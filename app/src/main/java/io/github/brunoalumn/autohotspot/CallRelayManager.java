// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.drawable.Icon;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.CallLog;
import android.provider.ContactsContract;
import android.telecom.TelecomManager;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;
import android.util.Log;
import android.widget.RemoteViews;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Shows calls to one phone on the user's other phones, and answers or declines them from there.
 * Off unless the user turns it on. Numbers and names are never stored or logged.
 */
final class CallRelayManager {
    static final String CMD_RING_PREFIX = "CALL_RING:";
    static final String CMD_END_PREFIX = "CALL_END:";
    static final String CMD_ANSWER = "CALL_ANSWER";
    static final String CMD_ANSWER_SPEAKER = "CALL_ANSWER_SPEAKER";
    static final String CMD_DECLINE = "CALL_DECLINE";
    static final String CMD_DECLINE_SMS_PREFIX = "CALL_DECLINE_SMS:";

    static final String ERR_RELAY_OFF = HotspotProtocol.RESP_ERR_PREFIX + "RELAY_OFF";
    static final String ERR_NO_CALL_PERM = HotspotProtocol.RESP_ERR_PREFIX + "NO_CALL_PERM";
    static final String ERR_NOT_RINGING = HotspotProtocol.RESP_ERR_PREFIX + "NOT_RINGING";
    static final String ERR_CALL_FAILED = HotspotProtocol.RESP_ERR_PREFIX + "CALL_FAILED";
    static final String ERR_BAD_REQUEST = HotspotProtocol.RESP_ERR_PREFIX + "BAD_REQUEST";

    static final int NOTIF_CALL_RING_ID = 1010;
    static final int NOTIF_CALL_MISSED_ID = 1011;
    static final long RING_TIMEOUT_MS = 60_000L;
    /** Long enough to hear it and try a button. */
    static final long TEST_RING_MS = 20_000L;
    /** Where a phone's address goes on a real ring, so a test never replaces one. */
    private static final String TEST_TAG = "test";

    private static final String TAG = "AutoHotspotCall";
    private static final String PREFS = "autohotspot_relay";
    static final String KEY_CALL_SMS_RELAY = "call_sms_relay_enabled";
    private static final String CHANNEL_INCOMING = "incoming_calls";
    private static final String CHANNEL_MISSED = "missed_calls";
    /** Android announces a call twice, the second time with its number. */
    private static final long NUMBER_WAIT_MS = 1_000L;
    /** The audio route can only change once the call is up, and Android may reset it once. */
    private static final long[] SPEAKER_DELAYS_MS = {400L, 1_000L, 2_000L, 3_000L};
    private static final int MAX_ENDED = 32;
    private static final long DONE_TIMEOUT_MS = 4_000L;
    /** The log dates a call from just before Android says it rings. */
    private static final long LOG_MARGIN_MS = 5_000L;
    private static final int LOG_TRIES = 5;
    private static final long LOG_PAUSE_MS = 300L;

    /** One call, as it travels in CALL_RING and CALL_END. */
    static final class CallEvent {
        final String id;
        final boolean missed;
        /** Empty when the caller hides it. */
        final String num;
        /** The contact's name, or empty. */
        final String name;
        /** The phone being called. */
        final String host;
        final String hostMac;
        final long ts;

        CallEvent(String id, boolean missed, String num, String name, String host, String hostMac,
                  long ts) {
            this.id = id == null ? "" : id;
            this.missed = missed;
            this.num = RelayWire.clean(num, RelayWire.MAX_NUMBER);
            this.name = RelayWire.clean(name, RelayWire.MAX_NAME);
            this.host = RelayWire.clean(host, RelayWire.MAX_NAME);
            this.hostMac = WifiPeerStore.normalizeMac(hostMac);
            this.ts = ts;
        }

        /** The same call, attributed to the phone it provably came from. */
        CallEvent from(String mac, String hostName) {
            return new CallEvent(id, missed, num, name, hostName, mac, ts);
        }

        /** "Mum (+34600111222)", or whichever half is known. */
        String caller() {
            if (num.isEmpty()) return name.isEmpty() ? "Hidden number" : name;
            return name.isEmpty() || name.equals(num) ? num : name + " (" + num + ")";
        }
    }

    private CallRelayManager() {}

    // ── Preference ──

    static boolean isRelayEnabled(Context context) {
        return prefs(context).getBoolean(KEY_CALL_SMS_RELAY, false);
    }

