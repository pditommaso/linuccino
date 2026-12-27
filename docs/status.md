# Status

A proof of concept. The host's CPU can be arm64 or amd64, since the kernel and, by default, the programs run as JVM bytecode: tested on
macOS arm64, and in CI on Linux amd64 and arm64. The images are linux/arm64 ones on every host: see [Limitations](#limitations).

## What works

- **Linux 7.3 boots in the JVM**, translated to JVM bytecode at build time. A cached `hello-world` takes about 0.3 s.
- **`run IMAGE`**: pulls an image from a registry, with your `docker login` if there is one, converts it to a disk, and runs it with its entrypoint,
  environment, user and directory. Separate stdout and stderr, binary-safe stdin, real exit codes, interactive terminal
  with Ctrl-C.
- **Real software**: Redis answers `set`/`get`, nginx serves pages over the guest's own TCP stack, and Python, Perl, Go and
  Node.js (which generates code of its own) programs run.
- **Network and host files**: containers reach the internet, publish ports, and use directories and volumes of the host.
- **Alpine and Debian 13** boot as full distros.
- **Hot guest code becomes JVM bytecode**: arm64 instructions are translated straight to JVM methods at run time.
- **`--native`** runs them as machine code instead, on arm64 hosts: 5 to 10 times faster for big programs.

## Limitations

- **Network:** IPv4 only, no `ping` beyond the gateway, no UDP ports with `-p`, and no network between machines. `--disk` machines have loopback only.
- **Images:** linux/arm64 only, on amd64 hosts too. Of an image built for several CPUs the arm64 variant is taken, and an image without
  one is refused. Running in a JVM does not change this: the programs in an image are machine code, and the emulator, the interpreter
  and the translator read only arm64 code. No zstd-compressed layers.
- **Storage:** disks are read-only, and changes outside `-v` live in the guest's memory. Extended attributes and file watchers do not
  work on volumes, and a `chmod` there changes your real files, except that it sets no setuid or setgid bit.
- **Speed and memory:** see [Performance](performance.md). Not for compute-heavy work: `pip install six` takes 33 seconds, `apk add curl` 13. `--native` helps, on arm64 hosts.
- **One guest CPU**, no snapshots of your own machines, no `exec` into a running machine, no Java API yet.
- **Process 1** is the init, not the program, so images built on s6-overlay will not start.
- **Terminal:** `run` keeps the window size it had at the start; `--disk` machines do not know it.

## Security

**Do not use it as a sandbox for hostile code.** Nobody outside the project has reviewed it. [Security](security.md) says what protects
the host, what was tested, and what is missing. In short:

- By default, guest programs run as JVM bytecode or in the emulator, so the JVM's own checks keep them inside the guest's memory. That is
  the only barrier: the JVM runs as you, with your files and your environment.
- With `--native` that rests on a verifier of this project, and a mistake there could let a program reach the host's memory or end the JVM.
  See [Native mode](native-mode.md#how-it-works).
- A container can reach whatever your own programs can on the network, your local network included, unless it has `--network none`.
  It cannot reach `localhost` of the host, but it does reach services of the host that listen on its other addresses.
- With `-v`, a container changes your real files. `:ro` prevents that. A link never leads out of the directory.
- Memory is limited, and `--timeout` and `--volume-quota` limit time and what volumes grow by. Processor time is not limited.
- Docker logins go only to the image's registry and its token service, and are never stored or printed.

## Next steps

Ideas, none of them started:

- `--native` on amd64 hosts, by translating arm64 to amd64 code
- saving a machine with your own program in it, and going on from there
- `exec` into a running machine
- keeping translated code between runs
