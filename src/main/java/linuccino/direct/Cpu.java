package linuccino.direct;

import java.lang.invoke.*;
import java.nio.ByteOrder;
import java.util.*;
import java.util.concurrent.*;
import run.endive.runtime.*;
import run.endive.runtime.Memory;

/**
 * Experiment: runs the guest's arm64 code in place of the emulator's run loop (kw_run, see unkernel's include/kw_emu.h): hot code
 * as JVM bytecode translated straight from it, the rest in {@link Interp}. What neither knows, the emulator runs.
 */
public final class Cpu {
    /** Set before boot. The kernel's functions call the hooks below only through {@link Patch}. */
    public static volatile boolean enabled;
    public static final boolean CHECK = Boolean.getBoolean("linuccino.direct.check");
    /** How often the interpreter comes to a place before it is translated. */
    private static final int THRESHOLD = Math.min(Integer.getInteger("linuccino.direct.threshold", CHECK ? 5 : 3000), Short.MAX_VALUE);

    private static final int PHYS = 0, PGD = 8, IRQ = 16, BUDGET = 24, ICOUNT = 32, KIND = 40, ACCESS = 44, ADDR = 48, INSN = 56;
    private static final int PC = 256, NZCV = 264, FPCR = 268, FPSR = 272, TPIDR = 280, V = 288;
    static final int RUN = 0, OUT_OF_BUDGET = 1, SVC = 2, FAULT = 3, EVENT = 4;

    /** Translated code: runs from its first instruction, leaves the state in the Cpu, returns the next pc. */
    public abstract static class Unit { public abstract long run(Cpu c); }

    /** A pc that is hot: its first block's length, and its translation once made. */
    static final class Entry {
        long pc;
        int gen, n;
        /** Translating it did not work: it stays with the interpreter. */
        boolean failed;
        boolean fp;
        Unit unit;
        /** The same pc with a unit, while and after another thread makes it. */
        Future<Entry> next;
        long[] sitePc;
        int[] siteLeft;
        /** The code it was made from: pcs and words. */
        long[] codePc;
        int[] codeWord;
    }

    @SuppressWarnings("serial")
    static final class Fault extends RuntimeException {
        Fault() { super(null, null, false, false); }
    }
    static final Fault FAULTED = new Fault();

    // The guest's registers outside translated code; 31 is sp. Flags are kept as the operation that set them.
    public final long[] x = new long[32];
    /** The vector registers, low and high halves, while {@code vectors} says they are here and not in the kernel's memory. */
    public final long[] v = new long[64];
    private boolean vectors;
    /** The guest's cumulative inexact flag: once set, most floating point changes no flag. */
    boolean inexact;
    int fpcr;
    public int fk, left, reason, site;
    public long fa, fb;
    long pc;

    static final int SETS = 1024;
    final long[] readTag = new long[SETS], writeTag = new long[SETS], execTag = new long[SETS];
    final byte[][] readPage = new byte[SETS][], writePage = new byte[SETS][], execPage = new byte[SETS][];
    final int[] readBase = new int[SETS], writeBase = new int[SETS], execBase = new int[SETS];

    private final Memory mem;
    private final Instance instance;
    private final byte[][] pages;
    private long cpu, regs;
    private long reserved = -1;
    /** Where a store-exclusive found a page it may not write; -1: nowhere. */
    long denied = -1;
    private int reservedSize, event;
    private int gen = 1;
    private final Entry[] cache = new Entry[1 << 14];
    /** How often the guest came to a pc that has no entry, by the pc's low bits. */
    private final short[] heat = new short[1 << 16];
    private final Map<Long, Entry> entries = new HashMap<>();
    /** The pages that code of any entry came from. */
    private final TreeSet<Long> codePages = new TreeSet<>();
    /** Threads that translate while the guest goes on; 0: it waits. */
    private static final int THREADS = Integer.getInteger("linuccino.direct.threads", CHECK ? 0 : Math.clamp(Runtime.getRuntime().availableProcessors() / 2, 1, 4));
    private static final ExecutorService translators = THREADS == 0 ? null : Executors.newFixedThreadPool(THREADS, Thread.ofPlatform().daemon().name("translator-", 0).factory());
    /**
     * How many pcs may have an entry, and how many translations may wait. Each unit is a class, and each one that waits holds its
     * code: a guest that keeps making hot code would take the host's memory otherwise.
     */
    private static final int MAX_UNITS = Integer.getInteger("linuccino.direct.units", 1 << 14), MAX_WAITING = Integer.getInteger("linuccino.direct.waiting", 1024);
    private static final java.util.concurrent.atomic.AtomicInteger waiting = new java.util.concurrent.atomic.AtomicInteger();

