# Performance

Measured on an Apple M5 Pro with Corretto 25. The guest has one CPU.

## Native mode

Wall time of whole commands, image cached (2026-12-26):

| | default | `--native` |
|---|---:|---:|
| Pi (a coding agent on Node.js), start | 12 s | 5.0 s |
| Python, a dozen large imports | 14 s | 3.2 s |
| `pip install six` | 33 s | 9 s |
| shell loop, 20,000 rounds | 1.1 s | 0.7 s |
| Node.js `console.log(1)` | 1.1 s | 1.3 s |
| Python `print(1)` | 1.0 s | 0.95 s |
| `alpine true` | 0.31 s | 0.5 s |

The default column was 39, 30, 74, 3.9, 2.9, 2.7 and 0.37 s before the changes of [Default mode](#default-mode) below.


## Default mode and the others

Warm where noted. Rough sizes from single runs, against the same kernel on V8 (Node 26,
without its JIT for guest code):

| | JVM, first → fifth round | `--wasm-jit` | `--no-jit` | V8 |
|---|---:|---:|---:|---:|
| `sha256sum` of 8 MiB | 1.0 → 0.6 s | 2.3 → 2.0 s | 14 s | 0.65 s |
| shell loop, 20,000 rounds | 2.7 → 0.7 s | 8.5 → 4.7 s | 6.5 s | 1.3 s |
| Python, dicts and JSON | 1.0 → 0.4 s | 4.4 → 2.9 s | 2.8 s | |
| Python, floating point (four rounds) | 0.6 → 0.2 s | 4.6 → 2.7 s | 3.0 s | |
| 100 x fork + exec (three rounds) | 0.6 → 0.3 s | 1.0 → 0.4 s | | |

Start to a BusyBox prompt takes 0.7 s (V8: 0.2 s). CPU-bound work in the default mode is still **about 25-65 times slower than native**: in the
Go sample, `fib(32)` takes 593 ms against 9 ms, and SHA-256 of 16 MiB 321 ms against 12 ms. An idle Alpine uses about
750 MiB of host memory with 256 MiB for the guest.

## Where the time goes now

### Starting

`run alpine true` takes 0.31 s. By its own log (`-v`): the kernel's classes are ready 0.04 s after `main` starts, the snapshot is loaded at 0.09 s,
and the program has ended at 0.2 s. The rest is the JVM's own start and exit. Of the 0.05 s for the machine, 0.02 s is a collection of garbage that
only moves the guest's new memory; a larger young generation saves it, but no setting helped beyond what differs from run to run.

### Default mode: warm-up

Share of the samples of a profile (JFR) on the thread that runs the guest:

| | Python imports | Pi start |
|---|---:|---:|
| translated code, compiled | 57% | 37% |
| our interpreter: cold code | 15% | 37% |
| run loop, between translated units | 15% | 10% |
| Linux kernel | 8% | 5% |
| emulator: what the interpreter does not know | 4% | 5% |
| translated code, still in HotSpot's interpreter | 1% | 4% |
| translating | 0% | 1% |

Large programs run much code, and most of it only a few times. Speeds are far apart, in million guest instructions a second for the shell loop: the
emulator about 30, a unit in HotSpot's interpreter 47, our interpreter 110, a unit compiled by HotSpot's first compiler 240, by its second 650. So a unit
is worth making only for code that runs thousands of times, and HotSpot's work on it is what counts: it still spends 48 s of CPU time on other threads to
compile for the 14 s of the Python run. Python leaves a unit after 20 instructions on average, for the next piece of its own interpreter: that is the run loop's share.

`apk add curl` takes 13 s, a third of it in the emulator: for 13 million SHA-1 and AES instructions, which units leave to it one at a time.

### Native mode: everything but the guest's code

| | Node.js `console.log(1)` | Python imports | Pi start |
|---|---:|---:|---:|
| whole command | 1.25 s | 3.2 s | 5.0 s |
| guest code, as machine code | 0.06 s | 1.4 s | 1.25 s |
| translating, verifier included | 0.7 s | 0.7 s | 1.75 s |
| run loop: finding and comparing code, page misses | 0.1 s | 0.4 s | 0.9 s |
| start, kernel, exit | 0.4 s | 0.7 s | 1.1 s |

- Guest code runs at about 1.9 billion instructions a second here. More speed there would hardly shorten such a start.
- **Translating** is the largest part for Node.js. Pi's start makes 67,000 units. About a fifth of the time goes to asking the emulator whether it knows an instruction.
- **Flushes**: Node.js changes its own code, and Pi's start flushes everything 8,200 times. After each, a unit is compared with memory before it runs again.
- **Code size**: about 11 host instructions for one of the guest, mostly the check of each load and store, and the cold paths behind them.
- **The kernel** is bytecode, and much of it still runs in HotSpot's interpreter in such a short time. No mode speeds that up.

## What made it faster

### Starting

The snapshot and the faster exit took a cached `hello-world` from 0.95 to 0.35 s. The lines below are `run alpine true` with and without each step, on 2026-12-26 (median of 5 to 7):

| | without | with |
|---|---:|---:|
| Image used without asking the registry (slow connection) | 5.2 s | 0.37 s |
| AOT cache | 0.76 s | 0.36 s |
| Snapshot of a booted kernel | 0.62 s | 0.36 s |
| Neither AOT cache nor snapshot | 1.03 s | |

- **No registry lookup.** The first version asked the registry on every run which image a tag names now, as `golinux` does. That takes a login token and a request or two:
  1-2 s with Docker Hub, and 5 s on the slow connection of the measurement above. Now an image that was pulled is used as it is, as `docker run` does.
  `--pull always` asks. The HTTP client is not even created for a cached image, as its thread would delay the exit.
- **AOT cache** (JEP 483, 514 and 515; `scripts/aot.sh`). The build ends with a training run, which writes `build/linuccino.aot` (47 MB): classes already loaded and linked, and
  the profiles of the methods. HotSpot then compiles the emulator and the kernel sooner. It counts most since there is a snapshot: before, it saved about 10%.
  It fits only the Java and the jar that made it. With another Java the start is just slower. The build deletes it when the jar changes, as Java 25 was seen
  to load old classes from it.
- **Snapshot.** The build boots Linux once and saves the machine (16 MB). See [Usage](usage.md#snapshot-start-without-booting-linux).
- **Exit.** HotSpot waits up to 0.3 s for threads that sit in a native call, such as a read of stdin. Reading it through a channel, which the exit closes, saves that.
- **Disks.** An image is converted once, to one EROFS disk in `cache/`. The guest reads only the blocks it needs from it.

### Default mode

Whole commands with and without each step, on 2026-12-26 (median of 2 or 3, taken in turn). The flags are those of the launcher:

| | before | only the flags | all but the flags | all, units of 250 | all |
|---|---:|---:|---:|---:|---:|
| Python `print(1)` | 2.65 s | 2.61 s | 1.75 s | 1.20 s | 1.02 s |
| shell loop, 20,000 rounds | 3.66 s | 1.95 s | 1.46 s | 1.71 s | 1.17 s |
| Python, dicts and JSON | 16.2 s | 12.8 s | 7.8 s | 8.0 s | 7.0 s |
| Python imports | 33.4 s | 23.8 s | 14.0 s | 16.4 s | 14.1 s |
| Pi start | 35.7 s | 33.8 s | 12.4 s | 15.6 s | 11.6 s |

- **An interpreter of our own for cold code** (`direct/Interp`). The emulator is one function of unkernel that Endive had to split into 189 methods, which share
  their variables in an array. Ours does the common instructions three to four times faster, in one method. It counts where calls, returns and jumps backwards
  lead, so hot code is found exactly, and not by where a stretch of 2,000 emulated instructions happened to end.
- **Translating much later**: at the 3,000th visit, not the 5th. With a fast interpreter, a unit pays only for what runs very often, and HotSpot has fewer to compile.
- **Smaller units**: 64 instructions, not 250. HotSpot's second compiler took 39 ms for a unit, now 15 ms, and its first 1 ms instead of 5.
- **More compiler threads for HotSpot.** It takes 4 on 8 to 15 cores, one of them for its first compiler, and they were busy all the time. The launcher asks for
  three for every four cores.
- **No traps** (`-XX:PerMethodTrapLimit=0`). HotSpot compiles a branch that was never taken as a trap, and drops the machine code when it is taken after all. In a
  unit that is the end of a time slice, once for each of its blocks: 1,076 times in one start of Pi, and each time the unit was back in HotSpot's interpreter.
  Alone it takes a quarter off the shell loop, the threads alone a third.
- **Warming a unit**: the translator's thread runs it 300 times with no time left, so that HotSpot compiles it before the guest comes to it. Worth 1 to 5%.
- **Skipping WebAssembly.** The emulator's own JIT makes wasm, which Endive can turn into bytecode (`--wasm-jit`). Translating arm64 straight to bytecode is 4 to 10 times
  faster once warm: methods stay below the 8,000 bytes that HotSpot compiles, and calls between blocks mostly disappear.
- **Translating on other threads**, up to four. The guest goes on in the interpreter meanwhile.
- **Dropping all units at 16,384**, and letting at most 1,024 wait for the translator. That is a limit for [security](security.md#limits), and
  costs no time: `npm install express`, which makes 36,000 units, takes 65 s with or without it, and 1.4 GB of memory instead of 1.8.
- **Smaller flushes.** The kernel tells which pages it changed. Before, any change made us compare all translated code with memory again, about 1,000 times a second.

Translating on other threads, sooner than then, and smaller flushes together, before the steps above, some of it measured beside other tests:

| | before | after |
|---|---:|---:|
| Pi start | 66-76 s | 41-49 s |
| Python imports | 56-58 s | 31-34 s |
| `pip install six` | 118 s | 72 s |
| `apk add curl` | 28 s | 18 s |

### Native mode

Machine code needs no warm-up, which is most of the gain. Then, for Pi's start:

| | before | after |
|---|---:|---:|
| Units of at most 40 instructions instead of 300: less is translated in vain | 12.4 s | 8.6 s |
| Translating at the first visit instead of the third: the emulator runs almost nothing | 8.8 s | 4.7 s |

A larger table of guest pages (16,384 entries instead of 1,024) cut its misses in the Python run from 3.6 to 0.2 million, for about 0.3 s. The verifier cost too little to measure.

### Tried, and no help

- Only HotSpot's first compiler, as the default (`JAVA_OPTS=-XX:TieredStopAtLevel=1`): 15 to 25% less for starts, such as 10.8 s for the Python imports
  and 9.8 s for Pi, as no unit waits for the second one. But 15% more for Python's floating point, and a loop that runs long is 2.7 times slower. Use it
  for programs known to be short.
- HotSpot's settings for when it moves a method from one compiler to the next (`Tier3DelayOn`, `Tier3DelayOff`, `Tier4InvocationThreshold`): nothing, or within what
  differs from run to run.
- Warming units when they were made at the 20th or 127th visit: 10 to 20% slower, as HotSpot then compiles many that are hardly used.
- Leaving the next 16 or 64 instructions to the emulator when the interpreter does not know one: 5 to 20% slower than one at a time.
- Units of 30 instructions: 10% slower for `sha256sum`. Of 150: up to 14% slower. Of 250: 10 to 40%.
- One thread for all kernel tasks (`jdk.virtualThreadScheduler.parallelism=1`), platform threads, the parallel collector, the guest's memory allocated
  as old (`PretenureSizeThreshold`): within what differs from run to run.

## What could help next

| Idea | Would shorten |
|---|---|
| SHA-1, SHA-256, AES and polynomial multiply instructions in Java | downloads and package installs: a third of `apk add curl` |
| Units that keep the registers in the `Cpu` at the end of each block: a fault then needs no local variable, and HotSpot has far less to compile | HotSpot's work, and the run loop |
| The interpreter: vector instructions, and loads and stores without a call | cold code |
| Save a machine with the program already started | almost all of a large program's start, in every mode |
| Keep translated code between runs | translating; in the default mode HotSpot would still have to compile it |
| Native mode: jump between units through fewer checks, reuse the check of a page for the next access | the guest's own code |
| Native mode: tell the page tables of processes apart, instead of flushing all when the kernel changes to another | the run loop; how many of the flushes come from that is not measured |
| Java 28, whose AOT cache also stores compiled code (JEP 544) | the start: before there was a snapshot, an early-access build took 0.44 s for `alpine true` instead of 0.97 s |

## How to measure

```sh
./linuccino -v run alpine true                                 # when each step was done, and counters of the translator
JAVA_OPTS=-XX:AOTMode=auto ./linuccino run alpine true         # without the AOT cache
./linuccino --no-snapshot run alpine true                      # without the snapshot
JAVA_OPTS='-XX:StartFlightRecording=filename=/tmp/a.jfr' ./linuccino run alpine true   # a profile, for `jfr print` or JDK Mission Control
```

- JFR does not see machine code: in native mode it shows only the Java side.
- Run one at a time: the translator and HotSpot use several cores, and runs side by side slow each other down.
- `scripts/perf.py` runs a set of commands for several builds or settings in turn, and prints the median and the best of each: see its first lines.
  Other programs on the host change a long run by 10% and more, so compare runs taken in turn, not on different days.
- `JAVA_OPTS='-Dlinuccino.direct.check=true -Dlinuccino.direct.threshold=32767' ./linuccino -v run IMAGE ...` runs every interpreted instruction on the
  emulator too, and counts where they differ: 300 million instructions of Python, Node.js and BusyBox, none wrong.
- These settings exist for experiments, as `-D` options in `JAVA_OPTS`: `linuccino.direct.threshold`, `.unit`, `.warm`, `.threads`, `.units` and `.waiting`, and `linuccino.arm.unit`,
  `.threshold` and `.pages`. `JAVA_OPTS` comes after the launcher's own options, so `-XX:CICompilerCount` and `-XX:PerMethodTrapLimit` can be given there too.
- The launcher sets `-XX:-DontCompileHugeMethods`, which `--wasm-jit` needs: its methods are larger than HotSpot's limit.

## Compared with go-linux

Both run the same kernel family and share the same idea: translate unkernel's WebAssembly to the host language ahead of time.
The image design here is go-linux's, and `Tree` and `Erofs` are ported from it. For python:3.13-alpine, redis:7-alpine,
nginx:alpine and perl:5-slim the disks are byte for byte the ones its converter writes, apart from the build time.

| | Linuccino | go-linux |
|---|---|---|
| Maturity | proof of concept | released library and command |
| Kernel becomes | JVM bytecode (Endive) | Go source (wasm2go), compiled to native code |
| Hot guest code becomes | JVM bytecode by default; native arm64 code, opt-in, on arm64 hosts | native code, opt-in, on arm64 and amd64 hosts |
| Use as | command | Go library, `golinux` command, Docker Engine API |
| `run` an image, `-e -u -w --entrypoint` | yes | yes |
| Outside network, `-p` | yes, allowed by default | yes, denied by default |
| Host directories, `-v` | yes | yes |
| Snapshots of your own machines, `exec`, several machines on a network | no | yes |
| zstd layers | no | yes |
| Isolation | not reviewed | a design goal, with checks on generated code |
| Boot to the first program | about 0.3 s, JVM start included | 23-50 ms (its README) |

Wall time of whole commands, image cached, on the same Apple M5 Pro (2026-12-25, one to four runs; the first column again on 2026-12-26). `golinux` v0.2.0 asks
Docker Hub which image the tag names on every run, which took 1-2 s of its figures; Linuccino does not. `golinux` has no JIT option on
its command line, so its column is its interpreter; its README reports 12 times faster for the loop and `sha256sum` with its block JIT.

| | Linuccino | `--wasm-jit` | `--no-jit` | golinux, with the lookup |
|---|---:|---:|---:|---:|
| `hello-world` | 0.27 s | 0.35 s | 0.35 s | 2.4 s |
| Python `print(1)` | 1.0 s | 9.1 s | 2.4 s | 2.0 s |
| shell loop, 20,000 rounds | 1.1 s | 15.9 s | 7.7 s | 3.1 s |
| `sha256sum` of 8 MiB | 0.55 s | 3.1 s | 14.3 s | 3.2 s |

What the JVM version would add is Linux containers inside a Java process, with only a JDK. If you do not need the JVM, use go-linux.
