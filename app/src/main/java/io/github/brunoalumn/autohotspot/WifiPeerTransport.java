// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * One encrypted request and its reply over TCP, on the home Wi-Fi or through Tailscale. The key
 * that opens a frame says which phone sent it; anything no key opens is dropped without an answer.
 */
final class WifiPeerTransport {
    static final int PORT = 47831;
    /** Longer than any relayed text once encrypted, short enough that strangers can't fill memory. */
    static final int MAX_LINE_BYTES = 128 * 1024;

    static final int READ_TIMEOUT_MS = 5_000;
    /**
     * The phone hangs up on a connection that says nothing for {@link #READ_TIMEOUT_MS}, which is
     * less than one address may take to answer. So one that waited this long is opened anew.
     */
    private static final long MAX_IDLE_MS = READ_TIMEOUT_MS - 1_000L;
    /** Covers read + handler + write so a stalled TCP peer cannot pin a server thread. */
    private static final long SERVE_WATCHDOG_MS = 25_000L;
    private static final int MAX_CLIENTS = 8;
    private static final int MAX_CLOCK_SKEW_IDS = 256;
    private static final long REBIND_MS = 5_000L;
    private static final String REPLY_ID_PREFIX = "re:";
    /** Marks a test of the link. Phones from before the test existed read it as any other id. */
    static final String TEST_ID_PREFIX = "test:";
    /** Only ever the answer to a test: this phone's clock and the sender's are too far apart. */
    static final String ERR_CLOCK_SKEW = HotspotProtocol.RESP_ERR_PREFIX + "CLOCK_SKEW";

