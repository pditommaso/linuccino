package linuccino.direct;

import static java.lang.Double.*;
import static java.lang.Float.floatToRawIntBits;
import static java.lang.Float.intBitsToFloat;

/**
 * Scalar floating point on raw bits, for FPCR = 0. Java has the results but not the guest's cumulative exception flags
 * and NaN rules, so anything that is not a plain number, or that would newly set a flag, is left to the emulator (FAULTED).
 */
public final class Fp {
    private static final long BIT63 = Long.MIN_VALUE;

    private static int exp(double d) { return Math.getExponent(d); } // MAX + 1: inf, NaN; MIN - 1: zero, subnormal
    private static int exp(float f) { return Math.getExponent(f); }
    private static double d(long b) { return longBitsToDouble(b); }
    private static float f(long b) { return intBitsToFloat((int) b); }
    private static long bits(double d) { return doubleToRawLongBits(d); }
    private static long bits(float f) { return floatToRawIntBits(f) & 0xffffffffL; }

    public static long addD(Cpu c, long a, long b) {
        double x = d(a), y = d(b), r = x + y;
        if (exp(r) > MAX_EXPONENT) throw Cpu.FAULTED;
        if (!c.inexact) {
            double z = r - x;
            if (!((x - (r - z)) + (y - z) == 0)) throw Cpu.FAULTED;
        }
        return bits(r);
    }
    public static long subD(Cpu c, long a, long b) {
        if (isNaN(d(b))) throw Cpu.FAULTED;
        return addD(c, a, b ^ BIT63);
    }
    public static long mulD(Cpu c, long a, long b) {
        double x = d(a), y = d(b), r = x * y;
        int e = exp(r);
        if (e > MAX_EXPONENT) throw Cpu.FAULTED;
        if (e < MIN_EXPONENT) { if (x == 0 || y == 0) return bits(r); throw Cpu.FAULTED; }
        if (!c.inexact && (e < -900 || Math.fma(x, y, -r) != 0)) throw Cpu.FAULTED;
        return bits(r);
    }
    public static long nmulD(Cpu c, long a, long b) { return mulD(c, a, b) ^ BIT63; }
    public static long divD(Cpu c, long a, long b) {
        double x = d(a), y = d(b), r = x / y;
        int e = exp(r);
        if (e > MAX_EXPONENT) throw Cpu.FAULTED;
        if (e < MIN_EXPONENT) { if (x == 0) return bits(r); throw Cpu.FAULTED; }
        if (!c.inexact && (exp(x) < -900 || e < -900 || Math.fma(r, y, -x) != 0)) throw Cpu.FAULTED;
        return bits(r);
    }
    public static long sqrtD(Cpu c, long a) {
        double x = d(a), r = Math.sqrt(x);
        if (exp(r) > MAX_EXPONENT) throw Cpu.FAULTED;
        if (x != 0 && !c.inexact && (exp(x) < -900 || Math.fma(r, r, -x) != 0)) throw Cpu.FAULTED;
        return bits(r);
    }
    /** a + n * m; the callers flip signs for the other forms. */
    public static long maddD(Cpu c, long n, long m, long a) {
        double x = d(n), y = d(m), z = d(a), r = Math.fma(x, y, z);
        int e = exp(r);
        if (e > MAX_EXPONENT) throw Cpu.FAULTED;
        if ((x == 0 || y == 0) && (z == 0 || e >= MIN_EXPONENT)) return bits(r);
        if (e < MIN_EXPONENT || !c.inexact) throw Cpu.FAULTED;
        return bits(r);
    }
    public static long maxD(Cpu c, long a, long b) {
        double r = Math.max(d(a), d(b));
        if (isNaN(r)) throw Cpu.FAULTED;
        return bits(r);
    }
    public static long minD(Cpu c, long a, long b) {
        double r = Math.min(d(a), d(b));
        if (isNaN(r)) throw Cpu.FAULTED;
        return bits(r);
    }

