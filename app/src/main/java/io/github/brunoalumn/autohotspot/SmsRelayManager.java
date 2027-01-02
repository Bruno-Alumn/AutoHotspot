// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.service.notification.StatusBarNotification;
import android.telephony.SmsManager;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import android.util.Log;
import androidx.core.app.NotificationCompat;
import androidx.core.app.Person;
import androidx.core.app.RemoteInput;
import androidx.core.content.ContextCompat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Shows texts to one phone on the user's other phones and sends the replies typed there. Off
 * unless the user turns it on. A text lives in the notification only; it is never stored or logged.
 */
final class SmsRelayManager {
    static final String CMD_IN_PREFIX = "SMS_IN:";
    static final String CMD_SEND_PREFIX = "SMS_SEND:";
    static final String RESP_OK_SEND = "OK:SMS_SEND";
    static final String RESP_OK_IN = "OK:SMS_IN";
    static final String ERR_NO_SMS_PERM = HotspotProtocol.RESP_ERR_PREFIX + "NO_SMS_PERM";
    static final String ERR_SMS_FAILED = HotspotProtocol.RESP_ERR_PREFIX + "SMS_FAILED";

    static final int NOTIF_SMS_BASE_ID = 1020;
    static final int NOTIF_SMS_SLOTS = 50;
    /** Ten texts' worth. Android takes longer ones, but nobody types that into a notification. */
    static final int MAX_REPLY = 1_600;
    static final int MAX_BODY = 10_000;
    private static final int MAX_SIMS_KNOWN = 200;

    private static final String TAG = "AutoHotspotSmsRelay";
    private static final String CHANNEL_SMS = "relayed_sms";
    private static final String ACTION_SENT = "io.github.brunoalumn.autohotspot.action.SMS_SENT";
    /** How long to wait for the network's verdict before trusting Android to keep trying. */
    static final long SENT_WAIT_MS = 6_000L;
    private static final Pattern TEXTABLE = Pattern.compile("\\+?[0-9]{3,15}");

    /** One received text, as it travels in SMS_IN. */
    static final class IncomingSms {
        final String id;
        final String num;
        final String name;
        final String body;
        final String host;
        final String hostMac;
        final long ts;
        /** The one-time code in the text when codes are shared too, else empty. */
        final String code;

        IncomingSms(String id, String num, String name, String body, String host, String hostMac,
                    long ts, String code) {
            this.id = id == null ? "" : id;
            this.num = RelayWire.clean(num, RelayWire.MAX_NUMBER);
            this.name = RelayWire.clean(name, RelayWire.MAX_NAME);
            this.body = RelayWire.clip(body == null ? "" : body, MAX_BODY);
            this.host = RelayWire.clean(host, RelayWire.MAX_NAME);
            this.hostMac = WifiPeerStore.normalizeMac(hostMac);
            this.ts = ts;
            this.code = code != null && code.matches("[0-9]{4,8}") ? code : "";
        }

        IncomingSms from(String mac, String hostName) {
            return new IncomingSms(id, num, name, body, hostName, mac, ts, code);
        }
    }

    /** One text to send, as it travels in SMS_SEND and CALL_DECLINE_SMS. */
    static final class OutgoingSms {
        final String id;
        final String to;
        final String body;
        /** The ringing call this answers, or empty. */
        final String call;

        OutgoingSms(String id, String to, String body, String call) {
            this.id = id == null ? "" : id;
            this.to = to == null ? "" : to.trim();
            this.body = body == null ? "" : body.trim();
            this.call = call == null ? "" : call;
        }
    }

