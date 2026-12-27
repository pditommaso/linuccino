package linuccino.direct;

import static linuccino.direct.Cpu.*;

/**
 * Runs code that is not hot: an interpreter for the common arm64 instructions, which reads them from the guest's memory each
 * time. It follows {@link Translator} form for form, and leaves to the emulator what that does, and all floating point.
 */
final class Interp {
    /** Why it stopped: the loop has a unit for the pc, should make one, or the time is up; a system call; a store-exclusive that may not write; the emulator's event. */
    static final int LOOK = 0, SVC = 1, DENIED = 2, EVENT = 3;

    /** Logical immediates by N, immr and imms, as 64 bits; 0: there is none. */
    private static final long[] MASKS = new long[1 << 13];
    static { for (int i = 0; i < MASKS.length; i++) MASKS[i] = Translator.mask(i >> 12, i & 63, i >> 6 & 63, true); }

    static int run(Cpu c) {
        final long[] x = c.x;
        long pc = c.pc, tag = -1;
        int left = c.left, base = 0, start = left;
        byte[] page = null;
        while (true) {
            try {
                while (left > 0) {
                    if (pc >>> 12 != tag) {
                        int i = (int) (pc >>> 12) & SETS - 1;
                        if ((pc & 3) != 0 || c.execTag[i] != pc >>> 12 && !c.fillExec(pc)) break;
                        page = c.execPage[i];
                        base = c.execBase[i];
                        tag = pc >>> 12;
                    }
                    int w = (int) I.get(page, base + ((int) pc & 4095));
                    known: {
                        switch (w >>> 24 & 31) {
                            case 0x10 -> { // ADR, ADRP
                                long i = (long) (w << 8 >> 13) << 2 | w >> 29 & 3;
                                if ((w & 31) != 31) x[w & 31] = w < 0 ? (pc & ~4095L) + (i << 12) : pc + i;
                            }
                            case 0x11 -> { // ADD, SUB of an immediate
                                if ((w & 0x00800000) != 0) break known;
                                addSub(c, x, w, x[w >> 5 & 31], (long) (w >> 10 & 4095) << (w >> 22 & 1) * 12, true);
                            }
                            case 0x12 -> {
                                int d = w & 31, n = w >> 5 & 31;
                                if (w >= 0 && (w & 0x00400000) != 0) break known;
                                if ((w & 0x00800000) == 0) { // AND, ORR, EOR, ANDS of an immediate
                                    long mask = MASKS[w >> 10 & 0x1fff];
                                    if (mask == 0) break known;
                                    logic(c, x, w >> 29 & 3, d, w < 0, n == 31 ? 0 : x[n], mask, true);
                                } else { // MOVN, MOVZ, MOVK
                                    int hw = (w >> 21 & 3) * 16;
                                    long i = (w >> 5 & 0xffffL) << hw, v;
                                    switch (w >> 29 & 3) {
                                        case 0 -> v = w < 0 ? ~i : ~i & 0xffffffffL;
                                        case 2 -> v = i;
                                        case 3 -> v = (d == 31 ? 0 : x[d]) & ~(0xffffL << hw) & (w < 0 ? -1L : 0xffffffffL) | i;
                                        default -> { break known; }
                                    }
                                    if (d != 31) x[d] = v;
                                }
                            }
                            case 0x13 -> { if (!field(x, w)) break known; }
                            case 0x14, 0x15, 0x16, 0x17 -> { // branches: they go on at their target
                                long to = pc + 4;
                                boolean look;
                                switch (w >>> 29) {
                                    case 0, 4 -> { // B, BL
                                        to = pc + ((long) w << 38 >> 36);
                                        if (w < 0) x[30] = pc + 4;
                                        look = w < 0 || to <= pc;
                                    }
                                    case 1, 5 -> {
                                        long v = (w & 31) == 31 ? 0 : x[w & 31];
                                        if ((w & 0x02000000) == 0) { // CBZ, CBNZ
                                            if ((w < 0 ? v == 0 : (int) v == 0) == ((w & 0x01000000) == 0)) to = pc + ((long) w << 40 >> 45 << 2);
                                        } else if ((v >>> ((w >>> 31) << 5 | w >> 19 & 31) & 1) == (w >> 24 & 1)) to = pc + ((long) w << 45 >> 50 << 2); // TBZ, TBNZ
                                        look = to < pc;
                                    }
                                    case 2 -> { // B.cond
                                        if ((w & 0xff000010) != 0x54000000) break known;
                                        if (test(c.fk, c.fa, c.fb, w & 15)) to = pc + ((long) w << 40 >> 45 << 2);
                                        look = to < pc;
                                    }
                                    case 6 -> {
                                        int n = w >> 5 & 31;
                                        if ((w & 0xff9ffc1f) == 0xd61f0000 && (w >> 21 & 3) != 3 && n != 31) { // BR, BLR, RET
                                            to = x[n] & 0x00ffffffffffffffL; // the top byte does not count
                                            if ((w >> 21 & 3) == 1) x[30] = pc + 4;
                                            look = true;
                                        } else if ((w & 0xffe0001f) == 0xd4000001) { // SVC
                                            return leave(c, pc + 4, left - 1, start, SVC);
                                        } else if (system(c, x, w)) look = false;
                                        else break known;
                                    }
                                    default -> { break known; }
                                }
                                pc = to;
                                left--;
                                if (look && c.stop(pc)) return leave(c, pc, left, start, LOOK);
                                continue;
                            }
                            case 0x19 -> { // loads and stores at an unsigned offset
                                if ((w & 0x20000000) == 0) break known;
                                int size = w >>> 30, opc = w >> 22 & 3, t = w & 31;
                                long va = x[w >> 5 & 31] + ((long) (w >> 10 & 4095) << size);
                                if (opc == 0) write(c, va, t == 31 ? 0 : x[t], size);
                                else if (opc == 1) {
                                    long v = read(c, va, size);
                                    if (t != 31) x[t] = v;
                                } else if (!memory(c, x, w, pc)) break known;
                            }
                            case 0x08, 0x09, 0x0c, 0x0d, 0x18, 0x1c, 0x1d -> { if (!memory(c, x, w, pc)) break known; }
                            case 0x0a -> { // AND, ORR, EOR, ANDS and their inverted forms, of a shifted register
                                if (w >= 0 && (w & 0x8000) != 0) break known;
                                int n = w >> 5 & 31, m = w >> 16 & 31;
                                long b = shift(m == 31 ? 0 : x[m], w >> 22 & 3, w >> 10 & 63, w < 0);
                                logic(c, x, w >> 29 & 3, w & 31, w < 0, n == 31 ? 0 : x[n], (w & 0x00200000) != 0 ? ~b : b, false);
                            }
                            case 0x0b -> { // ADD, SUB of a register
                                int n = w >> 5 & 31, m = w >> 16 & 31;
                                long b = m == 31 ? 0 : x[m];
                                if ((w & 0x00200000) == 0) { // shifted
                                    int type = w >> 22 & 3, amount = w >> 10 & 63;
                                    if (type == 3 || w >= 0 && amount > 31) break known;
                                    addSub(c, x, w, n == 31 ? 0 : x[n], shift(b, type, amount, w < 0), false);
                                } else { // extended
                                    int by = w >> 10 & 7;
                                    if ((w & 0x00c00000) != 0 || by > 4) break known;
                                    addSub(c, x, w, x[n], extend(b, w >> 13 & 7, by), true);
                                }
                            }
                            case 0x1a -> { if (!register(c, x, w)) break known; }
                            case 0x1b -> { // three sources
                                if ((w & 0x60000000) != 0) break known;
                                boolean sub = (w & 0x8000) != 0;
                                int d = w & 31, n = w >> 5 & 31, m = w >> 16 & 31, ra = w >> 10 & 31, op = w >> 21 & 7;
                                long a = n == 31 ? 0 : x[n], b = m == 31 ? 0 : x[m], v = ra == 31 ? 0 : x[ra];
                                if (op == 0) v = sub ? v - a * b : v + a * b;
                                else if (w >= 0) break known;
                                else if (op == 1) v = sub ? v - (long) (int) a * (int) b : v + (long) (int) a * (int) b;
                                else if (op == 5) v = sub ? v - (a & 0xffffffffL) * (b & 0xffffffffL) : v + (a & 0xffffffffL) * (b & 0xffffffffL);
                                else if ((op & 3) == 2 && !sub) v = op == 2 ? Math.multiplyHigh(a, b) : Math.unsignedMultiplyHigh(a, b);
                                else break known;
                                if (d != 31) x[d] = w < 0 ? v : v & 0xffffffffL;
                            }
                            default -> { break known; }
                        }
                        pc += 4;
                        left--;
                        continue;
                    }
                    break;
                }
            } catch (Fault f) { // nothing of the instruction at pc was done
                if (c.denied != -1) return leave(c, pc, left, start, DENIED);
            }
            if (left == 0) return leave(c, pc, left, start, LOOK);
            // The emulator runs what is not known here, and raises what a fault raises.
            leave(c, pc, left, start, LOOK);
            fallbacks++;
            if (STATS) STEPPED.merge(c.fetch(pc), 1, Integer::sum);
            if (!c.emulate(1)) return EVENT;
            pc = c.pc;
            start = left = c.left;
            tag = -1;
        }
    }

