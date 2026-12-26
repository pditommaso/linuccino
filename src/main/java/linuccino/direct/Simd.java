package linuccino.direct;

import static java.lang.constant.ConstantDescs.*;

import java.lang.classfile.CodeBuilder;
import java.lang.classfile.Label;
import java.lang.constant.*;

/** Floating point and vector data processing. As in {@link Translator}: false, and nothing emitted, if not translated. */
final class Simd {
    private static final ClassDesc CPU = ClassDesc.of("linuccino.direct.Cpu"), FP = ClassDesc.of("linuccino.direct.Fp"), VEC = ClassDesc.of("linuccino.direct.Vec");
    private static final MethodTypeDesc ONE = MethodTypeDesc.of(CD_long, CPU, CD_long), TWO = MethodTypeDesc.of(CD_long, CPU, CD_long, CD_long),
            THREE = MethodTypeDesc.of(CD_long, CPU, CD_long, CD_long, CD_long), ONE_I = MethodTypeDesc.of(CD_long, CPU, CD_long, CD_int),
            ONE_Z = MethodTypeDesc.of(CD_long, CPU, CD_long, CD_boolean), TWO_I = MethodTypeDesc.of(CD_long, CPU, CD_long, CD_long, CD_int),
            V2I = MethodTypeDesc.of(CD_long, CD_long, CD_long, CD_int), V2II = MethodTypeDesc.of(CD_long, CD_long, CD_long, CD_int, CD_int),
            V1II = MethodTypeDesc.of(CD_long, CD_long, CD_int, CD_int);

    private final Translator t;
    private CodeBuilder b;
    private int d, n, m;
    private boolean q, u;

    Simd(Translator t) { this.t = t; }

    /** Whether FPCR matters to it. */
    static boolean floating(int w) {
        if ((w & 0x5f000000) == 0x1e000000 || (w & 0x5f000000) == 0x1f000000) return true;
        return (w & 0x0e000000) == 0x0e000000;
    }

    private void lo(int r) { b.lload(t.vector(r)); }
    private void hi(int r) { b.lload(t.vector(r) + 2); }
    private void half(int r, int h) { b.lload(t.vector(r) + 2 * h); }
    /** Pops the high half, then the low one. */
    private void set(int r) { b.lstore(t.vector(r) + 2).lstore(t.vector(r)); t.wrote(r); }
    private void scalar(int r) { b.lconst_0(); set(r); }

    private interface Half { void push(int h); }
    /** Both halves of the result, the high one zero for 64-bit vectors. */
    private boolean halves(Half f) {
        f.push(0);
        if (q) f.push(1);
        else b.lconst_0();
        set(d);
        return true;
    }

    boolean emit(int w) {
        b = t.b;
        d = w & 31;
        n = w >> 5 & 31;
        m = w >> 16 & 31;
        q = (w >> 30 & 1) != 0;
        u = (w >> 29 & 1) != 0;
        if ((w & 0xff000000) == 0x1f000000) return multiplyAdd(w);
        if ((w & 0x7f000000) == 0x1e000000) return scalarFp(w);
        if ((w & 0x9f000000) == 0x0e000000) return vector(w);
        if ((w & 0x9f000000) == 0x0f000000) return (w & 0x400) == 0 ? byElement(w) : (w >> 19 & 15) == 0 ? constant(w) : shift(w);
        if ((w & 0xdf000000) == 0x5e000000 || (w & 0xdf000000) == 0x5f000000) return scalarVector(w);
        return false;
    }

    // ---- scalar floating point

    private String s(String name, boolean dbl) { return name + (dbl ? "D" : "S"); }

    private boolean multiplyAdd(int w) {
        int type = w >> 22 & 3, a = w >> 10 & 31;
        if (type > 1) return false;
        boolean dbl = type == 1, o1 = (w >> 21 & 1) != 0, o0 = (w >> 15 & 1) != 0;
        long sign = dbl ? Long.MIN_VALUE : 0x80000000L;
        b.aload(Translator.C);
        lo(n);
        if (o1 != o0) b.loadConstant(sign).lxor(); // FMSUB, FNMADD: -n
        lo(m);
        lo(a);
        if (o1) b.loadConstant(sign).lxor();
        b.invokestatic(FP, s("madd", dbl), THREE);
        scalar(d);
        return true;
    }

