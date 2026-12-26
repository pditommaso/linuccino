package linuccino.oci;

import static java.nio.charset.StandardCharsets.ISO_8859_1;

import java.io.*;
import java.util.*;

/** Reads tar archives: ustar, pax and GNU long names. Extended attributes stay bytes, which libraries lose. */
final class Tar {
    static final class Entry {
        String name, link;
        char type;
        int mode, uid, gid, major, minor, nanos;
        long size, seconds;
        final TreeMap<String, byte[]> xattrs = new TreeMap<>();
    }

    private static final int MAX_META = 16 << 20;
    private final InputStream in;
    private final byte[] h = new byte[512];
    private long left; // of the current entry: content, then padding
    private int padding;

    Tar(InputStream in) { this.in = in; }

    /** The content of the current entry. */
    InputStream content() {
        return new InputStream() {
            @Override public int read() throws IOException {
                byte[] b = new byte[1];
                return read(b, 0, 1) < 0 ? -1 : b[0] & 255;
            }
            @Override public int read(byte[] b, int off, int len) throws IOException {
                if (left == 0) return -1;
                int n = in.read(b, off, (int) Math.min(len, left));
                if (n < 0) throw new EOFException("the archive is cut short");
                left -= n;
                return n;
            }
        };
    }

    Entry next() throws IOException {
        Map<String, byte[]> pax = new HashMap<>();
        String longName = null, longLink = null;
        while (true) {
            in.skipNBytes(left + padding);
            left = padding = 0;
            int n = in.readNBytes(h, 0, 512);
            if (n == 0) return null;
            if (n < 512) throw new EOFException("the archive is cut short");
            boolean empty = true;
            for (byte b : h) empty &= b == 0;
            if (empty) return null;
            Entry e = new Entry();
            e.type = (char) h[156];
            size(number(124, 12));
            switch (e.type) {
                case 'x' -> { records(meta(), pax); continue; }
                case 'g' -> { meta(); continue; }
                case 'L' -> { longName = string(meta()); continue; }
                case 'K' -> { longLink = string(meta()); continue; }
                default -> { }
            }
            boolean ustar = new String(h, 257, 6, ISO_8859_1).equals("ustar\0");
            String prefix = ustar ? text(345, 155) : "";
            e.name = longName != null ? longName : prefix.isEmpty() ? text(0, 100) : prefix + "/" + text(0, 100);
            e.link = longLink != null ? longLink : text(157, 100);
            e.mode = (int) number(100, 8);
            e.uid = (int) number(108, 8);
            e.gid = (int) number(116, 8);
            e.seconds = number(136, 12);
            e.major = (int) number(329, 8);
            e.minor = (int) number(337, 8);
            for (var r : pax.entrySet()) {
                String value = new String(r.getValue(), ISO_8859_1), key = r.getKey();
                if (key.startsWith("GNU.sparse.")) throw new IOException(e.name + ": sparse files are not supported");
                if (key.startsWith("SCHILY.xattr.")) e.xattrs.put(key.substring(13), r.getValue());
                if (value.isEmpty()) continue;
                switch (key) {
                    case "path" -> e.name = value;
                    case "linkpath" -> e.link = value;
                    case "size" -> size(Long.parseLong(value));
                    case "uid" -> e.uid = (int) Long.parseLong(value);
                    case "gid" -> e.gid = (int) Long.parseLong(value);
                    case "mtime" -> {
                        var t = new java.math.BigDecimal(value);
                        var whole = t.setScale(0, java.math.RoundingMode.FLOOR);
                        e.seconds = whole.longValue();
                        e.nanos = t.subtract(whole).movePointRight(9).intValue();
                    }
                    default -> { }
                }
            }
            if (e.type == 0 || e.type == '7') e.type = '0';
            if (e.type == '0' && e.name.endsWith("/")) e.type = '5';
            if (e.type >= '1' && e.type <= '6') size(0);
            e.size = left;
            return e;
        }
    }

    private void size(long size) throws IOException {
        if (size < 0) throw new IOException("a file of negative size");
        left = size;
        padding = (int) (-size & 511);
    }

    private byte[] meta() throws IOException {
        if (left > MAX_META) throw new IOException("an oversized archive header");
        byte[] b = in.readNBytes((int) left);
        if (b.length < left) throw new EOFException("the archive is cut short");
        left = 0;
        return b;
    }

    /** "LENGTH KEY=VALUE\n", where LENGTH counts the whole record. */
    private static void records(byte[] b, Map<String, byte[]> into) throws IOException {
        for (int at = 0; at < b.length; ) {
            int space = at;
            while (space < b.length && b[space] != ' ') space++;
            int end = at + Integer.parseInt(new String(b, at, space - at, ISO_8859_1)), equals = space;
            if (end > b.length || end <= space) throw new IOException("a bad pax record");
            while (equals < end && b[equals] != '=') equals++;
            if (equals == end) throw new IOException("a bad pax record");
            into.put(new String(b, space + 1, equals - space - 1, ISO_8859_1), Arrays.copyOfRange(b, equals + 1, end - 1));
            at = end;
        }
    }

    private String text(int at, int length) { return string(Arrays.copyOfRange(h, at, at + length)); }

    private static String string(byte[] b) {
        int n = 0;
        while (n < b.length && b[n] != 0) n++;
        return new String(b, 0, n, ISO_8859_1);
    }

    private long number(int at, int length) {
        if ((h[at] & 0x80) != 0) { // base 256
            long v = (h[at] & 0x40) != 0 ? -1 : 0;
            for (int i = 0; i < length; i++) v = v << 8 | (i == 0 && v == 0 ? h[at] & 0x3f : h[at + i] & 255);
            return v;
        }
        String s = text(at, length).trim();
        return s.isEmpty() ? 0 : Long.parseLong(s, 8);
    }
}
