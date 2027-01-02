// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;
import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Sends one line to one phone and returns its answer, over Bluetooth when the phone is near and
 * over encrypted Wi-Fi or Tailscale when it isn't. Everything here blocks; call it off the main
 * thread.
 */
final class PeerRelayClient {
    enum Route {
        NONE, BLUETOOTH, LAN, TAILSCALE;

        boolean isWifi() {
            return this == LAN || this == TAILSCALE;
        }

        /** As the user knows it, or empty when nothing got through. */
        String label() {
            switch (this) {
                case BLUETOOTH:
                    return "Bluetooth";
                case LAN:
                    return "Home Wi-Fi";
                case TAILSCALE:
                    return "Tailscale";
                default:
                    return "";
            }
        }

        /**
         * The link an answer from this address came over. A name the user typed may resolve to
         * anything, so whatever isn't a home network counts as Tailscale.
         */
        static Route ofRemoteIp(String ip) {
            return WifiPeerStore.isPrivateLanIp(ip) ? LAN : TAILSCALE;
        }
    }

    enum Problem { NONE, PERMISSION, BLUETOOTH_OFF, BAD_ADDRESS, NOT_BONDED, UNREACHABLE }

    static final class Result {
        /** What the phone answered, possibly an error, or null when nothing got through. */
        final String reply;
        final Route route;
        /** Why there is no answer. */
        final Problem problem;

        Result(String reply, Route route, Problem problem) {
            this.reply = reply;
            this.route = route;
            this.problem = problem;
        }

        boolean isOk() {
            return RelayWire.isOk(reply);
        }
    }

    enum SyncResult { SYNCED, UNSUPPORTED, UNREACHABLE }

    /**
     * Says when a phone that looks unpaired really is. While Bluetooth restarts, Android reports
     * every phone as unpaired for a moment, and one such look must not throw away a key and the
     * user's yes to sharing with it. Pure, so it is unit-tested.
     */
    static final class UnpairWatch {
        /** How long a phone has to stay unpaired. */
        static final long CONFIRM_MS = 15_000L;
        /** A first look older than this is too old to build on. */
        static final long WINDOW_MS = 5 * 60_000L;

        private final Map<String, Long> since = new HashMap<>();

        /** True on a second look that still finds the phone unpaired, never on the first. */
        synchronized boolean confirm(String mac, long nowMs) {
            Long first = since.get(mac);
            if (first == null || nowMs - first > WINDOW_MS || nowMs < first) {
                since.put(mac, nowMs);
                return false;
            }
            if (nowMs - first < CONFIRM_MS) return false;
            since.remove(mac);
            return true;
        }

        synchronized void paired(String mac) {
            since.remove(mac);
        }

        /** Bluetooth went off, which says nothing about the pairings. */
        synchronized void reset() {
            since.clear();
        }
    }

    /** Below the 10 s a broadcast receiver may stay in goAsync(). */
    static final long PUSH_BUDGET_MS = 9_000L;
    /** For answers that take the other phone a moment, such as sending a text. */
    static final long ACTION_BUDGET_MS = 18_000L;
    static final long COMMAND_BUDGET_MS = 20_000L;

    private static final String TAG = "AutoHotspotRelay";
    private static final long HEAD_START_MS = 2_000L;
    /** Ends before SmartHostPicker stops waiting for answers. */
    private static final long NEAR_GRACE_MS = 3_200L;
    private static final int WIFI_CONNECT_MS = 3_000;
    private static final long RETRY_DELAY_MS = 1_200L;
    private static final long MIN_ATTEMPT_MS = 1_500L;
    private static final long ROUTE_MEMORY_MS = 10 * 60_000L;
    private static final long RESYNC_MS = 12 * 60 * 60_000L;
    private static final long KEY_LOST_RETRY_MS = 60_000L;
    private static final long SYNC_RETRY_MS = 30 * 60_000L;

