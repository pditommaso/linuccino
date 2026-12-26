package linuccino.arm;

import java.util.*;
import java.util.function.Function;

/**
 * Guest arm64 code to host arm64 code. Most instructions stay as they are, on the same registers. Rewritten are loads and
 * stores (through a table from guest pages to host addresses), branches, and what names a register that this code needs itself.
 */
final class Arm {
    // Host registers with a use of their own. Of the guest's registers 12 to 18 live in the context; its sp is in SP.
    static final int CTX = 12, SP = 13, LEFT = 14, T2 = 15, T0 = 16, T1 = 17;
    // Context. At 8 * r: guest register r, for 12 to 18.
    static final int REGS = 160, PC = 168, REASON = 176, RESUME = 184, INFO = 192, LEFT_AT = 200, HOST_FPCR = 208, HOST_FPSR = 216, TPIDR = 232, VA = 240,
            PAGE_BITS = Integer.getInteger("linuccino.arm.pages", 14),
            READ = 0x2000, WRITE = READ + (16 << PAGE_BITS), JUMPS = WRITE + (16 << PAGE_BITS), JUMP_BITS = 13, SIZE = JUMPS + (16 << JUMP_BITS);
    /** movz t1, #0x7c8, lsl #16: the bits of FPCR a guest may set. Others make the processor trap, which would end the JVM. */
    static final int FPCR_MASK = 0xd2a00000 | 0x7c8 << 5 | 17;
    static final int NEXT = 0, SVC = 1, BUDGET = 2, FAULT = 3, EMULATE = 4;
    /** INFO of a fault: what of the block is not run yet, and these. */
    static final int STORE = 1 << 16, ONLY_EMULATE = 1 << 17, EXCLUSIVE = 1 << 18, LENGTH = 20;

    private static final int MAX_BLOCK = 60;

    // ---- a small assembler

    int[] out = new int[1024];
    int n;
    void emit(int w) {
        if (n == out.length) out = Arrays.copyOf(out, 2 * n);
        out[n++] = w;
    }
    private void ldr(int t, int base, int off) { emit(0xf9400000 | off / 8 << 10 | base << 5 | t); }
    private void str(int t, int base, int off) { emit(0xf9000000 | off / 8 << 10 | base << 5 | t); }
    private void ldrw(int t, int base, int off) { emit(0xb9400000 | off / 4 << 10 | base << 5 | t); }
    private void strw(int t, int base, int off) { emit(0xb9000000 | off / 4 << 10 | base << 5 | t); }
    private void mov(int d, int m) { emit(0xaa0003e0 | m << 16 | d); }
    void constant(int d, long v) {
        boolean first = true;
        for (int i = 0; i < 4; i++) {
            int h = (int) (v >>> 16 * i) & 0xffff;
            if (h == 0 && !(first && i == 3)) continue;
            emit((first ? 0xd2800000 : 0xf2800000) | i << 21 | h << 5 | d);
            first = false;
        }
    }
    /** d = s + v, without the flags; d and s may be the same. T2 is lost if v is large. */
    private void add(int d, int s, long v) {
        long a = Math.abs(v);
        if (a < 4096) { if (v != 0 || d != s) emit((v < 0 ? 0xd1000000 : 0x91000000) | (int) a << 10 | s << 5 | d); }
        else if (a < 1 << 24) {
            emit((v < 0 ? 0xd1400000 : 0x91400000) | (int) (a >> 12) << 10 | s << 5 | d);
            if ((a & 4095) != 0) emit((v < 0 ? 0xd1000000 : 0x91000000) | (int) (a & 4095) << 10 | d << 5 | d);
        } else {
            constant(T2, v);
            emit(0x8b000000 | T2 << 16 | s << 5 | d);
        }
    }

