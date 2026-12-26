# Native mode

```sh
./linuccino --native run node:22-alpine node -e 'console.log(1)'
```

`--native` runs the guest's programs as machine code instead of JVM bytecode. It works on arm64 hosts: macOS, or Linux with a server
processor from about 2019 on, such as Graviton2. On others it stops with an error. Timings are in [Performance](performance.md#native-mode).

**Use it for images you trust.** Without it, the JVM itself keeps guest code inside the guest. With it, that rests on our own checks
of the machine code.

## How it works

The code is in `src/main/java/linuccino/arm`: Java only, through the Foreign Function & Memory API. The kernel stays JVM bytecode.

1. `Arm` copies the guest's instructions, up to 40 to a unit. It rewrites branches, loads and stores, and whatever names one of the seven registers
   it needs itself. The guest's memory is outside the Java heap, and a load or store goes through a table from guest pages to host addresses.
2. Each new instruction runs once in the emulator first, on scratch registers. What that does not know, the processor never sees: programs do
   try such instructions, OpenSSL for one, and in our process that would end the JVM.
3. `Verifier` then reads the finished machine code, without trusting `Arm`, and proves that each access to guest memory comes right after its check, is no
   longer than checked, and that nothing else reaches the host's memory, registers or stack. A unit it cannot prove stays in the emulator.
4. Pages of code are never writable and executable at one address.

The smoke checks compare random instructions with the emulator, break good units in 9,700 ways that the verifier must refuse, and run a hostile
program (`scripts/guest_hostile.py`). Nobody outside the project has reviewed it.

## Source files

All in `src/main/java/linuccino/arm`.

| Source | Role |
|---|---|
| `Arm` | Guest instructions to host instructions, and the code that enters and leaves them |
| `Verifier` | Proves a unit safe, or refuses it; also holds its own test |
| `NativeCpu` | Run loop, table of pages, cache of units, and the comparison with the emulator (`-Dlinuccino.arm.fuzz=N`) |
| `NativeMemory` | The guest's memory, outside the Java heap |
| `Host` | System calls of macOS and Linux, and which instructions the processor has |