    private static final ExecutorService POOL = Executors.newCachedThreadPool();
    private static final ScheduledExecutorService WATCHDOG =
            Executors.newSingleThreadScheduledExecutor();
    /** One RFCOMM link per phone: two at once collide. */
    private static final Map<String, ReentrantLock> LINKS = new ConcurrentHashMap<>();
    private static final Map<String, Long> LAST_WIFI = new ConcurrentHashMap<>();
    private static final Map<String, Long> LAST_SYNC_TRY = new ConcurrentHashMap<>();
    private static final UnpairWatch UNPAIRED = new UnpairWatch();
    private static final AtomicBoolean RECHECK_QUEUED = new AtomicBoolean();

    private PeerRelayClient() {}

    // ── One phone ──

    /**
     * Bluetooth first; if it hasn't answered after two seconds, Wi-Fi joins in and the first reply
     * counts. Bluetooth keeps its attempt all along, because a sleeping phone can need longer.
     * {@code sticky}, for calls and texts, turns the order around when Wi-Fi is how the phone was
     * last reached, so answering a call that came in over Tailscale is quick. Otherwise a Wi-Fi
     * reply waits a moment for Bluetooth, which alone shows that the phone is near.
     */
    static Result exchange(Context context, String mac, String line, boolean sticky, long budgetMs) {
        Context app = context.getApplicationContext();
        Result r = attempt(app, mac, line, sticky, budgetMs);
        RelayLog.Kind kind = RelayLog.kindOf(line);
        if (kind != null) {
            // Which link a call, a text or a code took, and never what it said.
            RelayLog.shared().record(RelayLog.Direction.OUT, kind,
                    WifiPeerStore.displayName(app, mac, ""), r.route,
                    System.currentTimeMillis(), r.reply);
        }
        return r;
    }

