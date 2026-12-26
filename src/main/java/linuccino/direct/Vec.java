package linuccino.direct;

/** Integer vector operations on 64-bit halves of the vector registers. size: log2 of a lane's bytes. */
public final class Vec {
    private static final long[] LSB = {0x0101010101010101L, 0x0001000100010001L, 0x0000000100000001L, 1};

    private static long mask(int bits) { return bits == 64 ? -1 : (1L << bits) - 1; }
    private static long lane(long v, int at, int bits, boolean signed) {
        return signed ? v << 64 - bits - at >> 64 - bits : v >>> at & mask(bits);
    }

    public static long add(long a, long b, int size) {
        if (size == 3) return a + b;
        long h = LSB[size] << (8 << size) - 1;
        return (a & ~h) + (b & ~h) ^ (a ^ b) & h;
    }
    public static long sub(long a, long b, int size) {
        if (size == 3) return a - b;
        long h = LSB[size] << (8 << size) - 1;
        return (a | h) - (b & ~h) ^ (a ^ ~b) & h;
    }
    public static long equal(long a, long b, int size) {
        long x = a ^ b;
        if (size == 3) return x == 0 ? -1 : 0;
        int top = (8 << size) - 1;
        long h = LSB[size] << top;
        long zero = ~((x & ~h) + ~h | x | ~h); // the top bit of each lane that is zero
        return zero | zero - (zero >>> top);
    }

    /** Lane by lane. op: the opcode of "three same", 32 for its unsigned half. */
    public static long three(long a, long b, int op, int size) {
        int bits = 8 << size;
        boolean signed = op < 32;
        long out = 0;
        for (int at = 0; at < 64; at += bits) {
            long x = lane(a, at, bits, signed), y = lane(b, at, bits, signed);
            long r = switch (op & 31) {
                case 0 -> x + y >> 1;
                case 2 -> x + y + 1 >> 1;
                case 4 -> x - y >> 1;
                case 6 -> (signed ? x > y : Long.compareUnsigned(x, y) > 0) ? -1 : 0;
                case 7 -> (signed ? x >= y : Long.compareUnsigned(x, y) >= 0) ? -1 : 0;
                case 8 -> shift(x, (byte) (b >>> at), bits, signed);
                case 12 -> signed ? Math.max(x, y) : Long.compareUnsigned(x, y) > 0 ? x : y;
                case 13 -> signed ? Math.min(x, y) : Long.compareUnsigned(x, y) < 0 ? x : y;
                case 14 -> Math.abs(x - y);
                case 17 -> (x & y) != 0 ? -1 : 0; // CMTST; CMEQ is equal()
                case 19 -> x * y;
                default -> throw new IllegalStateException();
            };
            out |= (r & mask(bits)) << at;
        }
        return out;
    }
    private static long shift(long x, int by, int bits, boolean signed) {
        if (by >= 0) return by >= bits ? 0 : x << by;
        by = -by;
        return signed ? x >> Math.min(by, 63) : by >= bits ? 0 : x >>> by;
    }

    /** Pairwise: neighbours of a, then of b. op: 23 add, 20 max, 21 min. */
    public static long pairs(long a, long b, int op, int size) {
        int bits = 8 << size;
        boolean signed = op < 32;
        long out = 0;
        for (int i = 0, at = 0; i < 2; i++) {
            long v = i == 0 ? a : b;
            for (int from = 0; from < 64; from += 2 * bits, at += bits) {
                long x = lane(v, from, bits, signed), y = lane(v, from + bits, bits, signed);
                long r = switch (op & 31) { case 23 -> x + y; case 20 -> Math.max(x, y); default -> Math.min(x, y); };
                out |= (r & mask(bits)) << at;
            }
        }
        return out;
    }

    /** Lanes of 32 bits of a (or of all of a, twice as wide: op 1, 3) and b make lanes twice as wide. */
    public static long wide(long a, long b, long d, int op, int size) {
        int bits = 8 << size;
        boolean signed = op < 32;
        long out = 0;
        for (int from = 0, at = 0; from < 32; from += bits, at += 2 * bits) {
            long x = (op & 13) == 1 ? lane(a, at, 2 * bits, signed) : lane(a, from, bits, signed), y = lane(b, from, bits, signed);
            long z = lane(d, at, 2 * bits, false);
            long r = switch (op & 31) {
                case 0, 1 -> x + y;
                case 2, 3 -> x - y;
                case 8 -> z + x * y;
                case 10 -> z - x * y;
                default -> x * y;
            };
            out |= (r & mask(2 * bits)) << at;
        }
        return out;
    }

