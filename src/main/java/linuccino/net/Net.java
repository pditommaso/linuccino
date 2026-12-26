package linuccino.net;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.locks.*;
import java.util.function.Supplier;

/**
 * The far end of the guest's Ethernet card: a small TCP/IP stack that turns what the guest sends into host sockets, so nothing
 * on the host needs configuring. The guest is 10.0.2.15; 10.0.2.2 is its gateway and offers the host's services to it (files,
 * see {@link P9}); 10.0.2.3 answers DNS with what the host resolves. IPv4 only. The link loses nothing, except a frame the
 * guest has no memory for, so there is a timer to send again but no congestion control.
 */
public final class Net {
    /** What a guest's connection leads to. All calls hold {@link #lock}. */
    interface Peer {
        /** The guest's end is established. */
        void opened(Conn c);
        void data(byte[] b, int off, int len);
        /** The guest sends no more. */
        void eof();
        /** The connection is gone. */
        void reset();
        /** Bytes taken from the guest and not passed on yet. */
        int queued();
    }

    public static final byte[] MAC = {0x52, 0x54, 0, 0x12, 0x34, 0x56};
    private static final byte[] HOST_MAC = {0x52, 0x55, 10, 0, 2, 2};
    private static final int GUEST = 0x0a00020f, GATEWAY = 0x0a000202, DNS = 0x0a000203;
    private static final int ETH = 14, IP = 20, L4 = ETH + IP, TCP = 20, UDP = 8;
    /** guest/init gives the card this MTU: larger costs less, but the guest must find that much memory in one piece. */
    private static final int MTU = 16000;
    private static final int FIN = 1, SYN = 2, RST = 4, PSH = 8, ACK = 16;
    private static final int BUFFER = 1 << 20, SCALE = 7, MAX_CONNS = 1024, MAX_FLOWS = 256, MAX_FRAMES = 4096;

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition space = lock.newCondition();
    private final Runnable interrupt;
    private final boolean outside;
    private final ArrayDeque<byte[]> toGuest = new ArrayDeque<>();
    private final Map<Long, Conn> conns = new HashMap<>();
    private final Map<Integer, Flow> flows = new HashMap<>();
    private final Map<Integer, Supplier<Peer>> services = new HashMap<>();
    private final Random random = new java.security.SecureRandom();
    private boolean timer;
    private int id, nextPort = 49152;

    /** interrupt: a frame waits for the guest; any thread may call it. Without {@code outside}, only services answer. */
    public Net(boolean outside, Runnable interrupt) {
        this.outside = outside;
        this.interrupt = interrupt;
    }

    void service(int port, Supplier<Peer> peer) { services.put(port, peer); }

    /** Connections to a port of the host go to the guest's. */
    public void publish(InetSocketAddress at, int guestPort) throws IOException {
        ServerSocket server = new ServerSocket();
        server.setReuseAddress(true);
        try { server.bind(at); }
        catch (IOException e) { server.close(); throw new IOException("port " + at.getPort() + ": " + e.getMessage()); }
        Thread.startVirtualThread(() -> {
            while (true) {
                try {
                    Socket s = server.accept();
                    lock.lock();
                    try {
                        if (conns.size() >= MAX_CONNS) { s.close(); continue; }
                        do nextPort = nextPort == 65535 ? 49152 : nextPort + 1; while (conns.containsKey(key(GATEWAY, nextPort, guestPort)));
                        Conn c = new Conn(GATEWAY, nextPort, guestPort);
                        c.peer = new SocketPeer(c, s);
                        c.state = State.SYN_SENT;
                        c.segment(SYN, 0, 0);
                    } finally { lock.unlock(); }
                } catch (IOException e) { return; }
            }
        });
    }

    // ---- frames

    /** A frame from the guest. */
    public void send(byte[] f) {
        lock.lock();
        try { receive(ByteBuffer.wrap(f)); }
        catch (IndexOutOfBoundsException | IllegalArgumentException e) { /* malformed: dropped */ }
        finally { lock.unlock(); }
    }

    /** The length of the next frame for the guest, 0 if there is none. */
    public int nextLength() {
        lock.lock();
        try { return toGuest.isEmpty() ? 0 : toGuest.peek().length; } finally { lock.unlock(); }
    }