    private boolean scalarFp(int w) {
        int type = w >> 22 & 3;
        boolean dbl = type == 1;
        if ((w & 0x7f20fc00) == 0x1e200000) return integer(w, type);
        if (type > 1 || w < 0) return false;
        if ((w & 0xff20fc07) == 0x1e202000) { // FCMP, FCMPE
            if ((w >> 3 & 1) != 0 && m != 0) return false;
            compare(dbl, (w >> 3 & 1) != 0);
            b.lstore(Translator.FA);
            t.flags(Flags.RAW);
            t.known = Translator.UNKNOWN;
            return true;
        }
        if ((w & 0xff207c00) == 0x1e204000) {
            int op = w >> 15 & 63;
            switch (op) {
                case 0, 1, 2 -> {
                    lo(n);
                    long sign = dbl ? Long.MIN_VALUE : 0x80000000L;
                    if (op == 1) b.loadConstant(dbl ? Long.MAX_VALUE : 0x7fffffffL).land();
                    else if (dbl) { if (op == 2) b.loadConstant(sign).lxor(); }
                    else b.loadConstant(0xffffffffL).land().loadConstant(op == 2 ? sign : 0L).lxor();
                }
                case 3 -> { b.aload(Translator.C); lo(n); b.invokestatic(FP, s("sqrt", dbl), ONE); }
                case 4, 5 -> {
                    if (dbl == (op == 5)) return false;
                    b.aload(Translator.C);
                    lo(n);
                    b.invokestatic(FP, op == 5 ? "toD" : "toS", ONE);
                }
                case 8, 9, 10, 11, 12, 14, 15 -> {
                    b.aload(Translator.C);
                    lo(n);
                    b.loadConstant(op == 14 ? 5 : op == 15 ? 0 : op - 8).invokestatic(FP, s("round", dbl), ONE_I);
                }
                default -> { return false; }
            }
            scalar(d);
            return true;
        }
        if ((w & 0xff200c00) == 0x1e200800) {
            int op = w >> 12 & 15;
            if (op > 8) return false;
            b.aload(Translator.C);
            lo(n);
            lo(m);
            b.invokestatic(FP, s(new String[] {"mul", "div", "add", "sub", "max", "min", "max", "min", "nmul"}[op], dbl), TWO);
            scalar(d);
            return true;
        }
        if ((w & 0xff200c00) == 0x1e200400) { // FCCMP, FCCMPE
            Label yes = b.newLabel(), done = b.newLabel();
            t.condition(w >> 12 & 15, yes);
            b.loadConstant((long) (w & 15)).goto_(done).labelBinding(yes);
            compare(dbl, false);
            b.labelBinding(done).lstore(Translator.FA);
            t.flags(Flags.RAW);
            t.known = Translator.UNKNOWN;
            return true;
        }
        if ((w & 0xff200c00) == 0x1e200c00) { // FCSEL
            Label yes = b.newLabel(), done = b.newLabel();
            t.condition(w >> 12 & 15, yes);
            lo(m);
            b.goto_(done).labelBinding(yes);
            lo(n);
            b.labelBinding(done);
            if (!dbl) b.loadConstant(0xffffffffL).land();
            scalar(d);
            return true;
        }
        if ((w & 0xff201fe0) == 0x1e201000) { // FMOV #imm
            b.loadConstant(expand(w >> 13 & 255, dbl));
            scalar(d);
            return true;
        }
        return false;
    }

    private void compare(boolean dbl, boolean zero) {
        b.aload(Translator.C);
        lo(n);
        if (zero) b.lconst_0();
        else lo(m);
        b.invokestatic(FP, s("cmp", dbl), TWO);
    }

