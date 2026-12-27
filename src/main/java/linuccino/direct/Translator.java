package linuccino.direct;

import static java.lang.constant.ConstantDescs.*;

import java.lang.classfile.*;
import java.lang.classfile.instruction.*;
import java.lang.constant.*;
import java.lang.invoke.MethodHandles;
import java.util.*;

/** Translates the arm64 code reachable from one pc into one JVM method, branches between its blocks included. */
final class Translator {
    static final int MAX_BLOCK = 60;
    /** Small units: HotSpot takes much longer for one large method than for several small ones, and that is what the guest waits for. */
    private static final int MAX_UNIT = Integer.getInteger("linuccino.direct.unit", 64);
    private static final int HUGE = 7900; // HotSpot does not compile methods over 8000 bytes

    private static final ClassDesc CPU = ClassDesc.of("linuccino.direct.Cpu"), FLAGS = ClassDesc.of("linuccino.direct.Flags"),
            UNIT = ClassDesc.of("linuccino.direct.Cpu$Unit"), SELF = ClassDesc.of("linuccino.direct.Code"),
            LONGS = CD_long.arrayType(), FAULT = ClassDesc.of("linuccino.direct.Cpu$Fault");
    private static final MethodTypeDesc RUN = MethodTypeDesc.of(CD_long, CPU), LL_I = MethodTypeDesc.of(CD_int, CD_long, CD_long),
            READ = MethodTypeDesc.of(CD_long, CPU, CD_long), WRITE = MethodTypeDesc.of(CD_void, CPU, CD_long, CD_long),
            L_L = MethodTypeDesc.of(CD_long, CD_long),
            I_I = MethodTypeDesc.of(CD_int, CD_int), LLL = MethodTypeDesc.of(CD_long, CD_long, CD_long);

    // Local variables. Guest register r is at REGS + 2 * r, sp at r = 31.
    static final int THIS = 0, C = 1, LEFT = 2, SITE = 3, NEXT = 4, FK = 6, FA = 7, FB = 9, T0 = 11, T1 = 13, T2 = 15, REGS = 17, VECTORS = REGS + 64;
    static final int UNKNOWN = -1;

    // ---- finding the code

    /** The first block at pc, or null when there is no code there. */
    static Cpu.Entry scan(Cpu cpu, long pc) {
        if ((pc & 3) != 0) return null;
        int base = cpu.walk(pc, 8);
        if (base < 0) return null;
        Cpu.Entry e = new Cpu.Entry();
        e.pc = pc;
        List<Integer> words = new ArrayList<>();
        for (long p = pc; words.size() < MAX_BLOCK && p >>> 12 == pc >>> 12; p += 4) {
            int w = cpu.fetch(p);
            words.add(w);
            if (ends(w)) break;
        }
        e.n = words.size();
        e.codePc = new long[e.n];
        e.codeWord = new int[e.n];
        for (int i = 0; i < e.n; i++) {
            e.codePc[i] = pc + 4L * i;
            e.codeWord[i] = words.get(i);
        }
        return e;
    }

    static boolean isIcIvau(int w) { return (w & 0xffffffe0) == 0xd50b7520; }

    /** Branches, and what raises an exception. */
    private static boolean ends(int w) {
        return (w & 0x7c000000) == 0x14000000 || (w & 0xff000010) == 0x54000000 || (w & 0x7e000000) == 0x34000000
                || (w & 0x7e000000) == 0x36000000 || (w & 0xfe000000) == 0xd6000000 || (w & 0xff000000) == 0xd4000000 || isIcIvau(w)
                || (w & 0xffffffe0) == 0xd51b4400; // MSR FPCR: what follows may not be translated for it
    }

    /** Reads the code, which only the guest's thread may do. */
    static Translator read(Cpu cpu, long pc) { return new Translator(p -> cpu.walk(p, 8) < 0 ? null : (Integer) cpu.fetch(p), pc, MAX_UNIT); }

    /** Fills in the unit of {@code e}, on any thread. */
    void translate(Cpu.Entry e) {
        for (int max = MAX_UNIT; ; max /= 2) {
            Translator t = max == MAX_UNIT ? this : new Translator(code::get, entry, max);
            byte[] b;
            try { b = t.build(); }
            catch (IllegalArgumentException x) { // above 64 KB, the most a method may have
                if (t.code.size() > MAX_BLOCK) continue;
                throw x;
            }
            if (t.size > HUGE && t.code.size() > MAX_BLOCK) continue;
            Cpu.Unit unit = define(b);
            Cpu.warm(unit);
            e.fp = t.fp;
            e.sitePc = t.sitePc.stream().mapToLong(Long::longValue).toArray();
            e.siteLeft = t.siteLeft.stream().mapToInt(Integer::intValue).toArray();
            e.codePc = t.code.keySet().stream().mapToLong(Long::longValue).toArray();
            e.codeWord = t.code.values().stream().mapToInt(Integer::intValue).toArray();
            e.unit = unit;
            return;
        }
    }

    static Cpu.Unit define(byte[] b) {
        try {
            return (Cpu.Unit) MethodHandles.lookup().defineHiddenClass(b, true).lookupClass().getDeclaredConstructor().newInstance();
        } catch (ReflectiveOperationException x) { throw new IllegalStateException(x); }
    }

    private final long entry;
    final TreeMap<Long, Integer> code = new TreeMap<>();
    private final TreeSet<Long> leaders = new TreeSet<>();
    private final Set<Long> returns = new TreeSet<>();
    final List<Long> sitePc = new ArrayList<>();
    final List<Integer> siteLeft = new ArrayList<>();
    private final Map<Long, Label> labels = new HashMap<>();
    private int used, written, usedV, writtenV, size;
    boolean fp;

