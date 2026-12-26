package linuccino;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/** Console input queue and output. Waiting for input is also how the kernel idles. */
final class Console {
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition wake = lock.newCondition(), room = lock.newCondition();
    private final OutputStream out;
    private byte[] buf = new byte[4096];
    private int head, len;

    /** Without a terminal: output comes in frames (stream, length, bytes), so stdout and stderr stay apart. */
    private final boolean framed;
    private boolean ready, closed;
    private final byte[] header = new byte[5];
    private int headerLen, frameLeft;

    Console(OutputStream out) {
        this.out = out;
        framed = false;
        ready = true;
    }

    /** For {@code run}: until {@link #ready}, no input is given and output goes to stderr. */
    Console(OutputStream out, boolean framed) {
        this.out = out;
        this.framed = framed;
    }

    /** The program has ended: what the kernel still says is not its output. */
    void close() { closed = true; }

    void ready(InputStream in) {
        ready = true;
        pump(in);
    }

    void pump(InputStream in) {
        Thread.ofPlatform().daemon().name("stdin").start(() -> {
            byte[] b = new byte[4096];
            try {
                for (int n; (n = in.read(b)) >= 0; ) {
                    if (framed) typeEscaped(b, n);
                    else typeKeys(b, n);
                    if (framed) awaitRoom();
                }
            } catch (IOException e) { /* end of input */ }
            if (framed) type(new byte[] {4}, 1);
        });
    }

    /** Ctrl-O is the kernel's SysRq key on this console; twice, it is Ctrl-O. */
    private static final byte SYSRQ = 15;

    private void typeKeys(byte[] b, int n) {
        var keys = new java.io.ByteArrayOutputStream(n + 8);
        for (int i = 0; i < n; i++) {
            keys.write(b[i]);
            if (b[i] == SYSRQ) keys.write(SYSRQ);
        }
        type(keys.toByteArray(), keys.size());
    }

    /** 0x04 ends the input; it, SysRq and the escape itself go as 0x10 and the byte with bit 6 flipped. */
    private void typeEscaped(byte[] b, int n) {
        byte[] e = new byte[2 * n];
        int len = 0;
        for (int i = 0; i < n; i++) {
            boolean special = b[i] == 4 || b[i] == SYSRQ || b[i] == 16;
            if (special) e[len++] = 16;
            e[len++] = (byte) (special ? b[i] ^ 0x40 : b[i]);
        }
        type(e, len);
    }

    /** So that a large input does not pile up here. */
    private void awaitRoom() {
        lock.lock();
        try { while (len > 1 << 16) room.awaitUninterruptibly(); } finally { lock.unlock(); }
    }

    void type(byte[] b, int n) {
        lock.lock();
        try {
            if (len + n > buf.length) {
                byte[] g = new byte[Math.max(buf.length * 2, len + n)];
                for (int i = 0; i < len; i++) g[i] = buf[(head + i) % buf.length];
                buf = g;
                head = 0;
            }
            for (int i = 0; i < n; i++) buf[(head + len + i) % buf.length] = b[i];
            len += n;
            wake.signalAll();
        } finally { lock.unlock(); }
    }

    int available() {
        lock.lock();
        try { return len; } finally { lock.unlock(); }
    }

    byte[] read(int max) {
        lock.lock();
        try {
            byte[] r = new byte[Math.min(max, len)];
            for (int i = 0; i < r.length; i++) r[i] = buf[(head + i) % buf.length];
            head = (head + r.length) % buf.length;
            len -= r.length;
            room.signalAll();
            return r;
        } finally { lock.unlock(); }
    }

    private volatile int interrupts;

    /** Another thread has something for the kernel: ends its sleep. */
    void interrupt(int bits) {
        lock.lock();
        try { interrupts |= bits; wake.signalAll(); } finally { lock.unlock(); }
    }

    int takeInterrupts() {
        if (interrupts == 0) return 0; // asked often; what it misses, it sees the next time
        lock.lock();
        try { int r = interrupts; interrupts = 0; return r; } finally { lock.unlock(); }
    }

    /** Sleep until input or an interrupt arrives or {@code nanos} pass. */
    void idle(long nanos, boolean input) {
        lock.lock();
        try {
            while (nanos > 0 && interrupts == 0 && !(input && len > 0)) nanos = wake.awaitNanos(nanos);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally { lock.unlock(); }
    }

    void write(byte[] b) {
        try {
            if (closed) return;
            if (!ready) {
                for (byte c : b) if (c != '\r' || !framed) System.err.write(c);
                return;
            }
            if (framed) { frames(b); return; }
            out.write(b);
            out.flush();
        } catch (IOException e) { throw new java.io.UncheckedIOException(e); }
    }

    private void frames(byte[] b) throws IOException {
        for (int i = 0; i < b.length; ) {
            if (frameLeft == 0) {
                header[headerLen++] = b[i++];
                if (headerLen < 5) continue;
                headerLen = 0;
                frameLeft = java.nio.ByteBuffer.wrap(header).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(1);
                continue;
            }
            int n = Math.min(frameLeft, b.length - i);
            OutputStream to = header[0] == 2 ? System.err : out;
            to.write(b, i, n);
            to.flush();
            frameLeft -= n;
            i += n;
        }
    }
}