    static long count, fallbacks;
    private static final boolean STATS = Boolean.getBoolean("linuccino.direct.stats");

    private static int leave(Cpu c, long pc, int left, int start, int why) {
        c.pc = pc;
        c.left = left;
        count += start - left;
        return why;
    }

    private static boolean system(Cpu c, long[] x, int w) {
        int t = w & 31;
        if ((w & 0xfffff01f) == 0xd503201f) return true; // hints
        if ((w & 0xfffff0ff) == 0xd503309f || (w & 0xfffff0ff) == 0xd50330bf || (w & 0xfffff0ff) == 0xd50330df) return true; // barriers
        if ((w & 0xffffffe0) == 0xd53bd040) { if (t != 31) x[t] = tpidr(c); }
        else if ((w & 0xffffffe0) == 0xd53b00e0) { if (t != 31) x[t] = 4; } // DCZID_EL0
        else if ((w & 0xffffffe0) == 0xd50b7420) zero(c, t == 31 ? 0 : x[t]); // DC ZVA
        else if ((w & 0xffffffe0) == 0xd51bd040) setTpidr(c, t == 31 ? 0 : x[t]);
        else return false;
        return true;
    }

    /** As Flags.test, with the common comparisons first. */
    private static boolean test(int kind, long a, long b, int cond) {
        if (kind != Flags.SUB64 && kind != Flags.SUB32) return Flags.test(kind, a, b, cond);
        boolean r;
        switch (cond >> 1) {
            case 0 -> r = a == b;
            case 1 -> r = Long.compareUnsigned(a, b) >= 0;
            case 4 -> r = Long.compareUnsigned(a, b) > 0;
            case 5 -> r = a >= b;
            case 6 -> r = a > b;
            default -> { return Flags.test(kind, a, b, cond); }
        }
        return (cond & 1) != 0 ? !r : r;
    }

