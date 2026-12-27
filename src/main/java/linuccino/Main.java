package linuccino;

import java.nio.file.*;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.Function;
import linuccino.net.Net;
import linuccino.net.P9;
import linuccino.kernel.Vmlinux;
import run.endive.compiler.*;
import run.endive.runtime.Instance;
import run.endive.wasm.*;

public final class Main {
    private static final String USAGE = """
            usage: linuccino [options]                             boot a shell
                   linuccino [options] run [run options] IMAGE [ARG...]   run a linux/arm64 container image
            run options:
              -e, --env NAME=VALUE    -u, --user USER[:GROUP]    -w, --workdir DIR    --entrypoint PROGRAM
              -v, --volume SOURCE:TARGET[:ro]   a directory or file of this machine, or the name of a volume (kept in volumes/)
              -p, --publish [IP:]PORT:GUESTPORT   this machine's port leads to the container's (without IP: 127.0.0.1 only)
              --network none          no access to the network (default: all of it, as with docker)
              --pull always|missing   whether to look for a newer image when there is one here (default: missing)
            options:
              --disk FILE         read-only disk image or tar (repeatable: /dev/wda, /dev/wdb, ...)
              --mem MIB           guest memory (default 256)
              --timeout SECONDS   stop the machine after this long, with exit status 124 (default: never)
              --volume-quota MIB  run: what the container may add to the volumes, in all (default: any amount)
              --cmdline TEXT      kernel command line
              --kernel FILE       kernel module (initramfs source; also the code with --runtime-compile)
              --runtime-compile   translate the module now instead of using the classes built in
              --no-split          with --runtime-compile: no method splitting
              --native            user programs as machine code: fast, but less isolated, so for images you trust; only on arm64
              --no-jit            interpret user programs only
              --wasm-jit          use the emulator's own JIT, through WebAssembly (slower)
              --no-snapshot       run: boot Linux, instead of going on from the snapshot the build made
              --make-snapshot FILE   boot, save the machine just before it would take an image, and end
              --platform-threads  kernel tasks on platform threads instead of virtual ones
              -v                  host timings""";

    private static final String KERNEL = "assets/unkernel.wasm";

