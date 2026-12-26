package linuccino.direct;

import java.lang.classfile.*;
import java.lang.constant.*;
import java.nio.file.*;

/** Build step, from one class directory to another: makes the translated kernel's kw_run and TLB flushes call {@link Cpu} when it is enabled. */
public final class Patch {
    // Functions of the pinned unkernel.wasm, by its name section.
    private static final String RUN = "func_15771";
    private static final java.util.Set<String> FLUSHES = java.util.Set.of("func_15768", "func_15769", "func_15770");
    private static final String RANGE = "func_15768"; // kw_flush_tlb_range; the others drop everything
    private static final String GENERIC = "func_15676"; // .La64.decode.exec(result, state, word), all but the common instructions
    private static final ClassDesc CPU = ClassDesc.of("linuccino.direct.Cpu");

    public static void main(String[] a) throws Exception {
        String file = "linuccino/kernel/VmlinuxMachineFuncGroup_2.class";
        ClassModel c = ClassFile.of().parse(Path.of(a[0], file));
        byte[] b = ClassFile.of(ClassFile.StackMapsOption.STACK_MAPS_WHEN_REQUIRED).build(c.thisClass().asSymbol(), cb -> {
            for (ClassElement e : c) {
                if (!(e instanceof MethodModel m) || !FLUSHES.contains(m.methodName().stringValue()) && !m.methodName().equalsString(GENERIC) && !m.methodName().equalsString(RUN)) {
                    cb.with(e);
                    continue;
                }
                boolean run = m.methodName().equalsString(RUN);
                cb.withMethod(run ? "kwemu_run" : m.methodName().stringValue(), m.methodTypeSymbol(), m.flags().flagsMask(), mb -> {
                    for (MethodElement me : m) {
                        if (run || !(me instanceof CodeModel code)) mb.with(me);
                        else mb.withCode(x -> {
                            if (m.methodName().equalsString(GENERIC))
                                x.iload(4).invokestatic(CPU, "generic", MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_int));
                            else if (m.methodName().equalsString(RANGE)) // (cpu, start, end)
                                x.lload(2).lload(4).invokestatic(CPU, "flushed", MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_long, ConstantDescs.CD_long));
                            else x.invokestatic(CPU, "flushed", ConstantDescs.MTD_void);
                            code.forEach(x::with);
                        });
                    }
                });
                if (run) cb.withMethodBody(RUN, m.methodTypeSymbol(), m.flags().flagsMask(), x -> {
                    Label off = x.newLabel();
                    x.getstatic(CPU, "enabled", ConstantDescs.CD_boolean).ifeq(off);
                    x.lload(0).lload(2).aload(4).aload(5).invokestatic(CPU, "run", m.methodTypeSymbol()).ireturn();
                    x.labelBinding(off).lload(0).lload(2).aload(4).aload(5).invokestatic(c.thisClass().asSymbol(), "kwemu_run", m.methodTypeSymbol()).ireturn();
                });
            }
        });
        Path out = Path.of(a[1], file);
        Files.createDirectories(out.getParent());
        Files.write(out, b);
    }
}