    /** ADD, SUB, ADDS, SUBS. sp: register 31 as the result is the stack pointer, not nothing. */
    private static void addSub(Cpu c, long[] x, int w, long a, long b, boolean sp) {
        boolean wide = w < 0, sub = (w & 0x40000000) != 0;
        int d = w & 31;
        if ((w & 0x20000000) != 0) {
            if (!wide) { a = (int) a; b = (int) b; }
            c.fa = a;
            c.fb = b;
            c.fk = sub ? wide ? Flags.SUB64 : Flags.SUB32 : wide ? Flags.ADD64 : Flags.ADD32;
            sp = false;
        }
        long r = sub ? a - b : a + b;
        if (d != 31 || sp) x[d] = wide ? r : r & 0xffffffffL;
    }

    /** opc: AND, ORR, EOR, ANDS. */
    private static void logic(Cpu c, long[] x, int opc, int d, boolean wide, long a, long b, boolean sp) {
        long r = opc == 1 ? a | b : opc == 2 ? a ^ b : a & b;
        if (opc == 3) {
            c.fa = wide ? r : (int) r;
            c.fk = Flags.LOGIC;
            sp = false;
        }
        if (d != 31 || sp) x[d] = wide ? r : r & 0xffffffffL;
    }

    /** A shift by a constant. Of a 32-bit result only the low half counts. */
    private static long shift(long v, int type, int amount, boolean wide) {
        if (wide) return switch (type) { case 0 -> v << amount; case 1 -> v >>> amount; case 2 -> v >> amount; default -> Long.rotateRight(v, amount); };
        int i = (int) v;
        return switch (type) { case 0 -> i << amount; case 1 -> i >>> amount; case 2 -> i >> amount; default -> Integer.rotateRight(i, amount); };
    }