    private record Fix(int at, Object label) { }
    private final Map<Object, Integer> bound = new HashMap<>();
    private final List<Fix> fixes = new ArrayList<>();
    private void bind(Object label) { bound.put(label, n); }
    /** A branch to be aimed at the label later. */
    private void branch(int w, Object label) {
        fixes.add(new Fix(n, label));
        emit(w);
    }
    private void link() {
        for (Fix f : fixes) {
            int w = out[f.at], d = bound.get(f.label) - f.at;
            if ((w & 0x7c000000) == 0x14000000) w |= d & 0x3ffffff;
            else if ((w & 0x7e000000) == 0x36000000) w |= (d & 0x3fff) << 5; // TBZ
            else if ((w & 0x9f000000) == 0x10000000) w |= (d & 0x7ffff) << 5; // ADR
            else w |= (d & 0x7ffff) << 5;
            out[f.at] = w;
        }
    }

    // ---- in and out

    /** enter(context, code): puts the guest's state into the registers and goes to the code. Returns where {@code leave} is. */
    static int[] frame(int[] leaveAt) {
        Arm a = new Arm();
        a.emit(0xa9b57bfd); // stp x29, x30, [sp, #-176]!
        for (int i = 0; i < 5; i++) a.emit(0xa9000000 | 2 + 2 * i << 15 | 20 + 2 * i << 10 | 31 << 5 | 19 + 2 * i);
        for (int i = 0; i < 4; i++) a.emit(0x6d000000 | 12 + 2 * i << 15 | 9 + 2 * i << 10 | 31 << 5 | 8 + 2 * i);
        a.mov(CTX, 0);
        a.mov(T0, 1);
        a.ldr(T1, CTX, REGS);
        a.emit(0xd53b4400 | T2); a.str(T2, CTX, HOST_FPCR);
        a.emit(0xd53b4420 | T2); a.str(T2, CTX, HOST_FPSR);
        a.ldrw(T2, T1, 268);
        a.emit(FPCR_MASK & ~31 | SP);
        a.emit(0x8a000000 | SP << 16 | T2 << 5 | T2);
        a.emit(0xd51b4400 | T2);
        a.ldrw(T2, T1, 272); a.emit(0xd51b4420 | T2);
        a.ldrw(T2, T1, 264); a.emit(0xd51b4200 | T2);
        a.ldr(T2, T1, 280); a.str(T2, CTX, TPIDR);
        for (int r = 12; r <= 18; r++) { a.ldr(T2, T1, 8 * r); a.str(T2, CTX, 8 * r); }
        a.ldr(SP, T1, 248);
        a.ldrw(LEFT, CTX, LEFT_AT);
        for (int r = 0; r < 32; r += 2) a.emit(0xad400000 | 18 + r << 15 | r + 1 << 10 | T1 << 5 | r);
        for (int r = 0; r < 31; r++) if (r < 12 || r > 18) a.ldr(r, T1, 8 * r);
        a.emit(0xd61f0000 | T0 << 5);
        leaveAt[0] = a.n; // T0: pc, T1: reason
        a.str(T0, CTX, PC);
        a.str(T1, CTX, REASON);
        a.ldr(T1, CTX, REGS);
        a.str(T0, T1, 256);
        for (int r = 0; r < 31; r++) if (r < 12 || r > 18) a.str(r, T1, 8 * r);
        for (int r = 0; r < 32; r += 2) a.emit(0xad000000 | 18 + r << 15 | r + 1 << 10 | T1 << 5 | r);
        a.str(SP, T1, 248);
        a.strw(LEFT, CTX, LEFT_AT);
        for (int r = 12; r <= 18; r++) { a.ldr(T2, CTX, 8 * r); a.str(T2, T1, 8 * r); }
        a.ldr(T2, CTX, TPIDR); a.str(T2, T1, 280);
        a.emit(0xd53b4200 | T2); a.strw(T2, T1, 264);
        a.emit(0xd53b4420 | T2); a.strw(T2, T1, 272);
        a.emit(0xd53b4400 | T2); a.strw(T2, T1, 268);
        a.ldr(T2, CTX, HOST_FPCR); a.emit(0xd51b4400 | T2);
        a.ldr(T2, CTX, HOST_FPSR); a.emit(0xd51b4420 | T2);
        for (int i = 0; i < 5; i++) a.emit(0xa9400000 | 2 + 2 * i << 15 | 20 + 2 * i << 10 | 31 << 5 | 19 + 2 * i);
        for (int i = 0; i < 4; i++) a.emit(0x6d400000 | 12 + 2 * i << 15 | 9 + 2 * i << 10 | 31 << 5 | 8 + 2 * i);
        a.emit(0xa8cb7bfd); // ldp x29, x30, [sp], #176
        a.emit(0xd65f03c0);
        // jump: goes to the code for the pc in T0, or leaves
        leaveAt[1] = a.n;
        a.emit(0xd3400000 | 2 << 16 | 1 + JUMP_BITS << 10 | T0 << 5 | T2); // ubfx t2, t0, #2, #bits
        a.emit(0x91400000 | (JUMPS >> 12) << 10 | CTX << 5 | T1);
        a.emit(0x8b000000 | T2 << 16 | 4 << 10 | T1 << 5 | T1);
        a.emit(0xa9400000 | T1 << 10 | T1 << 5 | T2); // ldp t2, t1, [t1]
        a.emit(0xcb000000 | T0 << 16 | T2 << 5 | T2);
        a.emit(0xb5000000 | 2 << 5 | T2);
        a.emit(0xd61f0000 | T1 << 5);
        a.constant(T1, NEXT);
        a.emit(0xd2800000 | T1); // constant() of 0 emits nothing
        a.emit(0x14000000 | leaveAt[0] - a.n & 0x3ffffff);
        return Arrays.copyOf(a.out, a.n);
    }