    public static long addS(Cpu c, long a, long b) {
        float x = f(a), y = f(b), r = x + y;
        if (exp(r) > Float.MAX_EXPONENT) throw Cpu.FAULTED;
        if (!c.inexact) {
            float z = r - x;
            if (!((x - (r - z)) + (y - z) == 0)) throw Cpu.FAULTED;
        }
        return bits(r);
    }
    public static long subS(Cpu c, long a, long b) {
        if (Float.isNaN(f(b))) throw Cpu.FAULTED;
        return addS(c, a, b ^ 0x80000000L);
    }
    public static long mulS(Cpu c, long a, long b) {
        float x = f(a), y = f(b), r = x * y;
        int e = exp(r);
        if (e > Float.MAX_EXPONENT) throw Cpu.FAULTED;
        if (e < Float.MIN_EXPONENT) { if (x == 0 || y == 0) return bits(r); throw Cpu.FAULTED; }
        if (!c.inexact && (double) x * y != r) throw Cpu.FAULTED;
        return bits(r);
    }
    public static long nmulS(Cpu c, long a, long b) { return mulS(c, a, b) ^ 0x80000000L; }
    public static long divS(Cpu c, long a, long b) {
        float x = f(a), y = f(b), r = x / y;
        int e = exp(r);
        if (e > Float.MAX_EXPONENT) throw Cpu.FAULTED;
        if (e < Float.MIN_EXPONENT) { if (x == 0) return bits(r); throw Cpu.FAULTED; }
        if (!c.inexact && (double) r * y != x) throw Cpu.FAULTED;
        return bits(r);
    }
    public static long sqrtS(Cpu c, long a) {
        float x = f(a), r = (float) Math.sqrt(x);
        if (exp(r) > Float.MAX_EXPONENT) throw Cpu.FAULTED;
        if (!c.inexact && (double) r * r != x) throw Cpu.FAULTED;
        return bits(r);
    }
    public static long maddS(Cpu c, long n, long m, long a) {
        float x = f(n), y = f(m), z = f(a), r = Math.fma(x, y, z);
        int e = exp(r);
        if (e > Float.MAX_EXPONENT) throw Cpu.FAULTED;
        if ((x == 0 || y == 0) && (z == 0 || e >= Float.MIN_EXPONENT)) return bits(r);
        if (e < Float.MIN_EXPONENT || !c.inexact) throw Cpu.FAULTED;
        return bits(r);
    }
    public static long maxS(Cpu c, long a, long b) {
        float r = Math.max(f(a), f(b));
        if (Float.isNaN(r)) throw Cpu.FAULTED;
        return bits(r);
    }
    public static long minS(Cpu c, long a, long b) {
        float r = Math.min(f(a), f(b));
        if (Float.isNaN(r)) throw Cpu.FAULTED;
        return bits(r);
    }

    /** N, Z, C, V of a comparison. */
    public static long cmpD(Cpu c, long a, long b) {
        double x = d(a), y = d(b);
        if (x == y) return 6;
        if (x < y) return 8;
        if (x > y) return 2;
        throw Cpu.FAULTED;
    }
    public static long cmpS(Cpu c, long a, long b) {
        float x = f(a), y = f(b);
        if (x == y) return 6;
        if (x < y) return 8;
        if (x > y) return 2;
        throw Cpu.FAULTED;
    }

    public static long toD(Cpu c, long a) {
        float x = f(a);
        if (Float.isNaN(x)) throw Cpu.FAULTED;
        return bits((double) x);
    }
    public static long toS(Cpu c, long a) {
        double x = d(a);
        float r = (float) x;
        int e = exp(r);
        if (e > Float.MAX_EXPONENT || e < Float.MIN_EXPONENT && x != 0 || !c.inexact && r != x) throw Cpu.FAULTED;
        return bits(r);
    }

    /** mode: 0 nearest even, 1 up, 2 down, 3 to zero, 4 nearest away. */
    private static double round(double x, int mode) {
        switch (mode) {
            case 0: return Math.rint(x);
            case 1: return Math.ceil(x);
            case 2: return Math.floor(x);
            case 3: return x < 0 ? Math.ceil(x) : Math.floor(x);
            default: {
                double t = x < 0 ? Math.ceil(x) : Math.floor(x);
                if (Math.abs(x - t) >= 0.5) t += Math.copySign(1, x);
                return Math.copySign(t, x);
            }
        }
    }
    /** mode 5: nearest even, and says so when inexact. */
    public static long roundD(Cpu c, long a, int mode) {
        double x = d(a), r = round(x, mode == 5 ? 0 : mode);
        if (isNaN(r) || mode == 5 && !c.inexact && r != x) throw Cpu.FAULTED;
        return bits(r);
    }
    public static long roundS(Cpu c, long a, int mode) {
        float x = f(a);
        double r = round(x, mode == 5 ? 0 : mode);
        if (isNaN(r) || mode == 5 && !c.inexact && r != x) throw Cpu.FAULTED;
        return bits((float) r);
    }

