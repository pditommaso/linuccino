# Architecture

Linuccino is one Java process with a whole Linux machine inside: the kernel is JVM bytecode, and your program is arm64 code that the
kernel's emulator, or our translator, runs.

```mermaid
flowchart LR
    registry[(Image registry)]
    outside["Internet, published ports,<br/>host directories"]

    subgraph jvm[One JVM]
        oci["oci/<br/>merges the layers"]
        subgraph guest[Linux guest]
            kernel[Linux kernel<br/>as JVM bytecode]
            program[Your program<br/>arm64 code]
        end
        cpu["Emulator and direct/<br/>run arm64 code"]
        net["net/<br/>TCP/IP and file server"]
    end

    registry --> oci -->|one disk| guest
    program <-->|system calls| kernel
    cpu -->|run| program
    kernel <-->|Ethernet card| net <--> outside
```

## Build

```mermaid
flowchart LR
    wasm["unkernel.wasm<br/>Linux + arm64 emulator"] -->|Endive| classes[JVM classes]
    classes -->|direct/Patch<br/>adds hooks| jar[linuccino.jar]
    source[Java source] -->|javac| jar
    jar -->|boot Linux once| snapshot[linuccino.snapshot<br/>a booted machine]
    snapshot -->|training run| aot[linuccino.aot<br/>loaded classes, profiles]
```

