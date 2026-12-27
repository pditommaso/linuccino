package linuccino;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.Supplier;
import linuccino.net.Net;
import run.endive.runtime.*;
import run.endive.runtime.Memory;
import run.endive.wasm.WasmModule;
import run.endive.wasm.types.*;

/** One Linux kernel: the wasm module's memory, its imports and its tasks. */
final class Machine {
    private static final int SUCCESS = 0, BADF = 8, INVAL = 28;
    private static final long ENODEV = -19, EBUSY = -16;
    private static final int IRQ_NET = 2, IRQ_SNAPSHOT = 8, IRQ_DROP_CACHES = 11;
    static final int NET = 1 << IRQ_NET;
    private static final int CLOCK = 0, FD_READ = 1;

    interface Import { long call(long[] a); }

    final CompletableFuture<Integer> exit = new CompletableFuture<>();
    private final Map<String, Import> imports = new HashMap<>();
    private final Console console;
    private final Disks disks;
    /** Whether the guest has a network card, as the snapshot does; without {@code net}, nothing is behind it. */
    private final boolean card;
    private final Net net;
    private final Supplier<byte[]> initrdSource;
    private byte[] initrd;
    private final byte[][] args;
    private final Memory mem;
    private final Instance instance;
    final Jit jit;
    private final Tasks tasks;
    private final StringBuilder panic = new StringBuilder();
    private final SecureRandom random = new SecureRandom();
    /** When the guest's clock was at 0. */
    private long t0 = System.nanoTime();
    private Path snapshot;
    private int initrdPos;

    Machine(WasmModule module, Function<Instance, run.endive.runtime.Machine> code, int mib, Supplier<byte[]> initrd,
            String cmdline, Disks disks, Console console, boolean card, Net net, boolean virtual, boolean useJit) {
        this.disks = disks;
        this.card = card;
        this.net = net;
        this.console = console;
        this.initrdSource = initrd;
        this.args = new byte[][] {cstr("vmlinux"), cstr(cmdline)};
        int pages = mib * 16;
        this.mem = Boolean.getBoolean("linuccino.native") ? new linuccino.arm.NativeMemory(pages) : new ByteArrayMemory(new MemoryLimits(pages, pages));
        this.jit = new Jit(mem);
        wasi();
        unkernel(useJit);
        this.instance = Instance.builder(module).withMachineFactory(code).withStart(false)
                .withImportValues(link(module)).build();
        jit.attach(instance.exports().table("__indirect_function_table"));
        ExportFunction fork = instance.export("ret_from_fork");
        this.tasks = new Tasks(virtual, (prev, next) -> guard(() -> fork.apply(prev, next)));
    }

    void boot() {
        ExportFunction start = instance.export("_start");
        tasks.start(() -> guard(start::apply));
    }

    /** Goes on from a snapshot instead of booting. False if it does not fit. */
    boolean restore(Path file) throws IOException {
        long clock = Snapshot.load(file, mem, banner(), address("_end"));
        if (clock < 0) return false;
        t0 = System.nanoTime() - clock;
        mem.writeI32(address("wasm_host_irqs"), 0);
        ExportFunction resume = instance.export("kw_resume");
        tasks.start(() -> guard(resume::apply));
        return true;
    }

    /** Called by the guest's own write to the status disk: the kernel then parks all tasks and calls wasm_snapshot_point. */
    void save(Path file) {
        snapshot = file;
        int irqs = address("wasm_host_irqs");
        mem.writeI32(irqs, mem.readInt(irqs) | 1 << IRQ_SNAPSHOT | 1 << IRQ_DROP_CACHES);
    }

    private long snapshotPoint(long[] a) {
        if (snapshot == null) return EBUSY;
        try {
            if ((int) a[0] != 0) throw new IOException("no snapshot: error " + a[0] + ", " + Snapshot.text(mem, (int) a[1]));
            Snapshot.save(snapshot, mem, banner(), now(1), (int) a[2], (int) a[3]);
            exit.complete(0);
        } catch (IOException e) { exit.completeExceptionally(e); }
        throw new Tasks.Dropped();
    }

    private String banner() { return Snapshot.text(mem, address("linux_banner")); }
    private int address(String symbol) { return (int) instance.exports().global(symbol).getValue(); }

    long switches() { return tasks.switches; }

    private void guard(Runnable r) {
        try {
            r.run();
            exit.completeExceptionally(new IllegalStateException("a kernel task returned"));
        } catch (Tasks.Dropped e) {
            throw e;
        } catch (Throwable t) {
            exit.completeExceptionally(t);
        }
    }