    /** How often a new unit runs with no time left, so that HotSpot compiles it before the guest comes to it; 0: never. */
    private static final int WARM = Integer.getInteger("linuccino.direct.warm", 300);
    private static final ThreadLocal<Cpu> IDLE = ThreadLocal.withInitial(Cpu::new);

    public static int units, failed, forgotten;
    public static long nanos, native_, emulated, steps, exits;
    static final Map<Integer, Integer> STEPPED = new HashMap<>();
    static long checked;

    private static Cpu self;

    /** Not a guest's: for {@link #warm}. Its vector registers count as loaded, as it has no memory to load them from. */
    private Cpu() {
        mem = null;
        instance = null;
        pages = null;
        vectors = true;
    }

    /** A unit's first runs are in HotSpot's interpreter, which is slower than ours: these make HotSpot compile it, on the translator's thread. */
    static void warm(Unit unit) {
        Cpu idle = IDLE.get();
        for (int i = 0; i < WARM; i++) unit.run(idle);
    }

    private Cpu(Memory mem, Instance instance) {
        this.mem = mem;
        this.instance = instance;
        try {
            var f = ByteArrayMemory.class.getDeclaredField("pages");
            f.setAccessible(true);
            pages = (byte[][]) f.get(mem);
        } catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
        flush();
    }

    // ---- hooks, called by the patched kernel functions

    private static linuccino.arm.NativeCpu machine;
    private static int emulator(long cpu, long regs, Memory mem, Instance instance) {
        try { return (int) Emulator.RUN.invokeExact(cpu, regs, mem, instance); }
        catch (RuntimeException | Error e) { throw e; }
        catch (Throwable t) { throw new IllegalStateException(t); }
    }

    public static int run(long cpu, long regs, Memory mem, Instance instance) {
        if (machine != null) return machine.run(cpu, regs);
        if (mem instanceof linuccino.arm.NativeMemory m) {
            machine = new linuccino.arm.NativeCpu(m, instance, Cpu::emulator);
            return machine.run(cpu, regs);
        }
        if (self == null) self = new Cpu(mem, instance);
        return self.run(cpu, regs);
    }

    /** The emulator runs one of its less common instructions: IC IVAU, the guest made new code visible. */
    public static void generic(int word) { if (Translator.isIcIvau(word)) flushed(); }

    public static void flushed() { if (machine != null) machine.flushAll(); if (self != null) self.flush(); }

    private static final class Emulator {
        static final MethodHandle RUN, FLUSH;
        static {
            try {
                Class<?> c = Class.forName("linuccino.kernel.VmlinuxMachineFuncGroup_2");
                RUN = MethodHandles.privateLookupIn(c, MethodHandles.lookup()).findStatic(c, "kwemu_run",
                        MethodType.methodType(int.class, long.class, long.class, Memory.class, Instance.class));
                FLUSH = MethodHandles.privateLookupIn(c, MethodHandles.lookup()).findStatic(c, "func_15769",
                        MethodType.methodType(void.class, Memory.class, Instance.class));
            } catch (ReflectiveOperationException e) { throw new ExceptionInInitializerError(e); }
        }
    }

    // ---- the run loop

    public static void flushed(long start, long end) {
        if (machine != null) machine.flush(start >>> 12, end - 1 >>> 12);
        if (self != null) self.flush(start >>> 12, end - 1 >>> 12);
    }

    /** Pages changed. Usually they are data, and then the translated code stays good. */
    private void flush(long first, long last) {
        if (last - first >= 256) {
            Arrays.fill(readTag, -1);
            Arrays.fill(writeTag, -1);
            Arrays.fill(execTag, -1);
        } else for (long p = first; p <= last; p++) {
            int i = (int) p & SETS - 1;
            if (readTag[i] == p) readTag[i] = -1;
            if (writeTag[i] == p) writeTag[i] = -1;
            if (execTag[i] == p) execTag[i] = -1;
        }
        Long code = codePages.ceiling(first);
        if (code != null && code <= last) gen++;
    }