    private static long expand(int i, boolean dbl) {
        long sign = i >> 7, x = i >> 6 & 1, rest = i & 63;
        return dbl ? sign << 63 | (x != 0 ? 0xffL : 0x100L) << 54 | rest << 48 : sign << 31 | (x != 0 ? 0x1fL : 0x20L) << 25 | rest << 19;
    }

    private boolean integer(int w, int type) {
        boolean wide = w < 0, dbl = type == 1;
        int mode = w >> 19 & 3, op = w >> 16 & 7;
        if (op >= 6) {
            if (type == 2 && wide && mode == 1) { // the upper half
                if (op == 6) {
                    hi(n);
                    t.result(d, true);
                } else {
                    lo(d);
                    t.push(n, true);
                    set(d);
                }
                return true;
            }
            if (mode != 0 || type > 1 || wide != dbl) return false;
            if (op == 6) {
                lo(n);
                if (!wide) b.loadConstant(0xffffffffL).land();
                t.result(d, true);
            } else {
                t.push(n, true);
                if (!wide) b.loadConstant(0xffffffffL).land();
                scalar(d);
            }
            return true;
        }
        if (type > 1 || op >= 2 && mode != 0) return false;
        if (op == 2 || op == 3) {
            b.aload(Translator.C);
            t.push(n, true);
            if (!wide) { if (op == 2) b.l2i().i2l(); else b.loadConstant(0xffffffffL).land(); }
            b.loadConstant(op & 1).invokestatic(FP, s("fromInt", dbl), ONE_Z);
            scalar(d);
            return true;
        }
        b.aload(Translator.C);
        lo(n);
        b.loadConstant((op >= 4 ? 4 : mode) | (op & 1) << 3 | (wide ? 16 : 0)).invokestatic(FP, s("toInt", dbl), ONE_I);
        t.result(d, true);
        return true;
    }

    // ---- vectors

    private void vec(String name, MethodTypeDesc type) { b.invokestatic(VEC, name, type); }

    private boolean vector(int w) {
        int size = w >> 22 & 3;
        if ((w & 0x9f200400) == 0x0e200400) return same(w, size);
        if ((w & 0x9f200c00) == 0x0e200000) { // three different
            int op = w >> 12 & 15, from = q ? 1 : 0;
            if (size == 3 || op != 0 && op != 1 && op != 2 && op != 3 && op != 8 && op != 10 && op != 12) return false;
            for (int h = 0; h < 2; h++) {
                if (op == 1 || op == 3) half(n, h);
                else { half(n, from); if (h == 1) b.loadConstant(32).lushr(); }
                half(m, from);
                if (h == 1) b.loadConstant(32).lushr();
                half(d, h);
                b.loadConstant(op | (u ? 32 : 0)).loadConstant(size);
                vec("wide", MethodTypeDesc.of(CD_long, CD_long, CD_long, CD_long, CD_int, CD_int));
            }
            set(d);
            return true;
        }
        if ((w & 0x9f3e0c00) == 0x0e200800) return misc(w, size);
        if ((w & 0x9f3e0c00) == 0x0e300800) { // across lanes
            int op = w >> 12 & 31;
            if (size == 3 || size == 2 && !q || op != 3 && op != 10 && op != 26 && (op != 27 || u)) return false;
            lo(n);
            hi(n);
            b.loadConstant(q ? 1 : 0).loadConstant(op | (u ? 32 : 0)).loadConstant(size);
            vec("across", MethodTypeDesc.of(CD_long, CD_long, CD_long, CD_boolean, CD_int, CD_int));
            scalar(d);
            return true;
        }
        if ((w & 0x9fe08400) == 0x0e000400) return copy(w);
        if ((w & 0xbf208c00) == 0x0e000800) {
            int op = w >> 12 & 7;
            if ((op & 3) == 0 || size == 3 && !q) return false;
            return halves(h -> {
                lo(n); hi(n); lo(m); hi(m);
                b.loadConstant(op).loadConstant(size).loadConstant(q ? 1 : 0).loadConstant(h);
                vec("permute", MethodTypeDesc.of(CD_long, CD_long, CD_long, CD_long, CD_long, CD_int, CD_int, CD_boolean, CD_int));
            });
        }
        if ((w & 0xbfe08400) == 0x2e000000) { // EXT
            int at = w >> 11 & 15;
            if (!q && at > 7) return false;
            return halves(h -> {
                int i = at / 8 + h, by = at % 8 * 8;
                part(i);
                if (by == 0) return;
                b.loadConstant(by).lushr();
                part(i + 1);
                b.loadConstant(64 - by).lshl().lor();
            });
        }
        if ((w & 0xbfe0dc00) == 0x0e000000) { // TBL, one or two registers
            int regs = (w >> 13 & 1) + 1, n2 = n + 1 & 31;
            return halves(h -> {
                lo(n); hi(n);
                if (regs == 2) { lo(n2); hi(n2); } else b.lconst_0().lconst_0();
                b.loadConstant(16 * regs);
                half(m, h);
                vec("table", MethodTypeDesc.of(CD_long, CD_long, CD_long, CD_long, CD_long, CD_int, CD_long));
            });
        }
        return false;
    }
    /** The i-th 64 bits of m:n. */
    private void part(int i) {
        if (q) half(i < 2 ? n : m, i & 1);
        else lo(i == 0 ? n : m);
    }