    public byte[] next() {
        lock.lock();
        try { return toGuest.poll(); } finally { lock.unlock(); }
    }

    private void emit(ByteBuffer f) {
        toGuest.add(f.array());
        if (toGuest.size() == 1) interrupt.run();
    }

    private void receive(ByteBuffer f) {
        int type = f.getShort(12) & 0xffff;
        if (type == 0x0806 && f.getShort(ETH + 6) == 1 && f.getInt(ETH + 24) != GUEST) { // ARP: every address is here
            ByteBuffer r = ByteBuffer.allocate(42);
            r.put(0, f.array(), 6, 6).put(6, HOST_MAC).putShort(12, (short) 0x0806);
            r.put(ETH, f.array(), ETH, 6).putShort(ETH + 6, (short) 2).put(ETH + 8, HOST_MAC).putInt(ETH + 14, f.getInt(ETH + 24));
            r.put(ETH + 18, f.array(), ETH + 8, 10);
            emit(r);
        }
        if (type != 0x0800 || f.getInt(ETH + 12) != GUEST || (f.getShort(ETH + 6) & 0x3fff) != 0) return; // fragments: not handled
        int at = ETH + (f.get(ETH) & 15) * 4, end = ETH + (f.getShort(ETH + 2) & 0xffff), to = f.getInt(ETH + 16);
        if (end > f.capacity() || at > end) return;
        switch (f.get(ETH + 9)) {
            case 1 -> { // ping, of the gateway only
                if (to != GATEWAY && to != DNS || f.get(at) != 8) return;
                ByteBuffer r = packet(1, to, end - at);
                r.put(L4, f.array(), at, end - at).put(L4, (byte) 0).putShort(L4 + 2, (short) 0);
                r.putShort(L4 + 2, checksum(r, L4, r.capacity()));
                emit(r);
            }
            case 6 -> tcp(f, at, end, to);
            case 17 -> udp(f, at, end, to);
            default -> { }
        }
    }

    private ByteBuffer packet(int protocol, int from, int length) {
        ByteBuffer r = ByteBuffer.allocate(L4 + length);
        r.put(0, MAC).put(6, HOST_MAC).putShort(12, (short) 0x0800);
        r.putShort(ETH, (short) 0x4500).putShort(ETH + 2, (short) (IP + length)).putShort(ETH + 4, (short) id++);
        r.put(ETH + 8, (byte) 64).put(ETH + 9, (byte) protocol).putInt(ETH + 12, from).putInt(ETH + 16, GUEST);
        r.putShort(ETH + 10, checksum(r, ETH, L4)); // the guest's card does not check TCP's and UDP's
        return r;
    }

    private static short checksum(ByteBuffer b, int from, int to) {
        int sum = 0;
        for (int i = from; i < to; i += 2) sum += (b.get(i) & 255) << 8 | (i + 1 < to ? b.get(i + 1) & 255 : 0);
        while (sum >>> 16 != 0) sum = (sum & 0xffff) + (sum >>> 16);
        return (short) ~sum;
    }

    /** The host's address for one the guest names, or null if it may not go there: the host's loopback above all. */
    private InetAddress allowed(int ip) {
        if (!outside || ip >>> 8 == GUEST >>> 8 || ip == -1) return null;
        InetAddress a = address(ip);
        return ip >>> 24 == 0 || a.isLoopbackAddress() || a.isMulticastAddress() ? null : a;
    }

    private static InetAddress address(int ip) {
        try { return InetAddress.getByAddress(ByteBuffer.allocate(4).putInt(ip).array()); }
        catch (UnknownHostException e) { throw new IllegalStateException(e); }
    }

    // ---- TCP

    private enum State { CONNECTING, SYN_SENT, SYN_RECEIVED, OPEN, GONE }

    private static long key(int ip, int port, int guestPort) { return (long) ip << 32 | (long) port << 16 | guestPort; }

