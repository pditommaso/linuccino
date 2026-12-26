package linuccino.oci;

import static java.nio.charset.StandardCharsets.ISO_8859_1;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;

/**
 * Writes read-only, uncompressed EROFS images with 4 KiB blocks: the superblock, file content, directories, inodes.
 * What is left of a file behind its last whole block lies with its inode.
 *
 * <p>Ported from go-linux's internal/erofs, Copyright (c) 2026 Masaaki Goshima, MIT licence (LICENSE.go-linux).
 */
final class Erofs implements Closeable {
    private static final int BLOCK = 4096, SLOT = 32, INODE = 64, DIRENT = 12, XATTR_HEADER = 12;
    private static final int MAX_INLINE = BLOCK - INODE;

    private final FileChannel out, tails;
    private final byte[] buffer = new byte[1 << 16];
    private long next = 1, tailSize;

    Erofs(FileChannel out, Path tmp) throws IOException {
        this.out = out;
        tails = FileChannel.open(Files.createTempFile(tmp, "tails", ".part"), StandardOpenOption.READ,
                StandardOpenOption.WRITE, StandardOpenOption.DELETE_ON_CLOSE);
    }

    @Override public void close() throws IOException { tails.close(); }

    /** Stores the content of a regular file, whose extended attributes are set already. */
    void content(Node n, InputStream in, long size) throws IOException {
        long tail = inline(size, xattrs(n).length), whole = size - tail;
        n.size = size;
        n.block = (int) next;
        n.tail = tailSize;
        copy(in, out, next * BLOCK, whole);
        copy(in, tails, tailSize, tail);
        next += blocks(whole);
        tailSize += tail;
    }

    private void copy(InputStream in, FileChannel to, long at, long count) throws IOException {
        while (count > 0) {
            int n = in.read(buffer, 0, (int) Math.min(buffer.length, count));
            if (n < 0) throw new EOFException("a layer ends inside a file");
            write(to, ByteBuffer.wrap(buffer, 0, n), at);
            at += n;
            count -= n;
        }
    }

    private static void write(FileChannel to, ByteBuffer b, long at) throws IOException {
        while (b.hasRemaining()) at += to.write(b, at);
    }

    private static long blocks(long bytes) { return (bytes + BLOCK - 1) / BLOCK; }

    private static int inline(long size, int xattrs) {
        int tail = (int) (size % BLOCK);
        return tail <= MAX_INLINE - xattrs ? tail : 0;
    }

    /** The number of an attribute's name space, or 0 for one the format cannot keep. */
    private static int space(String name) {
        if (name.equals("system.posix_acl_access")) return 2;
        if (name.equals("system.posix_acl_default")) return 3;
        int dot = name.indexOf('.') + 1;
        if (dot == name.length()) return 0;
        return switch (name.substring(0, dot)) { case "user." -> 1; case "trusted." -> 4; case "security." -> 6; default -> 0; };
    }

    /** A file's extended attributes as they follow its inode. */
    private static byte[] xattrs(Node n) throws IOException {
        ByteArrayOutputStream area = new ByteArrayOutputStream();
        for (var e : n.xattrs.entrySet()) {
            int space = space(e.getKey());
            if (space == 0) continue;
            if (area.size() == 0) area.write(new byte[XATTR_HEADER]);
            byte[] name = space == 2 || space == 3 ? new byte[0]
                    : e.getKey().substring(e.getKey().indexOf('.') + 1).getBytes(ISO_8859_1);
            byte[] value = e.getValue();
            if (name.length > 255 || value.length > 0xffff) throw new IOException("extended attribute too long: " + e.getKey());
            area.write(name.length);
            area.write(space);
            area.write(value.length);
            area.write(value.length >> 8);
            area.write(name);
            area.write(value);
            area.write(new byte[-area.size() & 3]);
        }
        if (area.size() > MAX_INLINE) throw new IOException("a file has too many extended attributes");
        return area.toByteArray();
    }