    /** An extended register operand: UXTB ... SXTX, then a shift. */
    private static long extend(long v, int option, int shift) {
        switch (option) {
            case 0 -> v &= 0xff;
            case 1 -> v &= 0xffff;
            case 2 -> v &= 0xffffffffL;
            case 4 -> v = (byte) v;
            case 5 -> v = (short) v;
            case 6 -> v = (int) v;
            default -> { }
        }
        return v << shift;
    }

    /** SBFM, BFM, UBFM and EXTR. */
    private static boolean field(long[] x, int w) {
        boolean wide = w < 0;
        int d = w & 31, n = w >> 5 & 31, size = wide ? 64 : 32, r = w >> 16 & 63, s = w >> 10 & 63, opc = w >> 29 & 3;
        if (wide != ((w & 0x00400000) != 0) || !wide && s > 31) return false;
        long v = n == 31 ? 0 : x[n];
        if ((w & 0x00800000) != 0) { // EXTR: s is the lowest bit
            if (opc != 0 || (w & 0x00200000) != 0) return false;
            long lo = r == 31 ? 0 : x[r & 31];
            if (wide) v = s == 0 ? lo : lo >>> s | v << 64 - s;
            else v = s == 0 ? lo : (int) lo >>> s | (int) v << 32 - s;
        } else {
            if (opc == 3 || r >= size) return false;
            int len = s >= r ? s - r + 1 : s + 1, at = s >= r ? 0 : size - r; // the field goes to bit `at`
            if (opc == 1) { // BFM: into what d holds
                long ones = len == 64 ? -1 : (1L << len) - 1;
                if (!wide) v &= 0xffffffffL;
                v = (d == 31 ? 0 : x[d]) & ~(ones << at) | ((s >= r ? v >>> r : v) & ones) << at;
            } else if (wide) {
                v <<= 63 - s;
                v = (opc == 0 ? v >> 64 - len : v >>> 64 - len) << at;
            } else {
                int i = (int) v << 31 - s;
                v = (opc == 0 ? i >> 32 - len : i >>> 32 - len) << at;
            }
        }
        if (d != 31) x[d] = wide ? v : v & 0xffffffffL;
        return true;
    }

