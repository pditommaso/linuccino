# Architecture

Linuccino is one Java process with a whole Linux machine inside: the kernel is JVM bytecode, and your program is arm64 code, run by an
interpreter and a translator written in Java.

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
        cpu["direct/<br/>runs arm64 code"]
        net["net/<br/>TCP/IP and file server"]
    end

    registry --> oci -->|one disk| guest
    program <-->|system calls| kernel
    cpu -->|run| program
    kernel <-->|Ethernet card| net <--> outside
```

## Key components

Two components come from the unkernel project, unchanged: the Linux kernel and its arm64 emulator. Two are part of Linuccino, in the `direct/`
package: an interpreter and a translator, which run your program faster than the emulator does.

```mermaid
flowchart LR
    subgraph unkernel["unkernel: WebAssembly, made JVM bytecode by Endive"]
        kernel[Linux kernel]
        emulator[arm64 emulator]
    end
    subgraph pkg["direct/: Linuccino, in Java"]
        cpu[Run loop]
        interpreter[Interpreter]
        translator[Translator]
        methods[Java methods]
    end
    kernel -->|run this program| cpu
    cpu -->|"system call, page fault,<br/>time slice over"| kernel
    cpu -->|cold code| interpreter
    cpu -->|hot code| methods
    interpreter -.->|"address that<br/>became hot"| translator
    translator -.->|writes| methods
    interpreter -->|"instructions it<br/>does not handle"| emulator
    methods -->|rare instructions| emulator