    // ---- one unit

    final TreeMap<Long, Integer> code = new TreeMap<>();
    final TreeSet<Long> leaders = new TreeSet<>();
    private final List<Runnable> cold = new ArrayList<>();
    private static final Object LEAVE = new Object(), JUMP = new Object();

    /** Whether the instruction at a pc exists: any other would end the JVM with SIGILL. */
    private final java.util.function.LongPredicate known;

    private Arm() { known = pc -> false; }

    /** at, leave, jump: where the code will run, and the shared ends, all as host addresses. */
    Arm(Function<Long, Integer> source, java.util.function.LongPredicate known, long entry, int max) {
        this.known = known;
        Deque<Long> todo = new ArrayDeque<>(List.of(entry));
        while (!todo.isEmpty() && code.size() < max) {
            long pc = todo.poll();
            if (leaders.contains(pc)) continue;
            if (code.containsKey(pc)) { leaders.add(pc); continue; }
            if (source.apply(pc) == null) continue;
            leaders.add(pc);
            for (int k = 0; ; k++, pc += 4) {
                if (code.containsKey(pc) || k == MAX_BLOCK || code.size() >= max && k > 0) { todo.add(pc); break; }
                Integer w = source.apply(pc);
                if (w == null) break;
                code.put(pc, w);
                if (!ends(w)) continue;
                if ((w & 0xfc000000) == 0x14000000) todo.addFirst(pc + ((long) w << 38 >> 36));
                else if ((w & 0xfc000000) == 0x94000000) { todo.add(pc + 4); todo.add(pc + ((long) w << 38 >> 36)); }
                else if ((w & 0xff000010) == 0x54000000 || (w & 0x7e000000) == 0x34000000) { todo.addFirst(pc + 4); todo.add(pc + ((long) w << 40 >> 45 << 2)); }
                else if ((w & 0x7e000000) == 0x36000000) { todo.addFirst(pc + 4); todo.add(pc + ((long) w << 45 >> 50 << 2)); }
                else if ((w & 0xfffffc1f) == 0xd63f0000 || (w & 0xffe0001f) == 0xd4000001) todo.add(pc + 4);
                break;
            }
        }
        for (long p : todo) if (code.containsKey(p)) leaders.add(p);
    }

    private static boolean ends(int w) {
        return (w & 0x7c000000) == 0x14000000 || (w & 0xff000010) == 0x54000000 || (w & 0x7e000000) == 0x34000000
                || (w & 0x7e000000) == 0x36000000 || (w & 0xfe000000) == 0xd6000000 || (w & 0xff000000) == 0xd4000000;
    }

    /** Where each block's code is, in words. */
    final Map<Long, Integer> starts = new HashMap<>();

    int[] translate(int leave, int jump) {
        for (long pc : leaders) block(pc);
        for (int i = 0; i < cold.size(); i++) cold.get(i).run();
        bound.put(LEAVE, leave);
        bound.put(JUMP, jump);
        for (long pc : leaders) bound.put(pc, starts.get(pc));
        link();
        return Arrays.copyOf(out, n);
    }