    private void flush() {
        Arrays.fill(readTag, -1);
        Arrays.fill(writeTag, -1);
        Arrays.fill(execTag, -1);
        gen++;
    }

    private int run(long cpu, long regs) {
        this.cpu = cpu;
        this.regs = regs;
        reserved = -1;
        long budget = mem.readLong((int) cpu + BUDGET);
        int limit = left = (int) Math.min(budget, 1 << 30);
        long before = emulated;
        int irq = (int) mem.readLong((int) cpu + IRQ);
        if (left == 0) return event(0, budget);
        // Nothing outside the kernel sets the word while the guest's one CPU runs.
        if (irq != 0 && mem.readInt(irq) != 0) return event(6, budget);
        load();
        int kind = loop();
        if (kind >= 0) store();
        long ran = limit - left, own = ran - (emulated - before);
        native_ += own;
        mem.writeLong((int) cpu + ICOUNT, mem.readLong((int) cpu + ICOUNT) + own);
        if (kind >= 0) {
            event(kind, budget - ran);
            if (kind == 2) {
                mem.writeI32((int) cpu + ACCESS, 1);
                mem.writeLong((int) cpu + ADDR, denied);
                denied = -1;
            }
            return kind;
        }
        mem.writeLong((int) cpu + BUDGET, budget - ran);
        return event;
    }

    /** The kind of the event that ended the run, or -1 when the emulator raised it (and wrote the state). */
    private int loop() {
        while (true) {
            if (left == 0) return 0;
            Entry e = cache[(int) (pc >> 2) & cache.length - 1];
            if (e == null || e.pc != pc || e.gen != gen) e = find();
            if (e != null && e.next != null && e.next.isDone()) e = install(e);
            if (e == null || e.unit == null || e.fp && fpcr != 0) { // not hot, or not translated yet
                switch (CHECK ? Check.step(this) : Interp.run(this)) {
                    case Interp.SVC -> { return 1; }
                    case Interp.DENIED -> { return 2; }
                    case Interp.EVENT -> { return -1; }
                    default -> { }
                }
                continue;
            }
            exits++;
            reason = RUN;
            pc = e.unit.run(this);
            switch (reason) {
                case RUN -> { }
                case SVC -> { return 1; }
                case OUT_OF_BUDGET -> { if (left > 0 && !emulate(left)) return -1; } // less than a block
                case FAULT -> {
                    pc = e.sitePc[site];
                    left += e.siteLeft[site];
                    if (denied != -1) return 2;
                    if (!emulate(1)) return -1;
                }
                case EVENT -> { return -1; }
                default -> throw new IllegalStateException();
            }
        }
    }

    /** The entry of the pc, which it has from when it is hot; null before, and where there is no code. */
    private Entry find() {
        Entry e = entries.get(pc);
        int slot = (int) (pc >> 2) & cache.length - 1, h = (int) (pc >> 2) & heat.length - 1;
        if (e != null && e.gen != gen && !unchanged(e)) { // other code now: it starts cold
            entries.remove(pc);
            if (cache[slot] == e) cache[slot] = null;
            heat[h] = 0;
            return null;
        }
        if (e == null) {
            if (heat[h] < THRESHOLD && ++heat[h] < THRESHOLD) return null;
            if (waiting.get() >= MAX_WAITING) { // the translators are behind: it has to come as often again
                heat[h] = 0;
                return null;
            }
            if ((e = Translator.scan(this, pc)) == null) return null;
            if (entries.size() >= MAX_UNITS) forget();
            entries.put(pc, e);
            codePages.add(pc >>> 12);
            translate(e);
        }
        e.gen = gen;
        cache[slot] = e;
        return e;
    }

    /** Drops all translated code, which HotSpot then unloads: what is still hot comes back. Units that other threads still make are not taken. */
    private void forget() {
        entries.clear();
        codePages.clear();
        Arrays.fill(cache, null);
        Arrays.fill(heat, (short) 0);
        gen++;
        forgotten++;
    }

