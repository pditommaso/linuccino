package linuccino.net;

import java.io.IOException;
import java.nio.*;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.util.*;

/**
 * Directories of the host for the guest's 9p client (9P2000.L), each for one connection: guest/init mounts them before the
 * program starts, so nothing else in the guest can. Never follows a symbolic link: the guest resolves them, in its own tree.
 * <p>
 * The host's user is shown as root. Another owner that the guest sets is only noted, in an extended attribute of the file.
 */
public final class P9 {
    /** A directory, or one file: then {@code dir} is where it lies, and nothing else there exists for the guest. */
    public static final class Export {
        private final Path dir;
        private final String only;
        private final boolean readOnly;
        private Session owner;

        public Export(Path path, boolean readOnly) throws IOException {
            Path real = path.toRealPath();
            boolean isDir = Files.isDirectory(real);
            this.dir = isDir ? real : real.getParent();
            this.only = isDir ? null : real.getFileName().toString();
            this.readOnly = readOnly;
        }
        public String only() { return only; }
    }

    private static final int PORT = 564, MESSAGE = 128 << 10, HEADER = 7, MAX_FIDS = 1 << 16;
    /** The bits of a mode that the guest may set: a file of the host never becomes setuid or setgid. */
    private static final int MODE = 01777;
    /** What a name counts for, against the room that a quota leaves. */
    private static final int NAME = 4096;
    private static final int EPERM = 1, ENOENT = 2, EIO = 5, EBADF = 9, EACCES = 13, EBUSY = 16, EEXIST = 17, ENOTDIR = 20, EISDIR = 21,
            EINVAL = 22, ENFILE = 23, ENOSPC = 28, EROFS = 30, ENAMETOOLONG = 36, ENOTEMPTY = 39, ELOOP = 40, EOPNOTSUPP = 95, ESTALE = 116;
    private static final String OWNER = "linuccino.owner";
    private static final LinkOption NOFOLLOW = LinkOption.NOFOLLOW_LINKS;

    private static final class Errno extends RuntimeException {
        final int code;
        Errno(int code) { super(null, null, false, false); this.code = code; }
    }

    /** Exports are attached to by their index. quota: the bytes that the guest may add to them, in all; 0: any number. */
    public static void serve(Net net, List<Export> exports, long quota) {
        long[] room = quota > 0 ? new long[] {quota} : null;
        net.service(PORT, () -> new Session(exports, room));
    }

    /** What the guest calls a file: a path below the export, and the open file. */
    private static final class Fid {
        final Export export;
        final int uid;
        String path;
        FileChannel file;
        List<String> names;
        Map<String, Object> seen; // the attributes when it was opened, in case it is deleted

        Fid(Export export, String path, int uid) {
            this.export = export;
            this.path = path;
            this.uid = uid;
        }
    }

    private static final class Session implements Net.Peer {
        private final List<Export> exports;
        /** The bytes that the guest may still add, for all sessions; null: any number. */
        private final long[] room;
        private final Map<Integer, Fid> fids = new HashMap<>();
        private final int me, myGroup;
        private Net.Conn conn;
        private ByteBuffer in = ByteBuffer.allocate(MESSAGE).order(ByteOrder.LITTLE_ENDIAN), out;

        Session(List<Export> exports, long[] room) {
            this.exports = exports;
            this.room = room;
            try {
                Map<String, Object> home = Files.readAttributes(
                        Path.of(Files.exists(Path.of("/proc/self")) ? "/proc/self" : System.getProperty("user.home")), "unix:uid,gid");
                me = (int) home.get("uid");
                myGroup = (int) home.get("gid");
            } catch (IOException e) { throw new java.io.UncheckedIOException(e); }
        }

        @Override public void opened(Net.Conn c) { conn = c; }
        @Override public void eof() { conn.finish(); reset(); }
        @Override public int queued() { return 0; }
        @Override public void reset() {
            for (Fid f : fids.values()) close(f);
            fids.clear();
        }