    private void tcp(ByteBuffer f, int at, int end, int to) {
        int guestPort = f.getShort(at) & 0xffff, port = f.getShort(at + 2) & 0xffff;
        int seq = f.getInt(at + 4), ack = f.getInt(at + 8), flags = f.get(at + 13), window = f.getShort(at + 14) & 0xffff;
        int data = at + ((f.get(at + 12) & 0xf0) >> 2);
        Conn c = conns.get(key(to, port, guestPort));
        if (c != null) { c.receive(f, at, data, end, seq, ack, flags, window); return; }
        if ((flags & RST) != 0) return;
        Supplier<Peer> service = to == GATEWAY ? services.get(port) : null;
        InetAddress remote = service == null ? allowed(to) : null;
        if ((flags & (SYN | ACK)) != SYN || service == null && remote == null || conns.size() >= MAX_CONNS) {
            ByteBuffer r = packet(6, to, TCP); // refused
            r.putShort(L4, (short) port).putShort(L4 + 2, (short) guestPort).putInt(L4 + 4, (flags & ACK) != 0 ? ack : 0);
            r.putInt(L4 + 8, seq + end - data + ((flags & SYN) != 0 ? 1 : 0)).put(L4 + 12, (byte) 0x50).put(L4 + 13, (byte) (RST | ACK));
            emit(r);
            return;
        }
        c = new Conn(to, port, guestPort);
        c.options(f, at, data);
        c.received = seq + 1;
        c.window = window;
        if (service != null) {
            c.peer = service.get();
            c.accept();
        } else {
            SocketPeer p = new SocketPeer(c, new Socket());
            c.peer = p;
            Thread.startVirtualThread(() -> p.connect(new InetSocketAddress(remote, port)));
        }
    }

    /** Sends again what the guest did not acknowledge for a second. */
    private void tick() {
        while (true) {
            try { Thread.sleep(500); } catch (InterruptedException e) { return; }
            lock.lock();
            try {
                for (Conn c : List.copyOf(conns.values())) c.tick();
                if (conns.isEmpty()) { timer = false; return; }
            } finally { lock.unlock(); }
        }
    }

    final class Conn {
        private final int ip, port, guestPort;
        private State state = State.CONNECTING;
        private Peer peer;
        /** Sequence numbers: the first byte not acknowledged, the next to send, the first never sent. */
        private int una, next, unsent;
        /** What the guest may send next, and what it was told last. */
        private int received, told, toldWindow;
        private int window, scale, mss = 536;
        /** Bytes from {@code una} on, in a ring. */
        private byte[] buffer = new byte[1 << 14];
        private int head, size;
        private boolean finQueued, finAcked, guestFin;
        private long progress = System.nanoTime();
        private int retries;

        Conn(int ip, int port, int guestPort) {
            this.ip = ip;
            this.port = port;
            this.guestPort = guestPort;
            una = next = unsent = random.nextInt();
            conns.put(key(ip, port, guestPort), this);
            if (!timer) Thread.startVirtualThread(Net.this::tick);
            timer = true;
        }

        private void options(ByteBuffer f, int at, int data) {
            for (int o = at + TCP; o < data && f.get(o) != 0; o += f.get(o) == 1 ? 1 : Math.max(2, f.get(o + 1))) {
                if (f.get(o) == 2) mss = Math.min(f.getShort(o + 2) & 0xffff, MTU - IP - TCP);
                if (f.get(o) == 3) scale = Math.min(14, f.get(o + 2));
            }
        }

        private void accept() {
            state = State.SYN_RECEIVED;
            segment(SYN | ACK, 0, 0);
        }

        /** Sends {@code n} bytes from {@code from} on in the buffer; for a SYN, the options. */
        private void segment(int flags, int from, int n) {
            boolean syn = (flags & SYN) != 0;
            int head = syn ? TCP + 8 : TCP;
            ByteBuffer r = packet(6, ip, head + n);
            int free = Math.max(0, BUFFER - peer.queued());
            told = received;
            toldWindow = syn ? 65535 : free >> SCALE << SCALE;
            r.putShort(L4, (short) port).putShort(L4 + 2, (short) guestPort).putInt(L4 + 4, next).putInt(L4 + 8, received);
            r.put(L4 + 12, (byte) (head << 2)).put(L4 + 13, (byte) flags).putShort(L4 + 14, (short) (syn ? 65535 : free >> SCALE));
            if (syn) r.putInt(L4 + TCP, 2 << 24 | 4 << 16 | MTU - IP - TCP).putInt(L4 + TCP + 4, 1 << 24 | 3 << 16 | 3 << 8 | SCALE);
            if (n > 0) copy(from, r.array(), L4 + head, n);
            next += n + (syn || (flags & FIN) != 0 ? 1 : 0);
            if (next - unsent > 0) unsent = next;
            emit(r);
        }

