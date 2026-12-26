package linuccino;

import java.util.HashMap;
import java.util.Map;
import run.endive.compiler.InterpreterFallback;
import run.endive.compiler.MachineFactoryCompiler;
import run.endive.runtime.*;
import run.endive.runtime.Memory;
import run.endive.wasm.Parser;
import run.endive.wasm.WasmModule;

/**
 * Host side of the kernel's JIT for user programs. The CPU emulator in the kernel turns hot arm64
 * code into small wasm modules; here each one becomes a JVM class, which HotSpot then compiles.
 * The kernel calls it through a slot of its own function table.
 */
final class Jit {
    /** Available, 32-bit memory, function table offered. No SIMD, no tail calls. */
    static final int CAPS = 1 | 2 | 16;

    private record Entry(int function, Instance instance) {}

    private final Memory mem;
    private final Map<Integer, Entry> original = new HashMap<>();
    private TableInstance table;
    int compiled, failed;
    long nanos, bytes;

    Jit(Memory mem) { this.mem = mem; }

    void attach(TableInstance kernelTable) { table = kernelTable; }

    long compile(int ptr, int len, int slot) {
        long t = System.nanoTime();
        try {
            WasmModule module = Parser.parse(mem.readBytes(ptr, len));
            ImportValues imports = ImportValues.builder().addMemory(new ImportMemory("env", "memory", mem))
                    .addTable(new ImportTable("env", "table", table)).build();
            Instance block = Instance.builder(module).withImportValues(imports)
                    .withMachineFactory(MachineFactoryCompiler.builder(module)
                            .withInterpreterFallback(InterpreterFallback.FAIL).compile())
                    .build();
            original.putIfAbsent(slot, new Entry(table.ref(slot), table.instance(slot)));
            table.setRef(slot, exportIndex(module, "f"), block);
            compiled++;
            bytes += len;
            return 0;
        } catch (RuntimeException e) {
            if (failed++ == 0) System.err.println("[jit] " + e);
            return -1; // the emulator goes on interpreting this block
        } finally {
            nanos += System.nanoTime() - t;
        }
    }

    void free(int slot) {
        Entry e = original.remove(slot);
        if (e != null) table.setRef(slot, e.function, e.instance);
    }

    private static int exportIndex(WasmModule m, String name) {
        for (int i = 0; i < m.exportSection().exportCount(); i++) {
            if (m.exportSection().getExport(i).name().equals(name)) return m.exportSection().getExport(i).index();
        }
        throw new IllegalArgumentException("no export " + name);
    }
}