    /** Every function the module imports; one without an implementation traps when called. */
    private ImportValues link(WasmModule module) {
        List<ImportFunction> fs = new ArrayList<>();
        ImportSection sec = module.importSection();
        for (int i = 0; i < sec.importCount(); i++) {
            if (!(sec.getImport(i) instanceof FunctionImport f)) continue;
            FunctionType type = module.typeSection().getType(f.typeIndex());
            Import impl = imports.get(f.name());
            if (impl == null && f.name().endsWith("_init")) impl = a -> ENODEV;
            Import fn = impl != null ? impl : a -> { throw new UnsupportedOperationException(f.name()); };
            boolean isVoid = type.returns().isEmpty();
            boolean i32 = !isVoid && type.returns().get(0).equals(ValType.I32);
            fs.add(new HostFunction(f.module(), f.name(), type, (inst, a) -> {
                long r = fn.call(a);
                return isVoid ? null : new long[] {i32 ? r & 0xffffffffL : r};
            }));
        }
        return ImportValues.builder().withFunctions(fs)
                .addMemory(new ImportMemory("env", "memory", mem)).build();
    }

    private void unkernel(boolean useJit) {
        imports.put("wasm_switch_to", a -> tasks.switchTo(a[0], a[1], (int) a[2] != 0, (int) a[3] != 0));
        imports.put("wasm_dump_stacktrace", a -> { mem.writeByte((int) a[0], (byte) 0); return 0; });
        imports.put("wasm_snapshot_point", this::snapshotPoint);
        imports.put("wasm_driver_console_size", a -> 0);
        imports.put("wasm_driver_block_info", a -> disks.info(mem, (int) a[0], (int) a[1]));
        imports.put("wasm_driver_block_submit", a -> disks.submit(mem, (int) a[0]));
        imports.put("wasm_driver_block_reap", a -> 0);
        imports.put("wasm_driver_net_init", a -> {
            if (!card) return ENODEV;
            mem.write((int) a[0], Net.MAC, 0, 6);
            return 0;
        });
        imports.put("wasm_driver_net_send", a -> {
            if (net != null) net.send(mem.readBytes((int) a[0], (int) a[1]));
            return a[1];
        });
        imports.put("wasm_driver_net_rx_len", a -> net == null ? 0 : net.nextLength());
        imports.put("wasm_driver_net_recv", a -> {
            byte[] f = net == null ? null : net.next();
            if (f == null) return 0;
            if (a[0] != 0) mem.write((int) a[0], f, 0, (int) Math.min(f.length, a[1]));
            return f.length;
        });
        imports.put("wasm_driver_virtio_init", a -> 0);
        imports.put("kw_host_jit_caps", a -> useJit ? Jit.CAPS : 0);
        // Only with --wasm-jit does the kernel have a reason to ask: otherwise it gets no code of its own choice into the JVM.
        imports.put("kw_host_jit_compile", a -> useJit ? jit.compile((int) a[0], (int) a[1], (int) a[2]) : -1);
        imports.put("kw_host_jit_free", a -> { jit.free((int) a[0]); return 0; });
    }

    private void wasi() {
        imports.put("args_sizes_get", a -> {
            mem.writeI32((int) a[0], args.length);
            mem.writeI32((int) a[1], args[0].length + args[1].length);
            return SUCCESS;
        });
        imports.put("args_get", a -> {
            int argv = (int) a[0], buf = (int) a[1];
            for (byte[] s : args) {
                mem.writeI32(argv, buf);
                mem.write(buf, s, 0, s.length);
                argv += 4;
                buf += s.length;
            }
            return SUCCESS;
        });
        imports.put("clock_time_get", a -> {
            if ((int) a[0] > 3) return INVAL;
            deliverInterrupts();
            mem.writeLong((int) a[2], now((int) a[0]));
            return SUCCESS;
        });
        imports.put("random_get", a -> {
            byte[] b = new byte[(int) a[1]];
            random.nextBytes(b);
            mem.write((int) a[0], b, 0, b.length);
            return SUCCESS;
        });
        imports.put("fd_write", this::fdWrite);
        imports.put("fd_read", this::fdRead);
        imports.put("poll_oneoff", this::poll);
        imports.put("sched_yield", a -> SUCCESS);
        imports.put("proc_exit", a -> {
            exit.complete((int) a[0]);
            throw new Tasks.Dropped();
        });
        // The initrd: the file "initrd" (fd 4) of the preopened "/" (fd 3).
        imports.put("fd_prestat_get", a -> {
            if ((int) a[0] != 3) return BADF;
            mem.writeI32((int) a[1], 0);
            mem.writeI32((int) a[1] + 4, 1);
            return SUCCESS;
        });
        imports.put("path_open", a -> {
            String path = new String(mem.readBytes((int) a[2], (int) a[3]), StandardCharsets.UTF_8);
            if (!path.equals("initrd")) return 44; // ENOENT
            initrd = initrdSource.get();
            initrdPos = 0;
            mem.writeI32((int) a[8], 4);
            return SUCCESS;
        });
        imports.put("fd_filestat_get", a -> {
            if ((int) a[0] != 4) return BADF;
            int p = (int) a[1];
            mem.fill((byte) 0, p, p + 64);
            mem.writeByte(p + 16, (byte) 4); // regular file
            mem.writeLong(p + 24, 1);
            mem.writeLong(p + 32, initrd.length);
            return SUCCESS;
        });
        imports.put("fd_close", a -> SUCCESS);
    }