    /** Daemon threads: a connection attempt that is still timing out holds nothing up. */
    private static final ExecutorService DIALERS = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "AutoHotspot-dial");
        t.setDaemon(true);
        return t;
    });

    private static final ScheduledExecutorService SERVE_WATCHDOG =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "AutoHotspot-tcp-watchdog");
                t.setDaemon(true);
                return t;
            });

    /** The other phone, its shared key, and the address it knows this phone by. */
    static final class PeerKey {
        final String mac;
        final String name;
        final String selfMac;
        final byte[] key;

        PeerKey(String mac, String name, String selfMac, byte[] key) {
            this.mac = mac;
            this.name = name;
            this.selfMac = selfMac;
            this.key = key;
        }
    }

    interface Handler {
        /**
         * Returns the reply. Runs on a connection thread and may block. {@code requestId} is the
         * same when the sender asks again at another address, and empty from older versions.
         */
        String handle(PeerKey peer, String fromName, String payload, String remoteIp,
                      String requestId);
    }

    static final class Reply {
        final String payload;
        final String remoteIp;

        Reply(String payload, String remoteIp) {
            this.payload = payload;
            this.remoteIp = remoteIp;
        }
    }

    /** What a test of the link to one phone found. */
    static final class Probe {
        enum Outcome {
            /** The phone answered with the shared key. */
            ANSWERED,
            /** It holds the key, but the two clocks are too far apart for it to accept anything. */
            CLOCK_SKEW,
            /** Something took the connection, but nothing came back that the key opens. */
            NO_ANSWER,
            /** No address took a connection. */
            UNREACHABLE
        }

        final Outcome outcome;
        /** Empty unless the phone answered. */
        final String payload;
        /** Where it answered from, or what took the connection. Empty when nothing did. */
        final String remoteIp;
        /** From sending the question to having read the answer. */
        final long roundTripMs;
        /** How far the other phone's clock is ahead of this one, when it answered. */
        final long clockAheadMs;

        Probe(Outcome outcome, String payload, String remoteIp, long roundTripMs,
              long clockAheadMs) {
            this.outcome = outcome;
            this.payload = payload == null ? "" : payload;
            this.remoteIp = remoteIp == null ? "" : remoteIp;
            this.roundTripMs = Math.max(0L, roundTripMs);
            this.clockAheadMs = clockAheadMs;
        }

        static Probe silent(String connectedIp) {
            return new Probe(connectedIp == null ? Outcome.UNREACHABLE : Outcome.NO_ANSWER, "",
                    connectedIp, 0L, 0L);
        }
    }

    private WifiPeerTransport() {}

    // ── Listening ──

    static final class Server implements Closeable {
        private final int port;
        private final Supplier<List<PeerKey>> keys;
        private final Supplier<String> localName;
        private final Handler handler;
        private final WifiCrypto.ReplayGuard guard;
        private final ThreadPoolExecutor clients = new ThreadPoolExecutor(0, MAX_CLIENTS,
                30L, TimeUnit.SECONDS, new SynchronousQueue<>());
        /** Each stale test frame gets at most one ERR:CLOCK_SKEW so replays can't probe presence. */
        private final Map<String, Boolean> clockSkewSeen = Collections.synchronizedMap(
                new LinkedHashMap<String, Boolean>(64, 0.75f, true) {
                    @Override
                    protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                        return size() > MAX_CLOCK_SKEW_IDS;
                    }
                });
        private volatile boolean running = true;
        private volatile ServerSocket socket;
        private Thread thread;

        /** The guard outlives a restarted server, so a restart doesn't make old frames new. */
        Server(int port, Supplier<List<PeerKey>> keys, Supplier<String> localName,
               WifiCrypto.ReplayGuard guard, Handler handler) {
            this.port = port;
            this.keys = keys;
            this.localName = localName;
            this.guard = guard;
            this.handler = handler;
        }

        void start() {
            thread = new Thread(this::acceptLoop, "AutoHotspot-TCP");
            thread.start();
        }

        /** -1 while not listening. */
        int boundPort() {
            ServerSocket s = socket;
            return s == null ? -1 : s.getLocalPort();
        }

        private void acceptLoop() {
            while (running) {
                try (ServerSocket s = new ServerSocket()) {
                    s.setReuseAddress(true);
                    s.bind(new InetSocketAddress(port));
                    socket = s;
                    while (running) {
                        Socket client = s.accept();
                        try {
                            clients.execute(() -> serve(client));
                        } catch (RejectedExecutionException e) {
                            closeQuietly(client);
                        }
                    }
                } catch (IOException e) {
                    // The port is still taken, or the network went away; try again.
                } finally {
                    socket = null;
                }
                if (!running) return;
                try {
                    Thread.sleep(REBIND_MS);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }

        private void serve(Socket client) {
            ScheduledFuture<?> watchdog = SERVE_WATCHDOG.schedule(
                    () -> closeQuietly(client), SERVE_WATCHDOG_MS, TimeUnit.MILLISECONDS);
            try (Socket s = client) {
                String reply = answer(readLine(s, MAX_LINE_BYTES, READ_TIMEOUT_MS),
                        s.getInetAddress());
                if (reply == null) return;
                s.getOutputStream().write((reply + "\n").getBytes(StandardCharsets.UTF_8));
                s.getOutputStream().flush();
            } catch (IOException | GeneralSecurityException | RuntimeException e) {
                // Gone, too slow, or not one of ours.
            } finally {
                watchdog.cancel(false);
            }
        }

        private String answer(String frame, InetAddress remote) throws GeneralSecurityException {
            if (frame == null || !frame.startsWith(WifiCrypto.FRAME_PREFIX)) return null;
            for (PeerKey peer : keys.get()) {
                WifiCrypto.Envelope in = WifiCrypto.open(peer.key, frame);
                if (in == null) continue;
                // Both phones hold the same key, so without this check a frame could be bounced
                // back at the phone that sent it, or a reply passed off as a request.
                if (in.id.isEmpty() || in.id.length() > RelayWire.MAX_ID
                        || !peer.mac.equalsIgnoreCase(in.fromMac)
                        || in.id.startsWith(REPLY_ID_PREFIX)) {
                    return null;
                }
                long now = System.currentTimeMillis();
                String reply;
                String frameKey = peer.mac + "|" + in.id;
                if (guard.accept(frameKey, in.ts, now)) {
                    reply = handler.handle(peer, in.fromName, in.payload, ip(remote),
                            in.requestId);
                } else if (in.id.startsWith(TEST_ID_PREFIX) && !WifiCrypto.isFresh(in.ts, now)
                        && clockSkewSeen.putIfAbsent(frameKey, Boolean.TRUE) == null) {
                    // A phone whose clock is off gets no answer to anything, and no hint why. A
                    // test of the link is told once per frame id: nothing is done for it, and only
                    // the other holder of the key can read the answer.
                    reply = ERR_CLOCK_SKEW;
                } else {
                    return null;
                }
                return WifiCrypto.seal(peer.key, new WifiCrypto.Envelope(REPLY_ID_PREFIX + in.id,
                        System.currentTimeMillis(), peer.selfMac, localName.get(), reply));
            }
            return null;
        }

        @Override
        public void close() {
            running = false;
            closeQuietly(socket);
            if (thread != null) thread.interrupt();
            clients.shutdown();
        }
    }

    // ── Sending ──

    /**
     * Dials all hosts at once, since only one of them may be reachable from here, then asks over
     * the first connection that opens. The next one is only used when that gives no valid answer.
     * Null when the phone couldn't be reached.
     */
    static Reply exchange(List<String> hosts, int port, PeerKey peer, String localName,
                          String payload, int connectTimeoutMs, int readTimeoutMs) {
        return exchange(hosts, port, peer, localName, payload, connectTimeoutMs, readTimeoutMs,
                null, null);
    }

    /** Cancellable variant used when racing Bluetooth against Wi-Fi/Tailscale. */
    static Reply exchange(List<String> hosts, int port, PeerKey peer, String localName,
                          String payload, int connectTimeoutMs, int readTimeoutMs,
                          AtomicBoolean cancelled, AtomicReference<Closeable> active) {
        return exchange(hosts, port, peer, localName, payload, connectTimeoutMs, readTimeoutMs,
                cancelled, active, PER_HOST_READ_CAP_MS);
    }

    static Reply exchange(List<String> hosts, int port, PeerKey peer, String localName,
                          String payload, int connectTimeoutMs, int readTimeoutMs,
                          AtomicBoolean cancelled, AtomicReference<Closeable> active,
                          long perHostReadCapMs) {
        if (hosts == null || hosts.isEmpty() || port <= 0 || port > 65535
                || peer == null || peer.key == null) return null;
        if (cancelled != null && cancelled.get()) return null;
        Dial dial = new Dial(hosts, port, connectTimeoutMs);
        AtomicReference<Socket> currentSocket = new AtomicReference<>();
        Closeable abort = () -> {
            dial.close();
            closeQuietly(currentSocket.get());
        };
        if (active != null) {
            active.set(abort);
            if (cancelled != null && cancelled.get()) {
                closeQuietly(abort);
                return null;
            }
        }
        boolean deadlineSet = false;
        long readDeadline = 0L;
        // Lets the phone tell a question asked again at its next address from a new one.
        String requestId = WifiCrypto.newId();
        try {
            Socket s;
            while ((s = dial.next()) != null) {
                try (Socket open = s) {
                    currentSocket.set(open);
                    if (cancelled != null && cancelled.get()) return null;
                    if (!deadlineSet) {
                        deadlineSet = true;
                        readDeadline = System.nanoTime()
                                + TimeUnit.MILLISECONDS.toNanos(readTimeoutMs);
                    }
                    long leftMs = TimeUnit.NANOSECONDS.toMillis(readDeadline - System.nanoTime());
                    if (leftMs <= 0L) return null;
                    String id = WifiCrypto.newId();
                    WifiCrypto.Envelope out = ask(open, peer, id, request(peer, id, localName,
                            payload, System.currentTimeMillis(), requestId), perHostReadCapMs,
                            leftMs, dial::hasMore);
                    if (cancelled != null && cancelled.get()) return null;
                    if (out != null) return new Reply(out.payload, ip(open.getInetAddress()));
                } catch (IOException | GeneralSecurityException e) {
                    // Something else answers at that address, or it dropped out.
                } finally {
                    currentSocket.set(null);
                }
            }
            return null;
        } finally {
            if (active != null) active.compareAndSet(abort, null);
            dial.close();
        }
    }

    /** Above SmsRelayManager.SENT_WAIT_MS (6 s) while leaving room for 2-host failover in 18 s. */
    static final long PER_HOST_READ_CAP_MS = 7_500L;

    /**
     * Tests the link with one encrypted PING, over these addresses and nothing else, and says how
     * long the answer took or how far it got. Blocks for up to the two timeouts together.
     */
    static Probe probe(List<String> hosts, int port, PeerKey peer, String localName,
                       int connectTimeoutMs, int readTimeoutMs) {
        return probe(hosts, port, peer, localName, connectTimeoutMs, readTimeoutMs,
                System::currentTimeMillis);
    }

    /** {@code clock} is this phone's, which only a test sets wrong. */
    static Probe probe(List<String> hosts, int port, PeerKey peer, String localName,
                       int connectTimeoutMs, int readTimeoutMs, LongSupplier clock) {
        if (hosts == null || hosts.isEmpty() || port <= 0 || port > 65535
                || peer == null || peer.key == null) {
            return Probe.silent(null);
        }
        Dial dial = new Dial(hosts, port, connectTimeoutMs);
        String connected = null;
        boolean deadlineSet = false;
        long readDeadline = 0L;
        long probeCapMs = Math.min(PER_HOST_READ_CAP_MS, Math.max(1_000L, readTimeoutMs / 2L));
        try {
            Socket s;
            while ((s = dial.next()) != null) {
                try (Socket open = s) {
                    String ip = ip(open.getInetAddress());
                    if (connected == null) connected = ip;
                    if (!deadlineSet) {
                        deadlineSet = true;
                        readDeadline = System.nanoTime()
                                + TimeUnit.MILLISECONDS.toNanos(readTimeoutMs);
                    }
                    long leftMs = TimeUnit.NANOSECONDS.toMillis(readDeadline - System.nanoTime());
                    if (leftMs <= 0L) break;
                    String id = TEST_ID_PREFIX + WifiCrypto.newId();
                    byte[] request = request(peer, id, localName, HotspotProtocol.CMD_PING,
                            clock.getAsLong(), "");
                    long sent = System.nanoTime();
                    WifiCrypto.Envelope out = ask(open, peer, id, request, probeCapMs, leftMs,
                            dial::hasMore);
                    if (out == null) continue;
                    long took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - sent);
                    return new Probe(ERR_CLOCK_SKEW.equals(out.payload) ? Probe.Outcome.CLOCK_SKEW
                            : Probe.Outcome.ANSWERED, out.payload, ip, took,
                            out.ts - clock.getAsLong());
                } catch (IOException | GeneralSecurityException e) {
                    // Something else answers at that address, or it dropped out.
                }
            }
            return Probe.silent(connected);
        } finally {
            dial.close();
        }
    }

    private static byte[] request(PeerKey peer, String id, String localName, String payload,
                                  long nowMs, String requestId)
            throws GeneralSecurityException {
        return (WifiCrypto.seal(peer.key, new WifiCrypto.Envelope(id, nowMs, peer.selfMac,
                localName, payload, requestId)) + "\n").getBytes(StandardCharsets.UTF_8);
    }

    /** Null unless what comes back answers this very request and is from that phone. */
    private static WifiCrypto.Envelope ask(Socket s, PeerKey peer, String id, byte[] request,
                                           long capMs, long maxMs, BooleanSupplier hasMore)
            throws IOException {
        s.getOutputStream().write(request);
        s.getOutputStream().flush();
        WifiCrypto.Envelope out = WifiCrypto.open(peer.key,
                readLine(s, MAX_LINE_BYTES, capMs, maxMs, hasMore));
        return out != null && out.id.equals(REPLY_ID_PREFIX + id)
                && peer.mac.equalsIgnoreCase(out.fromMac) ? out : null;
    }

    static final class Dial implements Closeable {
        private final BlockingQueue<Socket> opened = new LinkedBlockingQueue<>();
        /** When each connection in {@link #opened} opened. */
        private final Map<Socket, Long> openedAt = new IdentityHashMap<>();
        private final List<Socket> connecting = new ArrayList<>();
        private final Socket failed = new Socket();
        private final long deadline;
        private final int timeoutMs;
        private int left;
        /** Hosts that have neither connected nor failed yet. */
        private int unresolved;
        private boolean closed;

        Dial(List<String> hosts, int port, int timeoutMs) {
            this(hosts, port, timeoutMs, InetSocketAddress::new);
        }

        /** {@code lookup} finds the address of a host, which can take long for a name. */
        Dial(List<String> hosts, int port, int timeoutMs,
             BiFunction<String, Integer, InetSocketAddress> lookup) {
            // Looking up a host name isn't covered by the connect timeout.
            deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs + 250L);
            left = hosts.size();
            unresolved = hosts.size();
            this.timeoutMs = timeoutMs;
            for (String host : hosts) {
                DIALERS.execute(() -> {
                    Socket raw = new Socket();
                    if (!registerConnecting(raw)) {
                        closeQuietly(raw);
                        return;
                    }
                    Socket s = raw;
                    try {
                        s.setTcpNoDelay(true);
                        s.connect(lookup.apply(host, port), timeoutMs);
                    } catch (IOException | RuntimeException e) {
                        closeQuietly(s);
                        s = failed;
                    }
                    deliver(raw, s);
                });
            }
        }

        private synchronized boolean registerConnecting(Socket s) {
            if (closed) return false;
            connecting.add(s);
            return true;
        }

        private synchronized void deliver(Socket raw, Socket s) {
            connecting.remove(raw);
            unresolved--;
            if (closed) {
                closeQuietly(s);
                return;
            }
            if (s != failed) openedAt.put(s, System.nanoTime());
            opened.add(s);
        }

        /** Whether {@link #next} may still have a connection to give. */
        synchronized boolean hasMore() {
            // A name can take longer to look up than next() waits for it.
            return !closed && (!openedAt.isEmpty()
                    || unresolved > 0 && System.nanoTime() < deadline);
        }

        /** Null once every host failed, the dial was closed, or the time is up. */
        Socket next() {
            while (left > 0) {
                synchronized (this) {
                    if (closed) return null;
                }
                Socket s;
                try {
                    s = opened.poll(Math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
                if (s == null) return null;
                left--;
                if (s == failed) continue;
                Long at;
                synchronized (this) {
                    at = openedAt.remove(s);
                }
                if (at == null || TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - at)
                        < MAX_IDLE_MS) {
                    return s;
                }
                s = reopened(s);
                if (s != null) return s;
            }
            return null;
        }

        /** A new connection to the same address, or null when it can't be reached any more. */
        private Socket reopened(Socket idle) {
            SocketAddress address = idle.getRemoteSocketAddress();
            closeQuietly(idle);
            Socket s = new Socket();
            if (!registerConnecting(s)) return null;
            try {
                s.setTcpNoDelay(true);
                s.connect(address, timeoutMs);
            } catch (IOException | RuntimeException e) {
                closeQuietly(s);
                s = null;
            }
            synchronized (this) {
                if (s != null) connecting.remove(s);
                if (!closed) return s;
            }
            closeQuietly(s);
            return null;
        }

        @Override
        public synchronized void close() {
            if (closed) return;
            closed = true;
            for (Socket s : connecting) closeQuietly(s);
            connecting.clear();
            for (Socket s : opened) closeQuietly(s);
            opened.clear();
            openedAt.clear();
            // Wake next() immediately if it is waiting on opened.poll().
            opened.add(failed);
        }
    }

    // ── Shared ──

    /** Socket-aware readLine that tightens SO_TIMEOUT to the remaining budget on every read. */
    static String readLine(Socket socket, int maxBytes, long maxMs) throws IOException {
        return readLine(socket, maxBytes, maxMs, maxMs, () -> false);
    }

    /**
     * Gives up after {@code capMs} if {@code hasMore} says there is another address to turn to, and
     * after {@code maxMs} otherwise. Asked when the cap is reached, not before: the other addresses
     * may have failed in the meantime.
     */
    static String readLine(Socket socket, int maxBytes, long capMs, long maxMs,
                           BooleanSupplier hasMore) throws IOException {
        long start = System.nanoTime();
        long end = start + TimeUnit.MILLISECONDS.toNanos(maxMs);
        long deadline = start + TimeUnit.MILLISECONDS.toNanos(Math.min(capMs, maxMs));
        InputStream in = socket.getInputStream();
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        while (true) {
            long leftMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (leftMs <= 0L) {
                if (deadline == end || hasMore.getAsBoolean()) return null;
                deadline = end;
                continue;
            }
            socket.setSoTimeout((int) Math.min(Integer.MAX_VALUE, leftMs));
            int n;
            try {
                n = in.read(chunk);
            } catch (SocketTimeoutException e) {
                continue; // The top of the loop knows whether there is time left.
            }
            if (n < 0) {
                return line.size() == 0 ? null
                        : new String(line.toByteArray(), StandardCharsets.UTF_8);
            }
            for (int i = 0; i < n; i++) {
                if (chunk[i] != '\n') continue;
                line.write(chunk, 0, i);
                return line.size() > maxBytes ? null
                        : new String(line.toByteArray(), StandardCharsets.UTF_8);
            }
            line.write(chunk, 0, n);
            if (line.size() > maxBytes) return null;
        }
    }

    /** Null when the stream ends without any text, or when the line is longer or slower than allowed. */
    static String readLine(InputStream in, int maxBytes, long maxMs) throws IOException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(maxMs);
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        byte[] chunk = new byte[4096];
        while (true) {
            int n = in.read(chunk);
            if (n < 0) {
                return line.size() == 0 ? null
                        : new String(line.toByteArray(), StandardCharsets.UTF_8);
            }
            for (int i = 0; i < n; i++) {
                if (chunk[i] != '\n') continue;
                line.write(chunk, 0, i);
                return line.size() > maxBytes ? null
                        : new String(line.toByteArray(), StandardCharsets.UTF_8);
            }
            line.write(chunk, 0, n);
            if (line.size() > maxBytes || System.nanoTime() > deadline) return null;
        }
    }

    /** Without the interface name Java adds to IPv6 link-local addresses. */
    private static String ip(InetAddress address) {
        if (address == null) return "";
        String ip = address.getHostAddress();
        int scope = ip.indexOf('%');
        return scope < 0 ? ip : ip.substring(0, scope);
    }

    private static void closeQuietly(Closeable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (IOException ignored) {}
    }
}