        private void copy(int from, byte[] to, int at, int n) {
            int start = head + from & buffer.length - 1, first = Math.min(n, buffer.length - start);
            System.arraycopy(buffer, start, to, at, first);
            System.arraycopy(buffer, 0, to, at + first, n - first);
        }

        /** Queues bytes for the guest. */
        void write(byte[] b, int off, int n) {
            if (state == State.GONE) return;
            if (size + n > buffer.length) {
                byte[] g = new byte[Integer.highestOneBit(size + n - 1) << 1];
                copy(0, g, 0, size);
                buffer = g;
                head = 0;
            }
            int start = head + size & buffer.length - 1, first = Math.min(n, buffer.length - start);
            System.arraycopy(b, off, buffer, start, first);
            System.arraycopy(b, off + first, buffer, 0, n - first);
            size += n;
            pump();
        }

        void finish() {
            finQueued = true;
            pump();
        }

        private void pump() {
            if (state != State.OPEN) return;
            for (int sent; (sent = next - una) <= size; ) {
                int n = Math.min(Math.min(size - sent, window - sent), mss);
                if (n > 0) segment(ACK | PSH, sent, n);
                else {
                    if (sent == size && finQueued && !finAcked) segment(ACK | FIN, 0, 0);
                    return;
                }
            }
        }

        private void acknowledge() { if (state == State.OPEN) segment(ACK, 0, 0); }

        /** After the peer passed bytes on: opens a window that had become small. */
        private void drained() {
            if (toldWindow - (received - told) < BUFFER / 4 && BUFFER - peer.queued() >= BUFFER / 2) acknowledge();
        }

        private void receive(ByteBuffer f, int at, int data, int end, int seq, int ack, int flags, int window) {
            retries = 0;
            if ((flags & RST) != 0) { gone(); return; }
            if (state == State.CONNECTING) return; // SYN again, while the host connects
            if (state == State.SYN_SENT) {
                if ((flags & (SYN | ACK)) != (SYN | ACK) || ack != unsent) return;
                options(f, at, data);
                received = seq + 1;
                una = next = ack;
                this.window = window;
                state = State.OPEN;
                acknowledge();
                peer.opened(this);
                return;
            }
            if ((flags & SYN) != 0) { // our answer was lost
                if (state == State.SYN_RECEIVED) { next = una; segment(SYN | ACK, 0, 0); } else acknowledge();
                return;
            }
            if ((flags & ACK) == 0) return;
            int n = ack - una;
            if (n > 0 && unsent - ack >= 0) {
                progress = System.nanoTime();
                una = ack;
                if (state == State.SYN_RECEIVED) {
                    state = State.OPEN;
                    peer.opened(this);
                    if (state == State.GONE) return;
                } else {
                    if (n > size) { finAcked = true; una--; n = size; }
                    head = head + n & buffer.length - 1;
                    size -= n;
                }
                if (next - una < 0) next = una;
                space.signalAll();
            }
            if (state != State.OPEN) return;
            this.window = window << scale;
            int old = received - seq, length = end - data;
            if (old >= 0 && !guestFin) {
                if (length > old) {
                    received = seq + length;
                    peer.data(f.array(), data + old, length - old);
                    if (state == State.GONE) return;
                }
                if ((flags & FIN) != 0 && old <= length) {
                    received++;
                    guestFin = true;
                    peer.eof();
                }
            }
            pump();
            if (state == State.OPEN && (told != received || old != 0)) acknowledge();
            if (finAcked && guestFin) {
                state = State.GONE;
                conns.remove(key(ip, port, guestPort));
            }
        }

