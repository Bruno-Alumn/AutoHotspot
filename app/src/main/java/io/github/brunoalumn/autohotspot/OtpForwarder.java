// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.drawable.Icon;
import android.util.Log;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONObject;

/**
 * Forwards one-time codes from incoming texts to the user's other phones over Bluetooth, with no
 * internet involved. Off unless the user turns it on. Only the code and the sender's name leave
 * the phone, never the message, and neither is ever stored or logged.
 */
final class OtpForwarder {
    static final String CMD_OTP_PREFIX = "OTP:";
    static final String RESP_OK_OTP = "OK:OTP";
    static final int NOTIF_OTP_ID = 1006;

    private static final String TAG = "AutoHotspotOtp";
    private static final String PREFS = "autohotspot_otp";
    private static final String KEY_ENABLED = "otp_forward_enabled";
    private static final String CHANNEL_OTP = "otp_codes";
    private static final long NOTIF_TIMEOUT_MS = 5 * 60_000L;
    private static final int MAX_SENDER_LENGTH = 40;

    /** Whole budget per phone, below the 10 s a broadcast receiver may stay in goAsync(). */
    private static final long SEND_BUDGET_MS = 9_000L;
    private static final long RETRY_DELAY_MS = 1_200L;
    private static final long MIN_RETRY_BUDGET_MS = 3_000L;

    private static final ExecutorService IO = Executors.newCachedThreadPool();
    private static final ScheduledExecutorService WATCHDOG =
            Executors.newSingleThreadScheduledExecutor();

    static final class OtpPayload {
        /** 4 to 8 digits, without separators. */
        final String code;
        final String sender;
        final long timestampMs;

        OtpPayload(String code, String sender, long timestampMs) {
            this.code = code == null ? "" : code;
            this.sender = cleanSender(sender);
            this.timestampMs = timestampMs;
        }
    }

    private OtpForwarder() {}

    // ── Preference ──

    static boolean isOtpForwardEnabled(Context context) {
        return prefs(context).getBoolean(KEY_ENABLED, false);
    }

    static void setOtpForwardEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // ── Extraction ──
    // Patterns run on normalized text: lower case, no accents, single spaces, line breaks kept.
    // [0-9] rather than \d, which matches every Unicode digit on Android.

    private static final Pattern CODE = Pattern.compile("[0-9]{4,8}");
    private static final Pattern URL = Pattern.compile("(?:https?://|www\\.)\\S+");

    /** Bounds keep out parts of phone and card numbers, amounts, dates, times and paths. */
    private static final Pattern CANDIDATE = Pattern.compile(
            "(?<![a-z0-9+/=€$£])(?<![0-9][.,:/ -])"
                    + "([0-9]{3}[ -][0-9]{3}|[0-9]{4}[ -][0-9]{4}|[0-9]{4,8})"
                    + "(?![a-z0-9/€$£%])(?![.,:/ -][0-9])");

    private static final String CODE_NOUN = "(?:otp|2fa|codigo|code|passcode|pin)";
    private static final String NOUN = "(?<![a-z0-9])(?:otp|2fa|codigo|code|passcode|pin|clave"
            + "|token|password|contrasena|un solo uso|one[- ]time|verificacion|verification)(?![a-z])";
    private static final String SIGNAL = "(?:" + NOUN + "|(?<![a-z0-9])(?:verify|verificar|log-?in"
            + "|log in|sign-?in|sign in|inicio de sesion|iniciar sesion|autenticacion"
            + "|authentication)(?![a-z]))";
    private static final Pattern ANY_SIGNAL = Pattern.compile(SIGNAL);
    private static final Pattern ANY_NOUN = Pattern.compile(NOUN);

    /** Codes that are not secrets. Replaced by "ref", which {@link #OTHER_NUMBER} rejects. */
    private static final Pattern OTHER_CODE = Pattern.compile(
            "\\bcodigo (?:postal|promocional|promo|qr|amigo|(?:de )?(?:descuento|barras|cliente"
                    + "|pedido|reserva|envio|seguimiento|recogida|referencia|cupon|error))\\b"
                    + "|\\b(?:zip|postal|promo|promotional|discount|coupon|voucher|referral|area"
                    + "|country|booking|order|tracking|qr|bar|pick-?up|gift|error|customer"
                    + "|reference|status) code\\b"
                    + "|\\bpalabras? clave\\b");

