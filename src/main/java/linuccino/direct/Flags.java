package linuccino.direct;

/** The guest's condition flags, kept as the operation that set them. 32-bit operands are sign extended. */
public final class Flags {
    static final int RAW = 0, SUB64 = 1, SUB32 = 2, LOGIC = 3, ADD64 = 4, ADD32 = 5;

    /** N, Z, C, V in bits 3 to 0. */
    public static int nzcv(int kind, long a, long b) {
        switch (kind) {
            case RAW: return (int) a;
            case LOGIC: return (a < 0 ? 8 : 0) | (a == 0 ? 4 : 0);
            case SUB64, SUB32: {
                boolean n = kind == SUB64 ? a - b < 0 : (int) (a - b) < 0;
                return (n ? 8 : 0) | (a == b ? 4 : 0) | (Long.compareUnsigned(a, b) >= 0 ? 2 : 0) | (a < b != n ? 1 : 0);
            }
            case ADD64: {
                long r = a + b;
                return (r < 0 ? 8 : 0) | (r == 0 ? 4 : 0) | (Long.compareUnsigned(r, a) < 0 ? 2 : 0) | (((a ^ r) & (b ^ r)) < 0 ? 1 : 0);
            }
            default: {
                int x = (int) a, y = (int) b, r = x + y;
                return (r < 0 ? 8 : 0) | (r == 0 ? 4 : 0) | (Integer.compareUnsigned(r, x) < 0 ? 2 : 0) | (((x ^ r) & (y ^ r)) < 0 ? 1 : 0);
            }
        }
    }

    public static boolean test(int kind, long a, long b, int cond) {
        int f = nzcv(kind, a, b);
        boolean n = (f & 8) != 0, z = (f & 4) != 0, c = (f & 2) != 0, v = (f & 1) != 0;
        boolean r = switch (cond >> 1) {
            case 0 -> z;
            case 1 -> c;
            case 2 -> n;
            case 3 -> v;
            case 4 -> c && !z;
            case 5 -> n == v;
            case 6 -> n == v && !z;
            default -> true;
        };
        return cond < 14 && (cond & 1) != 0 ? !r : r;
    }

    public static int carry(int kind, long a, long b) { return nzcv(kind, a, b) >> 1 & 1; }
}