    /** Which SIM each number last texted, so a reply leaves from the same one. Memory only. */
    private static final Map<String, Integer> SIM_OF = Collections.synchronizedMap(
            new LinkedHashMap<String, Integer>() {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Integer> eldest) {
                    return size() > MAX_SIMS_KNOWN;
                }
            });

    private SmsRelayManager() {}

    /** Leave the SIM to Android. Its ids start at 0. */
    static final int NO_SIM = -1;

    /**
     * The SIM to send from, or {@link #NO_SIM} for the one Android would take. On a phone with two
     * SIMs set to ask every time, Android puts that question on a screen nobody is looking at, and
     * the text never leaves. So without a SIM for texts, the one for calls sends, or else the one
     * for mobile data. Pure, so it is unit-tested.
     */
    static int pickSim(Integer known, int defaultSms, int defaultVoice, int defaultData) {
        return pickSim(known, null, defaultSms, defaultVoice, defaultData);
    }

    /**
     * Same as {@link #pickSim(Integer, int, int, int)}, ignoring {@code known} when
     * {@code activeSubIds} is provided and no longer contains it (e.g. disabled/removed eSIM).
     */
    static int pickSim(Integer known, Set<Integer> activeSubIds, int defaultSms,
                       int defaultVoice, int defaultData) {
        if (known != null && known >= 0
                && (activeSubIds == null || activeSubIds.contains(known))) {
            return known;
        }
        if (defaultSms >= 0) return NO_SIM;
        if (defaultVoice >= 0) return defaultVoice;
        return defaultData >= 0 ? defaultData : NO_SIM;
    }

    @SuppressLint("MissingPermission")
    private static Set<Integer> activeSubIds(Context app) {
        if (app == null || app.checkSelfPermission(Manifest.permission.READ_PHONE_STATE)
                != PackageManager.PERMISSION_GRANTED) {
            return null;
        }
        SubscriptionManager sm = app.getSystemService(SubscriptionManager.class);
        if (sm == null) return null;
        try {
            List<SubscriptionInfo> list = sm.getActiveSubscriptionInfoList();
            if (list == null) return null;
            Set<Integer> ids = new HashSet<>();
            for (SubscriptionInfo info : list) {
                if (info != null) ids.add(info.getSubscriptionId());
            }
            return ids;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Whether a failed text is a reason to try another SIM next time. Not while this one is known
     * to be in the phone: a moment without signal would send the retry from the user's other
     * number.
     */
    static boolean mayForgetSim(int known, Set<Integer> activeSubIds) {
        return activeSubIds == null || !activeSubIds.contains(known);
    }

    private static int simFor(String key, Set<Integer> active) {
        Integer known = SIM_OF.get(key);
        if (known != null && active != null && !active.contains(known)) {
            SIM_OF.remove(key, known);
            known = null;
        }
        try {
            return pickSim(known, active, SmsManager.getDefaultSmsSubscriptionId(),
                    SubscriptionManager.getDefaultVoiceSubscriptionId(),
                    SubscriptionManager.getDefaultDataSubscriptionId());
        } catch (RuntimeException e) {
            return known == null ? NO_SIM : known;
        }
    }

    static void noteSim(String number, int subscriptionId) {
        if (SubscriptionManager.isValidSubscriptionId(subscriptionId)) {
            SIM_OF.put(dialable(number), subscriptionId);
        }
    }

    // ── Wire format ──

    static String formatIncoming(IncomingSms sms) {
        try {
            JSONObject o = new JSONObject()
                    .put("id", sms.id)
                    .put("num", sms.num)
                    .put("name", sms.name)
                    .put("body", sms.body)
                    .put("host", sms.host)
                    .put("hostMac", sms.hostMac)
                    .put("ts", sms.ts);
            if (!sms.code.isEmpty()) o.put("code", sms.code);
            return CMD_IN_PREFIX + o;
        } catch (JSONException e) {
            return "";
        }
    }

    static IncomingSms parseIncoming(String line) {
        JSONObject o = RelayWire.body(CMD_IN_PREFIX, line);
        String id = RelayWire.optString(o, "id");
        if (o == null || id.isEmpty() || id.length() > RelayWire.MAX_ID) return null;
        IncomingSms sms = new IncomingSms(id, RelayWire.optString(o, "num"),
                RelayWire.optString(o, "name"), RelayWire.optString(o, "body"),
                RelayWire.optString(o, "host"), RelayWire.optString(o, "hostMac"),
                o.optLong("ts", 0L), RelayWire.optString(o, "code"));
        return sms.num.isEmpty() && sms.body.isEmpty() ? null : sms;
    }

    static String formatSend(OutgoingSms sms) {
        return format(CMD_SEND_PREFIX, sms);
    }

    static String formatDeclineSms(OutgoingSms sms) {
        return format(CallRelayManager.CMD_DECLINE_SMS_PREFIX, sms);
    }

    private static String format(String prefix, OutgoingSms sms) {
        try {
            JSONObject o = new JSONObject()
                    .put("id", sms.id)
                    .put("to", sms.to)
                    .put("body", sms.body);
            if (!sms.call.isEmpty()) o.put("call", sms.call);
            return prefix + o;
        } catch (JSONException e) {
            return "";
        }
    }

    static OutgoingSms parseSend(String line) {
        return parseOutgoing(CMD_SEND_PREFIX, line);
    }

    static OutgoingSms parseDeclineSms(String line) {
        return parseOutgoing(CallRelayManager.CMD_DECLINE_SMS_PREFIX, line);
    }

    /**
     * Null without a number that can get a text and something to say. Also null when the id is too
     * long to remember, since the text would then be sent again with every repeat.
     */
    private static OutgoingSms parseOutgoing(String prefix, String line) {
        JSONObject o = RelayWire.body(prefix, line);
        if (o == null) return null;
        OutgoingSms sms = new OutgoingSms(RelayWire.optString(o, "id"),
                RelayWire.optString(o, "to"), RelayWire.optString(o, "body"),
                RelayWire.optString(o, "call"));
        return sms.id.length() <= RelayWire.MAX_ID && isTextable(sms.to)
                && !sms.body.isEmpty() && sms.body.length() <= MAX_REPLY ? sms : null;
    }

    /** Senders like "BBVA" and hidden callers can't be answered. */
    static boolean isTextable(String number) {
        return TEXTABLE.matcher(dialable(number)).matches();
    }

    static String dialable(String number) {
        return SmsCompose.normalizeNumber(number);
    }

    static int notificationId(String hostMac, String number) {
        return NOTIF_SMS_BASE_ID + Math.floorMod((hostMac + "|" + number).hashCode(), NOTIF_SMS_SLOTS);
    }

    /** What went wrong on {@code host}, or on the way there when {@code reply} is null. */
    static String describeError(String host, String reply) {
        if (reply == null) return "Couldn't reach " + host;
        switch (reply.trim()) {
            case "ERR:NO_SMS_PERM":
                return "Allow SMS in AutoHotspot on " + host;
            case "ERR:NO_CALL_PERM":
                return "Allow phone calls in AutoHotspot on " + host;
            case "ERR:NOT_RINGING":
                return "The call isn't ringing any more";
            case "ERR:RELAY_OFF":
                return "Share calls & texts is off on " + host;
            case "ERR:SMS_FAILED":
                return host + " couldn't send the text";
            default:
                return host + " couldn't do that";
        }
    }

    // ── The phone with the SIM ──

    /**
     * Sends a received text to the other phones. A phone that doesn't take texts but shares login
     * codes still gets the code by itself, so nobody is alerted twice.
     */
    static void forwardIncoming(Context context, String number, String body,
                                OtpForwarder.OtpPayload otp, Runnable onDone) {
        Context app = context.getApplicationContext();
        PeerRelayClient.forEachTarget(app, incomingSender(app, number, body, otp), onDone);
    }

    private static java.util.function.Consumer<String> incomingSender(
            Context app, String number, String body, OtpForwarder.OtpPayload otp) {
        String id = WifiCrypto.newId();
        long now = System.currentTimeMillis();
        String otpLine = OtpForwarder.formatOtpCommand(otp, id);
        return mac -> {
            // Built here because the contact lookup may not run on the main thread.
            String line = formatIncoming(new IncomingSms(id, number,
                    CallRelayManager.contactName(app, number), body,
                    PeerRelayClient.localName(app), CallRelayManager.selfMac(app), now,
                    otp == null ? "" : otp.code));
            long started = System.nanoTime();
            PeerRelayClient.Result r = PeerRelayClient.exchange(app, mac, line, true,
                    PeerRelayClient.PUSH_BUDGET_MS);
            if (r.reply == null || r.isOk() || otpLine.isEmpty()) return;
            long left = PeerRelayClient.PUSH_BUDGET_MS
                    - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            if (left <= 0L) return;
            PeerRelayClient.exchange(app, mac, otpLine, true, left);
        };
    }

    static String sendRequested(Context context, String line) {
        OutgoingSms sms = parseSend(line);
        if (sms == null) return CallRelayManager.ERR_BAD_REQUEST;
        String error = send(context, sms);
        return error == null ? RESP_OK_SEND : error;
    }

    /**
     * Sends a real text and waits a moment for the network to take it, so the other phone doesn't
     * claim it was sent when this one has no signal. Null on success, else the error reply.
     */
    @SuppressLint("MissingPermission")
    static String send(Context context, OutgoingSms sms) {
        Context app = context.getApplicationContext();
        if (app.checkSelfPermission(Manifest.permission.SEND_SMS)
                != PackageManager.PERMISSION_GRANTED) return ERR_NO_SMS_PERM;
        SmsManager manager = app.getSystemService(SmsManager.class);
        if (manager == null) return ERR_SMS_FAILED;
        String key = dialable(sms.to);
        Integer knownSim = SIM_OF.get(key);
        Set<Integer> active = activeSubIds(app);
        int sim = simFor(key, active);
        boolean forgetSim = knownSim != null && sim == knownSim
                && mayForgetSim(knownSim, active);
        ArrayList<String> parts;
        try {
            if (sim != NO_SIM) manager = manager.createForSubscriptionId(sim);
            parts = manager.divideMessage(sms.body);
        } catch (RuntimeException e) {
            if (forgetSim) SIM_OF.remove(key, knownSim);
            Log.w(TAG, "Text not sent: " + e.getClass().getSimpleName());
            return ERR_SMS_FAILED;
        }
        if (parts == null || parts.isEmpty()) return ERR_SMS_FAILED;

        String action = ACTION_SENT + "." + WifiCrypto.newId();
        CountDownLatch pending = new CountDownLatch(parts.size());
        AtomicBoolean failed = new AtomicBoolean();
        BroadcastReceiver onSent = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                if (getResultCode() != Activity.RESULT_OK) failed.set(true);
                pending.countDown();
            }
        };
        ContextCompat.registerReceiver(app, onSent, new IntentFilter(action),
                ContextCompat.RECEIVER_NOT_EXPORTED);
        try {
            ArrayList<PendingIntent> results = new ArrayList<>();
            for (int i = 0; i < parts.size(); i++) {
                results.add(PendingIntent.getBroadcast(app, i,
                        new Intent(action).setPackage(app.getPackageName()),
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_ONE_SHOT));
            }
            manager.sendMultipartTextMessage(key, null, parts, results, null);
            pending.await(SENT_WAIT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            if (forgetSim) SIM_OF.remove(key, knownSim);
            Log.w(TAG, "Text not sent: " + e.getClass().getSimpleName());
            return ERR_SMS_FAILED;
        } finally {
            try {
                app.unregisterReceiver(onSent);
            } catch (IllegalArgumentException ignored) {}
        }
        if (failed.get()) {
            if (forgetSim) SIM_OF.remove(key, knownSim);
            return ERR_SMS_FAILED;
        }
        return null;
    }

    // ── The phone that shows it ──

    static void onRemoteSms(Context context, IncomingSms sms) {
        Person sender = new Person.Builder()
                .setName((sms.name.isEmpty() ? sms.num : sms.name) + " · via " + sms.host)
                .setKey(sms.hostMac + "|" + sms.num)
                .build();
        post(context, sms.num, sms.name, sms.host, sms.hostMac, sms.code,
                new NotificationCompat.MessagingStyle.Message(sms.body, sms.ts, sender), null, true);
    }

    /** Shows how a typed reply went. This also takes Android's sending spinner away. */
    static void onReplied(Context context, String num, String name, String host, String hostMac,
                          String text, String error) {
        Person notSent = error == null ? null : new Person.Builder().setName("Not sent").build();
        post(context, num, name, host, hostMac, "",
                text.isEmpty() ? null : new NotificationCompat.MessagingStyle.Message(
                        error == null ? text : error + ": “" + text + "”",
                        System.currentTimeMillis(), notSent),
                error == null ? "Sent via " + host : error, false);
    }

    /** One notification per conversation, which keeps its earlier texts until it is dismissed. */
    private static synchronized void post(Context context, String num, String name, String host, String hostMac,
                             String code, NotificationCompat.MessagingStyle.Message message,
                             String status, boolean alert) {
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        if (nm == null) return;
        nm.createNotificationChannel(new NotificationChannel(CHANNEL_SMS,
                "Texts from your other phones", NotificationManager.IMPORTANCE_HIGH));
        // The tag keeps two conversations apart when their numbers land on the same id.
        String tag = hostMac + "|" + num;
        int id = notificationId(hostMac, num);

        NotificationCompat.MessagingStyle existing = null;
        for (StatusBarNotification shown : nm.getActiveNotifications()) {
            if (shown.getId() == id && tag.equals(shown.getTag())) {
                existing = NotificationCompat.MessagingStyle
                        .extractMessagingStyleFromNotification(shown.getNotification());
            }
        }
        NotificationCompat.MessagingStyle style =
                new NotificationCompat.MessagingStyle(new Person.Builder().setName("You").build());
        if (existing != null) {
            java.util.List<NotificationCompat.MessagingStyle.Message> prev = existing.getMessages();
            int maxKeep = message != null ? 14 : 15;
            int start = Math.max(0, prev.size() - maxKeep);
            for (int i = start; i < prev.size(); i++) {
                style.addMessage(prev.get(i));
            }
        }
        if (message != null) style.addMessage(message);
        if (style.getMessages().isEmpty()) return;

        NotificationCompat.Builder b = new NotificationCompat.Builder(context, CHANNEL_SMS)
                .setSmallIcon(R.drawable.ic_phone)
                .setStyle(style)
                .setSubText(status)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setOnlyAlertOnce(!alert)
                .setAutoCancel(true);
        if (!code.isEmpty()) {
            b.addAction(new NotificationCompat.Action.Builder(R.drawable.ic_copy, "Copy " + code,
                    OtpCopyReceiver.copyIntent(context, code, false))
                    .setAuthenticationRequired(true).build());
        }
        if (isTextable(num)) {
            b.addAction(new NotificationCompat.Action.Builder(R.drawable.ic_edit, "Reply",
                    SmsReplyReceiver.replyIntent(context, num, name, host, hostMac,
                            SmsReplyReceiver.KIND_SMS))
                    .addRemoteInput(new RemoteInput.Builder(SmsReplyReceiver.KEY_REPLY)
                            .setLabel("Reply via " + host).build())
                    .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
                    .setAuthenticationRequired(true)
                    .build());
        }
        nm.notify(tag, id, b.build());
    }
}