    /** source: the instruction at a pc, or null. */
    private Translator(java.util.function.Function<Long, Integer> source, long entry, int max) {
        this.entry = entry;
        Deque<Long> todo = new ArrayDeque<>(List.of(entry));
        while (!todo.isEmpty() && code.size() < max) {
            long pc = todo.poll();
            if (leaders.contains(pc)) continue;
            if (code.containsKey(pc)) { // a branch into a block: it starts a block too
                leaders.add(pc);
                continue;
            }
            if (source.apply(pc) == null) continue;
            leaders.add(pc);
            for (int n = 0; ; n++, pc += 4) {
                if (code.containsKey(pc) || n == MAX_BLOCK || code.size() >= max && n > 0) {
                    todo.add(pc);
                    break;
                }
                Integer w = source.apply(pc);
                if (w == null) break;
                code.put(pc, w);
                used |= registers(w);
                usedV |= vectors(w);
                fp |= (w >> 25 & 7) == 7 && Simd.floating(w);
                if (!ends(w)) continue;
                if ((w & 0xfc000000) == 0x14000000) todo.addFirst(pc + ((long) w << 38 >> 36));
                else if ((w & 0xfc000000) == 0x94000000) { // a call: the code after it, too
                    todo.add(pc + ((long) w << 38 >> 36));
                    todo.add(pc + 4);
                    returns.add(pc + 4);
                } else if ((w & 0xff000010) == 0x54000000 || (w & 0x7e000000) == 0x34000000) {
                    todo.addFirst(pc + 4);
                    todo.add(pc + ((long) w << 40 >> 45 << 2));
                } else if ((w & 0x7e000000) == 0x36000000) {
                    todo.addFirst(pc + 4);
                    todo.add(pc + ((long) w << 45 >> 50 << 2));
                } else if ((w & 0xfffffc1f) == 0xd63f0000) {
                    todo.add(pc + 4);
                    returns.add(pc + 4);
                }
                break;
            }
        }
        for (long p : todo) if (code.containsKey(p)) leaders.add(p);
        returns.removeIf(p -> !leaders.contains(p));
    }

    /** The registers an instruction may name, 31 as sp. */
    private static int registers(int w) {
        int d = 1 << (w & 31), n = 1 << (w >> 5 & 31), m = 1 << (w >> 16 & 31), a = 1 << (w >> 10 & 31);
        int op = w >> 25 & 15;
        if ((op & 14) == 8) return (w >> 23 & 7) <= 1 ? d : (w >> 23 & 7) == 5 ? d : d | n | ((w >> 23 & 7) == 7 ? m : 0);
        if ((op & 14) == 10) return ends(w) ? (w & 0xfe000000) == 0xd6000000 ? n | 1 << 30 : (w & 0xfc000000) == 0x94000000 ? 1 << 30
                : (w & 0x7c000000) == 0x34000000 ? d : 0 : d;
        if ((op & 5) == 4) return d | n | m | a;
        if ((op & 7) == 5) return d | n | m | a;
        if ((op & 7) == 7) return d | n; // moves and conversions between the two files
        return 0;
    }

    /** The vector registers an instruction may name. */
    private static int vectors(int w) {
        int d = 1 << (w & 31), n = 1 << (w >> 5 & 31), m = 1 << (w >> 16 & 31), a = 1 << (w >> 10 & 31);
        if ((w >> 25 & 7) == 7) return d | n | m | a | Integer.rotateLeft(n, 1) | 1 << (w >> 16 & 15);
        if (!memory(w) || (w >> 26 & 1) == 0) return 0;
        return (w & 0xbf000000) == 0x0c000000 ? Integer.rotateLeft(15, w & 31) : d | a;
    }

    // ---- the method around the code

    private final Simd simd = new Simd(this);
    CodeBuilder b;
    private Label out;
    int known; // the kind of the flags, where it is known

