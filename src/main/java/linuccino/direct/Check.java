package linuccino.direct;

import java.util.*;

/** Compares single instructions, translated and interpreted, with the emulator: on random registers and flags, and as the guest runs them. */
final class Check {
    private static final int FUZZ = Integer.getInteger("linuccino.direct.fuzz", 0);
    private static final Set<Integer> SEEN = new HashSet<>();
    private static final Random RANDOM = new Random(Long.getLong("linuccino.direct.seed", 1));
    private static final long[] CORNER = {0, 1, -1, Long.MIN_VALUE, Long.MAX_VALUE, 0x80000000L, 0x7fffffffL, 0xffffffffL, 63, 32};
    /** Encodings to fuzz: fixed bits, their mask. */
    private static final int[][] FORMS = {
        {0x10000000, 0x1c000000}, {0x0a000000, 0x0e000000}, {0x0e000000, 0x0e000000}, {0x1e200000, 0x7f200000}, {0x1e600000, 0x7fe00000},
        {0x1f000000, 0xff000000}, {0x0e200400, 0x9f200400}, {0x0e200800, 0x9f3e0c00}, {0x0f000400, 0x9f000400}, {0x0e000400, 0x9fe08400},
        {0x0f000000, 0x9f000400}, {0x0e200000, 0x9f200c00}, {0x0e000000, 0x9f208000}, {0x0e300800, 0x9f3e0c00}, {0x5e000000, 0xde000000},
        {0x1e600800, 0xffe00c00}, {0x1e200800, 0xffe00c00}, {0x5f400400, 0xdf400400}, {0x1a800000, 0x1fe00000}, {0x1ac00000, 0x5fe00000}, {0x5e000000, 0xffe08c00}};
    private static boolean fuzzed;
    static int wrong, refused, delegated;
    static long stepped, steppedWrong;

    /**
     * For the run loop: one instruction on the interpreter, and then again on the emulator from the same registers. The guest goes on
     * from what the emulator made of it. Not twice what changes memory by what it holds, nor system calls.
     */
    static int step(Cpu c) {
        int w = c.fetch(c.pc), left = c.left, flags = Flags.nzcv(c.fk, c.fa, c.fb);
        boolean once = (w & 0x3f000000) == 0x08000000 || (w & 0x3f200c00) == 0x38200000 || (w & 0xff000000) == 0xd4000000;
        boolean vector = (w >> 25 & 5) == 4 && (w >> 26 & 1) != 0;
        long[] x = c.x.clone();
        long pc = c.pc, fallbacks = Interp.fallbacks, emulated = Cpu.emulated;
        c.left = 1;
        int why = Interp.run(c);
        if (why != Interp.LOOK || once || Interp.fallbacks != fallbacks) {
            c.left += left - 1;
            return why;
        }
        long[] got = c.x.clone(), gotV = null;
        long gotPc = c.pc;
        int gotFlags = Flags.nzcv(c.fk, c.fa, c.fb);
        if (vector) { c.needVectors(); gotV = c.v.clone(); }
        System.arraycopy(x, 0, c.x, 0, 32);
        c.pc = pc;
        c.fk = Flags.RAW;
        c.fa = flags;
        c.left = 1;
        boolean ran = c.emulate(1);
        Cpu.emulated = emulated;
        stepped++;
        if (ran && vector) c.needVectors();
        if (!ran || !Arrays.equals(got, c.x) || gotPc != c.pc || gotFlags != Flags.nzcv(c.fk, c.fa, c.fb) || vector && !Arrays.equals(gotV, c.v)) {
            if (steppedWrong++ < 40) {
                System.err.printf("[direct] WRONG interpreted %08x at %x: pc %x, flags %x; the emulator: %s%n", w, pc, gotPc, gotFlags,
                        ran ? "pc %x, flags %x".formatted(c.pc, Flags.nzcv(c.fk, c.fa, c.fb)) : "an event");
                for (int r = 0; r < 32 && ran; r++) if (got[r] != c.x[r]) System.err.printf("   x%d in %x want %x got %x%n", r, x[r], c.x[r], got[r]);
            }
            if (!ran) return Interp.EVENT;
        }
        c.left += left - 1;
        return why;
    }

    static void unit(Cpu c, Cpu.Entry e) {
        long[] x = c.x.clone(), v = c.v.clone();
        c.store();
        byte[] vectors = c.vectors(null);
        long pc = c.pc, fa = c.fa, fb = c.fb, emulated = Cpu.emulated, steps = Cpu.steps;
        int fk = c.fk, left = c.left;
        for (int i = 0; i < e.codePc.length; i++) {
            int w = e.codeWord[i];
            if (Translator.checkable(w) && SEEN.add(w)) compare(c, e.codePc[i], w, 24);
        }
        if (FUZZ > 0 && !fuzzed) {
            fuzzed = true;
            int old = c.fetch(e.pc), tried = 0;
            for (int i = 0; i < FUZZ; i++) {
                int[] f = FORMS[RANDOM.nextInt(FORMS.length)];
                int w = RANDOM.nextInt() & ~f[1] | f[0];
                if (!Translator.checkable(w)) continue;
                c.plant(e.pc, w);
                if (compare(c, e.pc, w, 12)) tried++;
            }
            c.plant(e.pc, old);
            System.err.printf("[direct] fuzz: %d encodings, %d translated and compared, %d wrong, %d undefined; %d results left to the emulator; %d results of the interpreter compared%n", FUZZ, tried, wrong, refused, delegated, interpreted);
        }
        System.arraycopy(x, 0, c.x, 0, 32);
        c.pc = pc; c.fa = fa; c.fb = fb; c.fk = fk; c.left = left;
        c.store();
        c.vectors(vectors);
        c.load();
        Cpu.emulated = emulated;
        Cpu.steps = steps;
    }

