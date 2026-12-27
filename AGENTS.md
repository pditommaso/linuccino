# AGENTS.md

Linuccino runs Linux container images inside a JVM: a Linux kernel translated from WebAssembly to JVM bytecode, with user programs in arm64
code. Start with [Architecture](docs/architecture.md), which also says what each source file does.

## Commands

```sh
scripts/fetch-assets.sh       # once, and after each change in guest/
./gradlew assemble            # build; the launcher ./linuccino uses the result
scripts/smoke.sh              # all checks, about 90 s; pulls small images. Logs in build/smoke-*.log
python3 scripts/host_test.py  # only network and volumes
scripts/perf.py freeze /tmp/before; scripts/perf.py before=/tmp/before now=.   # wall times before and after a change
JAVA_OPTS='-Dlinuccino.direct.check=true -Dlinuccino.direct.fuzz=50000' ./linuccino run alpine true   # only the translator and the interpreter
JAVA_OPTS='-Dlinuccino.arm.fuzz=50000' ./linuccino --native run alpine true                          # only native mode, arm64 hosts
```

There are no unit tests: `scripts/smoke.sh` is the test suite, and CI runs it on Linux amd64 and arm64. Add new checks there.
`./linuccino -v run ...` prints timings and counters.

## Rules

- Java 25 and pure Java: no JNI, no native library, no new dependency without asking.
- Guest programs must behave the same in every mode. If something breaks, compare with `--no-jit`, which only emulates.
- A change in `direct/` or `arm/` needs its fuzz check, with 0 wrong.
- `arm/Verifier` must not trust `arm/Arm`, and refuses what it does not know. If `Arm` emits something new, teach the verifier exactly
  that, and add a case to its test. Never loosen it to make a program run.
- The hooks in `direct/Patch` fit only the kernel build that `scripts/fetch-assets.sh` pins.
- Do not commit what is downloaded or built: `assets/` images, `build/`, `cache/`, `volumes/`.

## Style

- Short code and short comments, which say why. Lines up to about 140 characters. Match the file you are in.
- Keep the README short. Details go to `docs/`; update them with the code, and measure before changing a number.
- Commits are signed and signed off: `git commit -s -S`.