    private byte[] build() {
        byte[] bytes = ClassFile.of().build(SELF, cb -> cb.withSuperclass(UNIT).withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_FINAL)
                .withMethodBody(INIT_NAME, MTD_void, ClassFile.ACC_PUBLIC, c -> c.aload(0).invokespecial(UNIT, INIT_NAME, MTD_void).return_())
                .withMethodBody("run", RUN, ClassFile.ACC_PUBLIC, this::method));
        for (MethodModel m : ClassFile.of().parse(bytes).methods())
            if (m.methodName().equalsString("run")) size = m.code().map(c -> ((java.lang.classfile.attribute.CodeAttribute) c).codeLength()).orElse(0);
        return bytes;
    }

    private void method(CodeBuilder cb) {
        b = cb;
        out = b.newLabel();
        for (long l : leaders) labels.put(l, b.newLabel());
        reload();
        b.iconst_0().istore(SITE).lconst_0().lstore(NEXT);
        b.goto_(labels.get(entry));
        Label start = b.newBoundLabel();
        for (long l : leaders) block(l);
        Label end = b.newBoundLabel();
        // A load or store that has no page: every register is as before that instruction.
        b.pop().aload(C).iload(SITE).putfield(CPU, "site", CD_int);
        reason(Cpu.FAULT);
        b.labelBinding(out);
        save();
        b.lload(NEXT).lreturn();
        b.exceptionCatch(start, end, end, FAULT);
    }

    private void reload() {
        if (usedV != 0) {
            b.aload(C).invokevirtual(CPU, "needVectors", MTD_void);
            for (int r = 0; r < 32; r++) if ((usedV >> r & 1) != 0) unspill(r);
        }
        b.aload(C).getfield(CPU, "x", LONGS).astore(T0);
        for (int r = 0; r < 32; r++) if ((used >> r & 1) != 0) b.aload(T0).loadConstant(r).laload().lstore(REGS + 2 * r);
        b.aload(C).getfield(CPU, "left", CD_int).istore(LEFT).aload(C).getfield(CPU, "fk", CD_int).istore(FK);
        b.aload(C).getfield(CPU, "fa", CD_long).lstore(FA).aload(C).getfield(CPU, "fb", CD_long).lstore(FB);
    }

    private void save() {
        for (int r = 0; r < 32; r++) if ((writtenV >> r & 1) != 0) spill(r);
        b.aload(C).getfield(CPU, "x", LONGS).astore(T0);
        for (int r = 0; r < 32; r++) if ((written >> r & 1) != 0) b.aload(T0).loadConstant(r).lload(REGS + 2 * r).lastore();
        b.aload(C).iload(LEFT).putfield(CPU, "left", CD_int).aload(C).iload(FK).putfield(CPU, "fk", CD_int);
        b.aload(C).lload(FA).putfield(CPU, "fa", CD_long).aload(C).lload(FB).putfield(CPU, "fb", CD_long);
    }

    void spill(int r) {
        for (int h = 0; h < 2; h++) b.aload(C).getfield(CPU, "v", LONGS).loadConstant(2 * r + h).lload(vector(r) + 2 * h).lastore();
    }
    void unspill(int r) {
        for (int h = 0; h < 2; h++) b.aload(C).getfield(CPU, "v", LONGS).loadConstant(2 * r + h).laload().lstore(VECTORS + 4 * r + 2 * h);
        // Only what an instruction writes is written back; a reload is not such a write.
    }
    int vector(int r) {
        if ((usedV >> r & 1) == 0) throw new IllegalStateException("vector register " + r);
        return VECTORS + 4 * r;
    }
    void wrote(int r) { writtenV |= 1 << r; }

    private void reason(int r) { b.aload(C).loadConstant(r).putfield(CPU, "reason", CD_int); }

    private void leave(long pc) { b.loadConstant(pc).lstore(NEXT).goto_(out); }

    private void jump(long pc) {
        Label l = labels.get(pc);
        if (l != null) b.goto_(l);
        else leave(pc);
    }

    private void block(long pc) {
        b.labelBinding(labels.get(pc));
        known = UNKNOWN;
        int n = 1;
        while (!ends(code.get(pc + 4L * (n - 1))) && code.containsKey(pc + 4L * n) && !leaders.contains(pc + 4L * n)) n++;
        Label ok = b.newLabel();
        b.iload(LEFT).loadConstant(n).if_icmpge(ok);
        reason(Cpu.OUT_OF_BUDGET);
        leave(pc);
        b.labelBinding(ok).iinc(LEFT, -n);
        for (int i = 0; i < n; i++) {
            long at = pc + 4L * i;
            int w = code.get(at);
            if (ends(w)) {
                if (!branch(w, at)) {
                    b.iinc(LEFT, 1); // not run here: the emulator raises what it raises
                    known = UNKNOWN;
                    emulated(at, 1, 0);
                    leave(at + 4);
                }
                return;
            }
            site(at, n - i);
            if (instruction(w, at)) continue;
            int m = 1;
            // Those that follow it and are not translated either go along.
            while (i + m < n && !ends(code.get(at + 4L * m)) && !Probe.translates(this, code.get(at + 4L * m), at + 4L * m)) m++;
            emulated(at, m, n - i);
            i += m - 1;
        }
        jump(pc + 4L * n);
    }

    private void emulated(long at, int n, int refund) {
        int all = written, allV = writtenV;
        written = used;
        writtenV = usedV;
        save();
        written = all;
        writtenV = allV;
        if (refund == 0) { // charged by the emulator itself
            refund = 1;
            b.aload(C).dup().getfield(CPU, "left", CD_int).iconst_1().isub().putfield(CPU, "left", CD_int);
        }
        b.aload(C).loadConstant(at).loadConstant(n).loadConstant(refund)
                .invokevirtual(CPU, "step", MethodTypeDesc.of(CD_boolean, CD_long, CD_int, CD_int));
        Label ok = b.newLabel();
        b.ifne(ok).lconst_0().lreturn().labelBinding(ok);
        reload();
        known = UNKNOWN;
    }

    private long lastSite = -1;

    private void site(long pc, int rest) {
        if (!memory(code.get(pc)) && (code.get(pc) >> 25 & 7) != 7) return; // these may throw
        sitePc.add(pc);
        siteLeft.add(rest);
        b.loadConstant(sitePc.size() - 1).istore(SITE);
    }

    private static boolean memory(int w) { return (w >> 25 & 5) == 4 || (w & 0xffffffe0) == 0xd50b7420; }

    // ---- branches

    private boolean branch(int w, long pc) {
        if ((w & 0xfc000000) == 0x14000000) {
            jump(pc + ((long) w << 38 >> 36));
        } else if ((w & 0xfc000000) == 0x94000000) {
            b.loadConstant(pc + 4);
            set(30);
            jump(pc + ((long) w << 38 >> 36));
        } else if ((w & 0xff000010) == 0x54000000) {
            Label taken = b.newLabel();
            condition(w & 15, taken);
            jump(pc + 4);
            b.labelBinding(taken);
            jump(pc + ((long) w << 40 >> 45 << 2));
        } else if ((w & 0x7e000000) == 0x34000000) {
            Label taken = b.newLabel();
            push(w & 31, true); // 31 is zero here, not sp
            if (w < 0) b.lconst_0().lcmp();
            else b.l2i();
            if ((w >> 24 & 1) == 0) b.ifeq(taken);
            else b.ifne(taken);
            jump(pc + 4);
            b.labelBinding(taken);
            jump(pc + ((long) w << 40 >> 45 << 2));
        } else if ((w & 0x7e000000) == 0x36000000) {
            Label taken = b.newLabel();
            push(w & 31, true);
            b.loadConstant(1L << ((w >>> 31) << 5 | w >> 19 & 31)).land().lconst_0().lcmp();
            if ((w >> 24 & 1) == 0) b.ifeq(taken);
            else b.ifne(taken);
            jump(pc + 4);
            b.labelBinding(taken);
            jump(pc + ((long) w << 45 >> 50 << 2));
        } else if ((w & 0xff9ffc1f) == 0xd61f0000 && (w >> 21 & 3) != 3) { // BR, BLR, RET
            if ((w >> 5 & 31) == 31) return false;
            b.lload(get(w >> 5 & 31)).lstore(NEXT);
            if ((w >> 21 & 3) == 1) {
                b.loadConstant(pc + 4);
                set(30);
            }
            if ((w >> 21 & 3) == 2) {
                for (long r : returns) {
                    Label no = b.newLabel();
                    b.lload(NEXT).loadConstant(r).lcmp().ifne(no).goto_(labels.get(r)).labelBinding(no);
                }
            }
            // The top byte does not count, for the user half.
            b.lload(NEXT).loadConstant(0x00ffffffffffffffL).land().lstore(NEXT).goto_(out);
        } else if ((w & 0xffe0001f) == 0xd4000001) {
            reason(Cpu.SVC);
            leave(pc + 4);
        } else return false;
        return true;
    }

    /** Goes to {@code taken} if the condition holds. */
    void condition(int cond, Label taken) {
        if (cond >= 14) { b.goto_(taken); return; }
        boolean sub = known == Flags.SUB64 || known == Flags.SUB32, add = known == Flags.ADD64 || known == Flags.ADD32;
        int k = cond >> 1;
        boolean not = (cond & 1) != 0;
        if (sub && k != 2 && k != 3) {
            b.lload(FA).lload(FB);
            if (k == 1 || k == 4) b.invokestatic(CD_Long, "compareUnsigned", LL_I);
            else b.lcmp();
            switch (k) {
                case 0 -> { if (not) b.ifne(taken); else b.ifeq(taken); }
                case 1, 5 -> { if (not) b.iflt(taken); else b.ifge(taken); }
                default -> { if (not) b.ifle(taken); else b.ifgt(taken); }
            }
        } else if (sub && k == 2 || add && (k == 0 || k == 2)) {
            b.lload(FA).lload(FB);
            if (sub) b.lsub();
            else b.ladd();
            if (known == Flags.SUB32 || known == Flags.ADD32) b.l2i();
            else b.lconst_0().lcmp();
            zeroOrSign(k, not, taken);
        } else if (known == Flags.LOGIC && k != 1 && k != 3 && k != 4) {
            b.lload(FA).lconst_0().lcmp();
            switch (k) {
                case 5 -> { if (not) b.iflt(taken); else b.ifge(taken); }
                case 6 -> { if (not) b.ifle(taken); else b.ifgt(taken); }
                default -> zeroOrSign(k, not, taken);
            }
        } else {
            b.iload(FK).lload(FA).lload(FB).loadConstant(cond)
                    .invokestatic(FLAGS, "test", MethodTypeDesc.of(CD_boolean, CD_int, CD_long, CD_long, CD_int)).ifne(taken);
        }
    }

    private void zeroOrSign(int k, boolean not, Label taken) {
        if (k == 0) { if (not) b.ifne(taken); else b.ifeq(taken); }
        else { if (not) b.ifge(taken); else b.iflt(taken); }
    }

    // ---- registers

    private int get(int r) {
        if ((used >> r & 1) == 0) throw new IllegalStateException("register " + r);
        return REGS + 2 * r;
    }
    /** Pushes register r, 31 as zero: a long, or the low half as an int. */
    void push(int r, boolean wide) {
        if (r == 31) { if (wide) b.lconst_0(); else b.iconst_0(); }
        else pushSp(r, wide);
    }
    private void pushSp(int r, boolean wide) {
        b.lload(get(r));
        if (!wide) b.l2i();
    }
    /** Pops a long into register r (31: sp). */
    private void set(int r) {
        b.lstore(get(r));
        written |= 1 << r;
    }
    private void widen() { b.i2l().loadConstant(0xffffffffL).land(); }
    /** Pops the result (long or int) into r, 31 as nowhere. */
    void result(int r, boolean wide) {
        if (r == 31) { if (wide) b.pop2(); else b.pop(); return; }
        if (!wide) widen();
        set(r);
    }
    private void resultSp(int r, boolean wide) {
        if (!wide) widen();
        set(r);
    }
    private void number(long v, boolean wide) { if (wide) b.loadConstant(v); else b.loadConstant((int) v); }

    void flags(int kind) {
        b.loadConstant(kind).istore(FK);
        known = kind;
    }

    /** Pushes a shifted by a constant. */
    private void shift(int type, int amount, boolean wide) {
        if (amount == 0) return;
        if (type == 3) {
            b.loadConstant(amount).invokestatic(wide ? CD_Long : CD_Integer, "rotateRight",
                    wide ? MethodTypeDesc.of(CD_long, CD_long, CD_int) : MethodTypeDesc.of(CD_int, CD_int, CD_int));
            return;
        }
        b.loadConstant(amount);
        shift(type, wide);
    }
    private void shift(int type, boolean wide) {
        switch (type) {
            case 0 -> { if (wide) b.lshl(); else b.ishl(); }
            case 1 -> { if (wide) b.lushr(); else b.iushr(); }
            case 2 -> { if (wide) b.lshr(); else b.ishr(); }
            default -> b.invokestatic(wide ? CD_Long : CD_Integer, "rotateRight",
                    wide ? MethodTypeDesc.of(CD_long, CD_long, CD_int) : MethodTypeDesc.of(CD_int, CD_int, CD_int));
        }
    }
    /** Extends the long on the stack as an extended register operand: UXTB ... SXTX, then a shift. */
    private void extend(int option, int shift) {
        switch (option) {
            case 0 -> b.loadConstant(0xffL).land();
            case 1 -> b.loadConstant(0xffffL).land();
            case 2 -> b.loadConstant(0xffffffffL).land();
            case 4 -> b.l2i().i2b().i2l();
            case 5 -> b.l2i().i2s().i2l();
            case 6 -> b.l2i().i2l();
            default -> { }
        }
        if (shift != 0) b.loadConstant(shift).lshl();
    }

    // ---- instructions. False: not translated, and nothing was emitted

    /** Answers whether an instruction is translated, by translating it into nothing. */
    private static final class Probe {
        static final Map<Integer, Boolean> KNOWN = new java.util.concurrent.ConcurrentHashMap<>();
        static boolean translates(Translator t, int w, long pc) {
            Boolean k = KNOWN.get(w);
            if (k != null) return k;
            CodeBuilder real = t.b;
            int written = t.written, writtenV = t.writtenV, known = t.known;
            boolean[] r = new boolean[1];
            ClassFile.of(ClassFile.StackMapsOption.DROP_STACK_MAPS).build(SELF, cb -> cb.withMethodBody("probe", MTD_void, ClassFile.ACC_STATIC, c -> {
                t.b = c;
                c.lconst_0().lstore(T0).lconst_0().lstore(T1).lconst_0().lstore(T2);
                r[0] = t.instruction(w, pc);
                c.return_();
            }));
            t.b = real;
            t.written = written;
            t.writtenV = writtenV;
            t.known = known;
            KNOWN.put(w, r[0]);
            return r[0];
        }
    }

    /** Encodings that no instruction has, among those the code below does not look at. */
    private static boolean undefined(int w) {
        boolean wide = w < 0, n = (w >> 22 & 1) != 0;
        return switch (w >> 23 & 63) {
            case 0x25 -> !wide && n; // a 32-bit MOV of an upper half
            case 0x26 -> wide != n || !wide && (w & 0x00208000) != 0;
            case 0x27 -> wide != n || (w & 0x00200000) != 0 || !wide && (w & 0x8000) != 0;
            case 0x36, 0x37 -> (w >> 21 & 3) == 2 && (w & 0x8000) != 0; // SMULH and UMULH do not subtract
            default -> (w & 0x9f800400) == 0x0f800400; // vector shifts and constants
        };
    }

    private boolean instruction(int w, long pc) {
        if (undefined(w)) return false;
        int op = w >> 25 & 15;
        if ((op & 14) == 8) return immediate(w, pc);
        if ((op & 5) == 4) return loadStore(w, pc);
        if ((op & 7) == 5) return register(w);
        if ((op & 7) == 7) return simd.emit(w);
        if ((op & 14) == 10) return system(w);
        return false;
    }

    private boolean system(int w) {
        if ((w & 0xfffff01f) == 0xd503201f) return true; // hints
        if ((w & 0xfffff0ff) == 0xd503309f || (w & 0xfffff0ff) == 0xd50330bf || (w & 0xfffff0ff) == 0xd50330df) return true; // barriers
        if ((w & 0xffffffe0) == 0xd53bd040) {
            b.aload(C).invokestatic(CPU, "tpidr", MethodTypeDesc.of(CD_long, CPU));
            result(w & 31, true);
            return true;
        }
        if ((w & 0xffffffe0) == 0xd53b00e0) { // DCZID_EL0
            b.loadConstant(4L);
            result(w & 31, true);
            return true;
        }
        if ((w & 0xffffffe0) == 0xd50b7420) { // DC ZVA
            b.aload(C);
            push(w & 31, true);
            b.invokestatic(CPU, "zero", MethodTypeDesc.of(CD_void, CPU, CD_long));
            return true;
        }
        if ((w & 0xffffffe0) == 0xd51bd040) {
            b.aload(C);
            push(w & 31, true);
            b.invokestatic(CPU, "setTpidr", MethodTypeDesc.of(CD_void, CPU, CD_long));
            return true;
        }
        return false;
    }

    private boolean immediate(int w, long pc) {
        int d = w & 31, n = w >> 5 & 31;
        boolean wide = w < 0;
        switch (w >> 23 & 7) {
            case 0, 1 -> { // ADR, ADRP
                long i = (long) (w << 8 >> 13) << 2 | w >> 29 & 3;
                b.loadConstant(wide ? (pc & ~4095L) + (i << 12) : pc + i);
                result(d, true);
            }
            case 2 -> { // ADD, SUB
                long i = (long) (w >> 10 & 4095) << ((w >> 22 & 1) * 12);
                addSub(w, wide, () -> pushSp(n, wide), () -> number(i, wide), true);
            }
            case 4 -> { // AND, ORR, EOR, ANDS
                long mask = mask(w >> 22 & 1, w >> 10 & 63, w >> 16 & 63, wide);
                if (mask == 0) return false;
                push(n, wide);
                number(mask, wide);
                logic(w >> 29 & 3, d, wide, true);
            }
            case 5 -> { // MOVN, MOVZ, MOVK
                int hw = (w >> 21 & 3) * 16;
                long i = (w >> 5 & 0xffffL) << hw;
                switch (w >> 29 & 3) {
                    case 0 -> b.loadConstant(wide ? ~i : ~i & 0xffffffffL);
                    case 2 -> b.loadConstant(i);
                    case 3 -> {
                        push(d, true);
                        b.loadConstant(~(0xffffL << hw) & (wide ? -1L : 0xffffffffL)).land().loadConstant(i).lor();
                    }
                    default -> { return false; }
                }
                result(d, true);
            }
            case 6 -> { return bitfield(w, wide, d, n); }
            case 7 -> { // EXTR
                if ((w >> 29 & 3) != 0 || (w >> 21 & 1) != 0) return false;
                int m = w >> 16 & 31, lsb = w >> 10 & 63;
                if (!wide && lsb > 31) return false;
                push(m, wide);
                if (m == n) shift(3, lsb, wide);
                else if (lsb != 0) {
                    shift(1, lsb, wide);
                    push(n, wide);
                    shift(0, (wide ? 64 : 32) - lsb, wide);
                    if (wide) b.lor(); else b.ior();
                }
                result(d, wide);
            }
            default -> { return false; }
        }
        return true;
    }

    private boolean bitfield(int w, boolean wide, int d, int n) {
        int size = wide ? 64 : 32, r = w >> 16 & 63, s = w >> 10 & 63, opc = w >> 29 & 3;
        if (opc == 3 || r >= size || s >= size) return false;
        int len = s >= r ? s - r + 1 : s + 1, at = s >= r ? 0 : size - r; // the field goes to bit `at`
        long ones = len == 64 ? -1 : (1L << len) - 1;
        if (opc == 1) { // BFM: into what d holds
            push(d, wide);
            number(~(ones << at), wide);
            if (wide) b.land(); else b.iand();
            push(n, wide);
            if (s >= r) shift(1, r, wide);
            number(ones, wide);
            if (wide) b.land(); else b.iand();
            shift(0, at, wide);
            if (wide) b.lor(); else b.ior();
        } else {
            push(n, wide);
            shift(0, size - 1 - s, wide);
            shift(opc == 0 ? 2 : 1, size - len, wide);
            shift(0, at, wide);
        }
        result(d, wide);
        return true;
    }

    /** The mask of a logical immediate, 0 if there is none. */
    static long mask(int n, int s, int r, boolean wide) {
        if (n != 0 && !wide) return 0;
        int len = 31 - Integer.numberOfLeadingZeros(n << 6 | ~s & 63);
        if (len < 1) return 0;
        int size = 1 << len, levels = size - 1;
        s &= levels;
        r &= levels;
        if (s == levels) return 0;
        long e = (1L << s + 1) - 1, all = size == 64 ? -1 : (1L << size) - 1;
        if (r != 0) e = (e >>> r | e << size - r) & all;
        for (int i = size; i < 64; i *= 2) e |= e << i;
        return e;
    }

    private void addSub(int w, boolean wide, Runnable first, Runnable second, boolean immediate) {
        boolean sub = (w >> 30 & 1) != 0, s = (w >> 29 & 1) != 0;
        int d = w & 31;
        first.run();
        if (s) {
            if (!wide) b.i2l();
            b.lstore(T0);
            second.run();
            if (!wide) b.i2l();
            b.lstore(T1).lload(T0).lstore(FA).lload(T1).lstore(FB);
            flags(sub ? wide ? Flags.SUB64 : Flags.SUB32 : wide ? Flags.ADD64 : Flags.ADD32);
            if (d == 31) return;
            b.lload(FA).lload(FB);
            if (sub) b.lsub(); else b.ladd();
            if (!wide) b.loadConstant(0xffffffffL).land();
            set(d);
            return;
        }
        second.run();
        if (wide) { if (sub) b.lsub(); else b.ladd(); }
        else { if (sub) b.isub(); else b.iadd(); }
        if (immediate) resultSp(d, wide);
        else result(d, wide);
    }

    /** opc: AND, ORR, EOR, ANDS on the two operands on the stack. */
    private void logic(int opc, int d, boolean wide, boolean sp) {
        switch (opc) {
            case 1 -> { if (wide) b.lor(); else b.ior(); }
            case 2 -> { if (wide) b.lxor(); else b.ixor(); }
            default -> { if (wide) b.land(); else b.iand(); }
        }
        if (opc == 3) {
            if (!wide) b.i2l();
            b.lstore(FA);
            flags(Flags.LOGIC);
            if (d == 31) return;
            b.lload(FA);
            if (!wide) b.loadConstant(0xffffffffL).land();
            set(d);
        } else if (sp) resultSp(d, wide);
        else result(d, wide);
    }

    private boolean register(int w) {
        boolean wide = w < 0;
        int d = w & 31, n = w >> 5 & 31, m = w >> 16 & 31, a = w >> 10 & 31;
        if ((w & 0x1f000000) == 0x0a000000) { // logical, shifted
            if (!wide && a > 31 - 0 && a >= 32 || !wide && (w >> 15 & 1) != 0) return false;
            int amount = w >> 10 & 63;
            push(n, wide);
            push(m, wide);
            shift(w >> 22 & 3, amount, wide);
            if ((w >> 21 & 1) != 0) { if (wide) b.loadConstant(-1L).lxor(); else b.iconst_m1().ixor(); }
            logic(w >> 29 & 3, d, wide, false);
            return true;
        }
        if ((w & 0x1f200000) == 0x0b000000) { // ADD, SUB, shifted
            int type = w >> 22 & 3, amount = w >> 10 & 63;
            if (type == 3 || !wide && amount > 31) return false;
            addSub(w, wide, () -> push(n, wide), () -> { push(m, wide); shift(type, amount, wide); }, false);
            return true;
        }
        if ((w & 0x1fe00000) == 0x0b200000) { // extended
            int by = w >> 10 & 7;
            if (by > 4) return false;
            boolean s = (w >> 29 & 1) != 0;
            addSub(w, wide, () -> pushSp(n, wide), () -> {
                push(m, true);
                extend(w >> 13 & 7, by);
                if (!wide) b.l2i();
            }, !s);
            return true;
        }
        if ((w & 0x3fe0fc00) == 0x1a000000) { // ADC, SBC
            boolean sub = (w >> 30 & 1) != 0;
            push(n, wide);
            push(m, wide);
            if (sub) { if (wide) b.loadConstant(-1L).lxor(); else b.iconst_m1().ixor(); }
            if (wide) b.ladd(); else b.iadd();
            b.iload(FK).lload(FA).lload(FB).invokestatic(FLAGS, "carry", MethodTypeDesc.of(CD_int, CD_int, CD_long, CD_long));
            if (wide) b.i2l().ladd(); else b.iadd();
            result(d, wide);
            return true;
        }
        if ((w & 0x3fe00410) == 0x3a400000) { // CCMP, CCMN
            Label yes = b.newLabel(), done = b.newLabel();
            condition(w >> 12 & 15, yes);
            b.loadConstant((long) (w & 15)).lstore(FA).loadConstant(Flags.RAW).istore(FK).goto_(done).labelBinding(yes);
            push(n, wide);
            if (!wide) b.i2l();
            b.lstore(FA);
            if ((w >> 11 & 1) != 0) b.loadConstant((long) m);
            else {
                push(m, wide);
                if (!wide) b.i2l();
            }
            b.lstore(FB).loadConstant((w >> 30 & 1) != 0 ? wide ? Flags.SUB64 : Flags.SUB32 : wide ? Flags.ADD64 : Flags.ADD32).istore(FK);
            b.labelBinding(done);
            known = UNKNOWN;
            return true;
        }
        if ((w & 0x3fe00800) == 0x1a800000) { // CSEL, CSINC, CSINV, CSNEG
            Label yes = b.newLabel(), done = b.newLabel();
            condition(w >> 12 & 15, yes);
            push(m, wide);
            if ((w >> 30 & 1) != 0) { if (wide) b.loadConstant(-1L).lxor(); else b.iconst_m1().ixor(); }
            if ((w >> 10 & 1) != 0) { if (wide) b.lconst_1().ladd(); else b.iconst_1().iadd(); }
            if (!wide) widen();
            b.lstore(T0).goto_(done).labelBinding(yes);
            push(n, wide);
            if (!wide) widen();
            b.lstore(T0).labelBinding(done);
            if (d != 31) {
                b.lload(T0);
                set(d);
            }
            return true;
        }
        if ((w & 0x7fe00000) == 0x1ac00000) { // two sources
            int op = w >> 10 & 63;
            if (op == 2 || op == 3) {
                Label zero = b.newLabel(), done = b.newLabel();
                push(m, wide);
                if (wide) b.lconst_0().lcmp();
                b.ifeq(zero);
                push(n, wide);
                push(m, wide);
                if (op == 3) { if (wide) b.ldiv(); else b.idiv(); }
                else b.invokestatic(wide ? CD_Long : CD_Integer, "divideUnsigned", wide ? LLL : MethodTypeDesc.of(CD_int, CD_int, CD_int));
                if (!wide) widen();
                b.lstore(T0).goto_(done).labelBinding(zero).lconst_0().lstore(T0).labelBinding(done).lload(T0);
                result(d, true);
                return true;
            }
            if (op < 8 || op > 11) return false;
            push(n, wide);
            push(m, false); // the JVM takes the amount modulo the size, as the guest does
            shift(op - 8, wide);
            result(d, wide);
            return true;
        }
        if ((w & 0x7fffc000) == 0x5ac00000) { // one source
            int op = w >> 10 & 15;
            ClassDesc box = wide ? CD_Long : CD_Integer;
            MethodTypeDesc same = wide ? L_L : I_I;
            push(n, wide);
            if (op == 0) b.invokestatic(box, "reverse", same);
            else if (op == (wide ? 3 : 2)) b.invokestatic(box, "reverseBytes", same);
            else if (op == 4) {
                b.invokestatic(box, "numberOfLeadingZeros", wide ? MethodTypeDesc.of(CD_int, CD_long) : I_I);
                if (wide) b.i2l();
            } else if (op == 1) {
                // REV16: swap the bytes of each half word
                long lo = wide ? 0x00ff00ff00ff00ffL : 0x00ff00ffL;
                if (!wide) widen();
                b.lstore(T0).lload(T0).loadConstant(8).lushr().loadConstant(lo).land();
                b.lload(T0).loadConstant(lo).land().loadConstant(8).lshl().lor();
                if (!wide) b.l2i();
            } else if (op == 2) b.invokestatic(box, "reverseBytes", same).loadConstant(32).invokestatic(box, "rotateRight", MethodTypeDesc.of(CD_long, CD_long, CD_int));
            else {
                if (wide) b.pop2(); else b.pop();
                return false;
            }
            result(d, wide);
            return true;
        }
        if ((w & 0x7f000000) == 0x1b000000) { // three sources
            int op = w >> 21 & 7;
            boolean sub = (w >> 15 & 1) != 0;
            if (op == 0) {
                push(a, wide);
                push(n, wide);
                push(m, wide);
                if (wide) { b.lmul(); if (sub) b.lsub(); else b.ladd(); }
                else { b.imul(); if (sub) b.isub(); else b.iadd(); }
                result(d, wide);
                return true;
            }
            if (!wide) return false;
            if (op == 1 || op == 5) {
                push(a, true);
                push(n, true);
                extend(op == 1 ? 6 : 2, 0);
                push(m, true);
                extend(op == 1 ? 6 : 2, 0);
                b.lmul();
                if (sub) b.lsub(); else b.ladd();
                result(d, true);
                return true;
            }
            if (op == 2 || op == 6) {
                push(n, true);
                push(m, true);
                b.invokestatic(ClassDesc.of("java.lang.Math"), op == 2 ? "multiplyHigh" : "unsignedMultiplyHigh", LLL);
                result(d, true);
                return true;
            }
        }
        return false;
    }

    // ---- loads and stores

    private static final String[] R = {"r8", "r16", "r32", "r64"}, W = {"w8", "w16", "w32", "w64"};

    private boolean loadStore(int w, long pc) {
        int t = w & 31, n = w >> 5 & 31, size = w >>> 30;
        boolean vector = (w >> 26 & 1) != 0;
        if ((w & 0x3f000000) == 0x08000000) return exclusive(w, t, n, size);
        if ((w & 0x3b000000) == 0x18000000) { // literal
            if (vector && size == 3) return false;
            if (size == 3) return true; // PRFM
            b.loadConstant(pc + ((long) w << 40 >> 45 << 2)).lstore(T0);
            if (vector) loadVector(size + 2, t, 0);
            else load(size == 1 ? 3 : 2, size == 2 ? 2 : 0, t);
            return true;
        }
        if ((w & 0x3a000000) == 0x28000000) return pair(w, t, n, vector);
        if ((w & 0x3f200c00) == 0x38200000) { // atomics
            int op = w >> 12 & 15;
            if (op > 8) return false;
            b.aload(C);
            pushSp(n, true);
            push(w >> 16 & 31, true);
            b.loadConstant(op).loadConstant(size).invokestatic(CPU, "atomic", MethodTypeDesc.of(CD_long, CPU, CD_long, CD_long, CD_int, CD_int));
            result(t, true);
            return true;
        }
        if ((w & 0xbe000000) == 0x0c000000) return structures(w, t, n);
        if ((w & 0x3a000000) != 0x38000000) return false;
        int opc = w >> 22 & 3;
        if (vector) {
            if ((opc & 2) != 0) { if (size != 0) return false; size = 4; }
        } else if (size == 3 && opc == 2) opc = -1; // PRFM
        else if (size >= 2 && opc == 3) return false;
        boolean unsigned = (w >> 24 & 1) != 0;
        int mode = unsigned ? 0 : (w >> 10 & 3) | (w >> 21 & 1) << 2;
        if (!unsigned && mode != 0 && mode != 1 && mode != 3 && mode != 6) return false;
        if (opc == -1) return mode == 0 || mode == 6;
        long i = w << 11 >> 23;
        pushSp(n, true);
        if (unsigned) offset((long) (w >> 10 & 4095) << size);
        else if (mode == 6) {
            int option = w >> 13 & 7;
            if ((option & 2) == 0) { b.pop2(); return false; }
            push(w >> 16 & 31, true);
            extend(option, (w >> 12 & 1) * size);
            b.ladd();
        } else if (mode != 1) offset(i);
        b.lstore(T0);
        if (vector) {
            if ((opc & 1) != 0) loadVector(size, t, 0);
            else storeVector(size, t, 0);
        } else if (opc == 0) {
            b.aload(C).lload(T0);
            push(t, true);
            b.invokestatic(CPU, W[size], WRITE);
        } else load(size, opc == 1 ? 0 : opc == 2 ? 2 : 3, t);
        if (mode == 1 || mode == 3) {
            b.lload(T0);
            if (mode == 1) offset(i);
            set(n);
        }
        return true;
    }

    private void offset(long i) { if (i != 0) b.loadConstant(i).ladd(); }

    /** Loads from T0 into t. sign: 0 none, 2 to 64 bits, 3 to 32. */
    private void load(int size, int sign, int t) {
        b.aload(C).lload(T0).invokestatic(CPU, R[size], READ);
        if (sign != 0) {
            b.l2i();
            if (size == 0) b.i2b(); else if (size == 1) b.i2s();
            b.i2l();
            if (sign == 3) b.loadConstant(0xffffffffL).land();
        }
        result(t, true);
    }

    /** Between T0 + at and register r, 1 << size bytes. */
    private void loadVector(int size, int r, long at) {
        for (int h = 0; h < 2; h++) {
            if (h == 1 && size < 4) { b.lconst_0(); continue; }
            b.aload(C).lload(T0);
            offset(at + 8 * h);
            b.invokestatic(CPU, R[Math.min(size, 3)], READ);
        }
        b.lstore(vector(r) + 2).lstore(vector(r));
        wrote(r);
    }
    private void storeVector(int size, int r, long at) {
        for (int h = 0; h < (size == 4 ? 2 : 1); h++) {
            b.aload(C).lload(T0);
            offset(at + 8 * h);
            b.lload(vector(r) + 2 * h).invokestatic(CPU, W[Math.min(size, 3)], WRITE);
        }
    }

    /** LD1 and ST1 of whole registers, LD1R. */
    private boolean structures(int w, int t, int n) {
        boolean q = (w >> 30 & 1) != 0, post = (w >> 23 & 1) != 0, load = (w >> 22 & 1) != 0;
        int m = w >> 16 & 31, bytes;
        if (!post && m != 0) return false;
        if ((w & 0xbf200000) == 0x0c000000) {
            int count = switch (w >> 12 & 15) { case 7 -> 1; case 10 -> 2; case 6 -> 3; case 2 -> 4; default -> 0; };
            if (count == 0) return false;
            pushSp(n, true);
            b.lstore(T0);
            for (int k = 0; k < count; k++) {
                if (load) loadVector(q ? 4 : 3, t + k & 31, k * (q ? 16 : 8));
                else storeVector(q ? 4 : 3, t + k & 31, k * (q ? 16 : 8));
            }
            bytes = count * (q ? 16 : 8);
        } else if ((w & 0xbf60f000) == 0x0d40c000) {
            int size = w >> 10 & 3;
            pushSp(n, true);
            b.lstore(T0).aload(C).lload(T0).invokestatic(CPU, R[size], READ);
            b.loadConstant(size).invokestatic(ClassDesc.of("linuccino.direct.Vec"), "dup", MethodTypeDesc.of(CD_long, CD_long, CD_int));
            b.dup2().lstore(vector(t));
            if (!q) b.pop2().lconst_0();
            b.lstore(vector(t) + 2);
            wrote(t);
            bytes = 1 << size;
        } else return false;
        if (post) {
            b.lload(T0);
            if (m == 31) offset(bytes);
            else {
                push(m, true);
                b.ladd();
            }
            set(n);
        }
        return true;
    }

    private boolean pair(int w, int t, int n, boolean vector) {
        int opc = w >>> 30, mode = w >> 23 & 3, t2 = w >> 10 & 31;
        boolean load = (w >> 22 & 1) != 0;
        if (opc == 3 || !vector && opc == 1 && (!load || mode == 0)) return false;
        int size = vector ? 2 + opc : opc == 2 ? 3 : 2;
        long i = (long) (w << 10 >> 25) << size;
        pushSp(n, true);
        if (mode != 1) offset(i);
        b.lstore(T0);
        if (vector) {
            // After a fault in the second the instruction runs again, and loads the first again.
            for (int k = 0; k < 2; k++) {
                if (load) loadVector(size, k == 0 ? t : t2, (long) k << size);
                else storeVector(size, k == 0 ? t : t2, (long) k << size);
            }
        } else if (load) {
            for (int k = 0; k < 2; k++) {
                b.aload(C).lload(T0);
                offset((long) k << size);
                b.invokestatic(CPU, R[size], READ);
                if (opc == 1) b.l2i().i2l();
                b.lstore(k == 0 ? T1 : T2);
            }
            b.lload(T1);
            result(t, true);
            b.lload(T2);
            result(t2, true);
        } else {
            for (int k = 0; k < 2; k++) {
                b.aload(C).lload(T0);
                offset((long) k << size);
                push(k == 0 ? t : t2, true);
                b.invokestatic(CPU, W[size], WRITE);
            }
        }
        if (mode == 1 || mode == 3) {
            b.lload(T0);
            if (mode == 1) offset(i);
            set(n);
        }
        return true;
    }

    private boolean exclusive(int w, int t, int n, int size) {
        boolean load = (w >> 22 & 1) != 0, plain = (w >> 23 & 1) != 0, pair = (w >> 21 & 1) != 0;
        if (plain && pair && (w >> 10 & 31) == 31) { // CAS
            b.aload(C);
            pushSp(n, true);
            push(w >> 16 & 31, true);
            push(t, true);
            b.loadConstant(size).invokestatic(CPU, "compareAndSwap", MethodTypeDesc.of(CD_long, CPU, CD_long, CD_long, CD_long, CD_int));
            result(w >> 16 & 31, true);
            return true;
        }
        if (pair || plain && (w >> 15 & 1) == 0) return false;
        pushSp(n, true);
        b.lstore(T0);
        if (plain) { // LDAR, STLR: aligned, or the emulator raises the event
            Label ok = b.newLabel();
            b.lload(T0).loadConstant((1L << size) - 1).land().lconst_0().lcmp().ifeq(ok);
            b.getstatic(CPU, "FAULTED", FAULT).athrow().labelBinding(ok);
            if (load) load(size, 0, t);
            else {
                b.aload(C).lload(T0);
                push(t, true);
                b.invokestatic(CPU, W[size], WRITE);
            }
        } else if (load) {
            b.aload(C).lload(T0).loadConstant(size).invokestatic(CPU, "loadExclusive", MethodTypeDesc.of(CD_long, CPU, CD_long, CD_int));
            result(t, true);
        } else {
            b.aload(C).lload(T0);
            push(t, true);
            b.loadConstant(size).invokestatic(CPU, "storeExclusive", MethodTypeDesc.of(CD_long, CPU, CD_long, CD_long, CD_int));
            result(w >> 16 & 31, true);
        }
        return true;
    }

    /** A unit of a single instruction, for {@link Check}. Null if it is not translated. */
    static Cpu.Entry single(Cpu cpu, long pc) {
        Translator t = new Translator(cpu::fetch, pc, 1);
        if (!Probe.translates(t, t.code.get(pc), pc)) return null;
        Cpu.Entry e = new Cpu.Entry();
        e.pc = pc;
        e.unit = define(t.build());
        return e;
    }
    static boolean checkable(int w) { return !ends(w) && !memory(w) && (w >> 25 & 14) != 10; }
}