    static void setRelayEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_CALL_SMS_RELAY, enabled).apply();
    }

    /** A Receiver shows other phones' calls and texts but keeps its own to itself. */
    static boolean sharesFromThisPhone(Context context) {
        return isRelayEnabled(context)
                && !HotspotPeerStore.ROLE_CLIENT.equals(HotspotPeerStore.getDeviceRole(context));
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // ── Wire format ──

    static String formatRing(CallEvent e) {
        return format(CMD_RING_PREFIX, e, false);
    }

    static String formatEnd(CallEvent e) {
        return format(CMD_END_PREFIX, e, true);
    }

    private static String format(String prefix, CallEvent e, boolean withMissed) {
        try {
            JSONObject o = new JSONObject()
                    .put("id", e.id)
                    .put("num", e.num)
                    .put("name", e.name)
                    .put("host", e.host)
                    .put("hostMac", e.hostMac)
                    .put("ts", e.ts);
            if (withMissed) o.put("missed", e.missed);
            return prefix + o;
        } catch (JSONException ex) {
            return "";
        }
    }

    static CallEvent parseRing(String line) {
        return parse(CMD_RING_PREFIX, line);
    }

    static CallEvent parseEnd(String line) {
        return parse(CMD_END_PREFIX, line);
    }

    private static CallEvent parse(String prefix, String line) {
        JSONObject o = RelayWire.body(prefix, line);
        String id = RelayWire.optString(o, "id");
        if (o == null || id.isEmpty() || id.length() > RelayWire.MAX_ID) return null;
        return new CallEvent(id, o.optBoolean("missed", false),
                RelayWire.optString(o, "num"), RelayWire.optString(o, "name"),
                RelayWire.optString(o, "host"), RelayWire.optString(o, "hostMac"),
                o.optLong("ts", 0L));
    }

    /**
     * CALL_ANSWER, CALL_ANSWER_SPEAKER or CALL_DECLINE, optionally followed by {@code :{"call":…}}
     * so that a late tap can't act on the next call. The id of the tap itself lets the phone
     * ignore a second copy that came over the other link.
     */
    static String formatAction(String command, String callId) {
        if (callId == null || callId.isEmpty()) return command;
        try {
            return command + ":" + new JSONObject().put("call", callId)
                    .put("id", WifiCrypto.newId());
        } catch (JSONException e) {
            return command;
        }
    }

    /** The bare command, or "" when the line is something else. */
    static String actionOf(String line) {
        if (line == null) return "";
        String t = line.trim();
        int colon = t.indexOf(':');
        String name = colon < 0 ? t : t.substring(0, colon);
        return CMD_ANSWER.equals(name) || CMD_ANSWER_SPEAKER.equals(name)
                || CMD_DECLINE.equals(name) ? name : "";
    }

    /** The call a command is about, or "" when it doesn't say. */
    static String callIdOf(String line) {
        int colon = line == null ? -1 : line.indexOf(':');
        JSONObject o = colon < 0 ? null : RelayWire.body(line.substring(0, colon + 1), line);
        return RelayWire.optString(o, "call");
    }

    // ── Following this phone's calls ──

    /** Turns phone states into one ring and one end per call. Pure, so it is unit-tested. */
    static final class CallTracker {
        private String id = "";
        private String num = "";
        private boolean declined;
        private boolean inCall;
        /** It rang during another call, which stays the phone's state either way. */
        private boolean waiting;
        private boolean unsure;

        /** Null when this call is already known. */
        synchronized String ring(String number, String newId) {
            String n = number == null ? "" : number;
            if (!id.isEmpty() && (n.isEmpty() || num.isEmpty() || n.equals(num))) return null;
            id = newId;
            num = n;
            declined = false;
            waiting = inCall;
            return id;
        }

        /** Null when no call was ringing, such as after one the user made. */
        synchronized CallEvent end(boolean answered, long nowMs) {
            inCall = answered;
            if (id.isEmpty()) return null;
            unsure = !declined && (waiting || !answered);
            CallEvent e = new CallEvent(id, !answered && !declined, num, "", "", "", nowMs);
            id = "";
            num = "";
            return e;
        }

        /**
         * Whether the last call may have ended otherwise than {@link #end} says: turned down on
         * this phone rather than missed, or missed during another call rather than answered.
         */
        synchronized boolean isUnsure() {
            return unsure;
        }

        /** Turned down from another phone, so nobody needs to hear that it was missed. */
        synchronized void setDeclined(boolean value) {
            declined = value;
        }

        synchronized boolean isRinging() {
            return !id.isEmpty();
        }

        /** False only when the command names a call that is no longer the one ringing. */
        synchronized boolean matches(String callId) {
            return callId.isEmpty() || id.isEmpty() || id.equals(callId);
        }
    }

    private static final CallTracker TRACKER = new CallTracker();
    private static final List<Runnable> SPEAKER_TASKS = new ArrayList<>();
    private static Handler mainHandler;
    private static Runnable ringWithoutNumber;
    /** True while waiting up to NUMBER_WAIT_MS for Android's second RINGING broadcast. */
    private static boolean pendingRing;
    /** Highest CallLog _ID seen when the current ring started, resolved asynchronously. */
    private static CompletableFuture<Long> ringBaselineFuture;
    private static final long BASELINE_WAIT_MS = 500L;
    private static final int MIN_SUFFIX_MATCH_DIGITS = 7;
    private static boolean speakerForced;
    private static long rangAtMs;

    private static synchronized Handler main() {
        if (mainHandler == null) mainHandler = new Handler(Looper.getMainLooper());
        return mainHandler;
    }

    /** Main thread. {@code number} is null when Android left it out of this announcement. */
    static void onPhoneState(Context context, String state, String number, Runnable onDone) {
        if (!TelephonyManager.EXTRA_STATE_RINGING.equals(state)
                && !TelephonyManager.EXTRA_STATE_OFFHOOK.equals(state)
                && !TelephonyManager.EXTRA_STATE_IDLE.equals(state)) {
            if (onDone != null) onDone.run();
            return;
        }
        Context app = context.getApplicationContext();
        if (ringWithoutNumber != null) {
            main().removeCallbacks(ringWithoutNumber);
            ringWithoutNumber = null;
        }
        if (TelephonyManager.EXTRA_STATE_RINGING.equals(state)) {
            if (!TRACKER.isRinging() && !pendingRing) {
                rangAtMs = System.currentTimeMillis();
                CompletableFuture<Long> baseline = new CompletableFuture<>();
                ringBaselineFuture = baseline;
                PeerRelayClient.execute(() -> baseline.complete(latestCallLogId(app)));
            }
            boolean numberFollows = number == null
                    && granted(app, Manifest.permission.READ_CALL_LOG);
            if (numberFollows && !TRACKER.isRinging()) {
                pendingRing = true;
                ringWithoutNumber = () -> {
                    pendingRing = false;
                    pushRing(app, "", null);
                };
                main().postDelayed(ringWithoutNumber, NUMBER_WAIT_MS);
                if (onDone != null) onDone.run();
            } else {
                pendingRing = false;
                pushRing(app, number, onDone);
            }
            return;
        }
        boolean answered = TelephonyManager.EXTRA_STATE_OFFHOOK.equals(state);
        if (!answered) releaseSpeaker(app);
        if (pendingRing) {
            pendingRing = false;
            // Caller hung up (or answered) within NUMBER_WAIT_MS before the second RINGING
            // broadcast arrived; synthesize a ring id so a short missed call is still relayed.
            TRACKER.ring("", WifiCrypto.newId());
        }
        CallEvent end = TRACKER.end(answered, System.currentTimeMillis());
        if (end == null) {
            if (onDone != null) onDone.run();
            return;
        }
        boolean unsure = TRACKER.isUnsure();
        long since = rangAtMs - LOG_MARGIN_MS;
        CompletableFuture<Long> baselineFuture = ringBaselineFuture;
        // Looking at the log comes on top of the budget that broadcast() keeps to.
        Runnable done = PeerRelayClient.once(onDone);
        if (onDone != null) main().postDelayed(done, PeerRelayClient.PUSH_BUDGET_MS);
        PeerRelayClient.execute(() -> {
            try {
                long baselineId = unsure ? awaitBaseline(baselineFuture, BASELINE_WAIT_MS) : -1L;
                CallLogVerdict verdict = unsure
                        ? resolveCallLog(app, since, baselineId, end.num, end.missed)
                        : new CallLogVerdict(end.missed, end.num);
                String num = end.num.isEmpty() && baselineId >= 0L ? verdict.number : end.num;
                CallEvent told = new CallEvent(end.id, verdict.missed, num, "", "", "", end.ts);
                PeerRelayClient.broadcast(app, formatEnd(describe(app, told)), done);
            } catch (RuntimeException e) {
                done.run();
                throw e;
            }
        });
    }

    static long awaitBaseline(Future<Long> future, long timeoutMs) {
        if (future == null) return -1L;
        try {
            Long id = future.get(Math.max(0L, timeoutMs), TimeUnit.MILLISECONDS);
            return id != null ? id : -1L;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return -1L;
        } catch (Exception e) {
            return -1L;
        }
    }

    private static final class CallLogVerdict {
        final boolean missed;
        final String number;

        CallLogVerdict(boolean missed, String number) {
            this.missed = missed;
            this.number = number == null ? "" : number;
        }
    }

    private static long latestCallLogId(Context app) {
        if (!granted(app, Manifest.permission.READ_CALL_LOG)) return -1L;
        try (Cursor c = app.getContentResolver().query(CallLog.Calls.CONTENT_URI,
                new String[] {CallLog.Calls._ID}, null, null, CallLog.Calls._ID + " DESC")) {
            return c != null && c.moveToFirst() ? c.getLong(0) : 0L;
        } catch (RuntimeException e) {
            return -1L;
        }
    }

    /** Only returns a CallLog number when the carrier allowed caller-ID presentation. */
    static String allowedCallLogNumber(String raw, int presentation) {
        if (presentation != CallLog.Calls.PRESENTATION_ALLOWED || raw == null) return "";
        String trimmed = raw.trim();
        // Android / Samsung sometimes write "-1", "-2", "-3" for unknown/private/payphone.
        return trimmed.isEmpty() || trimmed.startsWith("-") ? "" : trimmed;
    }

    /**
     * Matches a dialable target number against a CallLog row only when caller-ID presentation was
     * allowed, and requires at least 7 digits for suffix matching so sentinels or short codes
     * cannot collide with full subscriber numbers.
     */
    static boolean callLogNumbersMatch(String wantedDialable, String rowRaw, int presentation) {
        if (wantedDialable == null || wantedDialable.isEmpty()) return false;
        String allowed = allowedCallLogNumber(rowRaw, presentation);
        if (allowed.isEmpty()) return false;
        String rowNum = SmsRelayManager.dialable(allowed);
        if (rowNum.isEmpty()) return false;
        if (rowNum.equals(wantedDialable)) return true;
        if (Math.min(rowNum.length(), wantedDialable.length()) < MIN_SUFFIX_MATCH_DIGITS) {
            return false;
        }
        return rowNum.endsWith(wantedDialable) || wantedDialable.endsWith(rowNum);
    }

    /**
     * Android's phone states don't tell a missed call from a rejected one, but the kind of the
     * newest call log entry does. It is written moments after the call. Reads nothing else.
     */
    private static CallLogVerdict resolveCallLog(Context app, long sinceMs, long baselineId,
                                                 String number, boolean otherwise) {
        if (!granted(app, Manifest.permission.READ_CALL_LOG)) {
            return new CallLogVerdict(otherwise, number);
        }
        String wantedNum = SmsRelayManager.dialable(number);
        String selection = CallLog.Calls.DATE + " >= ? AND "
                + CallLog.Calls.TYPE + " != " + CallLog.Calls.OUTGOING_TYPE
                + (baselineId >= 0L ? " AND " + CallLog.Calls._ID + " > ?" : "");
        String[] args = baselineId >= 0L
                ? new String[] {String.valueOf(sinceMs), String.valueOf(baselineId)}
                : new String[] {String.valueOf(sinceMs)};
        for (int i = 0; i < LOG_TRIES; i++) {
            try {
                Thread.sleep(LOG_PAUSE_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new CallLogVerdict(otherwise, number);
            }
            try (Cursor c = app.getContentResolver().query(CallLog.Calls.CONTENT_URI,
                    new String[] {CallLog.Calls.TYPE, CallLog.Calls.NUMBER,
                            CallLog.Calls.NUMBER_PRESENTATION}, selection, args,
                    CallLog.Calls._ID + " DESC")) {
                if (c == null || !c.moveToFirst()) continue;
                int fallbackType = c.getInt(0);
                String fallbackNum = allowedCallLogNumber(c.getString(1), c.getInt(2));
                if (!wantedNum.isEmpty()) {
                    do {
                        if (callLogNumbersMatch(wantedNum, c.getString(1), c.getInt(2))) {
                            return new CallLogVerdict(
                                    c.getInt(0) == CallLog.Calls.MISSED_TYPE, number);
                        }
                    } while (c.moveToNext());
                }
                return new CallLogVerdict(fallbackType == CallLog.Calls.MISSED_TYPE,
                        number.isEmpty() ? fallbackNum : number);
            } catch (RuntimeException e) {
                return new CallLogVerdict(otherwise, number);
            }
        }
        return new CallLogVerdict(otherwise, number);
    }

    private static void pushRing(Context app, String number, Runnable onDone) {
        String id = TRACKER.ring(number, WifiCrypto.newId());
        if (id == null) {
            if (onDone != null) onDone.run();
            return;
        }
        CallEvent ring = new CallEvent(id, false, number, "", "", "", System.currentTimeMillis());
        Runnable done = PeerRelayClient.once(onDone);
        if (onDone != null) main().postDelayed(done, PeerRelayClient.PUSH_BUDGET_MS);
        PeerRelayClient.execute(() -> {
            try {
                PeerRelayClient.broadcast(app, formatRing(describe(app, ring)), done);
            } catch (RuntimeException e) {
                done.run();
                throw e;
            }
        });
    }

    private static CallEvent describe(Context app, CallEvent e) {
        return new CallEvent(e.id, e.missed, e.num, contactName(app, e.num),
                PeerRelayClient.localName(app), selfMac(app), e.ts);
    }

    /** Any phone this one synced with knows it; the receiver trusts the link, not this field. */
    static String selfMac(Context context) {
        for (WifiPeerStore.Link link : WifiPeerStore.loadLinks(context)) {
            if (!link.selfMac.isEmpty()) return link.selfMac;
        }
        return "";
    }

    /** The saved contact's name, or "". Queries the address book, so not on the main thread. */
    static String contactName(Context context, String number) {
        if (number == null || number.isEmpty()
                || !granted(context, Manifest.permission.READ_CONTACTS)) return "";
        Uri uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                Uri.encode(number));
        try (Cursor c = context.getContentResolver().query(uri,
                new String[] {ContactsContract.PhoneLookup.DISPLAY_NAME}, null, null, null)) {
            String name = c != null && c.moveToFirst() ? c.getString(0) : null;
            return name == null ? "" : name;
        } catch (RuntimeException e) {
            return "";
        }
    }

    private static boolean granted(Context context, String permission) {
        return context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    // ── Acting on this phone's call ──

    /** Runs CALL_ANSWER, CALL_ANSWER_SPEAKER or CALL_DECLINE and returns the reply. */
    static String act(Context context, String line) {
        String command = actionOf(line);
        String error = checkRinging(context, callIdOf(line));
        if (error != null) return error;
        boolean ok = CMD_DECLINE.equals(command) ? decline(context) : answer(context);
        if (ok && CMD_ANSWER_SPEAKER.equals(command)) scheduleSpeaker(context);
        return ok ? "OK:" + command : ERR_CALL_FAILED;
    }

    static String declineWithSms(Context context, String line) {
        SmsRelayManager.OutgoingSms sms = SmsRelayManager.parseDeclineSms(line);
        if (sms == null) return ERR_BAD_REQUEST;
        String error = declineSmsProblem(granted(context, Manifest.permission.SEND_SMS),
                checkRinging(context, sms.call));
        if (error != null) return error;
        if (!decline(context)) return ERR_CALL_FAILED;
        String smsError = SmsRelayManager.send(context, sms);
        return smsError == null ? "OK:CALL_DECLINE_SMS" : smsError;
    }

    /**
     * Why not to hang up, or null. A missing SMS permission never costs the caller the call, but a
     * call that is over is said to be over: the other phone would ring on for anything else.
     */
    static String declineSmsProblem(boolean maySendSms, String ringingError) {
        if (maySendSms || ERR_NOT_RINGING.equals(ringingError)) return ringingError;
        return SmsRelayManager.ERR_NO_SMS_PERM;
    }

    /** endCall() would hang up a call that was already answered on this phone. */
    @SuppressLint("MissingPermission")
    @SuppressWarnings("deprecation")
    private static String checkRinging(Context context, String callId) {
        if (!granted(context, Manifest.permission.ANSWER_PHONE_CALLS)) return ERR_NO_CALL_PERM;
        boolean ringing = TRACKER.isRinging();
        if (granted(context, Manifest.permission.READ_PHONE_STATE)) {
            TelephonyManager tm = context.getSystemService(TelephonyManager.class);
            try {
                ringing = isAnySimRinging(context, tm);
            } catch (RuntimeException ignored) {}
        }
        return ringing && TRACKER.matches(callId) ? null : ERR_NOT_RINGING;
    }

    /** Checks every active SIM on dual-SIM phones so a ringing secondary SIM isn't missed. */
    @SuppressLint("MissingPermission")
    @SuppressWarnings("deprecation")
    private static boolean isAnySimRinging(Context context, TelephonyManager tm) {
        if (tm == null) return false;
        if (tm.getCallState() == TelephonyManager.CALL_STATE_RINGING) return true;
        SubscriptionManager sm = context.getSystemService(SubscriptionManager.class);
        List<SubscriptionInfo> subs = sm == null ? null : sm.getActiveSubscriptionInfoList();
        if (subs == null) return false;
        for (SubscriptionInfo sub : subs) {
            TelephonyManager subTm = tm.createForSubscriptionId(sub.getSubscriptionId());
            if (subTm != null
                    && subTm.getCallStateForSubscription() == TelephonyManager.CALL_STATE_RINGING) {
                return true;
            }
        }
        return false;
    }

    @SuppressLint("MissingPermission")
    @SuppressWarnings("deprecation")
    private static boolean answer(Context context) {
        try {
            TelecomManager telecom = context.getSystemService(TelecomManager.class);
            if (telecom == null) return false;
            telecom.acceptRingingCall();
            return true;
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not answer: " + e.getClass().getSimpleName());
            return false;
        }
    }

    @SuppressLint("MissingPermission")
    @SuppressWarnings("deprecation")
    private static boolean decline(Context context) {
        try {
            TelecomManager telecom = context.getSystemService(TelecomManager.class);
            if (telecom == null) return false;
            TRACKER.setDeclined(true); // First: the call can end before endCall() returns.
            boolean ended = telecom.endCall();
            if (!ended) TRACKER.setDeclined(false);
            return ended;
        } catch (RuntimeException e) {
            // Still ringing, so if nobody picks up it was missed like any other.
            TRACKER.setDeclined(false);
            Log.w(TAG, "Could not decline: " + e.getClass().getSimpleName());
            return false;
        }
    }

    private static void scheduleSpeaker(Context context) {
        Context app = context.getApplicationContext();
        main().post(() -> {
            cancelPendingSpeaker();
            for (long delay : SPEAKER_DELAYS_MS) {
                Runnable task = () -> speakerOn(app);
                SPEAKER_TASKS.add(task);
                main().postDelayed(task, delay);
            }
        });
    }

    private static void cancelPendingSpeaker() {
        for (Runnable task : SPEAKER_TASKS) main().removeCallbacks(task);
        SPEAKER_TASKS.clear();
    }

    @SuppressWarnings("deprecation")
    private static void speakerOn(Context app) {
        AudioManager audio = app.getSystemService(AudioManager.class);
        if (audio == null) return;
        int mode = audio.getMode();
        if (mode != AudioManager.MODE_IN_CALL && mode != AudioManager.MODE_IN_COMMUNICATION) return;
        try {
            for (AudioDeviceInfo device : audio.getAvailableCommunicationDevices()) {
                if (device.getType() != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) continue;
                speakerForced = true;
                audio.setCommunicationDevice(device);
                break;
            }
            // Some phones only route a carrier call through the older switch.
            if (!audio.isSpeakerphoneOn()) {
                speakerForced = true;
                audio.setSpeakerphoneOn(true);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Speaker not switched on: " + e.getClass().getSimpleName());
        }
    }

    /** The request outlives the call, so without this the next one would be on speaker too. */
    @SuppressWarnings("deprecation")
    private static void releaseSpeaker(Context app) {
        cancelPendingSpeaker();
        if (!speakerForced) return;
        speakerForced = false;
        AudioManager audio = app.getSystemService(AudioManager.class);
        if (audio == null) return;
        try {
            audio.setSpeakerphoneOn(false);
            audio.clearCommunicationDevice();
        } catch (RuntimeException ignored) {}
    }

    // ── Showing another phone's call ──

    /**
     * Which call each phone's ring is showing, and which calls are over. Each phone has one ring
     * notification, and word of one call can arrive after the next call has begun: the end of a
     * call that was turned down just as the caller tries again, or a ring over the slower link
     * once the call is over. Neither may touch the ring of another call. Pure, so it is
     * unit-tested.
     */
    static final class RingBook {
        private final Set<String> ended = new LinkedHashSet<>();
        private final Map<String, String> showing = new HashMap<>();

        /** False when that call is over, so that its ring must not appear. */
        synchronized boolean ring(String hostMac, String id) {
            if (ended.contains(hostMac + "|" + id)) return false;
            showing.put(hostMac, id);
            return true;
        }

        /** Notes the call as over. True when the ring showing may be its own, and has to go. */
        synchronized boolean end(String hostMac, String id) {
            ended.add(hostMac + "|" + id);
            if (ended.size() > MAX_ENDED) ended.remove(ended.iterator().next());
            return clear(hostMac, id);
        }

        /**
         * True when that phone's ring is this call's, and from then on it shows none. Also true
         * when nothing is known, as after a restart of the app, when a ring may still be showing.
         */
        synchronized boolean clear(String hostMac, String id) {
            if (isShowingAnother(hostMac, id)) return false;
            showing.remove(hostMac);
            return true;
        }

        synchronized boolean isShowingAnother(String hostMac, String id) {
            String shown = showing.get(hostMac);
            return shown != null && !shown.equals(id);
        }
    }

    /** Also the lock that keeps deciding about a ring and showing it in one piece. */
    private static final RingBook RINGS = new RingBook();

    static void onRemoteRing(Context context, CallEvent call) {
        synchronized (RINGS) {
            if (RINGS.ring(call.hostMac, call.id)) postRing(context, call, null);
        }
    }

    static void onRemoteEnd(Context context, CallEvent call) {
        synchronized (RINGS) {
            if (RINGS.end(call.hostMac, call.id)) cancel(context, call.hostMac);
        }
        if (call.missed) postMissed(context, call, null);
    }

    /** Says why a tap did nothing, unless the call is over by now. */
    static void onActionFailed(Context context, CallEvent call, String error, boolean typed) {
        synchronized (RINGS) {
            // The next call's ring replaced this one, sending spinner included.
            if (RINGS.isShowingAnother(call.hostMac, call.id)) return;
            if (RINGS.ring(call.hostMac, call.id)) postRing(context, call, error);
            else if (typed) showDone(context, call, error == null ? "Call ended" : error);
        }
    }

    /**
     * Ends a ring that was answered with a text, typed or picked. Android keeps such a
     * notification, with its sending spinner, when it is only cancelled; an update takes the
     * spinner away.
     */
    static void finishTyped(Context context, CallEvent call, String status) {
        synchronized (RINGS) {
            if (RINGS.clear(call.hostMac, call.id)) showDone(context, call, status);
        }
    }

    private static void showDone(Context context, CallEvent call, String status) {
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        if (nm == null) return;
        ensureChannels(nm);
        nm.notify(call.hostMac, NOTIF_CALL_RING_ID,
                new Notification.Builder(context, CHANNEL_MISSED)
                        .setSmallIcon(R.drawable.ic_phone)
                        .setContentTitle(call.caller())
                        .setContentText(status)
                        .setVisibility(Notification.VISIBILITY_PRIVATE)
                        .setOnlyAlertOnce(true)
                        // Silent: a group's child leaves alerting to a summary, and there is none.
                        .setGroup("call_done")
                        .setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY)
                        .setTimeoutAfter(DONE_TIMEOUT_MS)
                        .setAutoCancel(true)
                        .build());
    }

    /** Takes that call's ring down, and leaves the ring of a call that came after it. */
    static void cancelRing(Context context, CallEvent call) {
        synchronized (RINGS) {
            if (RINGS.clear(call.hostMac, call.id)) cancel(context, call.hostMac);
        }
    }

    private static void cancel(Context context, String hostMac) {
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        if (nm != null) nm.cancel(hostMac, NOTIF_CALL_RING_ID);
    }

    /**
     * Android shows three buttons at most below a notification, so Answer and Speaker sit next to
     * the caller and Decline and Reply SMS below. Tagged by phone: two may ring at once.
     */
    private static void postRing(Context context, CallEvent call, String error) {
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        if (nm == null) return;
        ensureChannels(nm);
        Notification.Builder b = ringBuilder(context, "Incoming call · " + call.host,
                error == null ? call.caller() : error,
                action(context, CallActionReceiver.ACTION_ANSWER, call, false),
                action(context, CallActionReceiver.ACTION_SPEAKER, call, false),
                action(context, CallActionReceiver.ACTION_DECLINE, call, false))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setTimeoutAfter(RING_TIMEOUT_MS);
        if (SmsRelayManager.isTextable(call.num)) {
            RemoteInput.Builder reply = new RemoteInput.Builder(SmsReplyReceiver.KEY_REPLY)
                    .setLabel("Decline with a text");
            // Android offers these below the call. A tap on one arrives like a typed text.
            CharSequence[] quick = QuickReplies.choices(context);
            if (quick.length > 0) reply.setChoices(quick);
            b.addAction(new Notification.Action.Builder(
                    Icon.createWithResource(context, R.drawable.ic_edit), "Reply SMS",
                    action(context, CallActionReceiver.ACTION_DECLINE_SMS, call, true))
                    .addRemoteInput(reply.build())
                    .setAuthenticationRequired(true)
                    .build());
        }
        nm.notify(call.hostMac, NOTIF_CALL_RING_ID, b.build());
    }

    /** What a real ring and a test of one have in common, so the test looks and sounds the same. */
    private static Notification.Builder ringBuilder(Context context, String title, String text,
                                                    PendingIntent answer, PendingIntent speaker,
                                                    PendingIntent decline) {
        RemoteViews row = new RemoteViews(context.getPackageName(), R.layout.notif_call);
        row.setTextViewText(R.id.call_title, title);
        row.setTextViewText(R.id.call_text, text);
        row.setOnClickPendingIntent(R.id.call_answer, answer);
        row.setOnClickPendingIntent(R.id.call_speaker, speaker);
        Notification publicVersion = new Notification.Builder(context, CHANNEL_INCOMING)
                .setSmallIcon(R.drawable.ic_phone)
                .setContentTitle("Incoming call")
                .setContentText("Unlock to view caller and answer")
                .setCategory(Notification.CATEGORY_CALL)
                .build();
        return new Notification.Builder(context, CHANNEL_INCOMING)
                .setSmallIcon(R.drawable.ic_phone)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.DecoratedCustomViewStyle())
                .setCustomContentView(row)
                .setCustomBigContentView(row)
                .setCustomHeadsUpContentView(row)
                .setCategory(Notification.CATEGORY_CALL)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setPublicVersion(publicVersion)
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(context, R.drawable.ic_close), "Decline",
                        decline)
                        .setAuthenticationRequired(true)
                        .build());
    }

    // ── A test ring ──

    /**
     * A ring that nobody is behind: the channel, sound and buttons of a real one, except that a
     * button only says that it works. It goes away by itself, and every test sounds again.
     */
    static void postTestRing(Context context, String host, String detail) {
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        if (nm == null) return;
        ensureChannels(nm);
        nm.notify(TEST_TAG, NOTIF_CALL_RING_ID, ringBuilder(context, "Test call · " + host, detail,
                testAction(context, "Answer"), testAction(context, "Speaker"),
                testAction(context, "Decline"))
                .setTimeoutAfter(TEST_RING_MS)
                .setAutoCancel(true)
                .build());
    }

    /** A button of the test ring was tapped. Returns what to tell the user. */
    static String onTestButton(Context context, String button) {
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        if (nm != null) nm.cancel(TEST_TAG, NOTIF_CALL_RING_ID);
        return testButtonText(button);
    }

    static String testButtonText(String button) {
        String name = RelayWire.clean(button, 20);
        return (name.isEmpty() ? "The button" : name) + " works. This was only a test.";
    }

    private static PendingIntent testAction(Context context, String button) {
        return PendingIntent.getBroadcast(context, NOTIF_CALL_RING_ID,
                new Intent(context, CallActionReceiver.class)
                        .setAction(CallActionReceiver.ACTION_TEST)
                        .setIdentifier(TEST_TAG + "|" + button)
                        .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                        .putExtra(CallActionReceiver.EXTRA_BUTTON, button),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** {@code status} replaces the time of day once a reply was sent or failed. */
    static void postMissed(Context context, CallEvent call, String status) {
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        if (nm == null) return;
        ensureChannels(nm);
        Notification.Builder b = new Notification.Builder(context, CHANNEL_MISSED)
                .setSmallIcon(R.drawable.ic_phone)
                .setContentTitle("Missed call · " + call.host)
                .setContentText(call.caller())
                .setSubText(status)
                .setCategory(Notification.CATEGORY_MISSED_CALL)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setOnlyAlertOnce(true)
                .setAutoCancel(true);
        if (SmsRelayManager.isTextable(call.num)) {
            b.addAction(SmsReplyReceiver.replyAction(context, "Reply SMS", call.num, call.name,
                    call.host, call.hostMac, SmsReplyReceiver.KIND_MISSED_CALL));
        }
        nm.notify(call.hostMac + "|" + call.num, NOTIF_CALL_MISSED_ID, b.build());
    }

    private static PendingIntent action(Context context, String action, CallEvent call,
                                        boolean typed) {
        Intent i = new Intent(context, CallActionReceiver.class)
                .setAction(action)
                .setIdentifier(call.hostMac + "|" + call.id)
                .putExtra(CallActionReceiver.EXTRA_CALL, formatRing(call));
        // Android writes the typed text into the intent, which only a mutable one allows.
        return PendingIntent.getBroadcast(context, NOTIF_CALL_RING_ID, i,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | (typed ? PendingIntent.FLAG_MUTABLE : PendingIntent.FLAG_IMMUTABLE));
    }

    private static void ensureChannels(NotificationManager nm) {
        NotificationChannel incoming = new NotificationChannel(CHANNEL_INCOMING,
                "Calls to your other phones", NotificationManager.IMPORTANCE_HIGH);
        incoming.setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
                new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build());
        incoming.enableVibration(true);
        incoming.setVibrationPattern(new long[] {0L, 900L, 600L, 900L, 600L, 900L});
        incoming.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);
        nm.createNotificationChannel(incoming);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL_MISSED,
                "Missed calls on your other phones", NotificationManager.IMPORTANCE_DEFAULT));
    }
}
