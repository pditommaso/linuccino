package linuccino;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import run.endive.runtime.Memory;

/**
 * Host side of unkernel's block driver: read-only image files as /dev/wda, /dev/wdb, ... For {@code run}: the image as
 * /dev/wda, and as /dev/wdb a disk to talk to the guest's init. What that writes at 0 goes to a handler as text; at
 * {@link #SPEC} it reads what to start, after its length. Both have a fixed size, as a snapshot is for every image.
 */
final class Disks {
    private static final int READ = 0, WRITE = 1, FLUSH = 2, F_RO = 1;
    private static final int EIO = -5, ENODEV = -19, EROFS = -30;

    private static final int SPEC = 4096, STATUS_SIZE = 8 << 20;
    private static final long IMAGE_SIZE = 1L << 40;

    private final List<FileChannel> disks = new ArrayList<>();

    private final Consumer<String> status;
    private final byte[] host;

    Disks(List<Path> images) throws IOException { this(images, null, null); }

    /** Without a spec there is no image either: the guest's init waits for a snapshot. */
    Disks(List<Path> images, byte[] spec, Consumer<String> status) throws IOException {
        this.status = status;
        this.host = new byte[SPEC + 4 + (spec == null ? 0 : spec.length)];
        if (spec != null) {
            if (host.length > STATUS_SIZE) throw new IOException("arguments and environment are too long");
            ByteBuffer.wrap(host).order(ByteOrder.LITTLE_ENDIAN).putInt(SPEC, spec.length).put(SPEC + 4, spec);
        }
        for (Path p : images) disks.add(FileChannel.open(p, StandardOpenOption.READ));
    }

    long info(Memory mem, int dev, int info) {
        if (dev >= (status != null ? 2 : disks.size())) return ENODEV;
        mem.writeLong(info, isStatus(dev) ? STATUS_SIZE : status != null ? IMAGE_SIZE : size(dev));
        mem.writeI32(info + 8, isStatus(dev) ? 0 : F_RO);
        mem.writeI32(info + 12, 512);
        return 0;
    }

    /** struct kwblk_req: dev, op (u32), sector, bytes (u64), segments, status (u32), then {addr, len} (u64). */
    long submit(Memory mem, int req) {
        int dev = mem.readInt(req), op = mem.readInt(req + 4), segments = mem.readInt(req + 24);
        long off = mem.readLong(req + 8) * 512, bytes = mem.readLong(req + 16);
        if (isStatus(dev)) {
            for (int i = 0, s = req + 32; i < segments; i++, s += 16) {
                int at = (int) mem.readLong(s), n = (int) mem.readLong(s + 8);
                int from = (int) Math.min(off, host.length);
                if (op == READ) mem.write(at, Arrays.copyOfRange(host, from, from + n), 0, n);
                if (op == WRITE && off == 0) status.accept(new String(mem.readBytes(at, n), StandardCharsets.US_ASCII).trim());
                off += n;
            }
            return 0;
        }
        if (dev >= disks.size() && status == null) return ENODEV;
        if (op == FLUSH) return 0;
        if (op != READ) return EROFS;
        if (status == null && off + bytes > size(dev)) return EIO;
        try {
            for (int i = 0, s = req + 32; i < segments; i++, s += 16) {
                ByteBuffer b = ByteBuffer.allocate((int) mem.readLong(s + 8));
                while (b.hasRemaining() && dev < disks.size() && disks.get(dev).read(b, off + b.position()) >= 0) { }
                if (b.hasRemaining() && status == null) return EIO;
                mem.write((int) mem.readLong(s), b.array(), 0, b.capacity());
                off += b.capacity();
            }
            return 0;
        } catch (IOException e) {
            return EIO;
        }
    }

    private boolean isStatus(int dev) { return status != null && dev == 1; }

    private long size(int dev) {
        try { return disks.get(dev).size() & ~511L; } catch (IOException e) { return 0; }
    }
}