        @Override public void data(byte[] b, int off, int len) {
            while (len > 0) {
                int want = in.position() < 4 ? 4 : in.getInt(0);
                if (want < 4 || want > MESSAGE) { conn.reset(); return; }
                int n = Math.min(len, want - in.position());
                in.put(b, off, n);
                off += n;
                len -= n;
                if (in.position() < 4 || in.position() < in.getInt(0)) continue;
                if (in.getInt(0) < HEADER) { conn.reset(); return; }
                in.flip().position(HEADER);
                answer();
                in.clear();
            }
        }

        private void answer() {
            int type = in.get(4) & 255;
            short tag = in.getShort(5);
            int error = 0;
            out = ByteBuffer.allocate(type == 116 || type == 40 ? HEADER + 4 + Math.clamp(in.getInt(HEADER + 12), 0, MESSAGE) : 1 << 13)
                    .order(ByteOrder.LITTLE_ENDIAN).position(HEADER);
            try { handle(type); }
            catch (Errno e) { error = e.code; }
            catch (RuntimeException e) { error = EINVAL; } // a malformed request
            catch (IOException e) { error = errno(e); }
            if (error != 0) out.position(HEADER).putInt(error);
            out.putInt(0, out.position()).put(4, (byte) (error != 0 ? 7 : type + 1)).putShort(5, tag);
            conn.write(out.array(), 0, out.position());
        }

        private static int errno(IOException e) {
            if (e instanceof NoSuchFileException) return ENOENT;
            if (e instanceof FileAlreadyExistsException) return EEXIST;
            if (e instanceof DirectoryNotEmptyException) return ENOTEMPTY;
            if (e instanceof AccessDeniedException) return EACCES;
            String m = String.valueOf(e.getMessage());
            for (var x : MESSAGES.entrySet()) if (m.contains(x.getKey())) return x.getValue();
            return EIO;
        }
        private static final Map<String, Integer> MESSAGES = Map.of("not permitted", EPERM, "No space", ENOSPC, "Is a directory", EISDIR,
                "Not a directory", ENOTDIR, "Read-only", EROFS, "name too long", ENAMETOOLONG, "not empty", ENOTEMPTY,
                "Cross-device", 18, "Too many open", ENFILE, "symbolic links", ELOOP);

        // ---- names

        private String string() {
            byte[] b = new byte[in.getShort() & 0xffff];
            in.get(b);
            return new String(b, StandardCharsets.UTF_8);
        }

        private Fid fid() {
            Fid f = fids.get(in.getInt());
            if (f == null) throw new Errno(EBADF);
            return f;
        }

        private static Path path(Fid f) { return path(f.export, f.path); }

        /** The host's path, if no directory on the way has become a link since the guest walked there. */
        private static Path path(Export e, String path) {
            Path p = e.dir;
            if (path.isEmpty()) return p;
            String[] names = path.substring(1).split("/");
            for (int i = 0; i < names.length; i++) {
                p = p.resolve(names[i]);
                if (i < names.length - 1 && Files.isSymbolicLink(p)) throw new Errno(ESTALE);
            }
            return p;
        }

        private static String child(Fid dir, String name) {
            if (name.isEmpty() || name.equals(".") || name.equals("..") || name.indexOf('/') >= 0 || name.indexOf(0) >= 0) throw new Errno(EINVAL);
            if (dir.export.only != null && !name.equals(dir.export.only)) throw new Errno(ENOENT);
            return dir.path + "/" + name;
        }

        /** The same, for a name that is about to be made or taken away. */
        private static String changing(Fid dir, String name) {
            if (dir.export.readOnly) throw new Errno(EROFS);
            if (dir.export.only != null) throw new Errno(EPERM);
            return child(dir, name);
        }

        private static Map<String, Object> stat(Path p) throws IOException { return Files.readAttributes(p, "unix:*", NOFOLLOW); }

        private static Map<String, Object> stat(Fid f) throws IOException {
            try {
                Map<String, Object> a = stat(path(f));
                if (f.seen == null || f.seen.get("ino").equals(a.get("ino"))) return a;
            } catch (NoSuchFileException | Errno e) { if (f.seen == null) throw e; }
            Map<String, Object> a = new HashMap<>(f.seen);
            if (f.file != null) a.put("size", f.file.size());
            a.put("nlink", 0);
            return a;
        }

        private static int mode(Map<String, Object> a) { return (int) a.get("mode"); }
        private static boolean isDir(Map<String, Object> a) { return (mode(a) & 0170000) == 0040000; }
        private static boolean isLink(Map<String, Object> a) { return (mode(a) & 0170000) == 0120000; }

