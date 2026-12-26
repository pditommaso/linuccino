package linuccino.arm;

import java.util.*;

/**
 * Proves, on the machine code itself, that a unit stays inside the guest, before it can run. It shares with {@link Arm} only the
 * layout of the context, and refuses all that it does not know. What it proves:
 * <ul>
 * <li>every access to the guest's memory is at T0, right as the table check left it, no longer than what was checked, a store only
 *     after the check for stores, an atomic one only after the one for alignment, and no branch comes in between;
 * <li>every other access is to the few fields of the context that code may use;
 * <li>nothing writes the context's register, x18 or the stack pointer, or takes them as a value;
 * <li>branches lead to instructions of this unit or to the shared ends, and nothing runs past the end;
 * <li>of the system registers only the flags and the floating-point ones are written, and of FPCR only bits that enable no trap.
 * </ul>
 * It trusts the Java side to keep only pages of the guest's memory in the table, and each in its slot.
 */
final class Verifier {
    private static final int CTX = 12, PLATFORM = 18, T2 = 15, T0 = 16, T1 = 17, SP = 31;

    private final int[] w;
    private final int leave, jump;
    private final boolean[] target;
    private String why;
    private int size; // of the checked access at T0; 0: none
    private boolean write, aligned;

    private Verifier(int[] w, int leave, int jump) {
        this.w = w;
        this.leave = leave;
        this.jump = jump;
        target = new boolean[w.length];
    }

    /** Null, or what is wrong. starts: where code may be entered; leave, jump: the shared ends, relative to the code, in words. */
    static String check(int[] w, Collection<Integer> starts, int leave, int jump) {
        Verifier v = new Verifier(w, leave, jump);
        for (int s : starts) {
            if (s < 0 || s >= w.length) return "a start outside the code";
            v.target[s] = true;
        }
        return v.run();
    }

    private boolean no(String reason) {
        if (why == null) why = reason;
        return false;
    }

    private String run() {
        int n = w.length;
        if (n == 0 || (w[n - 1] & 0xfc000000) != 0x14000000) return "runs past its end";
        for (int i = 0; i < n; i++) if (!branch(i)) return at(i);
        for (int i = 0; i < n; ) {
            if (target[i]) size = 0;
            int k = checked(i);
            if (k == 0) k = control(i);
            if (k == 0) k = instruction(w[i]) ? 1 : 0;
            if (k == 0) return at(i);
            i += k;
        }
        return null;
    }
    private String at(int i) { return "%s: %08x at %d".formatted(why == null ? "unknown instruction" : why, w[i], i); }

    // ---- control flow

    /** Marks where a branch, or a resumption, leads. */
    private boolean branch(int i) {
        int x = w[i];
        long d;
        if ((x & 0xfc000000) == 0x14000000) d = x << 6 >> 6;
        else if ((x & 0xff000010) == 0x54000000 || (x & 0x7e000000) == 0x34000000) d = x << 8 >> 13;
        else if ((x & 0x7e000000) == 0x36000000) d = x << 13 >> 18;
        else if ((x & 0x9f000000) == 0x10000000) {
            if ((x & 0x60000000) != 0 || (x & 31) != T1 || i + 1 >= w.length || w[i + 1] != ctx(true, T1, Arm.RESUME)) return no("an address of code that is not kept to resume");
            d = x << 8 >> 13;
        } else return true;
        long to = i + d;
        if (to >= 0 && to < w.length) target[(int) to] = true;
        else if ((x & 0x9f000000) == 0x10000000 || to != leave && to != jump) return no("a branch out of the code");
        return true;
    }

    private static int ctx(boolean store, int t, int offset) { return (store ? 0xf9000000 : 0xf9400000) | offset / 8 << 10 | CTX << 5 | t; }

    /** The branch or system instruction at i, or the few that write FPCR. Returns how many words, 0 for none. */
    private int control(int i) {
        int x = w[i];
        // movz t1, #mask, lsl #16; and t0, r, t1; msr fpcr, t0
        if (x == Arm.FPCR_MASK && i + 2 < w.length && (w[i + 1] & ~(31 << 5)) == (0x8a000000 | T1 << 16 | T0) && value(w[i + 1] >> 5 & 31)
                && w[i + 2] == (0xd51b4400 | T0) && !target[i + 1] && !target[i + 2]) { size = 0; return 3; }
        if ((x & 0x9f000000) == 0x10000000) { // with the store after it: seen in branch()
            if (target[i + 1]) { no("a branch to the store of a resumption"); return 0; }
            return 2;
        }
        if ((x >> 26 & 7) != 5) return 0;
        int t = x & 31;
        if ((x & 0xfc000000) == 0x14000000 || (x & 0xff000010) == 0x54000000) return 1;
        if ((x & 0x7c000000) == 0x34000000) return value(t) ? 1 : 0; // CBZ, TBZ
        if ((x & 0xfffff0ff) == 0xd503309f || (x & 0xfffff0ff) == 0xd50330bf || (x & 0xfffff0ff) == 0xd50330df) return 1; // DSB, DMB, ISB
        switch (x & ~31) {
            case 0xd53b4200, 0xd53b4400, 0xd53b4420 -> { return result(t) ? 1 : 0; }
            case 0xd51b4200, 0xd51b4420 -> { return value(t) ? 1 : 0; }
            default -> { no("a branch or system instruction that is not allowed"); return 0; }
        }
    }

