package linuccino.oci;

import java.io.*;
import java.util.*;

/**
 * Merges an image's layers into one file tree. Nothing is unpacked on the host.
 *
 * <p>Ported from go-linux's internal/rootfs, Copyright (c) 2026 Masaaki Goshima, MIT licence (LICENSE.go-linux).
 */
final class Tree {
    private static final String WHITEOUT = ".wh.", OPAQUE = ".wh..wh..opq";
    private static final int MAX_LINKS = 40;

    private final Erofs out;
    private int layer;
    final Node root = directory();

    Tree(Erofs out) { this.out = out; }

    private Node directory() {
        Node n = new Node();
        n.mode = Node.DIRECTORY | 0755;
        n.entries = new TreeMap<>();
        n.layer = layer;
        // Without a time of its own, as Go has it.
        n.seconds = -62135596800L;
        return n;
    }

    void apply(InputStream layerTar) throws IOException {
        layer++;
        Tar tar = new Tar(layerTar);
        for (Tar.Entry e; (e = tar.next()) != null; ) apply(e, tar);
    }

    private void apply(Tar.Entry e, Tar tar) throws IOException {
        List<String> names = components(e.name);
        if (names.isEmpty()) {
            if (e.type == '5') meta(root, e, Node.DIRECTORY);
            return;
        }
        Node dir = lookup(names.subList(0, names.size() - 1));
        String name = names.getLast();
        if (name.equals(OPAQUE)) {
            hideBelow(dir);
            return;
        }
        if (name.startsWith(WHITEOUT)) {
            Node gone = dir.entries.get(name.substring(WHITEOUT.length()));
            if (gone != null && gone.layer < layer) dir.entries.remove(name.substring(WHITEOUT.length()));
            return;
        }
        Node n = switch (e.type) {
            case '0' -> {
                Node f = meta(new Node(), e, Node.REGULAR);
                out.content(f, tar.content(), e.size);
                yield f;
            }
            case '1' -> {
                List<String> to = components(e.link);
                Node f = to.isEmpty() ? null : lookup(to.subList(0, to.size() - 1)).entries.get(to.getLast());
                if (f == null || f.isDirectory()) throw new IOException(e.name + ": no file " + e.link + " to link to");
                yield f;
            }
            case '2' -> {
                Node f = meta(new Node(), e, Node.SYMLINK);
                f.target = e.link;
                yield f;
            }
            case '3', '4' -> {
                Node f = meta(new Node(), e, e.type == '3' ? Node.CHARACTER : Node.BLOCK);
                f.major = e.major;
                f.minor = e.minor;
                yield f;
            }
            case '5' -> { // a directory of the layers below keeps what it has
                Node d = dir.entries.get(name);
                yield meta(d != null && d.isDirectory() ? d : directory(), e, Node.DIRECTORY);
            }
            case '6' -> meta(new Node(), e, Node.FIFO);
            default -> throw new IOException(e.name + ": an archive entry of unknown type " + e.type);
        };
        dir.entries.put(name, n);
    }

    private Node meta(Node n, Tar.Entry e, int type) {
        n.mode = type | e.mode & 07777;
        n.uid = e.uid;
        n.gid = e.gid;
        n.seconds = e.seconds;
        n.nanos = e.nanos;
        n.xattrs = e.xattrs;
        n.layer = layer;
        return n;
    }

    private static List<String> components(String path) throws IOException {
        List<String> parts = parts(path);
        if (parts.contains("..")) throw new IOException("a path leaves the root: " + path);
        return parts;
    }

    private static List<String> parts(String path) {
        return Arrays.stream(path.split("/")).filter(s -> !s.isEmpty() && !s.equals(".")).toList();
    }

    /** The directory the names lead to, made where missing. Symbolic links are followed inside the tree. */
    private Node lookup(List<String> names) throws IOException {
        Deque<String> todo = new ArrayDeque<>(names);
        List<Node> path = new ArrayList<>(List.of(root));
        for (int links = 0; !todo.isEmpty(); ) {
            String name = todo.pop();
            if (name.equals("..")) {
                if (path.size() > 1) path.removeLast();
                continue;
            }
            Node dir = path.getLast(), next = dir.entries.get(name);
            if (next != null && next.type() == Node.SYMLINK) {
                if (++links > MAX_LINKS) throw new IOException("too many symbolic links in a path");
                if (next.target.startsWith("/")) path.subList(1, path.size()).clear();
                parts(next.target).reversed().forEach(todo::push);
                continue;
            }
            if (next == null || !next.isDirectory()) dir.entries.put(name, next = directory());
            path.add(next);
        }
        return path.getLast();
    }

    /** Removes what the layers below put in a directory. */
    private void hideBelow(Node dir) {
        dir.entries.values().removeIf(n -> n.layer < layer);
        for (Node n : dir.entries.values()) if (n.isDirectory()) hideBelow(n);
    }
}