    /** For the interpreter, after a jump to pc: whether the loop has a unit for it, or should make one. */
    boolean stop(long pc) {
        int i = (int) (pc >> 2);
        Entry e = cache[i & cache.length - 1];
        if (e != null && e.pc == pc) return e.unit != null || e.next != null && e.next.isDone();
        i &= heat.length - 1;
        return heat[i] >= THRESHOLD || ++heat[i] >= THRESHOLD;
    }

    /** The page of the code at pc, for the interpreter. False if there is none. */
    boolean fillExec(long pc) {
        int base = walk(pc, 8), i = (int) (pc >>> 12) & SETS - 1;
        if (base < 0 || (base & 4095) != 0) return false;
        execPage[i] = pages[base >>> 16];
        execBase[i] = base & 0xffff;
        execTag[i] = pc >>> 12;
        return true;
    }

    private boolean unchanged(Entry e) {
        long page = -1;
        int base = 0;
        for (int i = 0; i < e.codePc.length; i++) {
            long p = e.codePc[i];
            if (p >>> 12 != page) {
                if ((base = walk(p, 8)) < 0) return false;
                page = p >>> 12;
            }
            if (mem.readInt(base + (int) (p & 4095)) != e.codeWord[i]) return false;
        }
        return true;
    }

    private boolean translate(Entry e) {
        long t = System.nanoTime();
        try {
            Translator code = Translator.read(this, pc);
            if (translators != null) {
                Entry made = new Entry();
                made.pc = e.pc;
                made.n = e.n;
                waiting.incrementAndGet();
                e.next = translators.submit(() -> {
                    try {
                        code.translate(made);
                        return made;
                    } finally { waiting.decrementAndGet(); }
                });
                return false;
            }
            code.translate(e);
            for (long p : e.codePc) codePages.add(p >>> 12);
            units++;
            if (CHECK) Check.unit(this, e);
            return true;
        } catch (RuntimeException | LinkageError x) {
            if (failed++ < 5) x.printStackTrace();
            e.failed = true;
            return false;
        } finally { nanos += System.nanoTime() - t; }
    }

    /** Puts the unit that another thread made in the place of {@code e}, unless the guest has changed the code since. */
    private Entry install(Entry e) {
        Future<Entry> done = e.next;
        e.next = null;
        try {
            Entry made = done.get();
            if (!unchanged(made)) return e;
            for (long p : made.codePc) codePages.add(p >>> 12);
            made.gen = gen;
            entries.put(made.pc, made);
            cache[(int) (made.pc >> 2) & cache.length - 1] = made;
            units++;
            return made;
        } catch (InterruptedException | ExecutionException x) {
            if (failed++ < 5) x.printStackTrace();
            e.failed = true;
            return e;
        }
    }

    /** Runs {@code n} instructions on the emulator. False if that ended the run. */
    boolean emulate(int n) {
        store();
        mem.writeLong((int) cpu + BUDGET, n);
        try { event = (int) Emulator.RUN.invokeExact(cpu, regs, mem, instance); }
        catch (RuntimeException | Error e) { throw e; }
        catch (Throwable t) { throw new IllegalStateException(t); }
        int ran = n - (int) mem.readLong((int) cpu + BUDGET);
        left -= ran;
        emulated += ran;
        if (event != 0 || ran != n) return false;
        load();
        return true;
    }

    /** For translated code: instructions it leaves to the emulator, already charged. False: return at once. */
    public boolean step(long at, int n, int refund) {
        steps += n;
        if (Boolean.getBoolean("linuccino.direct.stats"))
            for (int i = 0; i < n; i++) STEPPED.merge(fetch(at + 4L * i), 1, Integer::sum);
        pc = at;
        left += refund;
        if (!emulate(n)) {
            reason = EVENT;
            return false;
        }
        left -= refund - n;
        return true;
    }

    private int event(int kind, long budget) {
        int c = (int) cpu;
        mem.writeLong(c + BUDGET, budget);
        mem.writeI32(c + KIND, kind);
        mem.writeI32(c + ACCESS, 0);
        mem.writeLong(c + ADDR, 0);
        mem.writeLong(c + INSN, 0);
        return kind;
    }