    private boolean same(int w, int size) {
        int op = w >> 11 & 31;
        if (op == 3) {
            int k = size | (u ? 4 : 0);
            return halves(h -> {
                switch (k) {
                    case 0 -> { half(n, h); half(m, h); b.land(); }
                    case 1 -> { half(n, h); half(m, h); b.loadConstant(-1L).lxor().land(); }
                    case 2 -> { half(n, h); half(m, h); b.lor(); }
                    case 3 -> { half(n, h); half(m, h); b.loadConstant(-1L).lxor().lor(); }
                    case 4 -> { half(n, h); half(m, h); b.lxor(); }
                    case 5 -> { half(m, h); half(n, h); half(m, h); b.lxor(); half(d, h); b.land().lxor(); }
                    case 6 -> { half(d, h); half(d, h); half(n, h); b.lxor(); half(m, h); b.land().lxor(); }
                    default -> { half(d, h); half(d, h); half(n, h); b.lxor(); half(m, h); b.loadConstant(-1L).lxor().land().lxor(); }
                }
            });
        }
        if (op >= 24) return sameFp(w, op);
        if (size == 3 && !q) return false;
        if (op == 20 || op == 21 || op == 23) {
            if (op == 23 ? u : size == 3) return false;
            if (q) {
                for (int r : new int[] {n, m}) {
                    lo(r); hi(r);
                    b.loadConstant(op | (u ? 32 : 0)).loadConstant(size);
                    if (size == 3) { b.pop2(); b.ladd(); }
                    else vec("pairs", V2II);
                }
            } else {
                lo(n); lo(m);
                b.loadConstant(op | (u ? 32 : 0)).loadConstant(size);
                vec("pairs", V2II);
                b.lconst_0();
            }
            set(d);
            return true;
        }
        if (op == 18) { // MLA, MLS
            if (size == 3) return false;
            return halves(h -> { half(d, h); half(n, h); half(m, h); accumulate(size, u); });
        }
        if (op == 16 || op == 17 && u) {
            return halves(h -> {
                half(n, h); half(m, h);
                b.loadConstant(size);
                vec(op == 17 ? "equal" : u ? "sub" : "add", V2I);
            });
        }
        switch (op) {
            case 0, 2, 4, 12, 13, 14 -> { if (size == 3) return false; }
            case 19 -> { if (size == 3 || u) return false; }
            case 6, 7, 8, 17 -> { }
            default -> { return false; }
        }
        return halves(h -> {
            half(n, h); half(m, h);
            b.loadConstant(op | (u ? 32 : 0)).loadConstant(size);
            vec("three", V2II);
        });
    }
    /** d, n, m on the stack: d + n * m, or minus. */
    private void accumulate(int size, boolean minus) {
        b.loadConstant(19).loadConstant(size);
        vec("three", V2II);
        b.loadConstant(size);
        vec(minus ? "sub" : "add", V2I);
    }