    private void block(long pc) {
        starts.put(pc, n);
        int count = 1;
        while (!ends(code.get(pc + 4L * (count - 1))) && code.containsKey(pc + 4L * count) && !leaders.contains(pc + 4L * count)) count++;
        int all = count;
        Object late = new Object();
        emit(0x51000000 | count << 10 | LEFT << 5 | LEFT);
        branch(0x37000000 | 31 << 19 | LEFT, late); // tbnz w14, #31
        cold.add(() -> {
            bind(late);
            emit(0x11000000 | all << 10 | LEFT << 5 | LEFT);
            leave(pc, BUDGET);
        });
        for (int i = 0; i < count; i++) {
            long at = pc + 4L * i;
            int w = code.get(at);
            if (ends(w)) { end(w, at); return; }
            if (!known.test(at) || !instruction(w, at, count - i)) { emulate(at, count - i); return; }
        }
        go(pc + 4L * count);
    }

    private void leave(long pc, int reason) {
        constant(T0, pc);
        emit(0xd2800000 | reason << 5 | T1);
        branch(0x14000000, LEAVE);
    }
    /** The instruction at pc and those after it are not run here. */
    private void emulate(long pc, int rest) {
        emit(0x11000000 | rest << 10 | LEFT << 5 | LEFT);
        leave(pc, EMULATE);
    }

    private void go(long pc) {
        if (leaders.contains(pc)) { branch(0x14000000, pc); return; }
        constant(T0, pc);
        branch(0x14000000, JUMP);
    }

    private void end(int w, long pc) {
        if ((w & 0xfc000000) == 0x14000000) go(pc + ((long) w << 38 >> 36));
        else if ((w & 0xfc000000) == 0x94000000) {
            constant(30, pc + 4);
            go(pc + ((long) w << 38 >> 36));
        } else if ((w & 0xff000010) == 0x54000000) two(w & 0xff00000f, pc, pc + ((long) w << 40 >> 45 << 2));
        else if ((w & 0x7e000000) == 0x34000000) two(w & 0xff000000 | in(w & 31, T0), pc, pc + ((long) w << 40 >> 45 << 2));
        else if ((w & 0x7e000000) == 0x36000000) two(w & 0xfff80000 | in(w & 31, T0), pc, pc + ((long) w << 45 >> 50 << 2));
        else if ((w & 0xff9ffc1f) == 0xd61f0000 && (w >> 21 & 3) != 3 && (w >> 5 & 31) != 31) {
            emit(0x9240dc00 | in(w >> 5 & 31, T0) << 5 | T0); // the top byte does not count
            if ((w >> 21 & 3) == 1) constant(30, pc + 4);
            branch(0x14000000, JUMP);
        } else if ((w & 0xffe0001f) == 0xd4000001) leave(pc + 4, SVC);
        else emulate(pc, 1);
    }
    private void two(int w, long pc, long to) {
        Object taken = new Object();
        branch(w, taken);
        go(pc + 4);
        bind(taken);
        go(to);
    }

    // ---- registers

    private static boolean away(int r) { return r >= 12 && r <= 18; }
    /** The host register with guest register r (31: zero), which for some is t, loaded now. */
    private int in(int r, int t) {
        if (!away(r)) return r;
        ldr(t, CTX, 8 * r);
        return t;
    }
    private int inSp(int r, int t) { return r == 31 ? SP : in(r, t); }
    private void done(int r, int t) { if (away(r)) str(t, CTX, 8 * r); }

    // Which fields of an instruction name general registers.
    private static final int D = 1, N = 2, M = 4, A = 8, DSP = 16, NSP = 32, D_IN = 64;

