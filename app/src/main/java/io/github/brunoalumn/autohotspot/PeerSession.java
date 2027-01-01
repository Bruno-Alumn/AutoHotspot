// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Process-wide, main-thread-only state shared by MainActivity and the Quick Settings sheet:
 * latest telemetry, reachability and the single command in flight. Living outside the activities
 * means a fold or theme change mid-command can't lose its result, and neither screen can start
 * a second command while one is running.
 */
final class PeerSession {
    interface Listener {
        void onPeersChanged();
        void onCommandFinished(boolean ok);
    }

    private static final class Message {
        final String text;
        final boolean error;
        final long atMs;

        Message(String text, boolean error, long atMs) {
            this.text = text;
            this.error = error;
            this.atMs = atMs;
        }

        boolean isCurrent(long nowMs) {
            return nowMs - atMs < (error ? ERROR_TTL_MS : INFO_TTL_MS);
        }
    }

    private static final long INFO_TTL_MS = 8_000L;
    private static final long ERROR_TTL_MS = 60_000L;

    /** Created on first use, so the join and clean-up rules here still run in plain JVM tests. */
    private static Handler mainHandler;
    private static final List<Listener> LISTENERS = new CopyOnWriteArrayList<>();
    private static final Map<String, HotspotProtocol.HostStatus> STATUSES = new HashMap<>();
    private static final Set<String> REACHABLE = new HashSet<>();
    private static final Set<String> CHECKING = new HashSet<>();
    private static final Map<String, Message> MESSAGES = new HashMap<>();
    private static String busyAddress;
    private static String busyCommand;
    private static int commandCount;
    /** The phone whose wake is being followed onto Wi-Fi, and how far that got. */
    private static String joinAddress = "";
    private static WifiJoinMonitor.State joinState = WifiJoinMonitor.State.IDLE;

    private PeerSession() {}

    private static Handler main() {
        if (mainHandler == null) mainHandler = new Handler(Looper.getMainLooper());
        return mainHandler;
    }

    // ── Wi-Fi join ──

    /** IDLE unless this is the phone woken last. */
    static WifiJoinMonitor.State getJoinState(String address) {
        return joinAddress.equalsIgnoreCase(address) ? joinState : WifiJoinMonitor.State.IDLE;
    }

    static boolean isJoining(String address) {
        WifiJoinMonitor.State state = getJoinState(address);
        return state != WifiJoinMonitor.State.IDLE && !state.isFinal();
    }

    /** This device joined a new Wi-Fi after waking that phone. */
    static boolean isJoined(String address) {
        return getJoinState(address) == WifiJoinMonitor.State.JOINED_WIFI;
    }

    static void setJoinState(String address, WifiJoinMonitor.State state) {
        joinAddress = address;
        joinState = state;
    }

    private static void clearJoin() {
        WifiJoinMonitor.cancel();
        setJoinState("", WifiJoinMonitor.State.IDLE);
    }

    private static void onJoinState(String key, WifiJoinMonitor.State state, String label) {
        setJoinState(key, state);
        if (state == WifiJoinMonitor.State.JOINED_WIFI) {
            putMessage(key, label, false);
        } else if (state == WifiJoinMonitor.State.TIMED_OUT) {
            // The screens say what to do next instead, for as long as the wake is recent.
            MESSAGES.remove(key);
        }
        notifyChanged();
    }

    private static void putMessage(String key, String text, boolean error) {
        MESSAGES.put(key, new Message(text, error, System.currentTimeMillis()));
        main().postDelayed(PeerSession::notifyChanged, (error ? ERROR_TTL_MS : INFO_TTL_MS) + 50L);
    }

    // ── Wake and turn-off results ──

    /**
     * Everything that follows an accepted wake, wherever it was sent from: the app, the tile, the
     * widget or the switch notification.
     */
    static void onWakeAccepted(Context context, HotspotPeerStore.Peer peer) {
        Context app = context.getApplicationContext();
        String key = peer.btAddress;
        UiPrefs.recordWake(app, key, System.currentTimeMillis());
        SessionUsageTracker.startSession(app, key);
        clearJoin();
        REACHABLE.add(key);
        AutoOffController.startMonitoring(app, peer, (p, ok, msg) -> {
            if (ok) onTurnedOff(app, p.btAddress);
            putMessage(p.btAddress, msg, !ok);
            notifyChanged();
        });
        // Reports its first state before returning, which also refreshes the screens.
        WifiJoinMonitor.startWatching(app, key, PeerSession::onJoinState);
        AutoHotspotWidgetProvider.updateAllWidgets(app);
    }

    /** Call once a phone accepted HOTSPOT_OFF, whoever asked for it. */
    static void onTurnedOff(Context context, String btAddress) {
        Context app = context.getApplicationContext();
        clearWakeState(app, btAddress);
        AutoHotspotWidgetProvider.updateAllWidgets(app);
        notifyChanged();
    }

    /** Forgets the wake, usage session, join and timer of this phone; another phone's are kept. */
    static void clearWakeState(Context context, String btAddress) {
        if (joinAddress.equalsIgnoreCase(btAddress)) clearJoin();
        AutoOffController.stopMonitoring(btAddress);
        UiPrefs.clearWake(context, btAddress);
        SessionUsageTracker.endSession(context, btAddress);
        HotspotSleepTimer.cancelFor(context, btAddress);
    }