    public static void main(String[] argv) throws Exception {
        String kernel = KERNEL, cmdline = null;
        List<Path> disks = new ArrayList<>();
        int mib = 256;
        long timeout = 0, quota = 0;
        boolean virtual = true, split = true, verbose = false, runtime = false, direct = true, jit = false;
        Run.Options container = null;
        Path snapshot = Path.of("build/linuccino.snapshot"), make = null;
        for (int i = 0; i < argv.length && container == null; i++) {
            switch (argv[i]) {
                case "--kernel" -> kernel = argv[++i];
                case "--cmdline" -> cmdline = argv[++i];
                case "--mem" -> mib = Integer.parseInt(argv[++i]);
                case "--timeout" -> timeout = Long.parseLong(argv[++i]);
                case "--volume-quota" -> quota = Long.parseLong(argv[++i]) << 20;
                case "--disk" -> disks.add(Path.of(argv[++i]));
                case "--no-snapshot" -> snapshot = null;
                case "--make-snapshot" -> make = Path.of(argv[++i]);
                case "--platform-threads" -> virtual = false;
                case "--runtime-compile" -> runtime = true;
                case "--no-jit" -> direct = jit = false;
                case "--wasm-jit" -> { direct = false; jit = true; }
                case "--native" -> System.setProperty("linuccino.native", "true");
                case "--no-split" -> split = false;
                case "run" -> container = runOptions(argv, i + 1);
                case "-v" -> verbose = true;
                default -> { System.err.println(USAGE); System.exit(2); }
            }
        }
        if (Boolean.getBoolean("linuccino.native")) {
            String no = !direct || runtime ? "does not go with --no-jit, --wasm-jit or --runtime-compile" : linuccino.arm.NativeCpu.unsupported();
            if (no != null) { System.err.println("linuccino: --native " + no); System.exit(125); }
        }
        long t0 = System.nanoTime();
        Path kernelFile = Path.of(kernel);
        Run run = null;
        if (container != null) {
            try {
                run = Run.prepare(container);
            } catch (java.io.IOException | IllegalArgumentException e) {
                System.err.println("linuccino: " + container.image + ": " + (e.getMessage() != null ? e.getMessage() : e));
                System.exit(125);
            }
            if (!disks.isEmpty()) { System.err.println("linuccino: --disk does not go with run"); System.exit(125); }
            disks.add(run.image().disk());
        }
        boolean runs = run != null || make != null;
        // Saved with the kernel built in, its own command line and the default memory size (checked again on loading).
        if (run == null || runtime || cmdline != null || !kernel.equals(KERNEL)) snapshot = null;
        if (cmdline == null) cmdline = runs ? Run.CMDLINE : new KernelImage(Files.readAllBytes(kernelFile)).cmdline();
        java.util.function.Supplier<byte[]> initrd = () -> {
            try {
                byte[] base = new KernelImage(Files.readAllBytes(kernelFile)).initrd();
                return runs ? Run.initrd(base) : base;
            } catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
        };
        // The build checked the module when it translated it: checking it again, as Vmlinux.load() does, takes 20 ms of every start.
        WasmModule module = runtime ? Parser.parse(Files.readAllBytes(kernelFile))
                : Parser.builder().withValidation(false).build().parse(() -> Vmlinux.class.getResourceAsStream("Vmlinux.meta"));
        Function<Instance, run.endive.runtime.Machine> code = runtime
                ? MachineFactoryCompiler.builder(module).withInterpreterFallback(InterpreterFallback.SILENT)
                        .withMethodSplitting(split).compile()
                : Vmlinux::create;
        if (verbose) System.err.printf("[host] kernel code ready in %d ms%n", ms(t0));

        // From here on the guest's terminal does the echo and line editing. The launcher restores the settings.
        if ("1".equals(System.getenv("LINUCCINO_TTY"))) new ProcessBuilder("stty", "raw", "-echo").inheritIO().start().waitFor();
        Console console = run == null ? new Console(System.out) : new Console(System.out, !run.tty());
        // A channel, as closing it ends a read that waits: the JVM's exit takes 0.3 s longer with a thread in one.
        var stdin = new java.io.FileInputStream(java.io.FileDescriptor.in).getChannel();
        var input = java.nio.channels.Channels.newInputStream(stdin);
        if (!runs) console.pump(input);
        Net net = null;
        if (run != null && (container.network || !run.exports().isEmpty())) {
            net = new Net(container.network, () -> console.interrupt(Machine.NET));
            if (!run.exports().isEmpty()) P9.serve(net, run.exports(), quota);
            try {
                if (container.network) for (var p : container.ports.entrySet()) net.publish(p.getKey(), p.getValue());
            } catch (java.io.IOException e) { System.err.println("linuccino: " + e.getMessage()); System.exit(125); }
        }
        CompletableFuture<Integer> ended = new CompletableFuture<>();
        CompletableFuture<Machine> made = new CompletableFuture<>();
        Path file = make;
        Disks attached = !runs ? new Disks(disks) : new Disks(disks, run == null ? null : run.spec(), s -> {
            if (s.equals("booted") && file != null) made.join().save(file);
            if (s.equals("ready")) console.ready(input);
            if (!s.startsWith("exit ")) return;
            console.close();
            ended.complete(Integer.parseInt(s.substring(5)));
        });
        long t1 = System.nanoTime();
        if (direct && runtime) jit = true; // the hooks are in the kernel translated at build time
        else linuccino.direct.Cpu.enabled = direct;
        Machine vm = new Machine(module, code, mib, initrd, cmdline,
                attached, console, runs, net, virtual, jit);
        made.complete(vm);
        boolean restored = snapshot != null && Files.exists(snapshot) && vm.restore(snapshot);
        if (!restored) vm.boot();
        if (verbose) System.err.printf("[host] %s after %d ms%n", restored ? "snapshot loaded" : "booting", ms(t0));
        int status;
        try {
            var end = CompletableFuture.anyOf(ended, vm.exit);
            status = (Integer) (timeout > 0 ? end.get(timeout, java.util.concurrent.TimeUnit.SECONDS) : end.get());
            if (run != null && !ended.isDone()) { // the kernel stopped before the program did
                System.err.println("linuccino: the machine stopped");
                status = 125;
            }
        } catch (ExecutionException e) {
            e.getCause().printStackTrace();
            status = 254;
        } catch (java.util.concurrent.TimeoutException e) {
            System.err.println("linuccino: stopped after " + timeout + " s");
            status = 124; // as timeout(1)
        }
        if (!vm.panicText().isEmpty()) System.err.println(vm.panicText());
        if (verbose) System.err.printf("[host] exit %d after %d ms, %d task switches%n", status, ms(t1), vm.switches());
        if (verbose && jit) System.err.printf("[host] jit: %d blocks (%d KiB of wasm) in %d ms, %d failed%n", vm.jit.compiled,
                vm.jit.bytes >> 10, vm.jit.nanos / 1_000_000, vm.jit.failed);
        if (verbose && linuccino.direct.Cpu.enabled) System.err.println("[host] " + linuccino.direct.Cpu.stats());
        System.out.flush();
        stdin.close();
        System.exit(status);
    }

    private static Run.Options runOptions(String[] argv, int i) {
        Run.Options o = new Run.Options();
        for (; i < argv.length && argv[i].startsWith("-") && i + 1 < argv.length; i += 2) {
            switch (argv[i]) {
                case "-e", "--env" -> o.env.add(argv[i + 1]);
                case "-u", "--user" -> o.user = argv[i + 1];
                case "-w", "--workdir" -> o.workdir = argv[i + 1];
                case "-v", "--volume" -> o.volumes.add(argv[i + 1]);
                case "-p", "--publish" -> {
                    try { Run.publish(o, argv[i + 1]); }
                    catch (IllegalArgumentException e) { System.err.println("linuccino: " + e.getMessage()); System.exit(125); }
                }
                case "--network", "--net" -> {
                    if (!argv[i + 1].matches("none|bridge|default")) { System.err.println("--network takes none or default"); System.exit(125); }
                    o.network = !argv[i + 1].equals("none");
                }
                case "--entrypoint" -> o.entrypoint = argv[i + 1];
                case "--pull" -> {
                    if (!argv[i + 1].matches("always|missing")) { System.err.println("--pull takes always or missing"); System.exit(125); }
                    o.pull = argv[i + 1].equals("always");
                }
                default -> { System.err.println("unknown run option " + argv[i] + "\n" + USAGE); System.exit(125); }
            }
        }
        if (i >= argv.length) { System.err.println(USAGE); System.exit(125); }
        o.image = argv[i];
        o.args.addAll(List.of(argv).subList(i + 1, argv.length));
        return o;
    }

    private static long ms(long since) { return (System.nanoTime() - since) / 1_000_000; }
}