        private void tick() {
            boolean waits = state == State.SYN_SENT || state == State.SYN_RECEIVED || state == State.OPEN && (size > 0 || finQueued && !finAcked);
            if (!waits || System.nanoTime() - progress < 1_000_000_000L) return;
            progress = System.nanoTime();
            if (++retries > 15) { reset(); return; }
            next = una;
            if (state != State.OPEN) segment(state == State.SYN_SENT ? SYN : SYN | ACK, 0, 0);
            else {
                window = Math.max(window, 1); // a full guest answers with its window
                pump();
            }
        }

        /** Ends the connection on both sides. */
        void reset() {
            if (state == State.GONE) return;
            segment(RST | ACK, 0, 0);
            gone();
        }

        private void gone() {
            state = State.GONE;
            conns.remove(key(ip, port, guestPort));
            peer.reset();
            space.signalAll();
        }
    }

    /** A connection of the host. One thread connects and writes, another reads. */
    private final class SocketPeer implements Peer {
        private final Conn conn;
        private final Socket socket;
        private final ArrayDeque<byte[]> out = new ArrayDeque<>();
        private final Condition more = lock.newCondition();
        private int queued;
        private boolean eof, gone, halfDone;

        SocketPeer(Conn conn, Socket socket) {
            this.conn = conn;
            this.socket = socket;
        }

        void connect(InetSocketAddress to) {
            try {
                socket.connect(to, 60_000);
            } catch (IOException e) {
                lock.lock();
                try { conn.reset(); } finally { lock.unlock(); }
                return;
            }
            lock.lock();
            try { if (!gone) conn.accept(); } finally { lock.unlock(); }
        }

        @Override public void opened(Conn c) {
            Thread.startVirtualThread(this::read);
            Thread.startVirtualThread(this::write);
        }

        private void read() {
            byte[] b = new byte[1 << 16];
            try {
                socket.setTcpNoDelay(true);
                InputStream in = socket.getInputStream();
                while (true) {
                    int n = in.read(b);
                    lock.lock();
                    try {
                        while (conn.size > BUFFER && !gone) space.awaitUninterruptibly();
                        if (gone) return;
                        if (n < 0) { conn.finish(); break; }
                        conn.write(b, 0, n);
                    } finally { lock.unlock(); }
                }
                done();
            } catch (IOException e) { fail(); }
        }

        private void write() {
            try {
                OutputStream to = socket.getOutputStream();
                while (true) {
                    byte[] b;
                    lock.lock();
                    try {
                        while (out.isEmpty() && !eof && !gone) more.awaitUninterruptibly();
                        if (gone) return;
                        b = out.poll();
                    } finally { lock.unlock(); }
                    if (b == null) break;
                    to.write(b);
                    lock.lock();
                    try { queued -= b.length; conn.drained(); } finally { lock.unlock(); }
                }
                socket.shutdownOutput();
                done();
            } catch (IOException e) { fail(); }
        }

        private void done() throws IOException {
            lock.lock();
            try {
                if (halfDone) socket.close();
                halfDone = true;
            } finally { lock.unlock(); }
        }

        private void fail() {
            lock.lock();
            try { conn.reset(); reset(); } finally { lock.unlock(); }
        }

        @Override public void data(byte[] b, int off, int len) {
            out.add(Arrays.copyOfRange(b, off, off + len));
            queued += len;
            more.signal();
        }
        @Override public void eof() { eof = true; more.signal(); }
        @Override public void reset() {
            gone = true;
            more.signal();
            try { socket.close(); } catch (IOException e) { /* closed */ }
        }
        @Override public int queued() { return queued; }
    }

    // ---- UDP

    /** A UDP port of the guest: one of the host's, which takes answers from where the guest sent something, for a minute. */
    private final class Flow {
        final DatagramSocket socket = new DatagramSocket();
        final Set<SocketAddress> to = new HashSet<>();

        Flow() throws SocketException { socket.setSoTimeout(60_000); }

        void read(int guestPort) {
            DatagramPacket p = new DatagramPacket(new byte[1 << 16], 1 << 16);
            try {
                while (true) {
                    p.setLength(1 << 16);
                    socket.receive(p);
                    lock.lock();
                    try {
                        if (to.contains(p.getSocketAddress()) && p.getAddress() instanceof Inet4Address a)
                            answer(ByteBuffer.wrap(a.getAddress()).getInt(), p.getPort(), guestPort, p.getData(), p.getLength());
                    } finally { lock.unlock(); }
                }
            } catch (IOException e) { /* idle, or closed */ }
            lock.lock();
            try { flows.remove(guestPort, this); } finally { lock.unlock(); }
            socket.close();
        }
    }