    // ---- registers

    private boolean value(int r) { return r != CTX && r != PLATFORM || no("a register of the host as a value"); }
    private boolean result(int r) {
        if (r == T0) size = 0;
        return r != CTX && r != PLATFORM || no("a write to a register of the host");
    }

    // ---- instructions without memory

    private boolean instruction(int x) {
        int op = x >> 25 & 15;
        if ((op & 14) == 8) return immediate(x);
        if ((op & 5) == 4) return memory(x);
        if ((op & 7) == 5) return register(x);
        if ((op & 7) == 7) return vector(x);
        return false;
    }

    private boolean immediate(int x) {
        int d = x & 31, n = x >> 5 & 31, opc = x >> 29 & 3;
        return switch (x >> 23 & 7) {
            case 2 -> (n != SP && (d != SP || (opc & 1) != 0) || no("the stack pointer")) && value(n) && result(d);
            case 4 -> (d != SP || opc == 3 || no("the stack pointer")) && value(n) && result(d);
            case 5 -> opc != 1 && result(d);
            case 6 -> opc != 3 && value(n) && result(d);
            case 7 -> opc == 0 && value(n) && value(x >> 16 & 31) && result(d);
            default -> false;
        };
    }

    private boolean register(int x) {
        int d = x & 31, n = x >> 5 & 31, a = x >> 10 & 31, m = x >> 16 & 31;
        if ((x & 0x1f000000) == 0x0a000000 || (x & 0x1f200000) == 0x0b000000) return value(n) && value(m) && result(d);
        if ((x & 0x1fe00000) == 0x0b200000) return (n != SP && (d != SP || (x >> 29 & 1) != 0) || no("the stack pointer")) && value(n) && value(m) && result(d);
        if ((x & 0x7f000000) == 0x1b000000) return value(n) && value(m) && value(a) && result(d);
        int f = x >> 10 & 63;
        return switch (x >> 21 & 0xff) {
            case 0xd0 -> f == 0 && value(n) && value(m) && result(d);
            case 0xd2 -> (x >> 29 & 1) != 0 && (x & 0x410) == 0 && value(n) && ((x >> 11 & 1) != 0 || value(m));
            case 0xd4 -> (x >> 29 & 1) == 0 && (x >> 11 & 1) == 0 && value(n) && value(m) && result(d);
            case 0xd6 -> (x >> 29 & 1) == 0 && ((x >> 30 & 1) != 0 ? m == 0 && f <= 5 : (f == 2 || f == 3 || f >= 8 && f <= 11 || f >= 16 && f <= 23) && value(m)) && value(n) && result(d);
            default -> false;
        };
    }

    private boolean vector(int x) {
        int d = x & 31, n = x >> 5 & 31;
        // Between the two files, in either direction. Everything else has only vector registers.
        if ((x & 0x7f20fc00) == 0x1e200000 || (x & 0x7f200000) == 0x1e000000) {
            int op = x >> 16 & 7;
            return op == 2 || op == 3 || op == 7 ? value(n) : result(d);
        }
        if ((x & 0xbfe0fc00) == 0x0e000c00 || (x & 0xffe0fc00) == 0x4e001c00) return value(n);
        if ((x & 0xbfe0fc00) == 0x0e002c00 || (x & 0xbfe0fc00) == 0x0e003c00) return result(d);
        return true;
    }

    // ---- memory

