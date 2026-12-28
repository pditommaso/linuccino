# Linuccino

<img src="docs/logo.svg" alt="A penguin in a coffee cup" width="240">

Runs Linux container images **inside a JVM**. It boots a real Linux kernel, translated to JVM bytecode, and runs unmodified arm64
programs on it. No Docker, no hypervisor, no root, no native library: only Java.

```
$ ./linuccino run hello-world

Hello from Docker!
This message shows that your installation appears to be working correctly.
```

It is a proof of concept: it runs real software, but it is slow, and it is not a sandbox for hostile code. See [Status](docs/status.md)
and [Security](docs/security.md).

## Why

Linux containers normally need a Linux host or a virtual machine. [go-linux](https://github.com/goccy/go-linux) showed another way:
take a Linux kernel compiled to WebAssembly and make it part of an ordinary program. This project tries the same on the JVM, to find out
how far plain Java can go: a container that needs nothing but a JDK, and could one day run within a Java application.

If you do not need the JVM, use go-linux: it is faster and more complete.

## Features

- **Runs linux/arm64 images from any registry**, with your `docker login`: Redis, nginx, Python, Node.js, Perl, Go programs
- **On arm64 and amd64 hosts alike**: the images are arm64 ones on both, and run as JVM bytecode
- **Works like `docker run`**: environment, user, entrypoint, pipes, exit status, interactive terminal
- **Network**: internet access and published ports
- **Volumes**: directories and files of the host, and named volumes
- **Starts fast**: `hello-world` in about 0.3 s, from a snapshot of a booted kernel
- **Coding agents**: [ready-made images](docs/usage.md#coding-agents) run fx or Pi on a project of yours, and see only that directory of your files
- **Compiles hot code**: arm64 instructions become JVM bytecode while the program runs
- **Native mode**: on arm64 hosts, `--native` runs big programs 5 to 10 times faster, for images you trust

## Get started

You need Java 17 or later, Go 1.25 or later and curl. Gradle downloads Java 25, which the build uses, if it is missing.

```sh
scripts/fetch-assets.sh     # kernel and distro images, about 95 MB
./gradlew build
```

Then:

```sh
# An interactive shell; `exit` ends it
./linuccino run alpine

# A one-liner in Python
./linuccino run python:3.13-alpine python -c 'import sys; print(sys.version)'

# A page fetched with curl, over HTTPS
./linuccino run curlimages/curl -s https://example.com

# The current directory, in the container
./linuccino run -v "$PWD":/src -w /src alpine ls -l

# A web server on http://localhost:8080
./linuccino run -p 8080:80 -v "$PWD":/usr/share/nginx/html:ro nginx:alpine

# A coding agent on the current directory
./linuccino run -v "$PWD":/work -e OPENROUTER_API_KEY ghcr.io/pditommaso/linuccino-fx

# Faster, on an arm64 host
./linuccino --native run node:22-alpine node -e 'console.log("hi")'
```

`./linuccino -h` lists the options. If a program hangs on a terminal, run `pkill -f linuccino.Main` from another one.

## Documentation

- [Usage](docs/usage.md): options, network, volumes, coding agents, private images, snapshots, full distros
- [Status](docs/status.md): what works, limitations, next steps
- [Security](docs/security.md): what protects the host, what was tested, what is missing
- [Architecture](docs/architecture.md): how it works, the modes, the source files
- [Native mode](docs/native-mode.md): guest programs as machine code, and what keeps them inside
- [Performance](docs/performance.md): timings, what we learned, comparison with go-linux

## Credits

This project stands on other people's work.

Built on:

- **[unkernel](https://github.com/pithings/unkernel)**: a real Linux kernel compiled to WebAssembly, with the arm64 emulator that
  runs the programs. It is the kernel here, and its way of parking tasks makes the snapshot possible.
- **[Endive](https://github.com/bytecodealliance/endive)**: the WebAssembly runtime for the JVM, a fork of
  [Chicory](https://github.com/dylibso/chicory). It translates the kernel to JVM bytecode.

Similar projects, on the same kernel:

- **[go-linux](https://github.com/goccy/go-linux)**: a Linux machine inside a Go process, which runs container images. It inspired
  this project; the image disks follow its design, and the code that writes them is ported from it. See the
  [comparison](docs/performance.md#compared-with-go-linux).
- **[wasmkernel](https://github.com/Aditya1404Sal/wasmkernel)**: Linux sandboxes for Rust programs and AI agents, on wasmtime. It can
  save, restore and fork running machines. The idea to start from a snapshot came from there.

Also an inspiration: **[Rulidot](https://github.com/mayuki/Rulidot)**, the same idea on .NET.

## Licence

The source in this repository is under the [GNU GPL, version 2 or later](LICENSE), like unkernel's own code. Some of it comes from
MIT-licensed projects: see [NOTICE](NOTICE).

**Do not distribute a build yet**, nor a container image with one. The build translates unkernel's kernel (Linux and BusyBox, GPL-2.0-only) into
`build/linuccino-0.1.jar`, and runs it with Endive and Gson, which are under the Apache License 2.0. The Free Software Foundation considers
GPL-2.0-only and Apache-2.0 incompatible in one program. Building and running it yourself is fine. See `assets/COPYING.GPL-2.0` and
`assets/THIRD-PARTY.md`. Distro images carry their own licences.
