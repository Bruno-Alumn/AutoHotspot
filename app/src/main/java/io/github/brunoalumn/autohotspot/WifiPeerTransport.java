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
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * One encrypted request and its reply over TCP, on the home Wi-Fi or through Tailscale. The key
 * that opens a frame says which phone sent it; anything no key opens is dropped without an answer.
 */
final class WifiPeerTransport {
    static final int PORT = 47831;
    /** Longer than any relayed text once encrypted, short enough that strangers can't fill memory. */
    static final int MAX_LINE_BYTES = 128 * 1024;

    private static final int READ_TIMEOUT_MS = 5_000;
    private static final int MAX_CLIENTS = 8;
    private static final long REBIND_MS = 5_000L;
    private static final String REPLY_ID_PREFIX = "re:";

    /** Daemon threads: a connection attempt that is still timing out holds nothing up. */
    private static final ExecutorService DIALERS = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "AutoHotspot-dial");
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
        /** Returns the reply. Runs on a connection thread and may block. */
        String handle(PeerKey peer, String fromName, String payload, String remoteIp);
    }

    static final class Reply {
        final String payload;
        final String remoteIp;

        Reply(String payload, String remoteIp) {
            this.payload = payload;
            this.remoteIp = remoteIp;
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
            try (Socket s = client) {
                s.setSoTimeout(READ_TIMEOUT_MS);
                String reply = answer(readLine(s.getInputStream(), MAX_LINE_BYTES,
                        READ_TIMEOUT_MS), s.getInetAddress());
                if (reply == null) return;
                s.getOutputStream().write((reply + "\n").getBytes(StandardCharsets.UTF_8));
                s.getOutputStream().flush();
            } catch (IOException | GeneralSecurityException | RuntimeException e) {
                // Gone, too slow, or not one of ours.
            }
        }

        private String answer(String frame, InetAddress remote) throws GeneralSecurityException {
            if (frame == null || !frame.startsWith(WifiCrypto.FRAME_PREFIX)) return null;
            for (PeerKey peer : keys.get()) {
                WifiCrypto.Envelope in = WifiCrypto.open(peer.key, frame);
                if (in == null) continue;
                // Both phones hold the same key, so without this check a frame could be bounced
                // back at the phone that sent it, or a reply passed off as a request.
                if (!peer.mac.equalsIgnoreCase(in.fromMac) || in.id.startsWith(REPLY_ID_PREFIX)
                        || !guard.accept(peer.mac + "|" + in.id, in.ts, System.currentTimeMillis())) {
                    return null;
                }
                String reply = handler.handle(peer, in.fromName, in.payload, ip(remote));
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
        if (hosts.isEmpty()) return null;
        Dial dial = new Dial(hosts, port, connectTimeoutMs);
        try {
            Socket s;
            while ((s = dial.next()) != null) {
                try (Socket open = s) {
                    String reply = ask(open, peer, localName, payload, readTimeoutMs);
                    if (reply != null) return new Reply(reply, ip(open.getInetAddress()));
                } catch (IOException | GeneralSecurityException e) {
                    // Something else answers at that address, or it dropped out.
                }
            }
            return null;
        } finally {
            dial.close();
        }
    }

    private static String ask(Socket s, PeerKey peer, String localName, String payload,
                              int readTimeoutMs) throws IOException, GeneralSecurityException {
        String id = WifiCrypto.newId();
        s.setSoTimeout(readTimeoutMs);
        s.getOutputStream().write((WifiCrypto.seal(peer.key, new WifiCrypto.Envelope(id,
                System.currentTimeMillis(), peer.selfMac, localName, payload)) + "\n")
                .getBytes(StandardCharsets.UTF_8));
        s.getOutputStream().flush();
        WifiCrypto.Envelope out = WifiCrypto.open(peer.key,
                readLine(s.getInputStream(), MAX_LINE_BYTES, readTimeoutMs));
        return out != null && out.id.equals(REPLY_ID_PREFIX + id)
                && peer.mac.equalsIgnoreCase(out.fromMac) ? out.payload : null;
    }

    private static final class Dial implements Closeable {
        private final BlockingQueue<Socket> opened = new LinkedBlockingQueue<>();
        private final Socket failed = new Socket();
        private final long deadline;
        private int left;
        private boolean closed;

        Dial(List<String> hosts, int port, int timeoutMs) {
            // Looking up a host name isn't covered by the connect timeout.
            deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs + 250L);
            left = hosts.size();
            for (String host : hosts) {
                DIALERS.execute(() -> {
                    Socket s = new Socket();
                    try {
                        s.connect(new InetSocketAddress(host, port), timeoutMs);
                    } catch (IOException | RuntimeException e) {
                        closeQuietly(s);
                        s = failed;
                    }
                    deliver(s);
                });
            }
        }

        private synchronized void deliver(Socket s) {
            if (closed) closeQuietly(s);
            else opened.add(s);
        }

        /** Null once every host failed or the time is up. */
        Socket next() {
            while (left > 0) {
                Socket s;
                try {
                    s = opened.poll(Math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
                if (s == null) return null;
                left--;
                if (s != failed) return s;
            }
            return null;
        }

        @Override
        public synchronized void close() {
            closed = true;
            for (Socket s : opened) closeQuietly(s);
            opened.clear();
        }
    }

    // ── Shared ──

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