    /** Text right before a number that makes it something other than a code. */
    private static final Pattern OTHER_NUMBER = Pattern.compile(
            "\\b(?:pedido|order|factura|invoice|ref|referencia|reference|tracking|envio|seguimiento"
                    + "|shipment|expediente|reserva|booking|ticket|incidencia)"
                    + "(?: (?:number|numero|num|no|id|code))?(?: ?n[º°o])?(?: (?:is|es))?[ .:#]*$"
                    + "|\\b(?:cuenta|account|tarjeta|card)(?: (?:number|numero|no))? ?$"
                    + "|\\b(?:ending|terminad[ao]|acabad[ao])(?: (?:in|with|en))? ?$"
                    + "|(?:[*•]{2,}|x{2,}) ?$"
                    + "|\\b(?:al|to|call|llama|llamanos|tel|tfno|tlf|telefono|phone|movil)[ .:]*$"
                    + "|\\b(?:eur|usd|gbp|importe(?: de)?|amount(?: of)?)[ :]*$|[€$£] ?$");
    private static final Pattern UNIT_NEXT = Pattern.compile(
            "^ ?(?:[€$£%]|(?:euros?|eur|usd|gbp|dolares|dollars|pounds|pesos|mxn|gb|mb|sms|km|kg"
                    + "|min|mins|minutos?|minutes?|segundos?|seconds?|horas?|hours?|dias?|days?"
                    + "|puntos|points)\\b)");
    /** "G-" and "FB-" are Google's and Facebook's; any other "ABC-1234" is an ID. */
    private static final Pattern ID_PREFIX = Pattern.compile("([a-z0-9]+)-$");
    private static final Pattern CODE_PREFIX =
            Pattern.compile("g|fb|code|codigo|otp|pin|clave|passcode");
    /** 1900 to 2099, alone or as the start of a compact date. */
    private static final Pattern YEAR = Pattern.compile(
            "(?:19|20)[0-9]{2}(?:(?:0[1-9]|1[0-2])(?:0[1-9]|[12][0-9]|3[01]))?");

    /** Rest of the same sentence, at most n characters. The dot in "amazon.es" ends nothing. */
    private static String within(int n) {
        return "(?:(?![.!?] )[^\\n]){0," + n + "}?";
    }

    private static final String LINK = "(?:(?: (?:is|es))?[ ]?[:=]|[ ](?:is|es)|[ ][-–])";
    private static final String QUOTES = "[ \\n\"'«“(*]*";
    private static final Pattern INTRODUCED = Pattern.compile(
            NOUN + within(60) + LINK + QUOTES + "(?:g-|fb-)?$");
    private static final Pattern ADJACENT = Pattern.compile(
            SIGNAL + "[ :=#-]*" + QUOTES + "(?:g-|fb-)?$");
    private static final Pattern IS_YOUR_CODE = Pattern.compile(
            "^[\"'»”)*]* (?:is|es|as|como) " + within(60) + SIGNAL);
    private static final Pattern IMPERATIVE = Pattern.compile(
            "\\b(?:use|usa|utiliza|enter|type|introduce|introduzca|ingresa|ingrese|escribe)[ :]*$");
    private static final Pattern NOUN_BEFORE = Pattern.compile(NOUN + within(30) + "$");
    private static final Pattern NOUN_AFTER = Pattern.compile("^" + within(40) + NOUN);
    private static final Pattern STARTS_ALONE = Pattern.compile("(?:^|\\n|[.!?] )[ ]*$");
    private static final Pattern ENDS_ALONE = Pattern.compile("^[ ]*(?:$|\\n|[.!?](?:\\s|$))");

    /** A year only counts when the text plainly calls it a code. */
    private static final Pattern YEAR_INTRODUCED = Pattern.compile(
            "\\b(?:" + CODE_NOUN + "|clave)(?: (?:de|of|for|para) [a-z]+){0,2}"
                    + "(?:(?: (?:is|es))?[ ]?[:=]| (?:is|es))[ ]*$");
    private static final Pattern YEAR_IS_YOUR_CODE = Pattern.compile(
            "^ (?:is|es) (?:your|tu|su) (?:[a-z]+ ){0,2}" + CODE_NOUN + "\\b");

