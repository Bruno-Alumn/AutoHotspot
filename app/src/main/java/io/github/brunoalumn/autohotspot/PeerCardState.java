// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

/**
 * What a phone's card shows below its data: at most one live line, and the buttons that fit the
 * moment. Pure Java, so the order of precedence is unit-tested.
 *
 * Android hides which Wi-Fi this device is on without location access, so nothing here claims to
 * be connected to a particular phone.
 */
final class PeerCardState {
    enum Phase { BUSY, ACTIVE, WAKING, IDLE }

    enum Line { NONE, ERROR, INFO, SESSION }

    static final String WAKE_SENT = "Wake sent. Open Wi-Fi to join.";

    final Phase phase;
    final Line line;
    final String lineText;
    final String lineDescription;
    /** The session is using data fast enough to be worth a warning colour. */
    final boolean heavyUse;
    /** "Timer", or "Off in 45m" once one is set; empty when the pill is hidden. */
    final String timerLabel;
    /** What TalkBack says for the pill. */
    final String timerDescription;
    final boolean timerActive;
    final boolean showOpenWifi;
    final boolean showMeteredNudge;
    final boolean meteredDismissible;
    final boolean showConnect;
    final boolean showTurnOff;

    private PeerCardState(Phase phase, Line line, String lineText, String lineDescription,
                          boolean heavyUse, String timerLabel,
                          String timerDescription, boolean timerActive,
                          boolean showOpenWifi, boolean showMeteredNudge,
                          boolean meteredDismissible) {
        this.phase = phase;
        this.line = line;
        this.lineText = lineText;
        this.lineDescription = lineDescription;
        this.heavyUse = heavyUse;
        this.timerLabel = timerLabel;
        this.timerDescription = timerDescription;
        this.timerActive = timerActive;
        this.showOpenWifi = showOpenWifi;
        this.showMeteredNudge = showMeteredNudge;
        this.meteredDismissible = meteredDismissible;
        showConnect = phase != Phase.ACTIVE;
        showTurnOff = phase == Phase.ACTIVE || phase == Phase.WAKING;
    }

    /** A wake is recent or its hotspot is in use, so suggesting another phone would be noise. */
    boolean inUse() {
        return phase == Phase.ACTIVE || phase == Phase.WAKING;
    }

    /**
     * @param session this phone's running session, or null
     * @param timerRemainingMs time until its turn-off timer fires, or 0 without one
     */
    static PeerCardState of(PeerUiModel m, SessionUsageTracker.SessionStats session,
                            boolean onWifi, WifiJoinMonitor.State join, long timerRemainingMs,
                            boolean meteredDismissed) {
        boolean joined = join == WifiJoinMonitor.State.JOINED_WIFI;
        Phase phase = phase(m, session != null, onWifi, joined);
        if (phase == Phase.BUSY) {
            return new PeerCardState(phase, Line.NONE, "", "", false, "", "", false, false, false, false);
        }

        boolean active = phase == Phase.ACTIVE;
        Line line = Line.NONE;
        String text = "";
        String description = "";
        boolean openWifi = false;
        if (!m.message.isEmpty()) {
            // Join progress arrives here as the message too.
            line = m.messageIsError ? Line.ERROR : Line.INFO;
            text = m.message;
        } else if (active) {
            line = Line.SESSION;
            String used = SessionUsageTracker.formatBytes(session.bytesUsed);
            String duration = SessionUsageTracker.formatDuration(session.durationMs);
            text = used + " · " + duration;
            description = SessionUsageTracker.spokenBytes(session.bytesUsed)
                    + " used by this phone since waking, "
                    + SessionUsageTracker.spokenDuration(session.durationMs);
        } else if (phase == Phase.WAKING) {
            line = Line.INFO;
            boolean settled = joined && onWifi;
            boolean joining = join == WifiJoinMonitor.State.WAITING_FOR_WIFI
                    || join == WifiJoinMonitor.State.STILL_TRYING;
            openWifi = !settled && !joining;
            text = openWifi ? WAKE_SENT : join.label;
        }
        if (description.isEmpty()) description = text;

        boolean pill = active && line != Line.ERROR;
        boolean timerActive = pill && timerRemainingMs > 0L;
        return new PeerCardState(phase, line, text, description,
                line == Line.SESSION && session.highBurnRate,
                !pill ? "" : timerActive ? HotspotSleepTimer.formatRemaining(timerRemainingMs) : "Timer",
                !pill ? "" : timerActive
                        ? "Turn-off timer. " + HotspotSleepTimer.spokenRemaining(timerRemainingMs)
                        : "Set a turn-off timer",
                timerActive, openWifi,
                active && showMeteredNudge(session.activeWifiUnmetered, session.highBurnRate,
                        meteredDismissed),
                !meteredDismissed);
    }

    static Phase phase(PeerUiModel m, boolean hasSession, boolean onWifi, boolean joined) {
        if (m.busy) return Phase.BUSY;
        if (hasSession && onWifi && (joined || !m.wakeActive)) return Phase.ACTIVE;
        return m.wakeActive ? Phase.WAKING : Phase.IDLE;
    }

    static boolean showMeteredNudge(boolean activeWifiUnmetered, boolean highBurnRate,
                                    boolean dismissed) {
        return activeWifiUnmetered && (highBurnRate || !dismissed);
    }
}