    /** Listener for {@link HotspotSleepTimer}; the result shows on the phone's card. */
    static void onSleepTimerFired(HotspotPeerStore.Peer peer, boolean ok, String message) {
        putMessage(peer.btAddress, message, !ok);
        notifyChanged();
    }

    static void addListener(Listener listener) {
        LISTENERS.add(listener);
    }

    static void removeListener(Listener listener) {
        LISTENERS.remove(listener);
    }

    static boolean isBusy() {
        return busyCommand != null;
    }

    static void poll(Context context) {
        Context app = context.getApplicationContext();
        for (HotspotPeerStore.Peer peer : HotspotPeerStore.loadPeers(app)) {
            String key = peer.btAddress;
            if (key.equals(busyAddress) || !CHECKING.add(key)) continue;
            int startedAt = commandCount;
            HotspotClient.queryStatus(app, peer, (status, live) -> {
                CHECKING.remove(key);
                if (!isSaved(app, key)) {
                    // Removed while the check was running, which just stored its status again.
                    forget(app, key);
                    notifyChanged();
                    return;
                }
                if (status != null) STATUSES.put(key, status);
                if (live && status != null) {
                    BatteryAlertManager.onLiveStatus(app, key, peer.name, status);
                    HostGuardrailManager.maybeSuggestSwitch(app);
                }
                AutoHotspotWidgetProvider.updateAllWidgets(app);
                if (startedAt != commandCount) {
                    // A command ran since; its result says more about this phone than this check.
                    if (live) REACHABLE.add(key);
                    notifyChanged();
                    return;
                }
                if (live) {
                    REACHABLE.add(key);
                    Message m = MESSAGES.get(key);
                    if (m != null && m.error) MESSAGES.remove(key);
                } else {
                    REACHABLE.remove(key);
                }
                notifyChanged();
            });
        }
        notifyChanged();
    }

    /** Starts a command unless another one is still running. */
    static boolean send(Context context, HotspotPeerStore.Peer peer, String command) {
        if (busyCommand != null) return false;
        Context app = context.getApplicationContext();
        String key = peer.btAddress;
        busyAddress = key;
        busyCommand = command;
        commandCount++;
        MESSAGES.clear();
        notifyChanged();
        HotspotClient.sendCommand(app, peer, command, (ok, text) -> {
            busyAddress = null;
            busyCommand = null;
            if (!isSaved(app, key)) {
                forget(app, key);
                notifyChanged();
                for (Listener l : LISTENERS) l.onCommandFinished(ok);
                return;
            }
            if (ok) {
                REACHABLE.add(key);
            } else {
                REACHABLE.remove(key);
            }
            putMessage(key, text, !ok);
            if (ok && HotspotProtocol.CMD_ON.equals(command)) {
                onWakeAccepted(app, peer);
            } else if (ok && HotspotProtocol.CMD_OFF.equals(command)) {
                onTurnedOff(app, key);
            } else {
                AutoHotspotWidgetProvider.updateAllWidgets(app);
            }
            notifyChanged();
            for (Listener l : LISTENERS) l.onCommandFinished(ok);
            if (ok && HotspotProtocol.CMD_PING.equals(command)) poll(app);
        });
        return true;
    }

    static List<PeerUiModel> models(Context context, List<HotspotPeerStore.Peer> peers, long nowMs) {
        List<PeerUiModel.Input> inputs = new ArrayList<>(peers.size());
        for (HotspotPeerStore.Peer peer : peers) {
            String key = peer.btAddress;
            PeerUiModel.Input in = new PeerUiModel.Input();
            in.address = key;
            in.name = peer.name;
            in.status = STATUSES.get(key);
            if (in.status == null) {
                in.status = HotspotPeerStore.loadPeerStatus(context, key);
                if (in.status != null) STATUSES.put(key, in.status);
            }
            in.reachable = REACHABLE.contains(key);
            in.route = HotspotClient.routeOf(key);
            in.checking = CHECKING.contains(key);
            in.busyCommand = key.equals(busyAddress) ? busyCommand : null;
            in.actionsLocked = busyCommand != null;
            in.lastWakeMs = UiPrefs.activeWakeMs(context, key, nowMs);
            Message m = MESSAGES.get(key);
            if (m != null && m.isCurrent(nowMs)) {
                in.message = m.text;
                in.messageIsError = m.error;
            }
            if (isJoining(key)) {
                in.message = joinState.label;
                in.messageIsError = false;
            }
            inputs.add(in);
        }
        return PeerUiModel.build(inputs, nowMs);
    }

    static void forget(Context context, String btAddress) {
        String key = WifiPeerStore.normalizeMac(btAddress);
        clearWakeState(context, key);
        UiPrefs.setMeteredNudgeDismissed(context, key, false);
        STATUSES.remove(key);
        REACHABLE.remove(key);
        MESSAGES.remove(key);
        HotspotPeerStore.clearPeerStatus(context, key);
        WifiPeerStore.remove(context, key);
    }

    private static boolean isSaved(Context context, String btAddress) {
        String key = WifiPeerStore.normalizeMac(btAddress);
        for (HotspotPeerStore.Peer p : HotspotPeerStore.loadPeers(context)) {
            if (p.btAddress.equalsIgnoreCase(key)) return true;
        }
        return false;
    }

    private static void notifyChanged() {
        for (Listener l : LISTENERS) l.onPeersChanged();
    }
}