    /** The check of the address in T0, as a whole. Returns its length, or 0. */
    private int checked(int i) {
        int k = i;
        boolean al = false;
        int mask = 0;
        if (k + 1 < w.length && (w[k] & ~(7 << 10)) == (0x92400000 | T0 << 5 | T1) && (w[k + 1] & 0xff00001f) == (0xb5000000 | T1)) {
            al = true;
            mask = 2 << (w[k] >> 10 & 7); // and t1, t0, #mask-1; cbnz t1
            k += 2;
        }
        if (k + 8 >= w.length || w[k++] != (0xd3400000 | 12 << 16 | 11 + Arm.PAGE_BITS << 10 | T0 << 5 | T1)) return 0;
        if (w[k++] != (0x8b000000 | T1 << 16 | 4 << 10 | CTX << 5 | T1)) return 0;
        boolean read = w[k] == (0x91400000 | (Arm.READ >> 12) << 10 | T1 << 5 | T1), store = w[k] == (0x91400000 | (Arm.WRITE >> 12) << 10 | T1 << 5 | T1);
        if (!read && !store) return 0;
        k++;
        if (w[k++] != (0xa9400000 | T1 << 10 | T1 << 5 | T2)) return 0;
        if (w[k++] != (0xcb000000 | T2 << 16 | T0 << 5 | T2)) return 0;
        int bytes = 1;
        if ((w[k] & ~(4095 << 10)) == (0x91000000 | T2 << 5 | T2)) bytes += w[k++] >> 10 & 4095;
        if (k + 2 >= w.length || w[k++] != (0xd34cfc00 | T2 << 5 | T2)) return 0;
        if ((w[k++] & 0xff00001f) != (0xb5000000 | T2)) return 0;
        if (w[k++] != (0x8b000000 | T1 << 16 | T0 << 5 | T0)) return 0;
        for (int j = i + 1; j < k; j++) if (target[j]) { no("a branch into the check of an address"); return 0; }
        size = bytes;
        write = store;
        aligned = bytes == 1 || al && mask >= bytes;
        return k - i;
    }

    private boolean guest(int offset, int bytes, boolean store, boolean atomic) {
        if (size == 0) return no("an access at an address that is not checked");
        if (offset < 0 || offset + bytes > size) return no("an access longer than was checked");
        if (store && !write) return no("a store after the check for loads");
        return !atomic || aligned || no("an atomic access without the check for alignment");
    }

    private boolean memory(int x) {
        int t = x & 31, n = x >> 5 & 31, t2 = x >> 10 & 31, s = x >> 16 & 31, z = x >>> 30;
        boolean vec = (x >> 26 & 1) != 0;
        if (n == CTX) {
            int at = (x >> 10 & 4095) * 8;
            boolean register = at >= 8 * 12 && at <= 8 * 18 || at == Arm.TPIDR;
            if ((x & 0xffc00000) == 0xf9400000) return (register || no("a field of the context")) && result(t);
            return (x & 0xffc00000) == 0xf9000000 && (register || at == Arm.VA || at == Arm.INFO || no("a field of the context")) && value(t);
        }
        if (n != T0) return no("an access at an address that is not checked");
        if ((x & 0x3f000000) == 0x08000000) { // exclusive, ordered, compare and swap
            boolean o2 = (x >> 23 & 1) != 0, load = (x >> 22 & 1) != 0, pair = (x >> 21 & 1) != 0;
            if (o2 && pair) return t2 == 31 && guest(0, 1 << z, true, true) && value(t) && value(s) && result(s);
            if (o2) return guest(0, 1 << z, !load, true) && (load ? result(t) : value(t));
            if (pair && z < 2) return false;
            if (!guest(0, (pair ? 2 : 1) << z, !load, true)) return false;
            return load ? result(t) && (!pair || result(t2)) : value(t) && (!pair || value(t2)) && result(s);
        }
        if ((x & 0x3b800000) == 0x29000000) { // a pair, at an offset
            boolean load = (x >> 22 & 1) != 0;
            if (z == 3 || !vec && z == 1 && !load) return false;
            int scale = vec ? 2 + z : z == 2 ? 3 : 2;
            return guest((x << 10 >> 25) << scale, 2 << scale, !load, false) && (vec || (load ? result(t) && result(t2) : value(t) && value(t2)));
        }
        int opc = x >> 22 & 3;
        if ((x & 0x3b000000) == 0x39000000) { // one, at an offset
            int scale = vec ? z | (opc & 2) << 1 : z;
            if (scale > 4 || !vec && (z == 3 && opc >= 2 || z == 2 && opc == 3)) return false;
            boolean load = vec ? (opc & 1) != 0 : opc != 0;
            return guest((x >> 10 & 4095) << scale, 1 << scale, !load, false) && (vec || (load ? result(t) : value(t)));
        }
        if ((x & 0x3f200c00) == 0x38200000) { // atomic; LDAPR
            boolean ldapr = (x & 0x3fe0fc00) == 0x38a0c000;
            return (ldapr || (x >> 12 & 15) <= 8) && guest(0, 1 << z, !ldapr, true) && value(s) && result(t);
        }
        if ((x & 0x3ffffc00) == (0x19000000 | x & 0xc00000 | T0 << 5 & 0xfc00)) // LDAPUR, STLUR, at 0
            return !(z == 3 && opc >= 2 || z == 2 && opc == 3) && guest(0, 1 << z, opc == 0, true) && (opc == 0 ? value(t) : result(t));
        if ((x & 0xbfbf0000) == 0x0c000000) { // LD1 to LD4, whole registers
            int count = switch (x >> 12 & 15) { case 0, 2 -> 4; case 4, 6 -> 3; case 7 -> 1; case 8, 10 -> 2; default -> 0; };
            return count != 0 && guest(0, count * ((x >> 30 & 1) != 0 ? 16 : 8), (x >> 22 & 1) == 0, false);
        }
        if ((x & 0xbf9f0000) == 0x0d000000) { // and of one element
            int op = x >> 13 & 7, e = x >> 10 & 3, each = (x >> 21 & 1 | (op & 1) << 1) + 1;
            int bytes = each * switch (op >> 1) { case 0 -> 1; case 1 -> 2; case 2 -> (e & 1) != 0 ? 8 : 4; default -> 1 << e; };
            return guest(0, bytes, (x >> 22 & 1) == 0, false);
        }
        return false;
    }

