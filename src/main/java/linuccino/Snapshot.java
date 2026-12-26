package linuccino;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import run.endive.runtime.Memory;

/**
 * A saved machine. The kernel parks every task where its whole state is in the guest's memory, so a snapshot is that memory
 * and the guest's clock. File: magic, MiB of memory, clock, the kernel's banner, then runs of pages: first, count, content.
 */
final class Snapshot {
    private static final int MAGIC = 0x4a4c5331, PAGE = 4096, RUN = 16;

    /** free: address of the kernel's map of free pages, one bit each for the first {@code bits}; nothing reads those pages. */
    static void save(Path file, Memory mem, String kernel, long clock, int free, int bits) throws IOException {
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        int pages = mem.pages() * 16;
        byte[] zero = new byte[PAGE];
        try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp), 1 << 20))) {
            out.writeInt(MAGIC);
            out.writeInt(mem.pages() / 16);
            out.writeLong(clock);
            out.writeUTF(kernel);
            var run = new ByteArrayOutputStream();
            int first = 0;
            for (int p = 0; p <= pages; p++) {
                byte[] b = p == pages || p < bits && (mem.read(free + (p >> 3)) >> (p & 7) & 1) != 0 ? zero : mem.readBytes(p * PAGE, PAGE);
                boolean used = !java.util.Arrays.equals(b, zero);
                if (run.size() > 0 && (!used || run.size() == RUN * PAGE)) {
                    out.writeInt(first);
                    out.writeInt(run.size() / PAGE);
                    run.writeTo(out);
                    run.reset();
                }
                if (!used) continue;
                if (run.size() == 0) first = p;
                run.write(b);
            }
            out.writeInt(-1);
        }
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
    }

    /**
     * Puts the machine into a memory that holds only the module's data, below {@code end}. Returns the clock, or -1 (and leaves
     * the memory alone) if the file is of another kernel or memory size.
     */
    static long load(Path file, Memory mem, String kernel, int end) throws IOException {
        try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file), 1 << 16))) {
            if (in.readInt() != MAGIC || in.readInt() != mem.pages() / 16) return -1;
            long clock = in.readLong();
            if (!in.readUTF().equals(kernel)) return -1;
            mem.fill((byte) 0, 0, end);
            byte[] b = new byte[RUN * PAGE];
            for (int first; (first = in.readInt()) >= 0; ) {
                int n = in.readInt() * PAGE;
                in.readFully(b, 0, n);
                mem.write(first * PAGE, b, 0, n);
            }
            return clock;
        }
    }

    static String text(Memory mem, int at) {
        int n = 0;
        while (mem.read(at + n) != 0) n++;
        return new String(mem.readBytes(at, n), StandardCharsets.UTF_8);
    }
}
