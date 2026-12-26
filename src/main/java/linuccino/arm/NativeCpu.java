package linuccino.arm;

import static java.lang.foreign.ValueLayout.*;

import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.util.*;
import run.endive.runtime.*;

/** The run loop for guest code as machine code. What {@link Arm} does not translate, the emulator runs. */
public final class NativeCpu {
    /** kw_run of the emulator itself. */
    public interface Emulator { int run(long cpu, long regs, Memory mem, Instance instance); }

    private static final int PHYS = 0, PGD = 8, IRQ = 16, BUDGET = 24, ICOUNT = 32, KIND = 40, ACCESS = 44, ADDR = 48, INSN = 56, PC = 256;
    private static final int SETS = 1 << Arm.PAGE_BITS, SPACE = 120 << 20, MAX = Integer.getInteger("linuccino.arm.unit", 40);
    private static final int THRESHOLD = Integer.getInteger("linuccino.arm.threshold", 0), STRETCH = Integer.getInteger("linuccino.arm.stretch", 100);
    /** Not the address of any code: a jump clears the top byte. */
    private static final long NONE = 1L << 62;
    /** Size of the guest's registers in its memory. */
    private static final int STATE = 800;

    private static final class Unit {
        int gen;
        long[] pcs;
        int[] words;
        Map<Long, Integer> starts;
        long at;
    }
    private record Entry(Unit unit, long at) { }

    private static MethodHandle enter;
    private final NativeMemory mem;
    private final Instance instance;
    private final Emulator emulator;
    private final long base, writable, runnable;
    private final MemorySegment code, ctx;
    private final int leave, jump, codeStart;
    private int codeEnd, gen = 1, left, event;
    private long cpu, regs, denied;
    private final Map<Long, Entry> entries = new HashMap<>();
    private final Set<Long> never = new HashSet<>();
    private final Map<Long, int[]> counts = new HashMap<>();
    private final TreeSet<Long> codePages = new TreeSet<>();
    static long unverified, units, nanos, native_, emulated, enters, misses, flushes, resets, words, from;

    public NativeCpu(NativeMemory mem, Instance instance, Emulator emulator) {
        this.mem = mem;
        this.instance = instance;
        this.emulator = emulator;
        base = mem.address();
        Host.Code two = Host.code(SPACE);
        writable = two.writable();
        runnable = two.runnable();
        code = MemorySegment.ofAddress(writable).reinterpret(SPACE);
        ctx = MemorySegment.ofAddress(Host.map(Arm.SIZE)).reinterpret(Arm.SIZE);
        int[] at = new int[2], frame = Arm.frame(at);
        MemorySegment.copy(frame, 0, code, JAVA_INT, 0, frame.length);
        MemorySegment.copy(Host.FLUSH, 0, code, JAVA_INT, SPACE - 4096, Host.FLUSH.length);
        Host.flusher(runnable + SPACE - 4096);
        Host.visible(runnable, 4L * frame.length);
        leave = at[0];
        jump = at[1];
        codeStart = codeEnd = frame.length + 15 & ~15;
        enter = Host.function(runnable);
        flushAll();
    }

    // ---- flushes

    public void flushAll() {
        flushes++;
        empty();
        dropCode();
    }
    private void dropCode() {
        gen++;
        for (int i = 0; i < 1 << Arm.JUMP_BITS; i++) ctx.set(JAVA_LONG, Arm.JUMPS + 16L * i, NONE);
    }
    private void empty() {
        for (int i = 0; i < SETS; i++) {
            ctx.set(JAVA_LONG, Arm.READ + 16L * i, nothing(i));
            ctx.set(JAVA_LONG, Arm.WRITE + 16L * i, nothing(i));
        }
    }
    /** For an empty slot: a page of another slot, not one next to it, so that no address the code looks up here can match. */
    private static long nothing(long slot) { return (slot & SETS - 1 ^ SETS / 2) << 12; }
    public void flush(long first, long last) {
        if (last - first >= 256) empty();
        else for (long p = first; p <= last; p++)
            for (int t = Arm.READ; t <= Arm.WRITE; t += Arm.WRITE - Arm.READ) {
                long at = t + 16 * (p & SETS - 1);
                if (ctx.get(JAVA_LONG, at) == p << 12) ctx.set(JAVA_LONG, at, nothing(p));
            }
        Long c = codePages.ceiling(first);
        if (c != null && c <= last) dropCode();
    }

    // ---- the run loop