    /** An instruction without memory, on the registers' places here. */
    private boolean plain(int w, int uses) {
        int d = w & 31, nn = w >> 5 & 31, m = w >> 16 & 31, a = w >> 10 & 31, r = w;
        if ((uses & N) != 0) r = r & ~(31 << 5) | ((uses & NSP) != 0 ? inSp(nn, T0) : in(nn, T0)) << 5;
        if ((uses & M) != 0) r = r & ~(31 << 16) | in(m, T1) << 16;
        if ((uses & A) != 0) r = r & ~(31 << 10) | in(a, T2) << 10;
        if ((uses & D) == 0) { emit(r); return true; }
        int t = (uses & DSP) != 0 && d == 31 ? SP : away(d) ? T2 : d;
        if ((uses & D_IN) != 0) in(d, T2);
        emit(r & ~31 | t);
        done(d, T2);
        return true;
    }

    private boolean instruction(int w, long pc, int rest) {
        int op = w >> 25 & 15;
        if ((op & 14) == 8) return immediate(w, pc);
        if ((op & 5) == 4) return memory(w, pc, rest);
        if ((op & 7) == 5) return register(w);
        if ((op & 7) == 7) return vector(w);
        if ((op & 14) == 10) return system(w, pc, rest);
        return false;
    }

    private boolean immediate(int w, long pc) {
        switch (w >> 23 & 7) {
            case 0, 1 -> {
                int d = w & 31, t = away(d) ? T0 : d;
                long i = (long) (w << 8 >> 13) << 2 | w >> 29 & 3;
                if (d == 31) return true;
                constant(t, w < 0 ? (pc & ~4095L) + (i << 12) : pc + i);
                done(d, t);
                return true;
            }
            case 2 -> { return plain(w, N | NSP | D | ((w >> 29 & 1) == 0 ? DSP : 0)); }
            case 4 -> { return plain(w, N | D | ((w >> 29 & 3) != 3 ? DSP : 0)); }
            case 5 -> { return plain(w, D | ((w >> 29 & 3) == 3 ? D_IN : 0)); }
            case 6 -> { return plain(w, N | D | ((w >> 29 & 3) == 1 ? D_IN : 0)); }
            case 7 -> { return plain(w, N | D | M); }
            default -> { return false; }
        }
    }

    private boolean register(int w) {
        if ((w & 0x1f000000) == 0x0a000000) return plain(w, N | D | M);
        if ((w & 0x1f200000) == 0x0b000000) return plain(w, N | D | M);
        if ((w & 0x1f200000) == 0x0b200000) return plain(w, N | NSP | D | M | ((w >> 29 & 1) == 0 ? DSP : 0));
        if ((w & 0x1f000000) == 0x1b000000) return plain(w, N | D | M | A);
        return switch (w >> 21 & 0xff) {
            case 0xd0 -> (w & 0xfc00) == 0 && plain(w, N | D | M);
            case 0xd2 -> plain(w, (w >> 11 & 1) != 0 ? N : N | M);
            case 0xd4 -> plain(w, N | D | M);
            case 0xd6 -> (w >> 30 & 1) != 0 ? (w >> 16 & 31) == 0 && plain(w, N | D) : plain(w, N | D | M);
            default -> false;
        };
    }

    private boolean vector(int w) {
        if ((w & 0x7f20fc00) == 0x1e200000) { // between the two files
            int op = w >> 16 & 7;
            return plain(w, op == 2 || op == 3 || op == 7 ? N : D);
        }
        if ((w & 0x7f200000) == 0x1e000000) return plain(w, (w >> 16 & 7) >= 2 && (w >> 16 & 7) <= 3 ? N : D);
        if ((w & 0xbfe0fc00) == 0x0e000c00 || (w & 0xffe0fc00) == 0x4e001c00) return plain(w, N);
        if ((w & 0xbfe0fc00) == 0x0e002c00 || (w & 0xbfe0fc00) == 0x0e003c00) return plain(w, D);
        emit(w);
        return true;
    }