    /** The one-time code in a text message, or null when it holds none. */
    static OtpPayload extractOtp(String sender, String body, long nowMs) {
        if (body == null) return null;
        String text = normalize(body);
        text = URL.matcher(text).replaceAll(" ");
        text = OTHER_CODE.matcher(text).replaceAll("ref");
        if (!ANY_SIGNAL.matcher(text).find()) return null;

        String best = null;
        int bestScore = 0;
        Matcher m = CANDIDATE.matcher(text);
        while (m.find()) {
            String code = m.group(1).replaceAll("[ -]", "");
            int score = score(code, text, m.start(1), m.end(1));
            if (score > bestScore) {
                best = code;
                bestScore = score;
            }
        }
        return best == null ? null : new OtpPayload(best, sender, nowMs);
    }

    /** 0 means not a code; otherwise higher is more certain. */
    private static int score(String code, String text, int start, int end) {
        String before = text.substring(0, start);
        String after = text.substring(end);
        if (OTHER_NUMBER.matcher(before).find() || UNIT_NEXT.matcher(after).find()) return 0;
        Matcher id = ID_PREFIX.matcher(before);
        if (id.find() && !CODE_PREFIX.matcher(id.group(1)).matches()) return 0;
        if (YEAR.matcher(code).matches()) {
            return YEAR_INTRODUCED.matcher(before).find()
                    || YEAR_IS_YOUR_CODE.matcher(after).find() ? 3 : 0;
        }
        if (INTRODUCED.matcher(before).find() || ADJACENT.matcher(before).find()
                || IS_YOUR_CODE.matcher(after).find()) return 3;
        if (IMPERATIVE.matcher(before).find()) return 2;
        if (STARTS_ALONE.matcher(before).find() && ENDS_ALONE.matcher(after).find()
                && ANY_NOUN.matcher(text).find()) return 2;
        return NOUN_BEFORE.matcher(before).find() || NOUN_AFTER.matcher(after).find() ? 1 : 0;
    }

    private static String normalize(String s) {
        return Normalizer.normalize(s, Normalizer.Form.NFD)
                .replaceAll("\\p{M}+", "")
                .toLowerCase(Locale.ROOT)
                .replaceAll("[\\t\\u00A0\\u2007\\u202F ]+", " ")
                .replaceAll("[\\u2010\\u2011]", "-")
                .replaceAll(" ?[\\r\\n]+ ?", "\n")
                .trim();
    }

    // ── Wire format ──