    /** ADC, SBC, CCMP, CCMN, the conditional selects, and operations of one and two sources. */
    private static boolean register(Cpu c, long[] x, int w) {
        boolean wide = w < 0;
        int d = w & 31, n = w >> 5 & 31, m = w >> 16 & 31;
        long a = n == 31 ? 0 : x[n], b = m == 31 ? 0 : x[m], v;
        if ((w & 0x3fe0fc00) == 0x1a000000) v = a + ((w & 0x40000000) != 0 ? ~b : b) + Flags.carry(c.fk, c.fa, c.fb); // ADC, SBC
        else if ((w & 0x3fe00410) == 0x3a400000) { // CCMP, CCMN
            if (test(c.fk, c.fa, c.fb, w >> 12 & 15)) {
                c.fa = wide ? a : (int) a;
                c.fb = (w & 0x800) != 0 ? m : wide ? b : (int) b;
                c.fk = (w & 0x40000000) != 0 ? wide ? Flags.SUB64 : Flags.SUB32 : wide ? Flags.ADD64 : Flags.ADD32;
            } else {
                c.fa = w & 15;
                c.fk = Flags.RAW;
            }
            return true;
        } else if ((w & 0x3fe00800) == 0x1a800000) { // CSEL, CSINC, CSINV, CSNEG
            if (test(c.fk, c.fa, c.fb, w >> 12 & 15)) v = a;
            else {
                v = (w & 0x40000000) != 0 ? ~b : b;
                if ((w & 0x400) != 0) v++;
            }
        } else if ((w & 0x7fe00000) == 0x1ac00000) { // two sources
            int op = w >> 10 & 63, i = (int) a, j = (int) b;
            if (op == 2) v = wide ? b == 0 ? 0 : Long.divideUnsigned(a, b) : j == 0 ? 0 : Integer.divideUnsigned(i, j);
            else if (op == 3) v = wide ? b == 0 ? 0 : a / b : j == 0 ? 0 : i / j;
            else if (op == 8) v = wide ? a << j : i << j; // the JVM takes the amount modulo the size, as the guest does
            else if (op == 9) v = wide ? a >>> j : i >>> j;
            else if (op == 10) v = wide ? a >> j : i >> j;
            else if (op == 11) v = wide ? Long.rotateRight(a, j) : Integer.rotateRight(i, j);
            else return false;
        } else if ((w & 0x7fffc000) == 0x5ac00000) { // one source
            int op = w >> 10 & 15, i = (int) a;
            long lo = wide ? 0x00ff00ff00ff00ffL : 0x00ff00ffL;
            if (op == 0) v = wide ? Long.reverse(a) : Integer.reverse(i);
            else if (op == (wide ? 3 : 2)) v = wide ? Long.reverseBytes(a) : Integer.reverseBytes(i);
            else if (op == 4) v = wide ? Long.numberOfLeadingZeros(a) : Integer.numberOfLeadingZeros(i);
            else if (op == 1) v = a >>> 8 & lo | (a & lo) << 8; // REV16
            else if (op == 2) v = Long.rotateRight(Long.reverseBytes(a), 32); // REV32
            else return false;
        } else return false;
        if (d != 31) x[d] = wide ? v : v & 0xffffffffL;
        return true;
    }

    // ---- loads and stores. They read before they change a register, as a fault leaves all as it was.

    private static boolean memory(Cpu c, long[] x, int w, long pc) {
        int t = w & 31, n = w >> 5 & 31, size = w >>> 30;
        boolean vector = (w >> 26 & 1) != 0;
        if ((w & 0x3f000000) == 0x08000000) return exclusive(c, x, w, t, n, size);
        if ((w & 0x3b000000) == 0x18000000) { // literal
            if (vector && size == 3) return false;
            if (size == 3) return true; // PRFM
            long va = pc + ((long) w << 40 >> 45 << 2);
            if (vector) loadVector(c, size + 2, t, va);
            else {
                long v = size == 1 ? r64(c, va) : size == 2 ? (int) r32(c, va) : r32(c, va);
                if (t != 31) x[t] = v;
            }
            return true;
        }
        if ((w & 0x3a000000) == 0x28000000) return pair(c, x, w, t, n, vector);
        if ((w & 0x3f200c00) == 0x38200000) { // atomics
            int op = w >> 12 & 15, s = w >> 16 & 31;
            if (op > 8) return false;
            long old = atomic(c, x[n], s == 31 ? 0 : x[s], op, size);
            if (t != 31) x[t] = old;
            return true;
        }
        if ((w & 0x3a000000) != 0x38000000) return false; // LD1 and ST1 too
        int opc = w >> 22 & 3;
        if (vector) {
            if ((opc & 2) != 0) { if (size != 0) return false; size = 4; }
        } else if (size == 3 && opc == 2) opc = -1; // PRFM
        else if (size >= 2 && opc == 3) return false;
        boolean unsigned = (w >> 24 & 1) != 0;
        int mode = unsigned ? 0 : (w >> 10 & 3) | (w >> 21 & 1) << 2;
        if (!unsigned && mode != 0 && mode != 1 && mode != 3 && mode != 6) return false;
        if (opc == -1) return mode == 0 || mode == 6;
        long i = w << 11 >> 23, va = x[n];
        if (unsigned) va += (long) (w >> 10 & 4095) << size;
        else if (mode == 6) {
            int option = w >> 13 & 7, m = w >> 16 & 31;
            if ((option & 2) == 0) return false;
            va += extend(m == 31 ? 0 : x[m], option, (w >> 12 & 1) * size);
        } else if (mode != 1) va += i;
        if (vector) {
            if ((opc & 1) != 0) loadVector(c, size, t, va);
            else storeVector(c, size, t, va);
        } else if (opc == 0) write(c, va, t == 31 ? 0 : x[t], size);
        else {
            long v = read(c, va, size);
            if (opc != 1) {
                v = size == 0 ? (byte) v : size == 1 ? (short) v : (int) v;
                if (opc == 3) v &= 0xffffffffL;
            }
            if (t != 31) x[t] = v;
        }
        if (mode == 1 || mode == 3) x[n] = mode == 1 ? va + i : va;
        return true;
    }