    private boolean sameFp(int w, int op) {
        boolean dbl = (w >> 22 & 1) != 0, a = (w >> 23 & 1) != 0;
        if (dbl && !q) return false;
        int k = switch (op | (u ? 32 : 0) | (a ? 64 : 0)) {
            case 26 -> 0;
            case 26 + 64 -> 1;
            case 27 + 32 -> 2;
            case 31 + 32 -> 3;
            case 30, 24 -> 4;
            case 30 + 64, 24 + 64 -> 5;
            case 28 -> 6;
            case 28 + 32 -> 7;
            case 28 + 96 -> 8;
            case 25, 25 + 64 -> 9;
            default -> -1;
        };
        if (k < 0) return false;
        if (k == 9) return halves(h -> fused(dbl, a, h, () -> half(m, h)));
        return halves(h -> {
            b.aload(Translator.C);
            half(n, h); half(m, h);
            b.loadConstant(k).invokestatic(FP, dbl ? "one" : "two", TWO_I);
        });
    }
    private void fused(boolean dbl, boolean minus, int h, Runnable by) {
        b.aload(Translator.C);
        half(n, h);
        if (minus) b.loadConstant(dbl ? Long.MIN_VALUE : 0x8000000080000000L).lxor();
        by.run();
        half(d, h);
        b.invokestatic(FP, dbl ? "maddD" : "madd2", THREE);
    }

    private boolean misc(int w, int size) {
        int op = w >> 12 & 31, k = op | (u ? 32 : 0);
        switch (k) {
            case 0 -> { if (size == 3) return false; }
            case 32 -> { if (size > 1) return false; }
            case 1, 5 -> { if (size != 0) return false; }
            case 37 -> {
                if (size > 1) return false;
                if (size == 0) return halves(h -> { half(n, h); b.loadConstant(-1L).lxor(); }); // NOT
            }
            case 8, 40, 9, 41, 10, 11 -> { if (size == 3 && !q) return false; }
            case 43 -> {
                if (size == 3 && !q) return false;
                return halves(h -> { b.lconst_0(); half(n, h); b.loadConstant(size); vec("sub", V2I); });
            }
            case 2, 34, 6, 38 -> {
                if (size == 3) return false;
                return halves(h -> {
                    half(n, h);
                    if (op == 6) half(d, h); else b.lconst_0();
                    b.loadConstant(u ? 1 : 0).loadConstant(size);
                    vec("addLongPairs", MethodTypeDesc.of(CD_long, CD_long, CD_long, CD_boolean, CD_int));
                });
            }
            case 18 -> { return size != 3 && narrow(0, false, size); }
            case 51 -> { return size != 3 && widen(8 << size, true, size); }
            case 15, 47 -> { // FABS, FNEG
                if (size < 2 || size == 3 && !q) return false;
                return halves(h -> {
                    half(n, h);
                    long sign = size == 3 ? Long.MIN_VALUE : 0x8000000080000000L;
                    if (u) b.loadConstant(sign).lxor(); else b.loadConstant(~sign).land();
                });
            }
            case 29, 61, 27, 59 -> { // SCVTF, UCVTF, FCVTZS, FCVTZU
                if (op == 29 ? size > 1 : size < 2) return false;
                boolean dbl = (size & 1) != 0;
                if (dbl && !q) return false;
                return halves(h -> {
                    for (int i = 0; i < (dbl ? 1 : 2); i++) {
                        b.aload(Translator.C);
                        half(n, h);
                        if (!dbl) {
                            if (i == 1) b.loadConstant(32).lushr();
                            if (op == 29 && !u) b.l2i().i2l(); else b.loadConstant(0xffffffffL).land();
                        }
                        convert(op == 29, dbl);
                        if (i == 1) b.loadConstant(32).lshl().lor();
                    }
                });
            }
            case 23 -> { // FCVTL
                if (size != 1) return false;
                for (int h = 0; h < 2; h++) {
                    b.aload(Translator.C);
                    half(n, q ? 1 : 0);
                    if (h == 1) b.loadConstant(32).lushr();
                    b.invokestatic(FP, "toD", ONE);
                }
                set(d);
                return true;
            }
            default -> { return false; }
        }
        return halves(h -> { half(n, h); b.loadConstant(k).loadConstant(size); vec("misc", V1II); });
    }
    private void convert(boolean fromInt, boolean dbl) {
        if (fromInt) b.loadConstant(u ? 1 : 0).invokestatic(FP, s("fromInt", dbl), ONE_Z);
        else b.loadConstant(3 | (u ? 8 : 0) | (dbl ? 16 : 0)).invokestatic(FP, s("toInt", dbl), ONE_I);
    }