    /** One line without the trailing newline, or "" when there is no valid code to send. */
    static String formatOtpCommand(OtpPayload otp) {
        if (otp == null || !CODE.matcher(otp.code).matches()) return "";
        try {
            JSONObject o = new JSONObject();
            o.put("code", otp.code);
            o.put("from", otp.sender);
            o.put("ts", otp.timestampMs);
            return CMD_OTP_PREFIX + o;
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** Null when the line isn't a valid OTP command. A missing or future time becomes nowMs. */
    static OtpPayload parseOtpCommand(String line, long nowMs) {
        if (line == null) return null;
        String t = line.trim();
        if (!t.startsWith(CMD_OTP_PREFIX)) return null;
        try {
            JSONObject o = new JSONObject(t.substring(CMD_OTP_PREFIX.length()).trim());
            String code = o.optString("code", "");
            if (!CODE.matcher(code).matches()) return null;
            long ts = o.optLong("ts", 0L);
            return new OtpPayload(code, o.optString("from", ""),
                    ts > 0L && ts <= nowMs ? ts : nowMs);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String cleanSender(String sender) {
        if (sender == null) return "";
        String s = sender.replaceAll("[\\p{Cc}\\p{Cf}]+", " ").trim();
        return s.length() <= MAX_SENDER_LENGTH ? s : s.substring(0, MAX_SENDER_LENGTH).trim();
    }

    // ── Receiving phone ──

    static void postOtpNotification(Context context, OtpPayload otp) {
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        if (nm == null || otp == null || !CODE.matcher(otp.code).matches()) return;
        nm.createNotificationChannel(new NotificationChannel(
                CHANNEL_OTP, "Codes from your other phones", NotificationManager.IMPORTANCE_HIGH));

        Intent copy = new Intent(context, OtpCopyReceiver.class)
                .setAction(OtpCopyReceiver.ACTION_COPY_OTP)
                .putExtra(OtpCopyReceiver.EXTRA_CODE, otp.code);
        PendingIntent onCopy = PendingIntent.getBroadcast(context, NOTIF_OTP_ID, copy,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        nm.notify(NOTIF_OTP_ID, new Notification.Builder(context, CHANNEL_OTP)
                .setSmallIcon(R.drawable.ic_hotspot_tile)
                .setContentTitle("Code from "
                        + (otp.sender.isEmpty() ? "unknown sender" : otp.sender))
                .setContentText(otp.code)
                .setCategory(Notification.CATEGORY_MESSAGE)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setAutoCancel(true)
                .setTimeoutAfter(NOTIF_TIMEOUT_MS)
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(context, R.drawable.ic_copy),
                        "Copy " + otp.code, onCopy)
                        .setAuthenticationRequired(true)
                        .build())
                .build());
    }

    static void cancelOtpNotification(Context context) {
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        if (nm != null) nm.cancel(NOTIF_OTP_ID);
    }

    // ── Sending phone ──

    static void forwardToSavedPeers(Context context, OtpPayload otp) {
        forwardToSavedPeers(context, otp, null);
    }

    /**
     * Does nothing unless forwarding is on. onDone, if given, always runs exactly once, on any
     * thread and within about {@link #SEND_BUDGET_MS}: use it to finish a goAsync() broadcast.
     */
    static void forwardToSavedPeers(Context context, OtpPayload otp, Runnable onDone) {
        Context app = context.getApplicationContext();
        String line = formatOtpCommand(otp);
        BluetoothAdapter adapter = line.isEmpty() || !isOtpForwardEnabled(app)
                ? null : readyAdapter(app);
        List<HotspotPeerStore.Peer> peers =
                adapter == null ? List.of() : HotspotPeerStore.loadPeers(app);
        if (peers.isEmpty()) {
            if (onDone != null) onDone.run();
            return;
        }
        AtomicInteger left = new AtomicInteger(peers.size());
        for (HotspotPeerStore.Peer peer : peers) {
            IO.execute(() -> {
                try {
                    sendWithRetry(adapter, peer.btAddress, line);
                } finally {
                    if (left.decrementAndGet() == 0 && onDone != null) onDone.run();
                }
            });
        }
    }

    private static BluetoothAdapter readyAdapter(Context app) {
        if (app.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED) return null;
        BluetoothManager bm = app.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = bm != null ? bm.getAdapter() : null;
        return adapter != null && adapter.isEnabled() ? adapter : null;
    }

    /** The retry covers a collision with a status check HotspotClient has open to that phone. */
    private static void sendWithRetry(BluetoothAdapter adapter, String address, String line) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SEND_BUDGET_MS);
        try {
            BluetoothDevice target = adapter.getRemoteDevice(address);
            if (target.getBondState() != BluetoothDevice.BOND_BONDED) return;
            if (send(target, line, SEND_BUDGET_MS)) return;
            long leftMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                    - RETRY_DELAY_MS;
            if (leftMs < MIN_RETRY_BUDGET_MS) return;
            Thread.sleep(RETRY_DELAY_MS);
            send(target, line, leftMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            // Bad address, or the Bluetooth permission was revoked meanwhile.
            Log.d(TAG, "Code not forwarded: " + e.getClass().getSimpleName());
        }
    }

    /** True once the phone answered, even with an error: an old version won't change its mind. */
    private static boolean send(BluetoothDevice target, String line, long timeoutMs) {
        ScheduledFuture<?> watchdog = null;
        try (BluetoothSocket socket =
                     target.createRfcommSocketToServiceRecord(HotspotProtocol.SERVICE_UUID)) {
            // RFCOMM never times out by itself; closing the socket unblocks connect and read.
            watchdog = WATCHDOG.schedule(() -> {
                try { socket.close(); } catch (Throwable ignored) {}
            }, timeoutMs, TimeUnit.MILLISECONDS);
            socket.connect();
            OutputStream out = socket.getOutputStream();
            out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            // Wait for the reply: closing right after the write can drop it.
            String reply = new BufferedReader(new InputStreamReader(
                    socket.getInputStream(), StandardCharsets.UTF_8)).readLine();
            if (reply != null && !RESP_OK_OTP.equals(reply.trim())) {
                Log.d(TAG, "A phone declined the code");
            }
            return reply != null;
        } catch (IOException e) {
            return false; // Out of reach, or not listening.
        } finally {
            if (watchdog != null) watchdog.cancel(false);
        }
    }
}