        private void qid(Map<String, Object> a) {
            FileTime t = (FileTime) a.get("lastModifiedTime");
            out.put((byte) (isDir(a) ? 0x80 : isLink(a) ? 2 : 0)).putInt((int) t.to(java.util.concurrent.TimeUnit.MICROSECONDS));
            out.putLong((long) a.get("ino") ^ Long.rotateLeft((long) a.get("dev"), 48));
        }

        private void time(Object t) {
            var i = ((FileTime) t).toInstant();
            out.putLong(i.getEpochSecond()).putLong(i.getNano());
        }

        // ---- quota

        /** Takes room for what the guest adds, or gives back what it takes away (a negative number). */
        private void take(long bytes) {
            if (room == null) return;
            if (bytes > room[0]) throw new Errno(ENOSPC);
            room[0] -= bytes;
        }

        /** Counts the name that was just made, or takes it away again where there is no room for it. */
        private void made(Path p) throws IOException {
            try { take(NAME); }
            catch (Errno e) {
                Files.delete(p);
                throw e;
            }
        }

        /** What goes away with the name p: the name, and the content if it is a file's last one. */
        private static long weight(Path p) {
            try {
                Map<String, Object> a = stat(p);
                return NAME + ((mode(a) & 0170000) == 0100000 && (int) a.get("nlink") == 1 ? (long) a.get("size") : 0);
            } catch (IOException e) { return 0; }
        }

        // ---- owners

        private static UserDefinedFileAttributeView notes(Path p) { return Files.getFileAttributeView(p, UserDefinedFileAttributeView.class, NOFOLLOW); }

        private int[] owner(Path p, Map<String, Object> a) {
            int uid = (int) a.get("uid"), gid = (int) a.get("gid");
            try {
                if (!isLink(a) && notes(p).list().contains(OWNER)) {
                    ByteBuffer b = ByteBuffer.allocate(32);
                    notes(p).read(OWNER, b);
                    String[] w = new String(b.array(), 0, b.position(), StandardCharsets.US_ASCII).split(":");
                    return new int[] {Integer.parseInt(w[0]), Integer.parseInt(w[1])};
                }
            } catch (IOException | RuntimeException e) { /* none, or not ours */ }
            return new int[] {uid == me ? 0 : uid, gid == myGroup ? 0 : gid};
        }

        private void own(Path p, int uid, int gid) throws IOException {
            Map<String, Object> a = stat(p);
            int[] now = owner(p, a);
            if (uid == -1) uid = now[0];
            if (gid == -1) gid = now[1];
            if (now[0] == uid && now[1] == gid || isLink(a)) return;
            notes(p).write(OWNER, ByteBuffer.wrap((uid + ":" + gid).getBytes(StandardCharsets.US_ASCII)));
        }

        // ---- requests