    private boolean system(int w, long pc, int rest) {
        int t = w & 31;
        if ((w & 0xfffff01f) == 0xd503201f) return true; // hints: nothing, also those for pointer authentication
        if ((w & 0xfffff0ff) == 0xd503309f || (w & 0xfffff0ff) == 0xd50330bf || (w & 0xfffff0ff) == 0xd50330df) { emit(w); return true; }
        if ((w & 0xffffffe0) == 0xd50b7b20 || (w & 0xffffffe0) == 0xd50b7a20 || (w & 0xffffffe0) == 0xd50b7e20) return true; // DC CVAU, CVAC, CIVAC
        switch (w & 0xffffffe0) {
            case 0xd53bd040 -> { ldr(away(t) ? T0 : t, CTX, TPIDR); if (t != 31) done(t, T0); }
            case 0xd51bd040 -> str(in(t, T0), CTX, TPIDR);
            case 0xd53b4200, 0xd53b4400, 0xd53b4420 -> plain(w, D);
            case 0xd51b4200, 0xd51b4420 -> emit(w & ~31 | in(t, T0));
            case 0xd51b4400 -> {
                int h = in(t, T0);
                emit(FPCR_MASK);
                emit(0x8a000000 | T1 << 16 | h << 5 | T0);
                emit(0xd51b4400 | T0);
            }
            case 0xd53b00e0 -> { if (t != 31) { constant(away(t) ? T0 : t, 4); done(t, T0); } }
            case 0xd50b7420 -> { // DC ZVA
                emit(0x927ae400 | in(t, T0) << 5 | T0); // and t0, t0, #~63
                translate(64, STORE, pc, rest, n - 1 - (away(t) ? 1 : 0));
                for (int i = 0; i < 4; i++) emit(0xa9000000 | 2 * i << 15 | 31 << 10 | T0 << 5 | 31); // stp xzr, xzr: the host's DC ZVA may clear another size
            }
            default -> { return false; }
        }
        return true;
    }

    // ---- memory

    /**
     * T0, a guest address, becomes the host's. T1 and T2 are lost, the flags are not. The table has the guest page's address, and
     * what to add to an address in it. Without a page, leaves; the instruction starts again at {@code from}.
     */
    private void translate(int size, int kind, long pc, int rest, int from) {
        Object miss = new Object(), wrong = new Object();
        boolean aligned = (kind & ONLY_EMULATE) != 0;
        int table = (kind & STORE) != 0 ? WRITE : READ;
        if (aligned && size > 1) {
            emit(0x92400000 | Integer.numberOfTrailingZeros(size) - 1 << 10 | T0 << 5 | T1); // and t1, t0, #size-1
            branch(0xb5000000 | T1, wrong);
        }
        emit(0xd3400000 | 12 << 16 | 11 + PAGE_BITS << 10 | T0 << 5 | T1); // ubfx t1, t0, #12, #bits
        emit(0x8b000000 | T1 << 16 | 4 << 10 | CTX << 5 | T1);
        emit(0x91400000 | (table >> 12) << 10 | T1 << 5 | T1);
        emit(0xa9400000 | T1 << 10 | T1 << 5 | T2); // ldp t2, t1, [t1]
        emit(0xcb000000 | T2 << 16 | T0 << 5 | T2); // the offset in the page, if it is this page
        if (size > 1) add(T2, T2, size - 1);
        emit(0xd34cfc00 | T2 << 5 | T2); // lsr #12
        branch(0xb5000000 | T2, miss);
        emit(0x8b000000 | T1 << 16 | T0 << 5 | T0);
        int info = rest | kind & ~ONLY_EMULATE | size << LENGTH;
        cold.add(() -> {
            if (aligned && size > 1) {
                bind(wrong);
                fault(pc, info | ONLY_EMULATE, from);
            }
            bind(miss);
            fault(pc, info, from);
        });
    }
    private void fault(long pc, int info, int from) {
        str(T0, CTX, VA);
        emit(0x10000000 | (from - n & 0x7ffff) << 5 | T1); // adr
        str(T1, CTX, RESUME);
        constant(T1, info);
        str(T1, CTX, INFO);
        leave(pc, FAULT);
    }