    /** op: the opcode of "two registers, miscellaneous", 32 for U. */
    public static long misc(long a, int op, int size) {
        switch (op) {
            case 0: { // REV64
                long r = Long.reverseBytes(a);
                return size == 0 ? r : size == 1 ? swap(r, 0) : Long.rotateRight(a, 32);
            }
            case 32: return size == 0 ? Long.rotateRight(Long.reverseBytes(a), 32) : (a & 0x0000ffff0000ffffL) << 16 | a >>> 16 & 0x0000ffff0000ffffL;
            case 1: return swap(a, 0);
            case 37: { // RBIT
                return Long.reverseBytes(Long.reverse(a));
            }
            default: break;
        }
        int bits = 8 << size;
        long out = 0;
        for (int at = 0; at < 64; at += bits) {
            long x = lane(a, at, bits, true);
            long r = switch (op) {
                case 5 -> Long.bitCount(x & 255);
                case 8 -> x > 0 ? -1 : 0;
                case 40 -> x >= 0 ? -1 : 0;
                case 9 -> x == 0 ? -1 : 0;
                case 41 -> x <= 0 ? -1 : 0;
                case 10 -> x < 0 ? -1 : 0;
                case 11 -> Math.abs(x);
                default -> throw new IllegalStateException();
            };
            out |= (r & mask(bits)) << at;
        }
        return out;
    }
    private static long swap(long a, int unused) { return (a & 0x00ff00ff00ff00ffL) << 8 | a >>> 8 & 0x00ff00ff00ff00ffL; }

    /** Adds neighbours into lanes twice as wide, and to d. */
    public static long addLongPairs(long a, long d, boolean unsigned, int size) {
        int bits = 8 << size;
        long out = 0;
        for (int at = 0; at < 64; at += 2 * bits) {
            long r = lane(a, at, bits, !unsigned) + lane(a, at + bits, bits, !unsigned) + lane(d, at, 2 * bits, false);
            out |= (r & mask(2 * bits)) << at;
        }
        return out;
    }

    /** The low halves of the lanes (twice 8 << size bits) of a, each shifted right first, in 32 bits. */
    public static long narrow(long a, int by, boolean round, int size) {
        int bits = 8 << size;
        long out = 0;
        for (int from = 0, at = 0; from < 64; from += 2 * bits, at += bits) {
            long x = lane(a, from, 2 * bits, false);
            if (round) x += 1L << by - 1;
            out |= (x >>> by & mask(bits)) << at;
        }
        return out;
    }
    /** Lanes of 32 bits of a, twice as wide and shifted left. */
    public static long widen(long a, int by, boolean unsigned, int size) {
        int bits = 8 << size;
        long out = 0;
        for (int from = 0, at = 0; from < 32; from += bits, at += 2 * bits)
            out |= (lane(a, from, bits, !unsigned) << by & mask(2 * bits)) << at;
        return out;
    }

    public static long shiftLeft(long a, int by, int size) { return a << by & (mask(8 << size) << by & mask(8 << size)) * LSB[size]; }
    /** Shifts right (by up to the lane's width), rounding or not, and adds d. */
    public static long shiftRight(long a, long d, int by, boolean unsigned, boolean round, int size) {
        int bits = 8 << size;
        long out = 0;
        for (int at = 0; at < 64; at += bits) {
            long x = lane(a, at, bits, !unsigned);
            long r = by == 64 ? unsigned ? 0 : x >> 63 : unsigned ? x >>> by : x >> by;
            if (round) r += x >>> by - 1 & 1;
            out |= (r + lane(d, at, bits, false) & mask(bits)) << at;
        }
        return out;
    }
    /** The bits of a lane that SRI (right) or SLI writes. */
    static long inserted(int by, boolean right, int size) {
        int bits = 8 << size;
        long m = right ? by == bits ? 0 : mask(bits) >>> by : mask(bits) << by & mask(bits);
        return m * LSB[size];
    }

    static long repeat(long v, int size) { return (v & mask(8 << size)) * LSB[size]; }
    public static long dup(long v, int size) { return (size == 0 ? v & 255 : size == 1 ? v & 0xffff : size == 2 ? v & 0xffffffffL : v) * LSB[size]; }

    /** op: 3 add long, 10 max, 26 min, 27 add; 32 for unsigned. */
    public static long across(long lo, long hi, boolean q, int op, int size) {
        int bits = 8 << size;
        boolean signed = op < 32;
        long r = lane(lo, 0, bits, signed);
        for (int at = bits; at < (q ? 128 : 64); at += bits) {
            long x = lane(at < 64 ? lo : hi, at & 63, bits, signed);
            r = switch (op & 31) { case 10 -> Math.max(r, x); case 26 -> Math.min(r, x); default -> r + x; };
        }
        return r & mask((op & 31) == 3 ? 2 * bits : bits);
    }