        private void handle(int type) throws IOException {
            switch (type) {
                case 100 -> { // version
                    int size = Math.min(in.getInt(), MESSAGE);
                    reset();
                    byte[] v = (string().startsWith("9P2000.L") ? "9P2000.L" : "unknown").getBytes(StandardCharsets.US_ASCII);
                    out.putInt(size).putShort((short) v.length).put(v);
                }
                case 104 -> { // attach
                    int fid = in.getInt();
                    in.getInt();
                    string();
                    int i = Integer.parseInt(string());
                    Export e = exports.get(i);
                    if (e.owner != null && e.owner != this) throw new Errno(EBUSY);
                    e.owner = this;
                    Fid f = new Fid(e, "", in.getInt());
                    qid(stat(f));
                    put(fid, f);
                }
                case 110 -> walk();
                case 24 -> getattr(fid());
                case 26 -> setattr(fid());
                case 12 -> { // lopen
                    Fid f = fid();
                    open(f, in.getInt());
                    qid(f.seen);
                    out.putInt(0);
                }
                case 14 -> { // lcreate
                    Fid f = fid();
                    String name = string();
                    int flags = in.getInt(), mode = in.getInt(), gid = in.getInt();
                    if (f.file != null || f.names != null) throw new Errno(EBADF);
                    String made = changing(f, name);
                    Path p = path(f.export, made);
                    boolean isNew = !Files.exists(p, NOFOLLOW);
                    if (!isNew && (flags & 0200) != 0) throw new Errno(EEXIST);
                    if (isNew) create(p, mode, f.uid, gid, true);
                    f.path = made;
                    // The mode may not even let the host's user in, but who makes a file may write it.
                    if (isNew) f.file = FileChannel.open(p, StandardOpenOption.READ, StandardOpenOption.WRITE, NOFOLLOW);
                    if (isNew) Files.setAttribute(p, "unix:mode", mode & MODE);
                    if (isNew) f.seen = stat(p);
                    else open(f, flags);
                    qid(f.seen);
                    out.putInt(0);
                }
                case 18 -> { // mknod: plain files only
                    Fid f = fid();
                    Path p = path(f.export, changing(f, string()));
                    int mode = in.getInt();
                    in.getLong();
                    if ((mode & 0170000) != 0100000) throw new Errno(EPERM);
                    create(p, mode, f.uid, in.getInt(), false);
                    qid(stat(p));
                }
                case 72 -> { // mkdir
                    Fid f = fid();
                    Path p = path(f.export, changing(f, string()));
                    int mode = in.getInt();
                    Files.createDirectory(p);
                    made(p);
                    own(p, f.uid, in.getInt());
                    Files.setAttribute(p, "unix:mode", mode & MODE);
                    qid(stat(p));
                }
                case 16 -> { // symlink
                    Fid f = fid();
                    Path p = path(f.export, changing(f, string()));
                    Files.createSymbolicLink(p, Path.of(string()));
                    made(p);
                    qid(stat(p));
                }
                case 22 -> { // readlink
                    byte[] b = Files.readSymbolicLink(path(fid())).toString().getBytes(StandardCharsets.UTF_8);
                    out.putShort((short) b.length).put(b);
                }
                case 70 -> { // link
                    Fid dir = fid(), f = fid();
                    if (dir.export != f.export) throw new Errno(18);
                    Path made = path(dir.export, changing(dir, string())), old = path(f);
                    // link(2) of macOS would follow it, to any file of the host.
                    if (isLink(stat(old))) throw new Errno(EPERM);
                    Files.createLink(made, old);
                    made(made);
                }
                case 74 -> { // renameat
                    Fid from = fid();
                    String old = changing(from, string());
                    Fid to = fid();
                    rename(from.export, old, to, string());
                }
                case 20 -> { // rename
                    Fid f = fid(), to = fid();
                    if (f.path.isEmpty()) throw new Errno(EINVAL);
                    rename(f.export, f.path, to, string());
                }
                case 76 -> { // unlinkat
                    Fid f = fid();
                    delete(path(f.export, changing(f, string())), (in.getInt() & 0x200) != 0);
                }
                case 122 -> { // remove, which also ends the fid
                    int n = in.getInt();
                    Fid f = fids.remove(n);
                    if (f == null) throw new Errno(EBADF);
                    close(f);
                    if (f.path.isEmpty() || f.export.only != null) throw new Errno(EPERM);
                    if (f.export.readOnly) throw new Errno(EROFS);
                    delete(path(f), isDir(stat(f)));
                }
                case 40 -> readdir(fid());
                case 116 -> { // read
                    Fid f = fid();
                    long at = in.getLong();
                    if (f.file == null) throw new Errno(EBADF);
                    out.position(HEADER + 4);
                    while (out.hasRemaining() && f.file.read(out, at + out.position() - HEADER - 4) > 0) { }
                    out.putInt(HEADER, out.position() - HEADER - 4);
                }
                case 118 -> { // write
                    Fid f = fid();
                    long at = in.getLong();
                    int n = in.getInt();
                    if (f.file == null || f.export.readOnly) throw new Errno(EBADF);
                    ByteBuffer b = in.slice(in.position(), n);
                    take(Math.max(0, at + n - f.file.size()));
                    while (b.hasRemaining()) f.file.write(b, at + b.position());
                    out.putInt(n);
                }
                case 50 -> { // fsync
                    Fid f = fid();
                    if (f.file != null) f.file.force(in.getInt() != 0);
                }
                case 120 -> { // clunk
                    Fid f = fids.remove(in.getInt());
                    if (f == null) throw new Errno(EBADF);
                    close(f);
                }
                case 8 -> { // statfs
                    FileStore s = Files.getFileStore(fid().export.dir);
                    long block = 4096;
                    out.putInt(0x01021997).putInt((int) block).putLong(s.getTotalSpace() / block).putLong(s.getUnallocatedSpace() / block);
                    out.putLong(Math.min(s.getUsableSpace(), room == null ? Long.MAX_VALUE : room[0]) / block).putLong(1 << 24).putLong(1 << 24).putLong(0).putInt(255);
                }
                case 52 -> out.put((byte) 0); // lock: the guest's kernel keeps its own, and it is alone
                case 54 -> { // getlock
                    fid();
                    in.get();
                    long start = in.getLong(), length = in.getLong();
                    int pid = in.getInt();
                    byte[] client = string().getBytes(StandardCharsets.UTF_8);
                    out.put((byte) 2).putLong(start).putLong(length).putInt(pid).putShort((short) client.length).put(client);
                }
                case 108 -> { } // flush: every request is answered before the next
                default -> throw new Errno(EOPNOTSUPP); // extended attributes among them
            }
        }