    private boolean memory(int w, long pc, int rest) {
        int t = w & 31, nn = w >> 5 & 31, from = n;
        boolean vec = (w >> 26 & 1) != 0;
        if ((w & 0x3b000000) == 0x18000000) { // literal
            int opc = w >>> 30, size = vec ? 4 << opc : opc == 1 ? 8 : 4;
            if (opc == 3) return !vec; // PRFM
            constant(T0, pc + ((long) (w << 8 >> 13) << 2));
            translate(size, 0, pc, rest, from);
            int f = vec ? opc == 2 ? 0x3dc00000 : opc == 1 ? 0xfd400000 : 0xbd400000 : opc == 0 ? 0xb9400000 : opc == 1 ? 0xf9400000 : 0xb9800000;
            return access(f, t, -1, -1, vec, true);
        }
        if ((w & 0x3f000000) == 0x08000000) { // exclusive, ordered, compare and swap
            boolean o2 = (w >> 23 & 1) != 0, load = (w >> 22 & 1) != 0, pair = (w >> 21 & 1) != 0;
            int s = w >> 16 & 31, t2 = w >> 10 & 31, size = 1 << (w >>> 30);
            if (pair && !o2 && w >= 0) return false; // CASP
            boolean cas = o2 && pair, exclusive = !o2;
            if (exclusive && (load ? pair && t == t2 : s != 31 && (s == t || s == nn) || pair && s == t2)) return false;
            address(nn, 0);
            translate(exclusive && pair ? 2 * size : size, ONLY_EMULATE | (cas || !load ? STORE : 0) | (exclusive && !load ? EXCLUSIVE : 0), pc, rest, from);
            if (cas) { // s is compared and gets what was there
                int hs = in(s, T1), ht = in(t, T2);
                emit(w & ~(31 << 16 | 31 << 5 | 31) | hs << 16 | T0 << 5 | ht);
                done(s, T1);
                return true;
            }
            if (load) return access(w & ~(31 << 5 | 31), t, exclusive && pair ? t2 : -1, -1, false, true);
            if (!exclusive) return access(w & ~(31 << 5 | 31), t, -1, -1, false, false);
            // The status needs a register that is none of the others; for a pair of which both are away there is none left.
            int hs = away(s) ? pair ? -1 : T2 : s;
            if (hs == -1) return false;
            int ht = in(t, T1), h2 = pair ? in(t2, T2) : 31;
            emit(w & ~(31 << 16 | 31 << 10 | 31 << 5 | 31) | hs << 16 | h2 << 10 | T0 << 5 | ht);
            done(s, T2);
            return true;
        }
        if ((w & 0x3a000000) == 0x28000000) { // pairs
            int opc = w >>> 30, mode = w >> 23 & 3, t2 = w >> 10 & 31, scale = vec ? 2 + opc : opc == 2 ? 3 : 2;
            boolean load = (w >> 22 & 1) != 0;
            if (opc == 3 || !vec && opc == 1 && (!load || mode == 0) || load && t == t2 || !vec && (mode & 1) != 0 && nn != 31 && (t == nn || t2 == nn)) return false;
            long i = (long) (w << 10 >> 25) << scale;
            address(nn, mode == 1 ? 0 : i);
            translate(2 << scale, load ? 0 : STORE, pc, rest, from);
            access(w & 0xfc400000 | 1 << 24, t, t2, -1, vec, load);
            if (mode == 1 || mode == 3) advance(nn, i);
            return true;
        }
        if ((w & 0x3a000000) == 0x38000000) { // single
            int size = w >>> 30, opc = w >> 22 & 3, scale = vec ? size | (opc & 2) << 1 : size;
            if (scale > 4) return false;
            boolean load = vec ? (opc & 1) != 0 : opc != 0, prefetch = !vec && size == 3 && opc >= 2;
            int f = 0x39000000 | w & 0xc4c00000;
            if ((w >> 24 & 1) != 0) {
                if (prefetch) return opc == 2;
                address(nn, (long) (w >> 10 & 4095) << scale);
            } else if ((w >> 21 & 1) != 0) {
                int m = w >> 16 & 31;
                if ((w >> 10 & 3) == 0 && !vec) { // atomic; LDAPR
                    if ((w >> 12 & 15) > 8 && (w & 0x3fe0fc00) != 0x38a0c000) return false;
                    address(nn, 0);
                    boolean ldapr = (w & 0x3fe0fc00) == 0x38a0c000;
                    translate(1 << size, ONLY_EMULATE | (ldapr ? 0 : STORE), pc, rest, from);
                    int hm = in(m, T2), ht = away(t) ? T1 : t;
                    emit(w & ~(31 << 16 | 31 << 5 | 31) | hm << 16 | T0 << 5 | ht);
                    done(t, T1);
                    return true;
                }
                if ((w >> 10 & 3) != 2 || (w >> 14 & 1) == 0) return false;
                if (prefetch) return opc == 2;
                int hn = inSp(nn, T0), hm = in(m, T1);
                emit(0x8b200000 | hm << 16 | (w >> 13 & 7) << 13 | ((w >> 12 & 1) != 0 ? scale : 0) << 10 | hn << 5 | T0); // add t0, n, m, extend: 31 is not sp here
            } else {
                int mode = w >> 10 & 3;
                long i = w << 11 >> 23;
                if (mode == 2) return false;
                if (prefetch) return opc == 2 && mode == 0;
                if (!vec && mode != 0 && nn != 31 && t == nn) return false;
                address(nn, mode == 1 ? 0 : i);
                translate(1 << scale, load ? 0 : STORE, pc, rest, from);
                access(f, t, -1, -1, vec, load);
                if (mode != 0) advance(nn, i);
                return true;
            }
            translate(1 << scale, load ? 0 : STORE, pc, rest, from);
            return access(f, t, -1, -1, vec, load);
        }
        if ((w & 0x3f200c00) == 0x19000000) { // LDAPUR, STLUR
            int size = w >>> 30, opc = w >> 22 & 3;
            if (vec || size == 3 && opc >= 2 || size == 2 && opc == 3) return false;
            address(nn, w << 11 >> 23);
            translate(1 << size, ONLY_EMULATE | (opc == 0 ? STORE : 0), pc, rest, from);
            return access(w & 0xffc00c00, t, -1, -1, false, opc != 0);
        }
        if ((w & 0xbe000000) == 0x0c000000) return structure(w, nn, pc, rest, from);
        return false;
    }