    private boolean narrow(int by, boolean round, int size) {
        if (q) lo(d);
        for (int h = 0; h < 2; h++) {
            half(n, h);
            b.loadConstant(by).loadConstant(round ? 1 : 0).loadConstant(size);
            vec("narrow", MethodTypeDesc.of(CD_long, CD_long, CD_int, CD_boolean, CD_int));
        }
        b.loadConstant(32).lshl().lor();
        if (q) set(d);
        else scalar(d);
        return true;
    }
    private boolean widen(int by, boolean unsigned, int size) {
        for (int h = 0; h < 2; h++) {
            half(n, q ? 1 : 0);
            if (h == 1) b.loadConstant(32).lushr();
            b.loadConstant(by).loadConstant(unsigned ? 1 : 0).loadConstant(size);
            vec("widen", MethodTypeDesc.of(CD_long, CD_long, CD_int, CD_boolean, CD_int));
        }
        set(d);
        return true;
    }

    /** Pushes lane i of r, zero extended. */
    private void element(int r, int i, int size) {
        int at = i << size;
        half(r, at >> 3);
        if ((at & 7) != 0) b.loadConstant((at & 7) * 8).lushr();
        if (size < 3) b.loadConstant((1L << (8 << size)) - 1).land();
    }
    private void repeat(int size) { if (size < 3) { b.loadConstant(size); vec("dup", MethodTypeDesc.of(CD_long, CD_long, CD_int)); } }
    /** Puts the value on the stack (zero extended) into lane i of d. */
    private void insert(int i, int size) {
        int at = i << size, h = at >> 3;
        b.lstore(Translator.T0);
        for (int k = 0; k < 2; k++) {
            if (k != h) { half(d, k); continue; }
            if (size == 3) { b.lload(Translator.T0); continue; }
            int by = (at & 7) * 8;
            half(d, k);
            b.loadConstant(~((1L << (8 << size)) - 1 << by)).land().lload(Translator.T0);
            if (by != 0) b.loadConstant(by).lshl();
            b.lor();
        }
        set(d);
    }

    private boolean copy(int w) {
        int imm = w >> 16 & 31, op = w >> 11 & 15, size = Integer.numberOfTrailingZeros(imm | 16), i = imm >> size + 1;
        if (size > 3) return false;
        if (u) { // INS, from an element
            if (!q) return false;
            element(n, op >> size, size);
            insert(i, size);
            return true;
        }
        switch (op) {
            case 0, 1 -> {
                if (size == 3 && !q) return false;
                if (op == 0) element(n, i, size); else t.push(n, true);
                repeat(size);
                b.lstore(Translator.T0);
                return halves(h -> b.lload(Translator.T0));
            }
            case 3 -> {
                if (!q) return false;
                t.push(n, true);
                if (size < 3) b.loadConstant((1L << (8 << size)) - 1).land();
                insert(i, size);
            }
            case 5 -> { // SMOV
                if (size == 3 || size == 2 && !q) return false;
                element(n, i, size);
                b.loadConstant(64 - (8 << size)).lshl().loadConstant(64 - (8 << size)).lshr();
                if (!q) b.loadConstant(0xffffffffL).land();
                t.result(d, true);
            }
            case 7 -> {
                if (q != (size == 3)) return false;
                element(n, i, size);
                t.result(d, true);
            }
            default -> { return false; }
        }
        return true;
    }