        private void put(int n, Fid f) {
            if (fids.size() >= MAX_FIDS) throw new Errno(ENFILE);
            Fid old = fids.put(n, f);
            if (old != null) close(old);
        }

        private static void close(Fid f) {
            try { if (f.file != null) f.file.close(); } catch (IOException e) { /* nothing to tell */ }
            f.file = null;
        }

        private void walk() throws IOException {
            Fid f = fid();
            int to = in.getInt(), n = in.getShort(), done = 0;
            Fid at = new Fid(f.export, f.path, f.uid);
            out.putShort((short) 0);
            for (; done < n && done < 16; done++) {
                String name = string();
                try {
                    at.path = name.equals("..") ? at.path.substring(0, Math.max(0, at.path.lastIndexOf('/'))) : child(at, name);
                    qid(stat(path(at)));
                } catch (IOException | Errno e) {
                    if (done == 0) throw e;
                    break;
                }
            }
            out.putShort(HEADER, (short) done);
            if (done == n) put(to, at);
        }

        private void getattr(Fid f) throws IOException {
            Map<String, Object> a = stat(f);
            int[] owner = a.get("nlink").equals(0) ? new int[2] : owner(path(f), a);
            long size = (long) a.get("size");
            out.putLong(0x7ff);
            qid(a);
            out.putInt(mode(a)).putInt(owner[0]).putInt(owner[1]).putLong((int) a.get("nlink")).putLong(0).putLong(size);
            out.putLong(4096).putLong((size + 511) / 512);
            time(a.get("lastAccessTime"));
            time(a.get("lastModifiedTime"));
            time(a.get("ctime"));
            for (int i = 0; i < 4; i++) out.putLong(0);
        }

        private void setattr(Fid f) throws IOException {
            if (f.export.readOnly) throw new Errno(EROFS);
            if (f.path.isEmpty() && f.export.only != null) throw new Errno(EPERM); // the directory that the one file lies in
            int valid = in.getInt(), mode = in.getInt(), uid = in.getInt(), gid = in.getInt();
            long size = in.getLong();
            FileTime atime = FileTime.from(java.time.Instant.ofEpochSecond(in.getLong(), in.getLong()));
            FileTime mtime = FileTime.from(java.time.Instant.ofEpochSecond(in.getLong(), in.getLong()));
            if ((valid & 8) != 0) {
                FileChannel c = f.file != null ? f.file : null;
                if (c != null) resize(c, size);
                else {
                    Path p = path(f);
                    if ((mode(stat(p)) & 0170000) != 0100000) throw new Errno(EINVAL);
                    try (FileChannel w = FileChannel.open(p, StandardOpenOption.WRITE, NOFOLLOW)) { resize(w, size); }
                }
            }
            if ((valid & ~8) == 0) return;
            Path p = path(f);
            Map<String, Object> a = stat(p);
            if (f.seen != null && !f.seen.get("ino").equals(a.get("ino"))) return; // deleted: nobody can tell
            if ((valid & 6) != 0) own(p, (valid & 2) != 0 ? uid : -1, (valid & 4) != 0 ? gid : -1);
            if ((valid & 1) != 0 && !isLink(a)) Files.setAttribute(p, "unix:mode", mode & MODE);
            FileTime now = FileTime.from(java.time.Instant.now());
            if ((valid & 48) != 0) Files.getFileAttributeView(p, BasicFileAttributeView.class, NOFOLLOW).setTimes(
                    (valid & 32) == 0 ? null : (valid & 256) != 0 ? mtime : now, (valid & 16) == 0 ? null : (valid & 128) != 0 ? atime : now, null);
        }