```

| Component | Source | Runs | Guest instructions a second |
|---|---|---|---|
| [unkernel](#unkernel) | unkernel project, as WebAssembly | the Linux kernel: everything outside your program's own code | not applicable: it is not arm64 code |
| [Emulator](#emulator) | part of unkernel | instructions the two below do not handle; everything with `--no-jit` | about 30 million |
| [Interpreter](#interpreter) | Linuccino, `direct/Interp` | cold code: all code at first | 110 million |
| [Translator](#translator) | Linuccino, `direct/Translator` | hot code, as Java methods | 650 million, once HotSpot has compiled the method |

Speeds were measured on a shell loop: see [Performance](performance.md#where-the-time-goes-now). The run loop in `direct/Cpu` picks between them:
see [The loop](#the-loop).

### unkernel

- **What it is.** The Linux kernel, compiled from C to one WebAssembly module by the [unkernel](https://github.com/pithings/unkernel) project, with
  an arm64 emulator linked in for user programs. At build time [Endive](https://github.com/bytecodealliance/endive) turns the module into JVM
  classes, which HotSpot compiles like any Java code. The kernel itself is therefore never emulated.
- **What it does.** System calls, processes, memory, file systems, TCP/IP, scheduling. It is Linux, not a reimplementation of its system calls, so
  images run unmodified.
- **Memory.** The module's memory is a set of `byte[]` arrays in the JVM, 256 MiB by default (`--mem`). Your program's pages are inside it, and the
  kernel's page tables say where.
- **Host interface.** The kernel imports a console, a clock, random numbers, block devices and a network card, implemented by `Machine`, `Disks`
  and `net/Net`. Each of its tasks runs on a thread of its own (`Tasks`).
- **Running a program.** The kernel calls its emulator with the program's registers and an instruction budget, the time slice. The call returns
  when the kernel is needed. The build redirects this call to `direct/Cpu` (`direct/Patch`), where the interpreter and the translator take over.

### Emulator

- **What it is.** An arm64 CPU written in C, part of unkernel, so it is JVM bytecode like the kernel. It is one function, which Endive has to split
  into 189 methods that share their variables in an array.
- **What it does.** It reads one instruction of the program, applies it to registers kept in the kernel's memory, and continues with the next. It
  handles every instruction, and reports system calls and faults to the kernel.
- **In the default mode** it runs only what the interpreter and the translator do not handle. In the two programs profiled in
  [Performance](performance.md#where-the-time-goes-now) that was 4 to 5% of the guest's time:
  - floating-point and vector arithmetic in cold code;
  - rare instructions in hot code, such as SHA and AES, and floating point that Java cannot reproduce exactly;
  - an instruction that faults: it is run again on the emulator, which reports the fault to the kernel;
  - the last instructions of a time slice, when fewer remain than the next block of translated code needs.
- **Reference.** `--no-jit` runs everything on the emulator, and `direct/Check` compares the interpreter's and the translator's results with its own.
- **Its own JIT** compiles hot arm64 code to WebAssembly. Only `--wasm-jit` uses it.

### Interpreter

- **What it is.** `direct/Interp`: a Java loop that decodes one instruction at a time with a `switch`.
- **What it does.** It runs cold code, which is all code at first. For each instruction it reads the word from the guest's memory, decodes it, and
  applies it to registers held in a Java array.
- **Coverage.** Integer arithmetic, branches, loads and stores, atomics. Every other instruction goes to the emulator, one at a time.
- **Hot code.** It counts arrivals at the targets of calls, returns and backward jumps. The 3,000th arrival at an address sends it to the
  translator, and interpretation continues until the method is ready.
- **Purpose.** It needs no preparation, unlike the translator, and is three to four times faster than the emulator. Translation can therefore wait
  for the 3,000th visit, which leaves HotSpot far fewer methods to compile.

### Translator

- **What it is.** `direct/Translator`, with `Simd` for vector instructions. The methods it writes call `Flags`, `Fp` and `Vec` at run time.
- **What it does.** It executes nothing itself. Starting at a hot address, it reads up to 64 instructions and writes one Java method with the same
  effect, using Java's class file API: guest registers become local variables, and branches inside the method become jumps.
- **Threads.** Translation runs on up to four threads of its own; the program continues in the interpreter meanwhile.
- **HotSpot** then compiles the method to machine code. That takes much longer than the translation, which is why only hot code is translated.
- **Limit.** Each method is a class, so a guest could fill the JVM with them. At 16,384, all are dropped: HotSpot unloads them, and what is
  still hot is translated again.
- **Coverage.** Integer, floating-point and most vector instructions. For a rare instruction, the method calls the emulator and then continues.

## Build

```mermaid
flowchart LR
    wasm["unkernel.wasm<br/>Linux + arm64 emulator"] -->|Endive| classes[JVM classes]
    classes -->|direct/Patch<br/>adds hooks| jar[linuccino.jar]
    source[Java source] -->|javac| jar
    jar -->|boot Linux once| snapshot[linuccino.snapshot<br/>a booted machine]
    snapshot -->|training run| aot[linuccino.aot<br/>loaded classes, profiles]
```

- Endive translates [unkernel](#unkernel), kernel and emulator, to JVM classes. Neither project needed a change.
- The snapshot is the guest's memory (16 MB), saved where the guest's init would take an image, so it serves every image. The kernel makes this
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

Your program is arm64 machine code, which the JVM cannot run. Three of the [key components](#key-components) deal with it:

- The **[interpreter](#interpreter)** starts at once, but decodes an instruction every time it runs.
- The **[translator](#translator)** decodes a piece of code once and writes a Java method for it, which takes time first.
- The **[emulator](#emulator)** runs what the two others do not handle.

Most code of a large program runs only a few times, and translating it would cost more than it saves: HotSpot has to compile each new method,
and that takes much longer than writing it. So all code starts in the interpreter, and only code that runs often is translated. HotSpot does the
same with Java bytecode.

This is the default mode; the other [modes](#modes) replace the translator, or leave it out.

### The loop

When the kernel lets a program run, it calls its emulator. The build has put a hook there, so the call arrives in `direct/Cpu`. That takes over
the program's registers, and then runs one piece of code after the other:

```mermaid
flowchart LR
    next[Next piece of<br/>arm64 code] --> known{Java method<br/>for it?}
    known -->|yes| method[Run the method]
    known -->|no| interpreter[Interpret it, one<br/>instruction at a time]
    method --> needed{Kernel<br/>needed?}
    interpreter --> needed
    needed -->|no| next
    needed -->|yes| kernel[Linux kernel,<br/>then go on]