    private boolean constant(int w) {
        if ((w >> 11 & 1) != 0) return false;
        int mode = w >> 12 & 15;
        long i = (w >> 16 & 7) << 5 | w >> 5 & 31;
        long v = switch (mode >> 1) {
            case 0, 1, 2, 3 -> (i << (mode >> 1) * 8) * 0x100000001L;
            case 4, 5 -> (i << (mode >> 1 & 1) * 8) * 0x0001000100010001L;
            case 6 -> ((mode & 1) == 0 ? i << 8 | 0xff : i << 16 | 0xffff) * 0x100000001L;
            default -> {
                if ((mode & 1) != 0) yield u ? expand((int) i, true) : expand((int) i, false) * 0x100000001L;
                if (!u) yield i * 0x0101010101010101L;
                long all = 0;
                for (int k = 0; k < 8; k++) if ((i >> k & 1) != 0) all |= 255L << 8 * k;
                yield all;
            }
        };
        if (mode == 15 && u && !q) return false;
        boolean into = mode < 12 && (mode & 1) != 0; // ORR, BIC
        long value = into || mode < 14 ? u ? ~v : v : v;
        return halves(h -> {
            if (into) half(d, h);
            b.loadConstant(value);
            if (into) { if (u) b.land(); else b.lor(); }
        });
    }

    private boolean shift(int w) {
        int imm = w >> 16 & 127, op = w >> 11 & 31, size = 28 - Integer.numberOfLeadingZeros(imm);
        size = 31 - Integer.numberOfLeadingZeros(imm >> 3);
        if (size == 3 && !q && op < 16) return false;
        return shift(op, size, (16 << size) - imm, imm - (8 << size));
    }
    private boolean shift(int op, int size, int right, int left) {
        switch (op) {
            case 0, 2, 4, 6 -> {
                return halves(h -> {
                    half(n, h);
                    if ((op & 2) != 0) half(d, h); else b.lconst_0();
                    b.loadConstant(right).loadConstant(u ? 1 : 0).loadConstant(op >> 2).loadConstant(size);
                    vec("shiftRight", MethodTypeDesc.of(CD_long, CD_long, CD_long, CD_int, CD_boolean, CD_boolean, CD_int));
                });
            }
            case 8, 10 -> {
                if (op == 8 && !u) return false;
                boolean r = op == 8;
                long keep = Vec.inserted(r ? right : left, r, size);
                return halves(h -> {
                    half(n, h);
                    if (r) b.loadConstant(Math.min(right, 63)).lushr(); else b.loadConstant(left).lshl();
                    b.loadConstant(keep).land();
                    if (u) { half(d, h); b.loadConstant(~keep).land().lor(); }
                });
            }
            case 16, 17 -> { return !u && size != 3 && narrow(right, op == 17, size); }
            case 20 -> { return size != 3 && widen(left, u, size); }
            default -> { return false; }
        }
    }

