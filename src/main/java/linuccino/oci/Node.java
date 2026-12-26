package linuccino.oci;

import java.util.TreeMap;

/** One file of an image. Names hold raw bytes (ISO-8859-1), so they sort as the format wants. */
final class Node {
    static final int TYPE = 0170000, SYMLINK = 0120000, REGULAR = 0100000, BLOCK = 0060000,
            DIRECTORY = 0040000, CHARACTER = 0020000, FIFO = 0010000;

    int mode, uid, gid, nanos, major, minor;
    long seconds;
    String target;
    TreeMap<String, byte[]> xattrs = new TreeMap<>();
    TreeMap<String, Node> entries;
    /** The layer the file came with. */
    int layer;

    // A regular file's content: whole blocks from {@code block}, the rest at {@code tail} of the tails file.
    long size, tail;
    int block;

    // Set by Erofs.finish.
    Node parent;
    int nid, ino, links;
    byte[] made;

    int type() { return mode & TYPE; }
    boolean isDirectory() { return type() == DIRECTORY; }
}