    // ---- a test of the verifier

    /**
     * Breaks good code in every way that matters and expects a refusal of each: all changes of one bit in the check of an address,
     * and a list of others. Returns how many were tried; fails if one passes.
     */
    static int test() {
        int[] guest = {0xf9400020, 0xa9000440, 0x885ffc23, 0x88047c23, 0xb8a40026, 0xd51b4405, 0xd50b7421, 0x4c402020, 0xb4000040, 0xd65f03c0, 0xd4000001};
        Arm a = new Arm(p -> p >= 0x1000 && p < 0x1000 + 4 * guest.length ? (Integer) guest[(int) (p - 0x1000) / 4] : null, p -> true, 0x1000, 40);
        int leave = -500, jump = -400, tried = 0;
        int[] good = a.translate(leave, jump);
        Collection<Integer> starts = a.starts.values();
        String s = check(good, starts, leave, jump);
        if (s != null) throw new IllegalStateException("the verifier refuses good code: " + s);
        for (int i = 0; i < good.length; i++) {
            Verifier v = new Verifier(good, leave, jump);
            int k = v.checked(i);
            if (k == 0) continue;
            for (int j = i; j < i + k; j++) for (int bit = 0; bit < 32; bit++) {
                boolean compare = (good[j] & 0xff000000) == 0xb5000000, length = (good[j] & ~(4095 << 10)) == (0x91000000 | T2 << 5 | T2);
                if (compare && bit >= 5 && bit < 24 || length && bit >= 10 && bit < 22 && (good[j] >> bit & 1) == 0) continue; // leads elsewhere; checks more
                if ((good[j] & ~(7 << 10)) == (0x92400000 | T0 << 5 | T1) && bit >= 10 && bit < 13 && (good[j] >> bit & 1) == 0) continue; // aligned to more
                if ((good[j] ^ 1 << bit) == (0x91400000 | (Arm.WRITE >> 12) << 10 | T1 << 5 | T1)) continue; // the stricter check
                tried++;
                refuse(good, j, good[j] ^ 1 << bit, starts, leave, jump);
            }
            i += k - 1;
        }
        int[] bad = {0xf9400020, 0xf9000020, 0xf9400180, 0xf9002d80, 0xa9400183, 0xaa0c03e0, 0xaa0003ec, 0xaa0003f2, 0x9100001f, 0x910003e0, 0xd61f0000, 0xd63f0000,
            0xd65f03c0, 0xd4000001, 0xd4200000, 0x94000000, 0x17ff0000, 0x15000000, 0x10000000, 0x10000011, 0x90000000, 0x58000000, 0xd51b4400, 0xd51bd040, 0xd50b7420, 0xd5033fff, 0xd503201f,
            0xf8408600, 0xf8408e00, 0xf8616a00, 0xf81f0200, 0xa8c10600, 0x4cdf7200, 0x00000000, 0x9ac11000, 0x91800000, 0x9e66000c, 0x0e013c0c, 0x04200000, 0x25800000};
        for (int x : bad) for (int i = 0; i < good.length - 1; i++) {
            if (x == 0x10000011 && (good[i] & 0x9f00001f) == x || !new Verifier(good, leave, jump).plain(good, i)) continue;
            tried++;
            refuse(good, i, x, starts, leave, jump);
        }
        return tried;
    }
    /** Not the store of a resumption, which has to be there. */
    private boolean plain(int[] good, int i) { return i == 0 || (good[i - 1] & 0x9f000000) != 0x10000000; }
    private static void refuse(int[] good, int at, int x, Collection<Integer> starts, int leave, int jump) {
        int[] b = good.clone();
        b[at] = x;
        if (check(b, starts, leave, jump) == null) throw new IllegalStateException("the verifier takes %08x for %08x at %d".formatted(x, good[at], at));
    }
}