    private boolean byElement(int w) {
        int size = w >> 22 & 3, op = w >> 12 & 15, high = w >> 11 & 1, l = w >> 21 & 1;
        boolean fp = !u && (op == 9 || op == 1 || op == 5), integer = op == 8 && !u || u && (op == 0 || op == 4);
        if (!fp && !integer || (fp ? size < 2 : size != 1 && size != 2) || fp && size == 3 && (l != 0 || !q)) return false;
        int r = size == 1 ? w >> 16 & 15 : m, i = size == 1 ? high << 2 | l << 1 | w >> 20 & 1 : size == 2 ? high << 1 | l : high;
        element(r, i, size);
        repeat(size);
        b.lstore(Translator.T0);
        if (fp && op != 9) return halves(h -> fused(size == 3, op == 5, h, () -> b.lload(Translator.T0)));
        return halves(h -> {
            if (fp) {
                b.aload(Translator.C);
                half(n, h);
                b.lload(Translator.T0).loadConstant(2).invokestatic(FP, size == 3 ? "one" : "two", TWO_I);
            } else if (op == 8) {
                half(n, h);
                b.lload(Translator.T0).loadConstant(19).loadConstant(size);
                vec("three", V2II);
            } else {
                half(d, h);
                half(n, h);
                b.lload(Translator.T0);
                accumulate(size, op == 4);
            }
        });
    }

    /** The vector instructions on a single lane: the common ones. */
    private boolean scalarVector(int w) {
        q = false;
        if ((w & 0xffe0fc00) == 0x5e000400) { // DUP, an element
            int imm = w >> 16 & 31, size = Integer.numberOfTrailingZeros(imm | 16);
            if (size > 3) return false;
            element(n, imm >> size + 1, size);
            scalar(d);
            return true;
        }
        if ((w & 0xfffffc00) == 0x5ef1b800) { // ADDP
            lo(n); hi(n);
            b.ladd();
            scalar(d);
            return true;
        }
        if ((w & 0xdfe0fc00) == 0x5ee08400) { // ADD, SUB
            lo(n); lo(m);
            if (u) b.lsub(); else b.ladd();
            scalar(d);
            return true;
        }
        if ((w & 0xffbffc00) == 0x7e30d800) { // FADDP
            boolean dbl = (w >> 22 & 1) != 0;
            b.aload(Translator.C);
            lo(n);
            if (dbl) hi(n);
            else { lo(n); b.loadConstant(32).lushr(); }
            b.invokestatic(FP, s("add", dbl), TWO);
            scalar(d);
            return true;
        }
        if ((w & 0xdfbffc00) == 0x5e21d800 || (w & 0xdfbffc00) == 0x5ea1b800) { // SCVTF, UCVTF, FCVTZS, FCVTZU
            boolean dbl = (w >> 22 & 1) != 0, from = (w >> 23 & 1) == 0;
            b.aload(Translator.C);
            lo(n);
            if (!dbl) { if (from && !u) b.l2i().i2l(); else b.loadConstant(0xffffffffL).land(); }
            convert(from, dbl);
            scalar(d);
            return true;
        }
        if ((w & 0xdf800400) == 0x5f000400 && (w >> 22 & 1) != 0) { // shifts of 64 bits
            int imm = w >> 16 & 127, op = w >> 11 & 31;
            return op <= 10 && shift(op, 3, 128 - imm, imm - 64);
        }
        if ((w & 0xffe08c00) == 0x5e000000 || (w & 0xfffffc00) == 0x5e282800) { // SHA-256: on the array, not the locals
            int op = (w & 0xfffffc00) == 0x5e282800 ? 3 : w >> 12 & 7;
            if (op != 3 && (op < 4 || op > 6)) return false;
            if (op == 3 && (w & 0xfffffc00) != 0x5e282800) return false;
            for (int r : op == 3 ? new int[] {d, n} : new int[] {d, n, m}) t.spill(r);
            b.aload(Translator.C).loadConstant(d).loadConstant(n);
            if (op == 3) vec("sha256su0", MethodTypeDesc.of(CD_void, CPU, CD_int, CD_int));
            else if (op == 6) { b.loadConstant(m); vec("sha256su1", MethodTypeDesc.of(CD_void, CPU, CD_int, CD_int, CD_int)); }
            else {
                b.loadConstant(m).loadConstant(op - 4);
                vec("sha256", MethodTypeDesc.of(CD_void, CPU, CD_int, CD_int, CD_int, CD_boolean));
            }
            t.unspill(d);
            return true;
        }
        return false;
    }
}