    private static long toInt(Cpu c, double x, int mode, boolean unsigned, boolean wide) {
        double r = round(x, mode);
        if (!c.inexact && r != x) throw Cpu.FAULTED;
        if (unsigned) {
            if (!(r >= 0 && r < (wide ? 0x1p64 : 0x1p32))) throw Cpu.FAULTED;
            return r < 0x1p63 ? (long) r : (long) (r - 0x1p63) ^ BIT63;
        }
        if (wide) {
            if (!(r >= -0x1p63 && r < 0x1p63)) throw Cpu.FAULTED;
            return (long) r;
        }
        if (!(r >= -0x1p31 && r < 0x1p31)) throw Cpu.FAULTED;
        return (long) r & 0xffffffffL;
    }
    /** how: mode, 8 unsigned, 16 to 64 bits. */
    public static long toIntD(Cpu c, long a, int how) { return toInt(c, d(a), how & 7, (how & 8) != 0, (how & 16) != 0); }
    public static long toIntS(Cpu c, long a, int how) { return toInt(c, f(a), how & 7, (how & 8) != 0, (how & 16) != 0); }

    private static void exact(Cpu c, long v, boolean unsigned, int digits) {
        if (c.inexact) return;
        long m = !unsigned && v < 0 ? -v : v;
        if (m != 0 && 64 - Long.numberOfLeadingZeros(m) - Long.numberOfTrailingZeros(m) > digits) throw Cpu.FAULTED;
    }
    /** From an integer, extended to 64 bits. */
    public static long fromIntD(Cpu c, long v, boolean unsigned) {
        exact(c, v, unsigned, 53);
        return bits(unsigned && v < 0 ? (double) (v >>> 1 | v & 1) * 2 : (double) v);
    }
    public static long fromIntS(Cpu c, long v, boolean unsigned) {
        exact(c, v, unsigned, 24);
        return bits(unsigned && v < 0 ? (float) (v >>> 1 | v & 1) * 2 : (float) v);
    }

    // ---- vectors, a half (64 bits) at a time. op: 0 add, 1 sub, 2 mul, 3 div, 4 max, 5 min, 6 ==, 7 >=, 8 >

    public static long two(Cpu c, long a, long b, int op) {
        long lo = oneS(c, a & 0xffffffffL, b & 0xffffffffL, op);
        return lo | oneS(c, a >>> 32, b >>> 32, op) << 32;
    }
    private static long oneS(Cpu c, long a, long b, int op) {
        return switch (op) {
            case 0 -> addS(c, a, b);
            case 1 -> subS(c, a, b);
            case 2 -> mulS(c, a, b);
            case 3 -> divS(c, a, b);
            case 4 -> maxS(c, a, b);
            case 5 -> minS(c, a, b);
            default -> holds(cmpS(c, a, b), op) & 0xffffffffL;
        };
    }
    public static long one(Cpu c, long a, long b, int op) {
        return switch (op) {
            case 0 -> addD(c, a, b);
            case 1 -> subD(c, a, b);
            case 2 -> mulD(c, a, b);
            case 3 -> divD(c, a, b);
            case 4 -> maxD(c, a, b);
            case 5 -> minD(c, a, b);
            default -> holds(cmpD(c, a, b), op);
        };
    }
    private static long holds(long nzcv, int op) { return (op == 6 ? nzcv == 6 : op == 7 ? nzcv != 8 : nzcv == 2) ? -1 : 0; }
    public static long madd2(Cpu c, long n, long m, long a) {
        return maddS(c, n & 0xffffffffL, m & 0xffffffffL, a & 0xffffffffL) | maddS(c, n >>> 32, m >>> 32, a >>> 32) << 32;
    }
}