    /** T0 = register n (31: sp) + i. */
    private void address(int r, long i) { add(T0, inSp(r, T0), i); }
    private void advance(int r, long i) {
        int h = inSp(r, T0);
        add(h, h, i);
        done(r, T0);
    }

    /** The load or store itself, at T0. */
    private boolean access(int w, int t, int t2, int unused, boolean vec, boolean load) {
        int h = t, h2 = t2;
        if (!vec) {
            h = away(t) ? T1 : t;
            h2 = away(t2) ? T2 : t2;
            if (!load) { in(t, T1); if (t2 >= 0) in(t2, T2); }
        }
        w = w & ~(31 << 5 | 31) | T0 << 5 | h;
        if (t2 >= 0) w = w & ~(31 << 10) | h2 << 10;
        emit(w);
        if (!vec && load) { done(t, T1); if (t2 >= 0) done(t2, T2); }
        return true;
    }

    private boolean structure(int w, int r, long pc, int rest, int from) {
        boolean q = (w >> 30 & 1) != 0, post = (w >> 23 & 1) != 0, load = (w >> 22 & 1) != 0;
        int m = w >> 16 & 31, bytes, clear;
        if ((w >> 24 & 1) == 0) {
            if ((w >> 21 & 1) != 0) return false;
            int count = switch (w >> 12 & 15) { case 0, 2 -> 4; case 4, 6 -> 3; case 7 -> 1; case 8, 10 -> 2; default -> 0; };
            if (count == 0) return false;
            bytes = count * (q ? 16 : 8);
        } else {
            int op = w >> 13 & 7, size = w >> 10 & 3, each = (w >> 21 & 1 | (op & 1) << 1) + 1;
            bytes = each * switch (op >> 1) { case 0 -> 1; case 1 -> 2; case 2 -> (size & 1) != 0 ? 8 : 4; default -> 1 << size; };
        }
        if (!post && m != 0) return false;
        address(r, 0);
        translate(bytes, load ? 0 : STORE, pc, rest, from);
        emit(w & ~(1 << 23 | 31 << 16 | 31 << 5) | T0 << 5);
        if (post) {
            if (m == 31) advance(r, bytes);
            else {
                int h = inSp(r, T0);
                emit(0x8b000000 | in(m, T1) << 16 | h << 5 | h);
                done(r, T0);
            }
        }
        return true;
    }
}