    /** False if the instruction is not translated. */
    private static boolean compare(Cpu c, long pc, int w, int rounds) {
        Cpu.Entry one = Translator.single(c, pc);
        if (one == null) return false;
        for (int round = 0; round < rounds; round++) {
            long[] in = new long[32], vin = new long[64];
            for (int r = 0; r < 32; r++) in[r] = RANDOM.nextInt(3) == 0 ? CORNER[RANDOM.nextInt(CORNER.length)] : RANDOM.nextLong();
            int kind = RANDOM.nextInt(4);
            for (int r = 0; r < 64; r++) vin[r] = number(kind);
            int flags = RANDOM.nextInt(16), fpsr = RANDOM.nextInt(3) == 0 ? 0 : 16;
            c.setFpsr(fpsr);
            set(c, in, vin, pc, flags);
            if (!c.emulate(1)) {
                if (refused++ < 20) System.err.printf("[direct] UNDEFINED %08x: translated, but the emulator refuses it%n", w);
                break;
            }
            c.needVectors();
            long[] want = c.x.clone(), vwant = c.v.clone();
            int wantFlags = Flags.nzcv(c.fk, c.fa, c.fb), wantFpsr = c.fpsr();
            c.setFpsr(fpsr);
            c.load();
            set(c, in, vin, pc, flags);
            c.reason = 0;
            long next = one.unit.run(c);
            if (c.reason == Cpu.FAULT) { // left to the emulator: it must have changed nothing
                delegated++;
                want = in;
                vwant = vin;
                wantFlags = flags;
                wantFpsr = fpsr;
                next = pc + 4;
            }
            if (c.reason != Cpu.FAULT) interpreted(c, in, vin, pc, w, flags, fpsr, want, wantFlags);
            if (!Arrays.equals(want, c.x) || !Arrays.equals(vwant, c.v) || wantFlags != Flags.nzcv(c.fk, c.fa, c.fb) || next != pc + 4 || wantFpsr != fpsr) {
                if (wrong++ >= 40) break;
                System.err.printf("[direct] WRONG %08x flags %x want %x got %x fpsr %x want %x reason %d%n", w, flags, wantFlags, Flags.nzcv(c.fk, c.fa, c.fb), fpsr, wantFpsr, c.reason);
                for (int r = 0; r < 32; r++) if (want[r] != c.x[r]) System.err.printf("   x%d in %x want %x got %x%n", r, in[r], want[r], c.x[r]);
                for (int r = 0; r < 64; r++) if (vwant[r] != c.v[r]) System.err.printf("   v%d.%d want %x got %x (n %x %x, m %x %x, d %x)%n", r / 2, r & 1, vwant[r], c.v[r],
                        vin[2 * (w >> 5 & 31)], vin[2 * (w >> 5 & 31) + 1], vin[2 * (w >> 16 & 31)], vin[2 * (w >> 16 & 31) + 1], vin[r]);
                break;
            }
        }
        Cpu.checked++;
        return true;
    }

    /** The same instruction on the interpreter, where it does not leave it to the emulator. Puts back what the unit made of it. */
    private static void interpreted(Cpu c, long[] in, long[] vin, long pc, int w, int flags, int fpsr, long[] want, int wantFlags) {
        long[] x = c.x.clone(), v = c.v.clone();
        long fa = c.fa, fb = c.fb, fallbacks = Interp.fallbacks;
        int fk = c.fk;
        c.setFpsr(fpsr);
        c.load();
        set(c, in, vin, pc, flags);
        int why = Interp.run(c);
        if (Interp.fallbacks == fallbacks) {
            interpreted++;
            if (why != Interp.LOOK || !Arrays.equals(want, c.x) || wantFlags != Flags.nzcv(c.fk, c.fa, c.fb) || c.pc != pc + 4) {
                if (wrong++ < 40) System.err.printf("[direct] WRONG interpreted %08x flags %x want %x got %x%n", w, flags, wantFlags, Flags.nzcv(c.fk, c.fa, c.fb));
                for (int r = 0; r < 32; r++) if (want[r] != c.x[r]) System.err.printf("   x%d in %x want %x got %x%n", r, in[r], want[r], c.x[r]);
            }
        }
        c.setFpsr(fpsr);
        c.load();
        System.arraycopy(x, 0, c.x, 0, 32);
        c.putVectors(v);
        c.fk = fk; c.fa = fa; c.fb = fb;
    }
    static int interpreted;

    private static long number(int kind) {
        if (RANDOM.nextInt(8) == 0) return CORNER[RANDOM.nextInt(CORNER.length)];
        return switch (kind) {
            case 0 -> RANDOM.nextLong();
            case 1 -> Double.doubleToRawLongBits(RANDOM.nextInt(4) == 0 ? RANDOM.nextInt(100) - 50 : (RANDOM.nextDouble() - 0.5) * Math.pow(2, RANDOM.nextInt(80) - 20));
            case 2 -> single() | single() << 32;
            default -> RANDOM.nextLong() & 0x0f0f0f0f0f0f0f0fL;
        };
    }
    private static long single() {
        return Float.floatToRawIntBits(RANDOM.nextInt(4) == 0 ? RANDOM.nextInt(100) - 50 : (RANDOM.nextFloat() - 0.5f) * (float) Math.pow(2, RANDOM.nextInt(50) - 10)) & 0xffffffffL;
    }

    private static void set(Cpu c, long[] x, long[] v, long pc, int flags) {
        System.arraycopy(x, 0, c.x, 0, 32);
        c.putVectors(v);
        c.pc = pc;
        c.fk = Flags.RAW;
        c.fa = flags;
        c.left = 1;
    }
}