    private static Result attempt(Context app, String mac, String line, boolean sticky,
                                  long budgetMs) {
        String key = WifiPeerStore.normalizeMac(mac);
        BluetoothAdapter adapter = adapter(app);
        Problem problem = bluetoothProblem(app, adapter, key);
        if (problem == Problem.NOT_BONDED) {
            // Nothing goes to a phone that looks unpaired, but its key stays until that is certain.
            if (WifiPeerStore.find(app, key) != null) {
                if (UNPAIRED.confirm(key, monotonicMs())) WifiPeerStore.remove(app, key);
                else recheckUnpaired(app);
            }
            return new Result(null, Route.NONE, problem);
        }
        if (problem == Problem.NONE) UNPAIRED.paired(key);
        WifiPeerStore.Link link = WifiPeerStore.find(app, key);
        boolean wifiOpen = link != null && link.isSynced() && !link.hosts().isEmpty();
        boolean bluetoothOpen = problem == Problem.NONE;
        Long lastWifi = LAST_WIFI.get(key);
        boolean wifiFirst = sticky && wifiOpen && lastWifi != null
                && monotonicMs() - lastWifi < ROUTE_MEMORY_MS;

        long start = System.nanoTime();
        long deadline = start + TimeUnit.MILLISECONDS.toNanos(budgetMs);
        BlockingQueue<Result> finished = new LinkedBlockingQueue<>();
        AtomicReference<BluetoothSocket> socket = new AtomicReference<>();
        AtomicReference<Closeable> wifiActive = new AtomicReference<>();
        AtomicBoolean cancelled = new AtomicBoolean();
        boolean bluetoothStarted = false;
        boolean wifiStarted = false;
        // Only proximity-sensitive STATUS queries wait for Bluetooth after Wi-Fi answers; state-
        // changing commands (HOTSPOT_ON, HOTSPOT_OFF, RING) settle immediately so Bluetooth never
        // executes them a second time.
        boolean holdForProximity = !sticky
                && HotspotProtocol.CMD_STATUS.equals(HotspotProtocol.normalizeCommand(line));
        Result overWifi = null;
        try {
            while (bluetoothOpen || wifiOpen || overWifi != null) {
                long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                if (elapsed >= budgetMs) break;
                if (overWifi != null && (!holdForProximity || !bluetoothOpen || elapsed >= NEAR_GRACE_MS)) break;
                if (bluetoothOpen && !bluetoothStarted
                        && (!wifiFirst || !wifiOpen || elapsed >= HEAD_START_MS)) {
                    bluetoothStarted = true;
                    BluetoothDevice device = adapter.getRemoteDevice(key);
                    POOL.execute(() -> {
                        String reply = null;
                        try {
                            reply = patientBluetooth(app, adapter, device, line, sticky, deadline,
                                    socket, cancelled);
                        } catch (RuntimeException e) {
                            Log.d(TAG, "Bluetooth link failed: " + e.getClass().getSimpleName());
                        } finally {
                            finished.add(new Result(reply, Route.BLUETOOTH, Problem.NONE));
                        }
                    });
                }
                if (wifiOpen && !wifiStarted
                        && (wifiFirst || !bluetoothOpen || elapsed >= HEAD_START_MS)) {
                    wifiStarted = true;
                    POOL.execute(() -> {
                        Result r = null;
                        try {
                            r = overWifi(app, link, line, deadline, cancelled, wifiActive);
                        } catch (RuntimeException e) {
                            // An uncaught one on this thread would end the app. Never log the line.
                            Log.d(TAG, "Wi-Fi link failed: " + e.getClass().getSimpleName());
                        } finally {
                            finished.add(r != null ? r : new Result(null, Route.NONE, Problem.NONE));
                        }
                    });
                }
                long next = elapsed < HEAD_START_MS ? HEAD_START_MS
                        : elapsed < NEAR_GRACE_MS ? NEAR_GRACE_MS : budgetMs;
                Result r = finished.poll(Math.min(next, budgetMs) - elapsed + 1L, TimeUnit.MILLISECONDS);
                if (r == null) continue;
                if (r.route == Route.BLUETOOTH) {
                    if (r.reply != null) return bluetoothResult(app, key, line, r.reply);
                    bluetoothOpen = false;
                } else {
                    wifiOpen = false;
                    if (r.reply != null) overWifi = r;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            cancelled.set(true);
            closeQuietly(socket.get());
            closeQuietly(wifiActive.get());
        }
        if (overWifi != null) return overWifi;
        return new Result(null, Route.NONE, problem != Problem.NONE ? problem : Problem.UNREACHABLE);
    }

    private static String patientBluetooth(Context app, BluetoothAdapter adapter,
                                           BluetoothDevice device, String line, boolean retry,
                                           long deadline, AtomicReference<BluetoothSocket> socket,
                                           AtomicBoolean cancelled) {
        String reply = overBluetooth(app, adapter, device, line, deadline, socket, cancelled);
        // Covers a collision with a link the other phone opened to this one.
        if (reply == null && retry && !cancelled.get()
                && msLeft(deadline) > RETRY_DELAY_MS + MIN_ATTEMPT_MS && pause(RETRY_DELAY_MS)) {
            reply = overBluetooth(app, adapter, device, line, deadline, socket, cancelled);
        }
        return reply;
    }

    private static Result bluetoothResult(Context app, String mac, String line, String reply) {
        LAST_WIFI.remove(mac);
        syncIfNeeded(app, mac, reply.startsWith(HotspotProtocol.RESP_STATUS_PREFIX)
                && reply.contains(HotspotProtocol.STATUS_NO_KEY));
        return new Result(reply, Route.BLUETOOTH, Problem.NONE);
    }

    /** Null when no address answered with this phone's key. */
    private static Result overWifi(Context app, WifiPeerStore.Link link, String line, long deadline,
                                   AtomicBoolean cancelled, AtomicReference<Closeable> active) {
        long left = msLeft(deadline);
        if (left < MIN_ATTEMPT_MS || cancelled.get()) return null;
        WifiPeerTransport.Reply reply = WifiPeerTransport.exchange(link.hosts(), link.port,
                link.peerKey(), localName(app), line, (int) Math.min(left, WIFI_CONNECT_MS),
                (int) left, cancelled, active);
        if (cancelled.get()) return null;
        if (reply == null) {
            LAST_WIFI.remove(link.mac);
            return null;
        }
        noteWifi(app, link.mac, reply.remoteIp);
        return new Result(reply.payload, Route.ofRemoteIp(reply.remoteIp), Problem.NONE);
    }

    /** That phone was just reached, or just wrote, over Wi-Fi. */
    static void noteWifi(Context app, String mac, String remoteIp) {
        LAST_WIFI.put(WifiPeerStore.normalizeMac(mac), monotonicMs());
        WifiPeerStore.noteAddress(app, mac, remoteIp);
    }

    static void noteBluetooth(String mac) {
        LAST_WIFI.remove(WifiPeerStore.normalizeMac(mac));
    }

    private static BluetoothAdapter adapter(Context app) {
        BluetoothManager bm = app.getSystemService(BluetoothManager.class);
        return bm != null ? bm.getAdapter() : null;
    }

    private static Problem bluetoothProblem(Context app, BluetoothAdapter adapter, String mac) {
        if (app.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED) return Problem.PERMISSION;
        try {
            if (adapter == null || !adapter.isEnabled()) return Problem.BLUETOOTH_OFF;
            if (adapter.getRemoteDevice(mac).getBondState() == BluetoothDevice.BOND_BONDED) {
                return Problem.NONE;
            }
            // While Bluetooth switches off, every phone looks unpaired.
            return adapter.isEnabled() ? Problem.NOT_BONDED : Problem.BLUETOOTH_OFF;
        } catch (IllegalArgumentException e) {
            return Problem.BAD_ADDRESS;
        } catch (SecurityException e) {
            return Problem.PERMISSION; // Revoked just now.
        }
    }

    /** Null when the phone couldn't be reached or closed the link without answering. */
    @SuppressLint("MissingPermission")
    private static String overBluetooth(Context app, BluetoothAdapter adapter, BluetoothDevice device,
                                        String line, long deadline,
                                        AtomicReference<BluetoothSocket> current,
                                        AtomicBoolean cancelled) {
        ReentrantLock link = LINKS.computeIfAbsent(device.getAddress(), a -> new ReentrantLock());
        boolean locked = false;
        ScheduledFuture<?> watchdog = null;
        try {
            // A tap waits for a status check already under way instead of colliding with it.
            locked = link.tryLock(msLeft(deadline), TimeUnit.MILLISECONDS);
            if (!locked || cancelled.get() || msLeft(deadline) <= 0L) return null;
            if (app.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN)
                    == PackageManager.PERMISSION_GRANTED && adapter.isDiscovering()) {
                adapter.cancelDiscovery();
            }
            try (BluetoothSocket socket =
                         device.createRfcommSocketToServiceRecord(HotspotProtocol.SERVICE_UUID)) {
                // RFCOMM never times out by itself; closing the socket unblocks connect and read.
                watchdog = closeAfter(socket, msLeft(deadline));
                current.set(socket);
                // Closed by the caller once Wi-Fi was faster, unless that was a moment too early.
                if (cancelled.get()) return null;
                socket.connect();
                if (cancelled.get()) return null;
                socket.getOutputStream().write((line + "\n").getBytes(StandardCharsets.UTF_8));
                socket.getOutputStream().flush();
                return WifiPeerTransport.readLine(socket.getInputStream(),
                        WifiPeerTransport.MAX_LINE_BYTES, Math.max(1L, msLeft(deadline)));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (IOException | RuntimeException e) {
            // Out of reach, not listening, or the permission went away. Never log the line.
            Log.d(TAG, "Bluetooth link failed: " + e.getClass().getSimpleName());
            return null;
        } finally {
            if (watchdog != null) watchdog.cancel(false);
            if (locked) link.unlock();
        }
    }

    static ScheduledFuture<?> closeAfter(BluetoothSocket socket, long ms) {
        return WATCHDOG.schedule(() -> closeQuietly(socket), Math.max(0L, ms), TimeUnit.MILLISECONDS);
    }

    private static void closeQuietly(Closeable c) {
        if (c == null) return;
        try { c.close(); } catch (Throwable ignored) {}
    }

    /**
     * Drops the keys of phones that are no longer paired, once a second look agrees. Needs
     * Bluetooth on to know.
     */
    @SuppressLint("MissingPermission")
    static void forgetUnpaired(Context context) {
        Context app = context.getApplicationContext();
        if (app.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED) return;
        try {
            BluetoothAdapter adapter = adapter(app);
            if (adapter == null) return;
            if (!adapter.isEnabled()) {
                UNPAIRED.reset();
                return;
            }
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            // Null or a switch-off meanwhile says nothing about the pairings.
            if (bonded == null || !adapter.isEnabled()) return;
            Set<String> macs = new HashSet<>();
            for (BluetoothDevice d : bonded) macs.add(WifiPeerStore.normalizeMac(d.getAddress()));
            if (keepPaired(app, macs, UNPAIRED, monotonicMs())) recheckUnpaired(app);
        } catch (RuntimeException e) {
            Log.d(TAG, "Pairings not read: " + e.getClass().getSimpleName());
        }
    }

    /**
     * Removes the links of phones missing from {@code paired} for the second time running. True
     * when one was missing for the first time, so another look is due.
     */
    static boolean keepPaired(Context context, Set<String> paired, UnpairWatch watch, long nowMs) {
        Set<String> keep = new HashSet<>(paired);
        boolean unsure = false;
        // In one piece, so that a phone syncing right now isn't taken for one that was unpaired.
        synchronized (WifiPeerStore.class) {
            for (WifiPeerStore.Link link : WifiPeerStore.loadLinks(context)) {
                if (paired.contains(link.mac)) {
                    watch.paired(link.mac);
                } else if (!watch.confirm(link.mac, nowMs)) {
                    keep.add(link.mac);
                    unsure = true;
                }
            }
            WifiPeerStore.keepOnly(context, keep);
        }
        return unsure;
    }

    /** Android said so itself: this phone was just unpaired. No second look needed. */
    static void forgetNow(Context context, String mac) {
        String key = WifiPeerStore.normalizeMac(mac);
        UNPAIRED.paired(key);
        LAST_WIFI.remove(key);
        WifiPeerStore.remove(context.getApplicationContext(), key);
    }

    /** The second look, a little after {@link UnpairWatch#CONFIRM_MS}; one at a time. */
    private static void recheckUnpaired(Context app) {
        if (!RECHECK_QUEUED.compareAndSet(false, true)) return;
        WATCHDOG.schedule(() -> {
            RECHECK_QUEUED.set(false);
            execute(() -> forgetUnpaired(app));
        }, UnpairWatch.CONFIRM_MS + 1_000L, TimeUnit.MILLISECONDS);
    }

    /** Unlike the wall clock, this never jumps. */
    private static long monotonicMs() {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
    }

    private static long msLeft(long deadline) {
        return TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
    }

    private static boolean pause(long ms) {
        try {
            Thread.sleep(ms);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    // ── All phones ──

    /**
     * Runs {@code send} for every phone calls, texts and codes are shared with, in parallel.
     * {@code onDone}, if given, runs exactly once, on any thread and within
     * {@link #PUSH_BUDGET_MS}: use it to finish a goAsync() broadcast.
     */
    static void forEachTarget(Context context, Consumer<String> send, Runnable onDone) {
        Context app = context.getApplicationContext();
        AtomicReference<ScheduledFuture<?>> timer = new AtomicReference<>();
        Runnable done = once(() -> {
            ScheduledFuture<?> f = timer.get();
            if (f != null) f.cancel(false);
            if (onDone != null) onDone.run();
        });
        if (onDone != null) {
            timer.set(WATCHDOG.schedule(done, PUSH_BUDGET_MS, TimeUnit.MILLISECONDS));
        }
        // Texts arrive on the main thread, and asking Bluetooth for its pairings can take a while.
        POOL.execute(() -> {
            List<String> targets;
            try {
                forgetUnpaired(app);
                targets = WifiPeerStore.relayTargets(app);
            } catch (RuntimeException e) {
                Log.w(TAG, "Not relayed: " + e.getClass().getSimpleName());
                done.run();
                return;
            }
            if (targets.isEmpty()) {
                done.run();
                return;
            }
            AtomicInteger left = new AtomicInteger(targets.size());
            for (String mac : targets) {
                POOL.execute(() -> {
                    try {
                        send.accept(mac);
                    } catch (RuntimeException e) {
                        Log.w(TAG, "Not relayed: " + e.getClass().getSimpleName());
                    } finally {
                        if (left.decrementAndGet() == 0) done.run();
                    }
                });
            }
        });
    }

    /** Sends the same event to every phone. Its id lets each of them ignore a second copy. */
    static void broadcast(Context context, String line, Runnable onDone) {
        Context app = context.getApplicationContext();
        forEachTarget(app, mac -> exchange(app, mac, line, true, PUSH_BUDGET_MS), onDone);
    }

    /** Off the main thread, for a broadcast that must finish in time whatever happens. */
    static void runWithin(long ms, Runnable work, Runnable onDone) {
        AtomicReference<ScheduledFuture<?>> timer = new AtomicReference<>();
        Runnable done = once(() -> {
            ScheduledFuture<?> f = timer.get();
            if (f != null) f.cancel(false);
            if (onDone != null) onDone.run();
        });
        if (onDone != null) {
            timer.set(WATCHDOG.schedule(done, ms, TimeUnit.MILLISECONDS));
        }
        POOL.execute(() -> {
            try {
                work.run();
            } catch (RuntimeException e) {
                Log.w(TAG, "Relay failed: " + e.getClass().getSimpleName());
            } finally {
                done.run();
            }
        });
    }

    static void execute(Runnable work) {
        runWithin(PUSH_BUDGET_MS, work, null);
    }

    static Runnable once(Runnable r) {
        AtomicBoolean ran = new AtomicBoolean();
        return () -> {
            if (r != null && ran.compareAndSet(false, true)) r.run();
        };
    }

    // ── Address and key exchange ──

    /** After any Bluetooth contact, so the Wi-Fi link sets itself up and follows new addresses. */
    private static void syncIfNeeded(Context app, String mac, boolean keyLost) {
        long monoNow = monotonicMs();
        long cooldownMs = keyLost ? KEY_LOST_RETRY_MS : SYNC_RETRY_MS;
        WifiPeerStore.Link link = WifiPeerStore.find(app, mac);
        if (!keyLost && link != null && link.isSynced()
                && Math.abs(System.currentTimeMillis() - link.syncedAtMs) < RESYNC_MS
                && link.sentAddresses.equals(WifiPeerStore.localAddresses().signature())) return;
        AtomicBoolean claimed = new AtomicBoolean();
        LAST_SYNC_TRY.compute(mac, (k, tried) -> {
            if (tried != null && monoNow - tried < cooldownMs) return tried;
            claimed.set(true);
            return monoNow;
        });
        if (!claimed.get()) return;
        POOL.execute(() -> {
            try {
                sync(app, mac);
            } catch (RuntimeException e) {
                LAST_SYNC_TRY.remove(mac);
                Log.d(TAG, "Not synced: " + e.getClass().getSimpleName());
            }
        });
    }

    /** Swaps keys and addresses over Bluetooth, and only over Bluetooth. */
    static SyncResult sync(Context context, String mac) {
        Context app = context.getApplicationContext();
        String key = WifiPeerStore.normalizeMac(mac);
        BluetoothAdapter adapter = adapter(app);
        if (bluetoothProblem(app, adapter, key) != Problem.NONE) {
            LAST_SYNC_TRY.remove(key);
            return SyncResult.UNREACHABLE;
        }
        LAST_SYNC_TRY.put(key, monotonicMs());
        WifiPeerStore.Addresses local = WifiPeerStore.localAddresses();
        String line = WifiPeerStore.beginSync(app, key, localName(app), local);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(COMMAND_BUDGET_MS);
        String reply = overBluetooth(app, adapter, adapter.getRemoteDevice(key), line, deadline,
                new AtomicReference<>(), new AtomicBoolean());
        if (reply == null) {
            LAST_SYNC_TRY.remove(key);
            return SyncResult.UNREACHABLE;
        }
        if (!WifiPeerStore.finishSync(app, key, reply, local, System.currentTimeMillis())) {
            return SyncResult.UNSUPPORTED;
        }
        LanDiscovery.refreshActive();
        return SyncResult.SYNCED;
    }

    /**
     * Finds which phone, if any, answers at an address on this Wi-Fi. Only the right phone can
     * read the question, and its answer proves who it is.
     */
    static void identify(Context context, String ip) {
        Context app = context.getApplicationContext();
        for (WifiPeerStore.Link link : WifiPeerStore.loadLinks(app)) {
            if (!link.isSynced()) continue;
            WifiPeerTransport.Reply reply = WifiPeerTransport.exchange(List.of(ip), link.port,
                    link.peerKey(), localName(app), HotspotProtocol.CMD_PING, WIFI_CONNECT_MS,
                    WIFI_CONNECT_MS);
            if (reply == null) continue;
            WifiPeerStore.noteAddress(app, link.mac, reply.remoteIp);
            return;
        }
    }

    /**
     * After this phone's own addresses changed: asks every synced phone a question over Wi-Fi or
     * Tailscale, so that each learns the new address from where the question came from, as this
     * phone does from the answer. Bluetooth isn't needed, and isn't used.
     */
    static void announce(Context context) {
        Context app = context.getApplicationContext();
        String name = localName(app);
        for (WifiPeerStore.Link link : WifiPeerStore.loadLinks(app)) {
            List<String> hosts = link.hosts();
            WifiPeerTransport.PeerKey key = link.isSynced() ? link.peerKey() : null;
            if (key == null || hosts.isEmpty()) continue;
            POOL.execute(() -> {
                try {
                    WifiPeerTransport.Reply reply = WifiPeerTransport.exchange(hosts, link.port,
                            key, name, HotspotProtocol.CMD_PING, WIFI_CONNECT_MS, WIFI_CONNECT_MS);
                    if (reply != null) WifiPeerStore.noteAddress(app, link.mac, reply.remoteIp);
                } catch (RuntimeException e) {
                    Log.d(TAG, "Not announced: " + e.getClass().getSimpleName());
                }
            });
        }
    }

    /** What this phone calls itself: its Bluetooth name, as in Android's own lists. */
    @SuppressLint("MissingPermission")
    static String localName(Context context) {
        String name = null;
        try {
            BluetoothAdapter adapter = adapter(context);
            if (adapter != null && context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                    == PackageManager.PERMISSION_GRANTED) name = adapter.getName();
            if (name == null || name.trim().isEmpty()) {
                name = Settings.Global.getString(context.getContentResolver(),
                        Settings.Global.DEVICE_NAME);
            }
        } catch (RuntimeException ignored) {}
        return name == null || name.trim().isEmpty() ? Build.MODEL : name.trim();
    }
}