    public int run(long cpu, long regs) {
        this.cpu = cpu;
        this.regs = regs;
        long budget = mem.readLong((int) cpu + BUDGET);
        int limit = left = (int) Math.min(budget, 1 << 30);
        long before = emulated;
        int irq = (int) mem.readLong((int) cpu + IRQ);
        if (left == 0) return event(0, budget);
        if (irq != 0 && mem.readInt(irq) != 0) return event(6, budget);
        ctx.set(JAVA_LONG, Arm.REGS, base + regs);
        if (FUZZ > 0 && !fuzzed) {
            fuzz();
            left = limit;
        }
        int kind = loop();
        long ran = limit - left, own = ran - (emulated - before);
        native_ += own;
        mem.writeLong((int) cpu + ICOUNT, mem.readLong((int) cpu + ICOUNT) + own);
        if (kind < 0) {
            mem.writeLong((int) cpu + BUDGET, budget - ran);
            return event;
        }
        event(kind, budget - ran);
        if (kind == 2) {
            mem.writeI32((int) cpu + ACCESS, 1);
            mem.writeLong((int) cpu + ADDR, denied);
        }
        return kind;
    }

    private int loop() {
        long at = 0; // where to go on, if known
        while (true) {
            if (at == 0) {
                if (left == 0) return 0;
                Entry e = find(mem.readLong((int) regs + PC));
                if (e == null) {
                    if (!emulate(Math.min(left, STRETCH))) return -1;
                    continue;
                }
                at = e.at;
            }
            ctx.set(JAVA_INT, Arm.LEFT_AT, left);
            enters++;
            try { enter.invokeExact(ctx.address(), at); } catch (Throwable t) { throw Host.sneaky(t); }
            at = 0;
            left = ctx.get(JAVA_INT, Arm.LEFT_AT);
            switch ((int) ctx.get(JAVA_LONG, Arm.REASON)) {
                case Arm.NEXT -> { }
                case Arm.SVC -> { return 1; }
                case Arm.BUDGET -> { if (left > 0 && !emulate(left)) return -1; }
                case Arm.EMULATE -> { if (!emulate(1)) return -1; }
                case Arm.FAULT -> {
                    int info = (int) ctx.get(JAVA_LONG, Arm.INFO);
                    long va = ctx.get(JAVA_LONG, Arm.VA);
                    boolean store = (info & Arm.STORE) != 0;
                    if ((info & Arm.ONLY_EMULATE) == 0 && (va & 4095) + (info >>> Arm.LENGTH) <= 4096) {
                        misses++;
                        int page = walk(va, store ? 4 : 2);
                        if (page >= 0 && page <= mem.size() - 4096) {
                            long slot = (store ? Arm.WRITE : Arm.READ) + 16 * (va >>> 12 & SETS - 1);
                            ctx.set(JAVA_LONG, slot, va & ~4095);
                            ctx.set(JAVA_LONG, slot + 8, base + page - (va & ~4095));
                            at = ctx.get(JAVA_LONG, Arm.RESUME);
                            continue;
                        }
                        if ((info & Arm.EXCLUSIVE) != 0) { // the emulator knows nothing of the reservation
                            left += info & 0xffff;
                            denied = va;
                            return 2;
                        }
                    }
                    left += info & 0xffff;
                    if (!emulate(1)) return -1;
                }
                default -> throw new IllegalStateException();
            }
        }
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

    private boolean emulate(int n) {
        mem.writeLong((int) cpu + BUDGET, n);
        event = emulator.run(cpu, regs, mem, instance);
        int ran = n - (int) mem.readLong((int) cpu + BUDGET);
        left -= ran;
        emulated += ran;
        return event == 0 && ran == n;
    }

    // ---- a check: random instructions, here and in the emulator

    private static final int FUZZ = Integer.getInteger("linuccino.arm.fuzz", 0);
    private boolean fuzzed;

    /** Runs one instruction and a SVC. Returns the guest's registers after it, or null if it did not get there. */
    private byte[] once(byte[] state, long pc, boolean here) {
        mem.write((int) regs, state, 0, STATE);
        if (here) {
            left = 2;
            if (loop() != 1) return null;
        } else {
            mem.writeLong((int) cpu + BUDGET, 2);
            if (emulator.run(cpu, regs, mem, instance) != 1) return null;
        }
        return mem.readBytes((int) regs, STATE);
    }

    private void fuzz() {
        int r = (int) regs, c = (int) cpu;
        long pc = mem.readLong(r + PC), sp = mem.readLong(r + 248) & ~4095;
        int page = walk(sp, 4), text = walk(pc, 8);
        if (page < 0 || text < 0 || (pc & 4095) > 4080) return; // the next time
        fuzzed = true;
        System.err.printf("[native] verifier: refused all of %d broken units%n", Verifier.test());
        int at = text + (int) (pc & 4095);
        mem.writeLong(c + IRQ, 0);
        Random random = new Random(Long.getLong("linuccino.arm.seed", 1));
        int native_ = 0, refusedByEmulator = 0, wrong = 0, faults = 0, other = 0;
        int[] group = {0x10000000, 0x0a000000, 0x0e000000, 0x08000000, 0x08000000, 0x28000000, 0x38000000};
        for (int i = 0; i < FUZZ; i++) {
            int g = group[random.nextInt(group.length)], w = random.nextInt() & (g == 0x10000000 ? 0xe3ffffff : g == 0x0a000000 || g == 0x0e000000 ? 0xf1ffffff : 0xc5ffffff) | g;
            boolean memory = (w >> 25 & 5) == 4;
            mem.writeI32(at, w);
            mem.writeI32(at + 4, 0xd4000001);
            entries.clear();
            codeEnd = codeStart;
            dropCode();
            flushEmulator();
            if (!known(pc)) { refusedByEmulator++; continue; }
            for (int round = 0; round < 3; round++) {
                byte[] in = new byte[STATE], data = new byte[4096];
                random.nextBytes(in);
                random.nextBytes(data);
                MemorySegment m = MemorySegment.ofArray(in);
                for (int k = 0; k < 32; k++) if (random.nextInt(4) == 0) m.set(JAVA_LONG_UNALIGNED, 8 * k, random.nextInt(5) - 2);
                if (memory) {
                    for (int k = 0; k < 32; k++) m.set(JAVA_LONG_UNALIGNED, 8 * k, random.nextInt(64));
                    m.set(JAVA_LONG_UNALIGNED, 8 * (w >> 5 & 31), sp + 1024 + 16 * random.nextInt(128) + (random.nextInt(4) == 0 ? random.nextInt(16) : 0));
                }
                m.set(JAVA_LONG_UNALIGNED, PC, pc);
                m.set(JAVA_LONG_UNALIGNED, 264, (long) random.nextInt(16) << 28 | (random.nextInt(3) == 0 ? (long) (random.nextInt() & 0x07c80000) << 32 : 0));
                m.set(JAVA_LONG_UNALIGNED, 272, 0);
                mem.write(page, data, 0, 4096);
                byte[] want = once(in, pc, false), wantData = mem.readBytes(page, 4096);
                if (want == null) { faults++; continue; }
                mem.write(page, data, 0, 4096);
                long before = emulated;
                byte[] got = once(in, pc, true), gotData = mem.readBytes(page, 4096);
                if (emulated != before) { other++; break; }
                native_++;
                if (got != null && Arrays.equals(want, got) && Arrays.equals(wantData, gotData)) continue;
                if (wrong++ < 25) {
                    StringBuilder b = new StringBuilder();
                    if (got == null) b.append(" no result");
                    else for (int k = 0; k < STATE; k += 8) {
                        long x = MemorySegment.ofArray(want).get(JAVA_LONG_UNALIGNED, k), y = MemorySegment.ofArray(got).get(JAVA_LONG_UNALIGNED, k);
                        if (x != y) b.append(" +%d want %x got %x".formatted(k, x, y));
                    }
                    System.err.printf("[native] WRONG %08x%s%s%n", w, b, Arrays.equals(wantData, gotData) ? "" : " memory differs");
                }
                break;
            }
        }
        System.err.printf("[native] fuzz: %d words, %d refused, %d native runs compared, %d wrong; %d fault in the emulator, %d left to it, %d not proved safe%n", FUZZ, refusedByEmulator, native_, wrong, faults, other, unverified);
        Runtime.getRuntime().halt(wrong + unverified == 0 ? 0 : 1); // the guest's memory is no longer its own
    }
    private void flushEmulator() {
        try { linuccino.direct.Cpu.flushEmulator(mem, instance); } catch (Throwable t) { throw Host.sneaky(t); }
    }

    // ---- code

    /** The code for a pc, which is put where a jump finds it. Null while the emulator should run it. */
    private Entry find(long pc) {
        Entry e = entries.get(pc);
        if (e == null || e.unit.gen != gen && !unchanged(e.unit)) {
            if (counts.computeIfAbsent(pc, k -> new int[1])[0]++ < THRESHOLD || (pc & 3) != 0 || walk(pc, 8) < 0) return null;
            if (never.contains(pc) || (e = translate(pc)) == null) return null;
        }
        e.unit.gen = gen;
        long slot = Arm.JUMPS + 16 * (pc >>> 2 & (1 << Arm.JUMP_BITS) - 1);
        ctx.set(JAVA_LONG, slot, pc);
        ctx.set(JAVA_LONG, slot + 8, e.at);
        return e;
    }

    private boolean unchanged(Unit u) {
        long page = -1;
        int at = 0;
        for (int i = 0; i < u.pcs.length; i++) {
            long p = u.pcs[i];
            if (p >>> 12 != page) {
                if ((at = walk(p, 8)) < 0) return false;
                page = p >>> 12;
            }
            if (mem.readInt(at + (int) (p & 4095)) != u.words[i]) return false;
        }
        return true;
    }

    private Integer fetch(long pc) {
        int at = walk(pc, 8);
        return at < 0 ? null : (Integer) mem.readInt(at + (int) (pc & 4095));
    }

    private final Map<Integer, Boolean> known = new HashMap<>();
    static long refused, gate, knownWords;

    /** Runs a new instruction once in the emulator, on registers that point nowhere, to see whether it knows it. */
    private boolean known(long pc) {
        Integer w = fetch(pc);
        if (w == null || !Host.has(w)) return false;
        Boolean k = known.get(w);
        if (k != null) return k;
        if ((w >> 26 & 7) == 5) return true; // branches and system: Arm takes only those it lists
        long t = System.nanoTime();
        int c = (int) cpu, r = (int) regs;
        byte[] was = mem.readBytes(r, STATE);
        long icount = mem.readLong(c + ICOUNT), irq = mem.readLong(c + IRQ);
        for (int i = 0; i < 32; i++) mem.writeLong(r + 8 * i, 1L << 50);
        mem.writeLong(r + PC, pc);
        mem.writeLong(c + IRQ, 0);
        mem.writeLong(c + BUDGET, 1);
        int e = emulator.run(cpu, regs, mem, instance);
        mem.writeLong(c + IRQ, irq);
        mem.writeLong(c + ICOUNT, icount);
        mem.write(r, was, 0, STATE);
        boolean ok = e != 3;
        if (!ok) refused++;
        known.put(w, ok);
        knownWords++;
        gate += System.nanoTime() - t;
        return ok;
    }

    private Entry translate(long pc) {
        long t = System.nanoTime();
        Arm a = new Arm(this::fetch, this::known, pc, MAX);
        if (codeEnd + 60 * a.code.size() + 2100 > SPACE / 4) { // full: start again
            resets++;
            entries.clear();
            never.clear();
            codeEnd = codeStart;
            dropCode();
        }
        int[] w = a.translate(leave - codeEnd, jump - codeEnd);
        String bad = Verifier.check(w, a.starts.values(), leave - codeEnd, jump - codeEnd);
        if (bad != null || codeEnd + w.length > SPACE / 4 - 1024) {
            if (unverified++ == 0) System.err.printf("[native] left to the emulator, as not proved safe: %s (guest code at %x)%n", bad, pc);
            for (long p : a.starts.keySet()) never.add(p);
            return null;
        }
        MemorySegment.copy(w, 0, code, JAVA_INT, 4L * codeEnd, w.length);
        Unit u = new Unit();
        u.at = runnable + 4L * codeEnd;
        Host.visible(u.at, 4L * w.length);
        codeEnd = codeEnd + w.length + 15 & ~15;
        u.pcs = a.code.keySet().stream().mapToLong(Long::longValue).toArray();
        u.words = a.code.values().stream().mapToInt(Integer::intValue).toArray();
        u.gen = gen;
        for (long p : u.pcs) codePages.add(p >>> 12);
        a.starts.forEach((p, s) -> { if (p != pc) entries.merge(p, new Entry(u, u.at + 4L * s), (old, now) -> old.unit.gen == gen ? old : now); });
        Entry e = new Entry(u, u.at + 4L * a.starts.get(pc));
        entries.put(pc, e);
        units++;
        words += w.length;
        from += u.words.length;
        nanos += System.nanoTime() - t;
        return e;
    }

    private int walk(long va, int need) {
        if (va >>> 48 != 0) return -1;
        long phys = mem.readLong((int) cpu + PHYS), table = mem.readLong((int) cpu + PGD);
        for (int level = 3; level >= 0; level--) {
            long pte = mem.readLong((int) (phys + table + (va >>> 12 + 9 * level & 511) * 8));
            if ((pte & 1) == 0) return -1;
            table = (pte >>> 10 & (1L << 44) - 1) << 12;
            if ((pte & 14) == 0) continue;
            int all = need | 16 | 64 | (need == 4 ? 128 : 0);
            return level != 0 || (pte & all) != all || (pte & 6) == 4 ? -1 : (int) (phys + table);
        }
        return -1;
    }

    /** Why --native does not work on this machine, or null. */
    public static String unsupported() { return Host.unsupported(); }

    public static String stats() {
        return "native: %d units in %d ms, %.1f host for 1 guest instruction; %.1f M instructions native, %.1f M emulated; %.2f M enters, %.2f M page misses, %d full flushes, %d resets; %d words asked about in %d ms, %d refused; %d units not proved safe"
                .formatted(units, nanos / 1_000_000, (double) words / Math.max(1, from), native_ / 1e6, emulated / 1e6, enters / 1e6, misses / 1e6, flushes, resets,
                        knownWords, gate / 1_000_000, refused, unverified);
    }
}