- [unkernel](https://github.com/pithings/unkernel) is Linux compiled to one WebAssembly module, with an arm64 CPU emulator linked in for
  user programs. [Endive](https://github.com/bytecodealliance/endive) translates it to JVM classes. Neither needed a change.
- The snapshot is the guest's memory (16 MB), saved where our init would take an image, so it serves every image. The kernel makes this
  possible: it parks every task so that nothing of it is left on a JVM stack.
- The hooks belong to the exact kernel build that `scripts/fetch-assets.sh` downloads.

## What `run` does

```mermaid
sequenceDiagram
    actor user as You
    participant host as Linuccino
    participant registry as Registry
    participant init as Guest init
    participant program as Your program

    user->>host: linuccino run IMAGE
    opt image not in cache/, or --pull always
        host->>registry: manifest and layers
        registry-->>host: checked against their digests
        host->>host: merge the layers into one EROFS disk
    end
    host->>init: load the snapshot, or boot Linux
    host->>init: disks: the image, and what to start
    init->>init: overlay in memory, network, volumes
    init->>program: start
    program-->>user: output
    program-->>init: exit status
    init-->>host: exit status
    host-->>user: exit status
```

- **Images.** The layers are merged in Java, in memory. Nothing is unpacked on the host.
- **Init** (`guest/init`) puts an in-memory overlay on the read-only disk. Changes go away with the machine, except on volumes.
- **After a restore** the kernel sets the date and reseeds its random numbers.
- **Tasks.** Each kernel task runs on a virtual thread. A task switch hands over from one thread to the next, so only one runs at a time: the
  guest has one CPU.

## How your program's code runs

Your program is arm64 machine code, which the JVM cannot run. Two parts deal with it:

- The **emulator** performs the instructions. It reads one, works out what it means, does it, and goes on to the next. It can start at once, but
  repeats that work each time the same instruction comes round. It is part of unkernel, so it is JVM bytecode like the rest of the kernel.
- The **translator** (`direct/Translator`) performs nothing. It reads a piece of code once and writes a Java method that does the same. That takes
  time first, but then the method runs without reading the arm64 code again.

Most code of a large program runs only a few times, and translating it would cost more than it saves. So everything starts in the
emulator, and only what keeps coming back is translated. HotSpot does the same with Java bytecode.

This is the default mode; the other [modes](#modes) replace the translator, or leave it out.

### The loop

When the kernel lets a program run, it calls its emulator. The build has put a hook there, so the call arrives in `direct/Cpu`. That takes over the program's
registers, and then runs one piece of code after the other:

```mermaid
flowchart LR
    next[Next piece of<br/>arm64 code] --> known{Java method<br/>for it?}
    known -->|yes| method[Run the method]
    known -->|no| emulator[Emulate it, one<br/>instruction at a time]
    method --> needed{Kernel<br/>needed?}
    emulator --> needed
    needed -->|no| next
    needed -->|yes| kernel[Linux kernel,<br/>then go on]
```

- **With a method**, that runs and returns the address to go on from. It holds up to 250 instructions, and can loop within them.
- **Without one**, the emulator runs a stretch of up to 2,000 instructions before the loop looks again.
- **The kernel is needed** for a system call, a page fault, an interrupt, or at the end of a time slice. The registers go back to where the kernel
  expects them. Once it has done its part, it calls again, and the program goes on.

### From cold to hot

Code that keeps coming back gets faster in two steps, both on other threads while the program goes on:

```mermaid
flowchart LR
    cold["Emulated<br/>22 million instructions/s"] -->|"5th visit:<br/>direct/Translator"| warm["Java method,<br/>interpreted by HotSpot"]
    warm -->|"hot:<br/>HotSpot compiles it"| hot["Machine code<br/>190 million instructions/s"]
```

The slow start of large programs is the time they spend in the first two boxes: see [Performance](performance.md#where-the-time-goes-now).

### Inside a method

The method contains only the work itself. Roughly:

| arm64 | In the Java method |
|---|---|
| `add x0, x1, x2` | `x0 = x1 + x2`, with `long` values |
| `ldr x3, [x0]` | look up the guest's page in a small table, then read from a `byte[]` |
| `cmp x0, #10` | keep the two values; the flags are worked out only if something asks for them |
| `b.ne loop` | a jump, if the target is in the same method; if not, return its address |
| `svc #0` (system call) | return, and say that the kernel is needed |
| a rare instruction | call the emulator for it, then go on |

Floating-point results that Java cannot reproduce exactly are also left to the emulator.

### When code changes

Programs load libraries, and some, such as Node.js, write new machine code as they run. The kernel tells which pages changed.
Usually they hold only data, and nothing happens. If one holds translated code, every method is compared with memory once, before it runs again. If
its arm64 code is the same, the method stays. If not, that code starts again in the emulator.

## Network and host files

```mermaid
flowchart LR
    subgraph guest["Guest, 10.0.2.15"]
        app[Your program] <--> stack[Linux TCP/IP]
        mount["Volume, a 9p mount"] <--> stack
    end
    subgraph java[Linuccino]
        net["net/Net<br/>ARP, TCP, UDP, DNS"]
        sockets[Java sockets]
        p9["net/P9<br/>9P file server"]
    end
    stack <-->|Ethernet frames| net
    net <-->|"10.0.2.2"| p9
    net <--> sockets
    sockets <--> outside["Internet and<br/>published ports"]
    p9 <--> dirs[Host directories]
```

- `net/Net` ends the guest's connections and goes on with ordinary Java sockets, so nothing on the host needs configuring.
- Only our init can attach to the file server, before your program starts.

## Who translates what

| What | From → to | Done by | When |
|---|---|---|---|
| Linux kernel, including its arm64 emulator | wasm → JVM bytecode | Endive | at build time |
| Hot code of your programs | arm64 → JVM bytecode | our `direct/` package | while running |
| Cold code of your programs | not translated, emulated | unkernel's emulator, itself translated by Endive | while running |
| All of that bytecode | JVM bytecode → machine code | HotSpot | while running |

`direct/` uses no translation library, only Java's class file API to write the classes.

## Modes

These options change the table. They go before `run`, as in `./linuccino --no-jit run alpine`:

| Option | Hot code of your programs | Kernel | Use it to |
|---|---|---|---|
| none | arm64 → JVM bytecode, by `direct/` | translated at build time | run things: the fastest that works on every host |
| `--native` | copied as arm64 machine code, by `arm/` | the same | run images you trust much faster, on arm64 hosts: see [Native mode](native-mode.md) |
| `--wasm-jit` | arm64 → wasm, by the emulator's own JIT, then wasm → JVM bytecode, by Endive | the same | compare with the original design; slower to warm up and once warm |
| `--no-jit` | not translated: the emulator runs everything | the same | check whether a problem comes from translation; very short programs can be slightly faster |
| `--runtime-compile` | as with `--wasm-jit`, or not at all with `--no-jit` | translated at every start (about 4 s more), from the `--kernel` file if given | try another kernel build |
| `--no-snapshot` | the same as without it | the same, but Linux boots on every `run` (0.25 s more) | check whether a problem comes from the snapshot |

`--runtime-compile` cannot use `direct/`, whose hooks are added to the kernel's classes at build time, so it runs with the emulator's own JIT. HotSpot compiles the bytecode
in every mode except `--native`, where it compiles only the kernel. The snapshot serves the first four; with `--mem`, `--cmdline`, `--kernel` or `--runtime-compile`, Linux boots.
Timings are in [Performance](performance.md).

## Source files

| Source | Role |
|---|---|
| `Main`, `Run` | Command line; what `run` has to boot and start |
| `Machine` | The kernel's imports: console, clock, random, initrd, idle; stubs for absent devices |
| `Tasks` | Kernel tasks as threads |
| `Snapshot` | Save a machine, and load it |
| `direct/Cpu` | Run loop for programs: finds hot code, guest memory access, calls the emulator |
| `direct/Translator`, `Simd` | arm64 to JVM bytecode; `Flags`, `Fp` and `Vec` are what it calls |
| `direct/Check` | Compares translated instructions with the emulator, on random operands |
| `direct/Patch` | Build step: the hooks in the emulator |
| `arm/` | `--native`: see [Native mode](native-mode.md) |
| `Jit` | `--wasm-jit`: the emulator's wasm blocks to JVM classes |
| `Disks`, `Console` | Block devices, and the disk that carries what to start and the exit status; terminal, or framed stdin/stdout/stderr |
| `net/Net` | The network behind the guest's card: ARP, TCP, UDP, DNS, published ports |
| `net/P9` | File server for `-v` |
| `oci/Registry`, `Image`, `Login` | Pull and cache images; what `docker login` saved |
| `oci/Tree`, `Erofs`, `Tar` | Merge layers and write the disk |
| `guest/init` | The guest's first process for `run` (static Go program) |
