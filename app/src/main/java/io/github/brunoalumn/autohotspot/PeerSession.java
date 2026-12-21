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

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final List<Listener> LISTENERS = new CopyOnWriteArrayList<>();
    private static final Map<String, HotspotProtocol.HostStatus> STATUSES = new HashMap<>();
    private static final Set<String> REACHABLE = new HashSet<>();
    private static final Set<String> CHECKING = new HashSet<>();
    private static final Map<String, Message> MESSAGES = new HashMap<>();
    private static String busyAddress;
    private static String busyCommand;
    private static int commandCount;
    private static String joinAddress;
    private static String joinLabel = "";

    private PeerSession() {}

    private static void stopJoinWatch() {
        WifiJoinMonitor.cancel();
        joinAddress = null;
    }

    private static void onJoinState(String key, WifiJoinMonitor.State state, String label) {
        if (state.isFinal()) {
            joinAddress = null;
            MESSAGES.put(key, new Message(label, false, System.currentTimeMillis()));
            MAIN.postDelayed(PeerSession::notifyChanged, INFO_TTL_MS + 50L);
        } else {
            joinAddress = key;
            joinLabel = label;
        }
        notifyChanged();
    }

    private static void endUsageSession(Context context, String key) {
        if (SessionUsageTracker.getActiveSession(context, key) != null) {
            SessionUsageTracker.endSession(context);
        }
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
        if (!HotspotProtocol.CMD_PING.equals(command)) {
            stopJoinWatch();
            AutoOffController.stopMonitoring();
        }
        MESSAGES.clear();
        notifyChanged();
        HotspotClient.sendCommand(app, peer, command, (ok, text) -> {
            long now = System.currentTimeMillis();
            busyAddress = null;
            busyCommand = null;
            if (ok && HotspotProtocol.CMD_ON.equals(command)) {
                UiPrefs.recordWake(app, key, now);
                SessionUsageTracker.startSession(app, key);
                AutoOffController.startMonitoring(app, peer, (p, offOk, msg) -> {
                    if (offOk) endUsageSession(app, p.btAddress);
                    MESSAGES.put(p.btAddress, new Message(msg, !offOk, System.currentTimeMillis()));
                    AutoHotspotWidgetProvider.updateAllWidgets(app);
                    notifyChanged();
                });
            } else if (ok && HotspotProtocol.CMD_OFF.equals(command)) {
                UiPrefs.clearWake(app, key);
                endUsageSession(app, key);
            }
            if (ok) {
                REACHABLE.add(key);
            } else {
                REACHABLE.remove(key);
            }
            MESSAGES.put(key, new Message(text, !ok, now));
            if (ok && HotspotProtocol.CMD_ON.equals(command)) {
                WifiJoinMonitor.startWatching(app, key, PeerSession::onJoinState);
            }
            AutoHotspotWidgetProvider.updateAllWidgets(app);
            MAIN.postDelayed(PeerSession::notifyChanged, (ok ? INFO_TTL_MS : ERROR_TTL_MS) + 50L);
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
            in.checking = CHECKING.contains(key);
            in.busyCommand = key.equals(busyAddress) ? busyCommand : null;
            in.actionsLocked = busyCommand != null;
            in.lastWakeMs = UiPrefs.activeWakeMs(context, key, nowMs);
            Message m = MESSAGES.get(key);
            if (m != null && m.isCurrent(nowMs)) {
                in.message = m.text;
                in.messageIsError = m.error;
            }
            if (key.equals(joinAddress)) {
                in.message = joinLabel;
                in.messageIsError = false;
            }
            inputs.add(in);
        }
        return PeerUiModel.build(inputs, nowMs);
    }

    static void forget(Context context, String btAddress) {
        if (btAddress.equals(joinAddress)) stopJoinWatch();
        AutoOffController.stopMonitoring();
        endUsageSession(context, btAddress);
        STATUSES.remove(btAddress);
        REACHABLE.remove(btAddress);
        MESSAGES.remove(btAddress);
        UiPrefs.clearWake(context, btAddress);
        HotspotPeerStore.clearPeerStatus(context, btAddress);
    }

    private static boolean isSaved(Context context, String btAddress) {
        for (HotspotPeerStore.Peer p : HotspotPeerStore.loadPeers(context)) {
            if (p.btAddress.equals(btAddress)) return true;
        }
        return false;
    }

    private static void notifyChanged() {
        for (Listener l : LISTENERS) l.onPeersChanged();
    }
}