    private void udp(ByteBuffer f, int at, int end, int to) {
        int guestPort = f.getShort(at) & 0xffff, port = f.getShort(at + 2) & 0xffff;
        byte[] data = Arrays.copyOfRange(f.array(), at + UDP, end);
        if (to == DNS && port == 53 && outside) {
            Thread.startVirtualThread(() -> {
                byte[] r = resolve(data);
                lock.lock();
                try { if (r != null) answer(DNS, 53, guestPort, r, r.length); } finally { lock.unlock(); }
            });
            return;
        }
        InetAddress remote = allowed(to);
        if (remote == null || port == 0) return;
        try {
            Flow flow = flows.get(guestPort);
            if (flow == null) {
                if (flows.size() >= MAX_FLOWS) return;
                Flow made = flow = new Flow();
                flows.put(guestPort, made);
                Thread.startVirtualThread(() -> made.read(guestPort));
            }
            InetSocketAddress target = new InetSocketAddress(remote, port);
            flow.to.add(target);
            flow.socket.send(new DatagramPacket(data, data.length, target));
        } catch (IOException e) { /* as lost on the way */ }
    }

    private void answer(int from, int port, int guestPort, byte[] data, int length) {
        if (IP + UDP + length > MTU || toGuest.size() > MAX_FRAMES) return;
        ByteBuffer r = packet(17, from, UDP + length);
        r.putShort(L4, (short) port).putShort(L4 + 2, (short) guestPort).putShort(L4 + 4, (short) (UDP + length));
        r.put(L4 + UDP, data, 0, length);
        emit(r);
    }

    // ---- DNS

    /** Addresses come from the host's resolver, so its hosts file and VPN count; other records from its first name server. */
    private static byte[] resolve(byte[] query) {
        try {
            ByteBuffer q = ByteBuffer.wrap(query);
            if (q.getShort(2) < 0 || q.getShort(4) != 1) return null;
            StringBuilder name = new StringBuilder();
            int at = 12;
            for (int n; (n = q.get(at)) != 0; at += n + 1) {
                if (n < 0) return null;
                name.append(name.isEmpty() ? "" : ".").append(new String(query, at + 1, n, StandardCharsets.ISO_8859_1));
            }
            int type = q.getShort(at + 1), end = at + 5, code = 0;
            if (type != 1 && type != 28) return forward(query);
            List<byte[]> found = new ArrayList<>();
            try {
                for (InetAddress a : InetAddress.getAllByName(name + (name.indexOf(".") < 0 ? "" : ".")))
                    if (a instanceof Inet4Address && type == 1) found.add(a.getAddress());
            } catch (UnknownHostException e) { code = 3; }
            ByteBuffer r = ByteBuffer.allocate(end + 16 * found.size());
            r.put(query, 0, end).putShort(2, (short) (0x8080 | q.getShort(2) & 0x0100 | code)).putShort(6, (short) found.size()).putInt(8, 0);
            for (byte[] a : found) r.putShort((short) 0xc00c).putShort((short) 1).putShort((short) 1).putInt(30).putShort((short) 4).put(a);
            return r.array();
        } catch (IndexOutOfBoundsException | IOException e) { return null; }
    }

    private static byte[] forward(byte[] query) throws IOException {
        for (String line : Files.readAllLines(Path.of("/etc/resolv.conf"))) {
            String[] w = line.trim().split("\\s+");
            if (!w[0].equals("nameserver") || w.length < 2) continue;
            try (DatagramSocket s = new DatagramSocket()) {
                s.setSoTimeout(5000);
                s.connect(new InetSocketAddress(w[1], 53));
                s.send(new DatagramPacket(query, query.length));
                DatagramPacket p = new DatagramPacket(new byte[MTU], MTU);
                s.receive(p);
                return Arrays.copyOf(p.getData(), p.getLength());
            }
        }
        return null;
    }
}