    void load() {
        int r = (int) regs;
        for (int i = 0; i < 32; i++) x[i] = mem.readLong(r + 8 * i);
        pc = mem.readLong(r + PC);
        fk = Flags.RAW;
        fa = mem.readInt(r + NZCV) >>> 28;
        fpcr = mem.readInt(r + FPCR);
        inexact = (mem.readInt(r + FPSR) & 16) != 0;
        vectors = false;
    }

    void store() {
        int r = (int) regs;
        for (int i = 0; i < 32; i++) mem.writeLong(r + 8 * i, x[i]);
        mem.writeLong(r + PC, pc);
        mem.writeI32(r + NZCV, Flags.nzcv(fk, fa, fb) << 28);
        if (vectors) for (int i = 0; i < 64; i++) mem.writeLong(r + V + 8 * i, v[i]);
    }

    /** For translated code that uses vector registers, on entry. */
    public void needVectors() {
        if (vectors) return;
        for (int i = 0; i < 64; i++) v[i] = mem.readLong((int) regs + V + 8 * i);
        vectors = true;
    }

    /** For {@link Check}: the floating-point control and vector registers, or puts them back. */
    byte[] vectors(byte[] put) {
        int at = (int) regs + NZCV + 4;
        if (put != null) mem.write(at, put, 0, put.length);
        return mem.readBytes(at, 800 - NZCV - 4);
    }
    int fpsr() { return mem.readInt((int) regs + FPSR); }
    void setFpsr(int f) { mem.writeI32((int) regs + FPSR, f); }
    void putVectors(long[] from) {
        System.arraycopy(from, 0, v, 0, 64);
        vectors = true;
    }
    /** For {@link Check}: another instruction at a pc, which the emulator has to notice. */
    void plant(long at, int word) {
        mem.writeI32(walk(at, 8) + (int) (at & 4095), word);
        try { Emulator.FLUSH.invokeExact(mem, instance); } catch (Throwable t) { throw new IllegalStateException(t); }
    }

    public static void flushEmulator(Memory mem, Instance instance) throws Throwable { Emulator.FLUSH.invokeExact(mem, instance); }

    int fetch(long at) {
        int base = walk(at, 8);
        return base < 0 ? 0 : mem.readInt(base + (int) (at & 4095));
    }

    // ---- guest memory

    /** The linear address of va's page, or -1. need: 2 read, 4 write, 8 execute (the page table's bits). */
    int walk(long va, int need) {
        if (va >>> 48 != 0) return -1;
        long phys = mem.readLong((int) cpu + PHYS), table = mem.readLong((int) cpu + PGD);
        for (int level = 3; level >= 0; level--) {
            long pte = mem.readLong((int) (phys + table + (va >>> 12 + 9 * level & 511) * 8));
            if ((pte & 1) == 0) return -1;
            table = (pte >>> 10 & (1L << 44) - 1) << 12;
            if ((pte & 14) == 0) continue;
            int all = need | 16 | 64 | (need == 4 ? 128 : 0); // user, accessed, dirty
            return level != 0 || (pte & all) != all || (pte & 6) == 4 ? -1 : (int) (phys + table);
        }
        return -1;
    }