    private static long pick(long lo, long hi, int i, int size) {
        int at = i * (8 << size);
        return lane(at < 64 ? lo : hi, at & 63, 8 << size, false);
    }
    /** op: 1 UZP, 2 TRN, 3 ZIP, 4 for the second form. half: which 64 bits of the result. */
    public static long permute(long nlo, long nhi, long mlo, long mhi, int op, int size, boolean q, int half) {
        int lanes = (q ? 16 : 8) >> size, per = 8 >> size, second = op >> 2;
        long out = 0;
        for (int k = 0; k < per; k++) {
            int i = k + half * per;
            boolean m;
            int from;
            switch (op & 3) {
                case 1 -> { m = i >= lanes / 2; from = 2 * (m ? i - lanes / 2 : i) + second; }
                case 2 -> { m = (i & 1) != 0; from = (i & ~1) + second; }
                default -> { m = (i & 1) != 0; from = (i >> 1) + second * lanes / 2; }
            }
            out |= pick(m ? mlo : nlo, m ? mhi : nhi, from, size) << k * (8 << size);
        }
        return out;
    }

    public static long table(long a, long b, long c, long d, int bytes, long index) {
        long out = 0;
        for (int at = 0; at < 64; at += 8) {
            int i = (int) (index >>> at) & 255;
            if (i >= bytes) continue;
            long v = switch (i >> 3) { case 0 -> a; case 1 -> b; case 2 -> c; default -> d; };
            out |= (v >>> (i & 7) * 8 & 255) << at;
        }
        return out;
    }

    // ---- SHA-256. The state's words as the guest has them: a = lane 0 of abcd

    public static void sha256(Cpu c, int d, int n, int m, boolean second) {
        long[] v = c.v;
        long xl = v[2 * d], xh = v[2 * d + 1], yl = v[2 * n], yh = v[2 * n + 1];
        if (second) { long t = xl; xl = yl; yl = t; t = xh; xh = yh; yh = t; }
        int a = (int) xl, b = (int) (xl >>> 32), cc = (int) xh, dd = (int) (xh >>> 32);
        int e = (int) yl, f = (int) (yl >>> 32), g = (int) yh, h = (int) (yh >>> 32);
        for (int i = 0; i < 4; i++) {
            int w = (int) (v[2 * m + (i >> 1)] >>> 32 * (i & 1));
            int t = h + (Integer.rotateRight(e, 6) ^ Integer.rotateRight(e, 11) ^ Integer.rotateRight(e, 25)) + (e & f ^ ~e & g) + w;
            int s = (Integer.rotateRight(a, 2) ^ Integer.rotateRight(a, 13) ^ Integer.rotateRight(a, 22)) + (a & b ^ a & cc ^ b & cc);
            h = g; g = f; f = e; e = dd + t; dd = cc; cc = b; b = a; a = t + s;
        }
        v[2 * d] = second ? e & 0xffffffffL | (long) f << 32 : a & 0xffffffffL | (long) b << 32;
        v[2 * d + 1] = second ? g & 0xffffffffL | (long) h << 32 : cc & 0xffffffffL | (long) dd << 32;
    }
    public static void sha256su0(Cpu c, int d, int n) {
        long[] v = c.v;
        int a = (int) v[2 * d], b = (int) (v[2 * d] >>> 32), e = (int) v[2 * d + 1], f = (int) (v[2 * d + 1] >>> 32), g = (int) v[2 * n];
        v[2 * d] = a + s0(b) & 0xffffffffL | (long) (b + s0(e)) << 32;
        v[2 * d + 1] = e + s0(f) & 0xffffffffL | (long) (f + s0(g)) << 32;
    }
    private static int s0(int x) { return Integer.rotateRight(x, 7) ^ Integer.rotateRight(x, 18) ^ x >>> 3; }
    private static int s1(int x) { return Integer.rotateRight(x, 17) ^ Integer.rotateRight(x, 19) ^ x >>> 10; }
    public static void sha256su1(Cpu c, int d, int n, int m) {
        long[] v = c.v;
        int r0 = (int) v[2 * d] + (int) (v[2 * n] >>> 32) + s1((int) v[2 * m + 1]);
        int r1 = (int) (v[2 * d] >>> 32) + (int) v[2 * n + 1] + s1((int) (v[2 * m + 1] >>> 32));
        int r2 = (int) v[2 * d + 1] + (int) (v[2 * n + 1] >>> 32) + s1(r0);
        int r3 = (int) (v[2 * d + 1] >>> 32) + (int) v[2 * m] + s1(r1);
        v[2 * d] = r0 & 0xffffffffL | (long) r1 << 32;
        v[2 * d + 1] = r2 & 0xffffffffL | (long) r3 << 32;
    }
}