    void finish(Node root, String label) throws IOException {
        List<Node> nodes = new ArrayList<>();
        walk(root, root, nodes);

        // Where each inode goes: with the content that lies with it, inside one block. Slot 0 stays empty.
        long meta = SLOT;
        for (Node n : nodes) {
            long size = switch (n.type()) {
                case Node.DIRECTORY -> directorySize(n);
                case Node.SYMLINK -> n.target.length();
                case Node.REGULAR -> n.size;
                default -> 0;
            };
            int xattrs = xattrs(n).length, need = INODE + xattrs + inline(size, xattrs);
            if (meta % BLOCK + need > BLOCK) meta = blocks(meta) * BLOCK;
            n.nid = (int) (meta / SLOT);
            meta = (meta + need + SLOT - 1) / SLOT * SLOT;
        }

        // Directories and link targets, now that every file has its inode number.
        for (Node n : nodes) {
            if (n.isDirectory()) n.made = directory(n);
            else if (n.type() == Node.SYMLINK) n.made = n.target.getBytes(ISO_8859_1);
            else continue;
            n.size = n.made.length;
            n.block = (int) next;
            int whole = n.made.length - inline(n.size, xattrs(n).length);
            write(out, ByteBuffer.wrap(n.made, 0, whole), next * BLOCK);
            next += blocks(whole);
        }

        long metaBlock = next, total = metaBlock + blocks(meta);
        if (total > 0xffffffffL) throw new IOException("the image is too large");
        ByteBuffer block = ByteBuffer.allocate(BLOCK).order(ByteOrder.LITTLE_ENDIAN);
        long at = 0;
        for (Node n : nodes) {
            long start = (long) n.nid * SLOT;
            for (; start >= at + BLOCK; at += BLOCK) flush(block, metaBlock * BLOCK + at);
            inode(block.position((int) (start - at)), n);
        }
        flush(block, metaBlock * BLOCK + at);

        block.putInt(1024, 0xE0F5E1E2).put(1036, (byte) 12).putShort(1038, (short) root.nid).putLong(1040, nodes.size())
                .putLong(1048, System.currentTimeMillis() / 1000).putInt(1060, (int) total).putInt(1064, (int) metaBlock)
                .put(1088, label.getBytes(ISO_8859_1));
        write(out, block, 0);
    }

    private void flush(ByteBuffer block, long at) throws IOException {
        write(out, block.clear(), at);
        Arrays.fill(block.array(), (byte) 0);
        block.clear();
    }

    private void inode(ByteBuffer b, Node n) throws IOException {
        byte[] xattrs = xattrs(n);
        int inline = inline(n.size, xattrs.length);
        int block = switch (n.type()) {
            case Node.CHARACTER, Node.BLOCK -> n.minor & 0xff | n.major << 8 | (n.minor & ~0xff) << 12;
            default -> n.block;
        };
        b.putShort((short) (1 | (inline > 0 ? 2 : 0) << 1))
                .putShort((short) (xattrs.length == 0 ? 0 : (xattrs.length - XATTR_HEADER) / 4 + 1))
                .putInt(n.mode).putLong(n.size).putInt(block).putInt(n.ino).putInt(n.uid).putInt(n.gid)
                .putLong(n.seconds).putInt(n.nanos).putInt(n.links).putLong(0).putLong(0).put(xattrs);
        if (inline == 0) return;
        if (n.made != null) {
            b.put(n.made, n.made.length - inline, inline);
            return;
        }
        ByteBuffer rest = b.slice(b.position(), inline);
        while (rest.hasRemaining()) {
            if (tails.read(rest, n.tail + rest.position()) < 0) throw new EOFException();
        }
    }

    private static void walk(Node n, Node parent, List<Node> nodes) throws IOException {
        if (n.ino != 0) { // another name of a file
            n.links++;
            return;
        }
        nodes.add(n);
        n.parent = parent;
        n.ino = nodes.size();
        n.links = 1;
        if (!n.isDirectory()) return;
        n.links++;
        for (var e : n.entries.entrySet()) {
            if (e.getKey().length() > 255 || e.getKey().indexOf(0) >= 0) throw new IOException("bad file name " + e.getKey());
            if (e.getValue().isDirectory()) n.links++;
            walk(e.getValue(), n, nodes);
        }
    }

    /** A directory's names split into its blocks. */
    private static List<List<String>> directoryBlocks(Node dir) {
        TreeSet<String> names = new TreeSet<>(dir.entries.keySet());
        names.add(".");
        names.add("..");
        List<List<String>> blocks = new ArrayList<>();
        int used = BLOCK;
        for (String name : names) {
            if (used + DIRENT + name.length() > BLOCK) {
                blocks.add(new ArrayList<>());
                used = 0;
            }
            blocks.getLast().add(name);
            used += DIRENT + name.length();
        }
        return blocks;
    }

    private static long directorySize(Node dir) {
        var blocks = directoryBlocks(dir);
        return (blocks.size() - 1L) * BLOCK + blocks.getLast().stream().mapToInt(s -> DIRENT + s.length()).sum();
    }

    private static byte[] directory(Node dir) {
        ByteBuffer b = ByteBuffer.allocate((int) directorySize(dir)).order(ByteOrder.LITTLE_ENDIAN);
        int start = 0;
        for (List<String> names : directoryBlocks(dir)) {
            int record = start, name = start + DIRENT * names.size();
            for (String s : names) {
                Node n = s.equals(".") ? dir : s.equals("..") ? dir.parent : dir.entries.get(s);
                b.putLong(record, n.nid & 0xffffffffL).putShort(record + 8, (short) (name - start)).put(record + 10, fileType(n));
                b.put(name, s.getBytes(ISO_8859_1));
                record += DIRENT;
                name += s.length();
            }
            start += BLOCK;
        }
        return b.array();
    }

    private static byte fileType(Node n) {
        return (byte) switch (n.type()) {
            case Node.REGULAR -> 1;
            case Node.DIRECTORY -> 2;
            case Node.CHARACTER -> 3;
            case Node.BLOCK -> 4;
            case Node.FIFO -> 5;
            case Node.SYMLINK -> 7;
            default -> 0;
        };
    }
}