    static final VarHandle L = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN),
            I = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN),
            S = MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.LITTLE_ENDIAN);

    public static long r64(Cpu c, long va) {
        int i = (int) (va >>> 12) & SETS - 1, o = (int) va & 4095;
        return c.readTag[i] == va >>> 12 && o <= 4088 ? (long) L.get(c.readPage[i], c.readBase[i] + o) : c.slowRead(va, 8);
    }
    public static long r32(Cpu c, long va) {
        int i = (int) (va >>> 12) & SETS - 1, o = (int) va & 4095;
        return c.readTag[i] == va >>> 12 && o <= 4092 ? (int) I.get(c.readPage[i], c.readBase[i] + o) & 0xffffffffL : c.slowRead(va, 4);
    }
    public static long r16(Cpu c, long va) {
        int i = (int) (va >>> 12) & SETS - 1, o = (int) va & 4095;
        return c.readTag[i] == va >>> 12 && o <= 4094 ? (short) S.get(c.readPage[i], c.readBase[i] + o) & 0xffffL : c.slowRead(va, 2);
    }
    public static long r8(Cpu c, long va) {
        int i = (int) (va >>> 12) & SETS - 1;
        return c.readTag[i] == va >>> 12 ? c.readPage[i][c.readBase[i] + ((int) va & 4095)] & 0xffL : c.slowRead(va, 1);
    }
    public static void w64(Cpu c, long va, long v) {
        int i = (int) (va >>> 12) & SETS - 1, o = (int) va & 4095;
        if (c.writeTag[i] == va >>> 12 && o <= 4088) L.set(c.writePage[i], c.writeBase[i] + o, v);
        else c.slowWrite(va, v, 8);
    }
    public static void w32(Cpu c, long va, long v) {
        int i = (int) (va >>> 12) & SETS - 1, o = (int) va & 4095;
        if (c.writeTag[i] == va >>> 12 && o <= 4092) I.set(c.writePage[i], c.writeBase[i] + o, (int) v);
        else c.slowWrite(va, v, 4);
    }
    public static void w16(Cpu c, long va, long v) {
        int i = (int) (va >>> 12) & SETS - 1, o = (int) va & 4095;
        if (c.writeTag[i] == va >>> 12 && o <= 4094) S.set(c.writePage[i], c.writeBase[i] + o, (short) v);
        else c.slowWrite(va, v, 2);
    }
    public static void w8(Cpu c, long va, long v) {
        int i = (int) (va >>> 12) & SETS - 1;
        if (c.writeTag[i] == va >>> 12) c.writePage[i][c.writeBase[i] + ((int) va & 4095)] = (byte) v;
        else c.slowWrite(va, v, 1);
    }

    private void fill(long va, boolean write) {
        int base = walk(va, write ? 4 : 2), i = (int) (va >>> 12) & SETS - 1;
        if (base < 0 || (base & 4095) != 0) throw FAULTED;
        if (write) {
            writePage[i] = pages[base >>> 16];
            writeBase[i] = base & 0xffff;
            writeTag[i] = va >>> 12;
        } else {
            readPage[i] = pages[base >>> 16];
            readBase[i] = base & 0xffff;
            readTag[i] = va >>> 12;
        }
    }

    private long slowRead(long va, int size) {
        fill(va, false);
        if ((va & 4095) + size > 4096) {
            long end = va + size - 1, v = 0;
            fill(end, false);
            for (int i = 0; i < size; i++) v |= r8(this, va + i) << 8 * i;
            return v;
        }
        return switch (size) { case 8 -> r64(this, va); case 4 -> r32(this, va); case 2 -> r16(this, va); default -> r8(this, va); };
    }

    private void slowWrite(long va, long v, int size) {
        fill(va, true);
        if ((va & 4095) + size > 4096) {
            fill(va + size - 1, true); // both pages, before the first byte
            for (int i = 0; i < size; i++) w8(this, va + i, v >>> 8 * i);
            return;
        }
        switch (size) { case 8 -> w64(this, va, v); case 4 -> w32(this, va, v); case 2 -> w16(this, va, v); default -> w8(this, va, v); }
    }

    // ---- less common operations of translated code

    /** 1 << size bytes. One look at the table for every size, so that it is small enough for HotSpot to put it where it is called. */
    static long read(Cpu c, long va, int size) {
        int i = (int) (va >>> 12) & SETS - 1, o = (int) va & 4095;
        if (c.readTag[i] != va >>> 12 || o > 4096 - (1 << size)) return c.slowRead(va, 1 << size);
        byte[] p = c.readPage[i];
        o += c.readBase[i];
        return switch (size) { case 3 -> (long) L.get(p, o); case 2 -> (int) I.get(p, o) & 0xffffffffL; case 1 -> (short) S.get(p, o) & 0xffffL; default -> p[o] & 0xffL; };
    }
    static void write(Cpu c, long va, long v, int size) {
        int i = (int) (va >>> 12) & SETS - 1, o = (int) va & 4095;
        if (c.writeTag[i] != va >>> 12 || o > 4096 - (1 << size)) { c.slowWrite(va, v, 1 << size); return; }
        byte[] p = c.writePage[i];
        o += c.writeBase[i];
        switch (size) { case 3 -> L.set(p, o, v); case 2 -> I.set(p, o, (int) v); case 1 -> S.set(p, o, (short) v); default -> p[o] = (byte) v; }
    }

    /** The bytes at va, which the guest reads and writes in one instruction: writable, and aligned to 1 << size. */
    private byte[] writable(long va, int size) {
        if ((va & (1 << size) - 1) != 0) throw FAULTED;
        int i = (int) (va >>> 12) & SETS - 1;
        if (writeTag[i] != va >>> 12) fill(va, true);
        return writePage[i];
    }
    private int offset(long va) { return writeBase[(int) (va >>> 12) & SETS - 1] + ((int) va & 4095); }
    private static long get(byte[] p, int o, int size) {
        return switch (size) { case 3 -> (long) L.get(p, o); case 2 -> (int) I.get(p, o) & 0xffffffffL; case 1 -> (short) S.get(p, o) & 0xffffL; default -> p[o] & 0xffL; };
    }

    /** The atomic memory operations; returns what was there. */
    public static long atomic(Cpu c, long va, long v, int op, int size) {
        byte[] p = c.writable(va, size);
        int shift = 64 - (8 << size);
        long old = get(p, c.offset(va), size), a = old << shift, b = v << shift;
        write(c, va, switch (op) {
            case 0 -> old + v;
            case 1 -> old & ~v;
            case 2 -> old ^ v;
            case 3 -> old | v;
            case 4 -> a > b ? old : v;
            case 5 -> a < b ? old : v;
            case 6 -> Long.compareUnsigned(a, b) > 0 ? old : v;
            case 7 -> Long.compareUnsigned(a, b) < 0 ? old : v;
            default -> v;
        }, size);
        return old;
    }
    public static long compareAndSwap(Cpu c, long va, long expected, long v, int size) {
        long old = get(c.writable(va, size), c.offset(va), size);
        if (old == (size == 3 ? expected : expected & (1L << (8 << size)) - 1)) write(c, va, v, size);
        return old;
    }
    /** DC ZVA. */
    public static void zero(Cpu c, long va) {
        va &= ~63;
        byte[] p = c.writable(va, 3);
        int o = c.offset(va);
        java.util.Arrays.fill(p, o, o + 64, (byte) 0);
    }
    public static long tpidr(Cpu c) { return c.mem.readLong((int) c.regs + TPIDR); }
    public static void setTpidr(Cpu c, long v) { c.mem.writeLong((int) c.regs + TPIDR, v); }

    public static long loadExclusive(Cpu c, long va, int size) {
        if ((va & (1 << size) - 1) != 0) throw FAULTED;
        long v = read(c, va, size);
        c.reserved = va;
        c.reservedSize = size;
        return v;
    }
    public static long storeExclusive(Cpu c, long va, long v, int size) {
        if ((va & (1 << size) - 1) != 0) throw FAULTED;
        boolean ok = c.reserved == va && c.reservedSize == size;
        if (ok && c.writeTag[(int) (va >>> 12) & SETS - 1] != va >>> 12 && c.walk(va, 4) < 0) {
            // Not for the emulator: it knows nothing of the reservation, so its store would fail without a fault, and forever.
            c.denied = va;
            throw FAULTED;
        }
        if (ok) write(c, va, v, size);
        c.reserved = -1;
        return ok ? 0 : 1;
    }

    public static String stats() {
        if (machine != null) return linuccino.arm.NativeCpu.stats();
        var top = STEPPED.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue()).limit(25)
                .map(e -> "%08x x%d".formatted(e.getKey(), e.getValue())).toList();
        return "direct: %d units in %d ms, %d failed, %d times all dropped; %.1f M instructions translated, %.1f M interpreted, %.1f M emulated, %.2f M of them inside units; %.1f M dispatches; %d checked%s %s"
                .formatted(units, nanos / 1_000_000, failed, forgotten, (native_ - Interp.count) / 1e6, Interp.count / 1e6, emulated / 1e6, steps / 1e6, exits / 1e6, checked,
                        CHECK ? ", %d interpreted and compared, %d wrong".formatted(Check.stepped, Check.steppedWrong) : "", top);
    }
}