        private void resize(FileChannel c, long size) throws IOException {
            take(size - c.size());
            if (size > c.size()) c.write(ByteBuffer.allocate(1), size - 1);
            else c.truncate(size);
        }

        private void open(Fid f, int flags) throws IOException {
            Path p = path(f);
            Map<String, Object> a = stat(p);
            if (f.file != null) throw new Errno(EBADF);
            boolean write = (flags & 3) != 0;
            if (isDir(a)) {
                if (write) throw new Errno(EISDIR);
                f.names = List.of();
            } else {
                if ((mode(a) & 0170000) != 0100000) throw new Errno(isLink(a) ? ELOOP : EPERM); // no pipes or devices of the host
                if ((write || (flags & 01000) != 0) && f.export.readOnly) throw new Errno(EROFS);
                Set<OpenOption> how = new HashSet<>(Set.of(NOFOLLOW));
                if ((flags & 3) != 1) how.add(StandardOpenOption.READ);
                if (write || (flags & 01000) != 0) how.add(StandardOpenOption.WRITE);
                f.file = FileChannel.open(p, how);
                if ((flags & 01000) != 0) resize(f.file, 0);
            }
            f.seen = stat(p);
        }

        private void create(Path p, int mode, int uid, int gid, boolean modeLater) throws IOException {
            FileChannel.open(p, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).close();
            made(p);
            own(p, uid, gid);
            if (!modeLater) Files.setAttribute(p, "unix:mode", mode & MODE);
        }

        private void delete(Path p, boolean dir) throws IOException {
            boolean is = isDir(stat(p));
            if (is != dir) throw new Errno(is ? EISDIR : ENOTDIR);
            long gone = weight(p);
            Files.delete(p);
            take(-gone);
        }

        private void rename(Export e, String old, Fid dir, String name) throws IOException {
            if (dir.export != e) throw new Errno(18);
            String made = changing(dir, name);
            long gone = Files.exists(path(e, made), NOFOLLOW) ? weight(path(e, made)) : 0; // what it replaces
            Files.move(path(e, old), path(e, made), StandardCopyOption.ATOMIC_MOVE);
            take(-gone);
            for (Fid f : fids.values())
                if (f.export == e && (f.path.equals(old) || f.path.startsWith(old + "/"))) f.path = made + f.path.substring(old.length());
        }

        private void readdir(Fid f) throws IOException {
            long from = in.getLong();
            if (f.names == null) throw new Errno(EBADF);
            Path dir = path(f);
            if (!isDir(stat(dir))) throw new Errno(ESTALE); // by now it may be a link
            if (from == 0) { // the whole list, so that changes meanwhile do not move the offsets
                List<String> names = new ArrayList<>(List.of(".", ".."));
                if (f.export.only != null) names.add(f.export.only);
                else try (DirectoryStream<Path> s = Files.newDirectoryStream(dir)) {
                    for (Path p : s) names.add(p.getFileName().toString());
                } catch (DirectoryIteratorException e) { throw e.getCause(); }
                f.names = names;
            }
            out.position(HEADER + 4);
            for (int i = (int) from; i < f.names.size(); i++) {
                byte[] name = f.names.get(i).getBytes(StandardCharsets.UTF_8);
                if (out.remaining() < 24 + name.length) break;
                Map<String, Object> a;
                try { a = stat(i < 2 ? dir : dir.resolve(f.names.get(i))); } catch (IOException e) { continue; } // gone
                qid(a);
                out.putLong(i + 1).put((byte) (mode(a) >> 12 & 15)).putShort((short) name.length).put(name);
            }
            out.putInt(HEADER, out.position() - HEADER - 4);
        }
    }
}