    private long now(int clock) {
        return clock == 0 ? System.currentTimeMillis() * 1_000_000L : System.nanoTime() - t0;
    }

    private long fdWrite(long[] a) {
        int fd = (int) a[0], total = 0;
        if (fd != 1 && fd != 2) return BADF;
        for (int i = 0, v = (int) a[1]; i < (int) a[2]; i++, v += 8) {
            byte[] b = mem.readBytes(mem.readInt(v), mem.readInt(v + 4));
            if (fd == 1) console.write(b);
            else panic.append(new String(b, StandardCharsets.UTF_8));
            total += b.length;
        }
        mem.writeI32((int) a[3], total);
        return SUCCESS;
    }

    private long fdRead(long[] a) {
        int fd = (int) a[0], total = 0;
        if (fd != 0 && fd != 4) return BADF;
        for (int i = 0, v = (int) a[1]; i < (int) a[2]; i++, v += 8) {
            int p = mem.readInt(v), len = mem.readInt(v + 4), n;
            if (fd == 0) {
                byte[] b = console.read(len);
                mem.write(p, b, 0, n = b.length);
            } else {
                mem.write(p, initrd, initrdPos, n = Math.min(len, initrd.length - initrdPos));
                initrdPos += n;
            }
            total += n;
            if (n < len) break;
        }
        mem.writeI32((int) a[3], total);
        return SUCCESS;
    }

    /** Only the kernel's own thread writes its word of pending interrupts. The kernel reads the clock often enough. */
    private void deliverInterrupts() {
        int bits = console.takeInterrupts();
        if (bits == 0) return;
        int irqs = address("wasm_host_irqs");
        mem.writeI32(irqs, mem.readInt(irqs) | bits);
    }

    /** Subscriptions: a clock deadline and/or stdin. The kernel idles here. */
    private long poll(long[] a) {
        int in = (int) a[0], out = (int) a[1], n = (int) a[2];
        long[] deadline = new long[n];
        long wait = Long.MAX_VALUE;
        boolean stdin = false;
        for (int i = 0; i < n; i++) {
            int s = in + 48 * i;
            if (mem.read(s + 8) == CLOCK) {
                int id = mem.readInt(s + 16);
                long t = mem.readLong(s + 24);
                deadline[i] = (mem.readShort(s + 40) & 1) != 0 ? t : now(id) + t;
                wait = Math.min(wait, deadline[i] - now(id));
            } else if (mem.read(s + 8) == FD_READ && mem.readInt(s + 16) == 0) {
                stdin = true;
            }
        }
        if (wait > 0) console.idle(wait, stdin);
        deliverInterrupts();
        int events = 0;
        for (int i = 0; i < n; i++) {
            int s = in + 48 * i, tag = mem.read(s + 8);
            long bytes = 0;
            if (tag == CLOCK ? now(mem.readInt(s + 16)) < deadline[i] : (bytes = console.available()) == 0) continue;
            int e = out + 32 * events++;
            mem.fill((byte) 0, e, e + 32);
            mem.writeLong(e, mem.readLong(s));
            mem.writeByte(e + 10, (byte) tag);
            mem.writeLong(e + 16, bytes);
        }
        mem.writeI32((int) a[3], events);
        return SUCCESS;
    }

    String panicText() { return panic.toString().strip(); }

    private static byte[] cstr(String s) { return (s + "\0").getBytes(StandardCharsets.UTF_8); }
}
