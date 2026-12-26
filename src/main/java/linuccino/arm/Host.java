package linuccino.arm;

import static java.lang.foreign.ValueLayout.*;

import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;

/** The few calls of the host's system that machine code needs: macOS and Linux, on arm64. */
final class Host {
    private static final Linker LINKER = Linker.nativeLinker();
    private static final boolean MAC = System.getProperty("os.name").startsWith("Mac");
    private static final MethodHandle MMAP = find("mmap", FunctionDescriptor.of(JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_LONG));

    /** What the processor must have. The emulator, and so the guest, has these, and no check below tells them apart. */
    private static final long NEEDED = bits(3, 4, 5, 6, 7, 8, 9, 10, 15, 20); // AES PMULL SHA1 SHA2 CRC32 ATOMICS FPHP ASIMDHP LRCPC ASIMDDP
    private static final long JSCVT = bits(13), SHA3 = bits(17), SHA512 = bits(21), ILRCPC = bits(26);
    /** The processor's features, as Linux names them (AT_HWCAP). Every Mac with an Apple chip has all that matter here. */
    private static final long FEATURES = Long.decode(System.getProperty("linuccino.arm.hwcap", "-1")) & (MAC || unsupportedSystem() != null ? -1 : hwcap());

    private Host() { }

    private static long bits(int... all) {
        long b = 0;
        for (int i : all) b |= 1L << i;
        return b;
    }
    private static MethodHandle find(String name, FunctionDescriptor d) {
        return LINKER.downcallHandle(LINKER.defaultLookup().find(name).orElseThrow(), d);
    }
    private static String unsupportedSystem() {
        String os = System.getProperty("os.name"), arch = System.getProperty("os.arch");
        return arch.equals("aarch64") && (MAC || os.equals("Linux")) ? null : "needs macOS or Linux on arm64, and this is " + os + " on " + arch;
    }
    /** Why this machine cannot run guest code as its own, or null. */
    static String unsupported() {
        String s = unsupportedSystem();
        return s != null ? s : (FEATURES & NEEDED) == NEEDED ? null : "needs a processor with the features of ARMv8.2 servers (such as Neoverse N1); this one lacks some (HWCAP 0x" + Long.toHexString(FEATURES) + ")";
    }
    private static long hwcap() {
        try { return (long) find("getauxval", FunctionDescriptor.of(JAVA_LONG, JAVA_LONG)).invokeExact(16L); } catch (Throwable t) { throw sneaky(t); }
    }
    /** Whether this processor has an instruction that the emulator knows. */
    static boolean has(int w) {
        if (w >>> 24 == 0xce) return (FEATURES & (SHA3 | SHA512)) == (SHA3 | SHA512);
        if ((w & 0xffe08c00) == 0xce608000 || (w & 0xfffffc00) == 0xcec08000) return (FEATURES & SHA512) != 0;
        if ((w & 0xfffffc00) == 0x1e7e0000) return (FEATURES & JSCVT) != 0;
        if ((w & 0x3f200c00) == 0x19000000) return (FEATURES & ILRCPC) != 0;
        return true;
    }

    /** Fresh zero pages, which cost nothing until they are used. */
    static long map(long size) { return mmap(size, 3, MAC ? 0x1002 : 0x22, -1); }
    private static long mmap(long size, int protection, int flags, int fd) {
        try {
            long p = (long) MMAP.invokeExact(0L, size, protection, flags, fd, 0L);
            if (p == -1) throw new IllegalStateException("--native: the system gives no " + ((protection & 4) != 0 ? "executable " : "") + "memory (mmap failed)");
            return p;
        } catch (Throwable t) { throw sneaky(t); }
    }

    /** The same pages at two addresses: one to write and one to run, so that no page is both. */
    record Code(long writable, long runnable) { }

    static Code code(long size) {
        try (Arena a = Arena.ofConfined()) {
            if (MAC) {
                long p = map(size);
                int self = LINKER.defaultLookup().find("mach_task_self_").orElseThrow().reinterpret(4).get(JAVA_INT, 0);
                MemorySegment at = a.allocate(8), x = a.allocate(4), y = a.allocate(4);
                int e = (int) find("mach_vm_remap", FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, JAVA_LONG, JAVA_LONG, JAVA_INT, JAVA_INT, JAVA_LONG, JAVA_INT, ADDRESS, ADDRESS, JAVA_INT))
                        .invokeExact(self, at, size, 0L, 1, self, p, 0, x, y, 1);
                long q = at.get(JAVA_LONG, 0);
                if (e != 0 || (int) find("mprotect", FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_LONG, JAVA_INT)).invokeExact(q, size, 5) != 0)
                    throw new IllegalStateException("--native: the system gives no executable memory");
                return new Code(p, q);
            }
            MethodHandle create = find("memfd_create", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT));
            MemorySegment name = a.allocateFrom("linuccino");
            int fd = (int) create.invokeExact(name, 0x11); // CLOEXEC, EXEC
            if (fd < 0) fd = (int) create.invokeExact(name, 1); // before Linux 6.3
            if (fd < 0 || (int) find("ftruncate", FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_LONG)).invokeExact(fd, size) != 0)
                throw new IllegalStateException("--native: memfd_create failed");
            Code c = new Code(mmap(size, 3, 1, fd), mmap(size, 5, 1, fd));
            int closed = (int) find("close", FunctionDescriptor.of(JAVA_INT, JAVA_INT)).invokeExact(fd);
            return c;
        } catch (Throwable t) { throw sneaky(t); }
    }

    /**
     * flush(start, end): makes new code visible to the instruction fetch. Linux has no call for it, but lets a program do it;
     * macOS is the other way round.
     * It needs no flush itself if it is written before its page is first run: Linux does it when it maps the page.
     */
    static final int[] FLUSH = {
        0xd53b0022, 0x53104c43, 0xd2800084, 0x9ac32083, 0x92400c42, 0x9ac22082, // x3, x2: the lines' sizes, from CTR_EL0
        0xd1000465, 0x8a250005, 0xd50b7b25, 0x8b0300a5, 0xeb0100bf, 0x54ffffa3, 0xd5033b9f, // DC CVAU, each line
        0xd1000445, 0x8a250005, 0xd50b7525, 0x8b0200a5, 0xeb0100bf, 0x54ffffa3, 0xd5033b9f, 0xd5033fdf, 0xd65f03c0}; // IC IVAU

    private static MethodHandle flush;
    /** Before the first {@link #visible}: where FLUSH is. */
    static void flusher(long at) { flush = MAC ? find("sys_icache_invalidate", FunctionDescriptor.ofVoid(JAVA_LONG, JAVA_LONG)) : function(at); }
    static void visible(long at, long size) {
        try { flush.invokeExact(at, MAC ? size : at + size); } catch (Throwable t) { throw sneaky(t); }
    }

    static MethodHandle function(long p) {
        return LINKER.downcallHandle(MemorySegment.ofAddress(p), FunctionDescriptor.ofVoid(JAVA_LONG, JAVA_LONG));
    }
    static RuntimeException sneaky(Throwable t) {
        if (t instanceof Error e) throw e;
        return t instanceof RuntimeException r ? r : new IllegalStateException(t);
    }
}