    private static boolean pair(Cpu c, long[] x, int w, int t, int n, boolean vector) {
        int opc = w >>> 30, mode = w >> 23 & 3, t2 = w >> 10 & 31;
        boolean load = (w >> 22 & 1) != 0;
        if (opc == 3 || !vector && opc == 1 && (!load || mode == 0)) return false;
        int size = vector ? 2 + opc : opc == 2 ? 3 : 2;
        long i = (long) (w << 10 >> 25) << size, va = x[n], second;
        if (mode != 1) va += i;
        second = va + (1L << size);
        if (vector) {
            if (load) { loadVector(c, size, t, va); loadVector(c, size, t2, second); }
            else { storeVector(c, size, t, va); storeVector(c, size, t2, second); }
        } else if (load) {
            long a = read(c, va, size), b = read(c, second, size);
            if (opc == 1) { a = (int) a; b = (int) b; }
            if (t != 31) x[t] = a;
            if (t2 != 31) x[t2] = b;
        } else {
            write(c, va, t == 31 ? 0 : x[t], size);
            write(c, second, t2 == 31 ? 0 : x[t2], size);
        }
        if (mode == 1 || mode == 3) x[n] = mode == 1 ? va + i : va;
        return true;
    }

    /** 1 << size bytes at va into vector register r, whose other bytes become zero. */
    private static void loadVector(Cpu c, int size, int r, long va) {
        long lo = read(c, va, Math.min(size, 3)), hi = size == 4 ? r64(c, va + 8) : 0;
        c.needVectors();
        c.v[2 * r] = lo;
        c.v[2 * r + 1] = hi;
    }

    private static void storeVector(Cpu c, int size, int r, long va) {
        c.needVectors();
        write(c, va, c.v[2 * r], Math.min(size, 3));
        if (size == 4) w64(c, va + 8, c.v[2 * r + 1]);
    }

    private static boolean exclusive(Cpu c, long[] x, int w, int t, int n, int size) {
        boolean load = (w >> 22 & 1) != 0, plain = (w >> 23 & 1) != 0, pair = (w >> 21 & 1) != 0;
        int s = w >> 16 & 31;
        long va = x[n], v = t == 31 ? 0 : x[t];
        if (plain && pair && (w >> 10 & 31) == 31) { // CAS
            long old = compareAndSwap(c, va, s == 31 ? 0 : x[s], v, size);
            if (s != 31) x[s] = old;
            return true;
        }
        if (pair || plain && (w >> 15 & 1) == 0) return false;
        if (plain && (va & (1L << size) - 1) != 0) throw FAULTED; // LDAR, STLR: aligned, or the emulator raises the event
        if (load) {
            v = plain ? read(c, va, size) : loadExclusive(c, va, size);
            if (t != 31) x[t] = v;
        } else if (plain) write(c, va, v, size);
        else {
            long failed = storeExclusive(c, va, v, size);
            if (s != 31) x[s] = failed;
        }
        return true;
    }
}
