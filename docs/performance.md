# Performance

Measured on an Apple M5 Pro with Corretto 25. The guest has one CPU.

## Native mode

Wall time of whole commands, image cached (2026-12-26):

| | default | `--native` |
|---|---:|---:|
| Pi (a coding agent on Node.js), start | 39 s | 5.0 s |
| Python, a dozen large imports | 30 s | 3.2 s |
| `pip install six` | 74 s | 9 s |
| shell loop, 20,000 rounds | 3.9 s | 0.7 s |
| Node.js `console.log(1)` | 2.9 s | 1.3 s |
| Python `print(1)` | 2.7 s | 0.95 s |
| `alpine true` | 0.37 s | 0.5 s |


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

Start to a BusyBox prompt takes 1.3-1.5 s (V8: 0.2 s). CPU-bound work in the default mode is still **about 25-65 times slower than native**: in the
Go sample, `fib(32)` takes 593 ms against 9 ms, and SHA-256 of 16 MiB 321 ms against 12 ms. An idle Alpine uses about
750 MiB of host memory with 256 MiB for the guest.

## Where the time goes now

### Starting

`run alpine true` takes 0.36 s. By its own log (`-v`): the kernel's classes are ready 0.06 s after `main` starts, the snapshot is loaded at 0.1 s,
and the program has ended at 0.24 s. The rest is the JVM's own start and exit.

### Default mode: warm-up

Share of the samples of a profile (JFR) on the thread that runs the guest:

| | Python imports | Pi start |
|---|---:|---:|
| emulator: cold code | 24% | 49% |
| translated code, still in HotSpot's interpreter | 33% | 22% |
| translated code, compiled | 21% | 7% |
| translating | 9% | 14% |
| run loop, between translated units | 7% | 3% |
| Linux kernel | 5% | 3% |

Large programs run much code, and most of it only a few times. Each piece goes through three slow stages: the emulator until it is hot, then our
translation, then HotSpot's interpreter until HotSpot has compiled our method. Speeds are far apart: the emulator does about 22 million guest instructions a
second, compiled units about 190 million. HotSpot spent over 90 s of CPU time on other threads to compile for the 26 s of the Python run, and its queue for the
first compiler was hundreds of methods long.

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

- **Skipping WebAssembly.** The emulator's own JIT makes wasm, which Endive can turn into bytecode (`--wasm-jit`). Translating arm64 straight to bytecode is 4 to 10 times
  faster once warm: methods stay below the 8,000 bytes that HotSpot compiles, and calls between blocks mostly disappear.
- **Translating on other threads**, up to four. The guest goes on in the emulator meanwhile.
- **Translating sooner**: after 5 visits to a place instead of 20, which other threads made affordable.
- **Smaller flushes.** The kernel tells which pages it changed. Before, any change made us compare all translated code with memory again, about 1,000 times a second.

The last three together, some of it measured beside other tests:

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

- More compiler threads for HotSpot, or making it compile our methods sooner; only its first compiler was much worse.
- Units smaller than now, and shorter turns of the emulator between the searches for hot code, in the default mode.
- Translating after 3 visits instead of 5 in the default mode: the same for Pi, slower for Python.

## What could help next

| Idea | Would shorten |
|---|---|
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
- These settings exist for experiments, as `-D` options in `JAVA_OPTS`: `linuccino.direct.threshold`, `.stretch`, `.unit` and `.threads`, and `linuccino.arm.unit`,
  `.threshold` and `.pages`.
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
| Boot to the first program | about 0.35 s, JVM start included | 23-50 ms (its README) |

Wall time of whole commands, image cached, on the same Apple M5 Pro (2026-12-25, one to four runs). `golinux` v0.2.0 asks
Docker Hub which image the tag names on every run, which took 1-2 s of its figures; Linuccino does not. `golinux` has no JIT option on
its command line, so its column is its interpreter; its README reports 12 times faster for the loop and `sha256sum` with its block JIT.

| | Linuccino | `--wasm-jit` | `--no-jit` | golinux, with the lookup |
|---|---:|---:|---:|---:|
| `hello-world` | 0.35 s | 0.35 s | 0.35 s | 2.4 s |
| Python `print(1)` | 2.9 s | 9.1 s | 2.4 s | 2.0 s |
| shell loop, 20,000 rounds | 3.9 s | 15.9 s | 7.7 s | 3.1 s |
| `sha256sum` of 8 MiB | 1.4 s | 3.1 s | 14.3 s | 3.2 s |

What the JVM version would add is Linux containers inside a Java process, with only a JDK. If you do not need the JVM, use go-linux.