```

- **With a method**, that runs and returns the address to go on from. It holds up to 64 instructions, and can loop within them.
- **Without one**, the interpreter goes on until a call, a return or a jump backwards leads to a place that has a method, or that has just become hot.
- **The kernel is needed** for a system call, a page fault, an interrupt, or at the end of a time slice. The registers go back to where the kernel
  expects them. Once it has done its part, it calls again, and the program goes on.

### From cold to hot

Code that keeps coming back gets faster in two steps, both on other threads while the program goes on:

```mermaid
flowchart LR
    cold["Interpreted<br/>110 million instructions/s"] -->|"3,000th visit:<br/>direct/Translator"| warm["Java method,<br/>interpreted by HotSpot"]
    warm -->|"at once:<br/>HotSpot compiles it"| hot["Machine code<br/>650 million instructions/s"]
```

HotSpot's bytecode interpreter is slower than `direct/Interp`. So the translator's thread calls each new method 300 times with an empty time
slice, which makes it return at once: the calls alone make HotSpot compile the method before the guest reaches it. Where the time of large programs
goes: see [Performance](performance.md#where-the-time-goes-now).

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
its arm64 code is the same, the method stays. If not, that code starts again in the interpreter, which reads the guest's memory each time and
so needs no such check.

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
- Only the guest's init can attach to the file server, before your program starts.

## Who translates what

| What | From → to | Done by | When |
|---|---|---|---|
| Linux kernel, including its arm64 emulator | wasm → JVM bytecode | Endive | at build time |
| Hot code of your programs | arm64 → JVM bytecode | `direct/Translator` | while running |
| Cold code of your programs | not translated, interpreted | `direct/Interp`; unkernel's emulator for the instructions it does not handle | while running |
| All of that bytecode | JVM bytecode → machine code | HotSpot | while running |

`direct/` uses no translation library, only Java's class file API to write the classes.

## Modes

These options change the table. They go before `run`, as in `./linuccino --no-jit run alpine`:

| Option | Hot code of your programs | Kernel | Use it to |
|---|---|---|---|
| none | arm64 → JVM bytecode, by `direct/` | translated at build time | run things: the fastest that works on every host |
| `--native` | copied as arm64 machine code, by `arm/` | the same | run images you trust much faster, on arm64 hosts: see [Native mode](native-mode.md) |
| `--wasm-jit` | arm64 → wasm, by the emulator's own JIT, then wasm → JVM bytecode, by Endive | the same | compare with the original design; slower to warm up and once warm |
| `--no-jit` | neither translated nor interpreted by `direct/`: the emulator runs everything | the same | check whether a problem comes from the interpreter or the translator |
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
| `direct/Interp` | Interpreter for code that is not hot |
| `direct/Translator`, `Simd` | arm64 to JVM bytecode; `Flags`, `Fp` and `Vec` are what it calls |
| `direct/Check` | Compares translated and interpreted instructions with the emulator: on random operands, and one by one as a program runs |
| `direct/Patch` | Build step: the hooks in the emulator |
| `arm/` | `--native`: see [Native mode](native-mode.md) |
| `Jit` | `--wasm-jit`: the emulator's wasm blocks to JVM classes |
| `Disks`, `Console` | Block devices, and the disk that carries what to start and the exit status; terminal, or framed stdin/stdout/stderr |
| `net/Net` | The network behind the guest's card: ARP, TCP, UDP, DNS, published ports |
| `net/P9` | File server for `-v` |
| `oci/Registry`, `Image`, `Login` | Pull and cache images; what `docker login` saved |
| `oci/Tree`, `Erofs`, `Tar` | Merge layers and write the disk |
| `guest/init` | The guest's first process for `run` (static Go program) |
