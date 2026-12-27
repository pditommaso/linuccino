# Security

**Do not use Linuccino as a sandbox for hostile code.** The default mode has one barrier between a guest and the host, and nobody outside the
project has reviewed it. This page says what protects the host, what a review in December 2026 tested, and what is missing.

It is about the default mode. `--native` runs guest code as machine code behind a verifier, which is a weaker barrier: see
[Native mode](native-mode.md).

## What the guest is assumed to do

The image and everything in it count as hostile. The program is root inside the guest, with every capability and no seccomp filter, so the
guest's kernel does not protect the host. A guest can therefore:

- run any arm64 code, and make new code as it runs;
- send any Ethernet frame to the network stack, and any request on the connection of a volume;
- read and write its two disks, and call any of the 28 host functions that the kernel imports, if it takes over the kernel.

## What protects the host

| Barrier | How it works |
|---|---|
| Memory | Guest code never runs as machine code of its own. It runs in the interpreter, as bytecode that the translator writes and the JVM checks, or in the emulator. Guest memory is Java `byte[]`s, so every access is bounds-checked. The default mode uses no `Unsafe`, foreign memory or JNI |
| Host functions | The kernel can call 28 functions: console, clock, random numbers, two disks, network card, task switch. The image disk is read-only. The kernel module is pinned by its SHA-256 |
| Host files | Reachable only through `-v`, by a 9p server in Java. It checks every name, follows no link, opens only files and directories, and gives each volume to one connection, which the guest's init takes before the program starts |
| Network | A TCP/IP stack in Java turns the guest's connections into Java sockets. It refuses the host's loopback (`127.0.0.0/8`, `0.0.0.0/8`), multicast and broadcast. `--network none` leaves only volumes. Published ports listen on `127.0.0.1` unless an address is given |
| Images | Layers are merged in memory and never unpacked on the host. Manifests fetched by digest, the configuration and every layer are checked against their digests. A `docker login` goes only to the image's registry and the token service it names |

## Limits

| Resource | Limit | Set by |
|---|---|---|
| Guest memory | 256 MiB | `--mem` |
| Java heap | 2 GB | launcher, `-Xmx` |
| Classes of translated code | 768 MB | launcher, `-XX:MaxMetaspaceSize` |
| Machine code of the JVM | 240 MB | HotSpot's default |
| Translated units | 16,384, then all are dropped and what is still hot comes back | `linuccino.direct.units` |
| Translations that wait | 1,024, then code stays interpreted until it is hot again | `linuccino.direct.waiting` |
| Connections, UDP ports | 1,024 and 256 | fixed |
| Open files of a volume | 65,536 | fixed |
| Time | none, unless `--timeout SECONDS` | option |
| What volumes may grow by | none, unless `--volume-quota MIB` | option |
| Processor time | none | |

A guest program of 480 KB that makes 60,000 pieces of hot code took the JVM from 0.8 to 3.9 GB before the limits on units. Now it stays
at about 2.6 GB, with 60,000 pieces and with 200,000. Programs that do no such thing are as fast as before, and `npm install express` needs
1.4 GB instead of 1.8.

## What was tested

| Test | Result |
|---|---|
| A service of the host on `127.0.0.1`, from the guest | not reachable |
| A service of the host on all interfaces, by the host's LAN address | **reachable** |
| Volume: links made on the host or in the guest, and `..` | never lead out |
| Volume: device nodes, pipes, writing with `:ro` | refused |
| Volume: a second 9p mount by the guest's root | refused |
| Volume: `chmod 6755` | the setuid and setgid bits are not set (fixed) |
| One file as a volume: changing the attributes of the export's root | refused (fixed: it changed the mode and time of the file's directory on the host) |
| A gzip layer whose bytes do not match the digest | refused (fixed: the check was lost inside Java's gzip reader) |
| 60,000 and 200,000 pieces of hot code | memory stays bounded (fixed) |
| A write to the status disk by the guest's root | **the exit status is forged**: `run` returned 42 for a program that ended with 7 |

`scripts/smoke.sh` repeats the tests of volumes, the quota, the time limit, and translated code with room for only 64 units. The tests of the
9p root, the digest and the memory were made once, by hand.

The same review made the host function that compiles WebAssembly for `--wasm-jit` refuse in every other mode.

## What is missing

In this order of weight:

1. **A second barrier.** The JVM runs as the user, with their files, their whole environment and their `docker login` in the same process.
   One mistake in HotSpot's compilers, in Endive, or in Linuccino's own host code gives the guest all of that. The shape of translated code is
   chosen by the guest, which is how compiler mistakes are usually reached. Nothing confines the process: no seccomp, Landlock or macOS sandbox.
2. **A network policy.** All that is not refused above is allowed: the local network, services of the host that listen on other addresses
   than loopback, and link-local addresses, where clouds keep instance credentials (`169.254.169.254`; read in the code, not tested). Names
   resolve as on the host, internal ones included.
3. **Limits on processor time and on images.** A guest can keep one core busy, and with new hot code also the translator's four threads and
   HotSpot's compiler threads. An image can be as large as the disk, and a tar with millions of entries fills the heap.
4. **Side channels.** Guest code shares the process and reads a clock of nanoseconds, so attacks of the Spectre kind on the JVM's memory are
   not excluded. Not tested.
5. **A barrier inside the guest.** The program is root in a chroot, and can write the disk that carries the exit status, so that status
   can be forged.
6. **Volumes are real files.** A guest can leave links that a program of the host follows later, fill the disk without `--volume-quota`,
   and change modes and times. Two machines on one directory could race each other past the check for links.
7. **Terminal.** With a terminal, the guest's output reaches it unfiltered, escape sequences included, as with `docker run -it`.
8. **Images, smaller points.** `a/b:1` and `a_b:1` share one entry of the cache. A tag is trusted to TLS alone. The registry chooses the token
   service that the login goes to.
9. **Assurance.** The fuzz checks compare the translator and the interpreter with the emulator: they find wrong results, not ways out. The
   network stack, the 9p server and the disks have no fuzz check. Unkernel, Endive and HotSpot were not reviewed.

## What a sandbox would take

1. Run each machine in a process of its own, with an empty environment, no credentials and the confinement that the system offers. Pull images
   in another process.
2. Refuse the host's own addresses, link-local and private networks unless asked for; or allow only what is listed.
3. Limit processor time, and the size of images.
4. Start the program without root's capabilities unless asked for.
5. Fuzz the network stack, the 9p server and the disks for ways out, and have the whole reviewed from outside.

`JAVA_OPTS=-XX:TieredStopAtLevel=1` takes HotSpot's larger compiler out of what has to be trusted, for less speed in long loops: see
[Performance](performance.md#tried-and-no-help).
