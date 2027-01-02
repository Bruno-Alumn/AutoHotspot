// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.provider.Telephony;
import android.telephony.SmsMessage;
import android.telephony.SubscriptionManager;
import android.util.Log;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Keeps the data plan in step with Vodafone's own renewal and usage texts, and hands new texts to
 * {@link SmsRelayManager} and login codes to {@link OtpForwarder}. Each is off unless the user
 * turns it on. Message text is never stored or logged, and only goes to the user's own phones.
 */
public final class VodafoneSmsReceiver extends BroadcastReceiver {
    private static final String TAG = "AutoHotspotSms";
    private static final String PREFS = "autohotspot_sms_sync";
    private static final String KEY_ENABLED = "sms_sync_enabled";
    private static final String KEY_LAST_SUMMARY = "last_sync_summary";
    private static final String KEY_LAST_TIME_MS = "last_sync_time_ms";

    static boolean isSmsSyncEnabled(Context context) {
        return prefs(context).getBoolean(KEY_ENABLED, false);
    }

    static void setSmsSyncEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply();
    }

    /** Such as "Auto-synced 12.5 GB from Vodafone SMS", or "" before the first sync. */
    static String getLastSyncSummary(Context context) {
        return prefs(context).getString(KEY_LAST_SUMMARY, "");
    }

    /** 0 before the first sync. */
    static long getLastSyncTimeMs(Context context) {
        return prefs(context).getLong(KEY_LAST_TIME_MS, 0L);
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null
                || !Telephony.Sms.Intents.SMS_RECEIVED_ACTION.equals(intent.getAction())) return;
        boolean syncPlan = isSmsSyncEnabled(context) && DataPlanTracker.loadConfig(context).enabled;
        boolean forwardOtp = OtpForwarder.sharesFromThisPhone(context);
        boolean relayTexts = CallRelayManager.sharesFromThisPhone(context);
        if (!syncPlan && !forwardOtp && !relayTexts) return;
        try {
            long now = System.currentTimeMillis();
            List<Consumer<Runnable>> sends = new ArrayList<>();
            boolean otpSent = false;
            for (Map.Entry<String, StringBuilder> sms : bodiesBySender(intent).entrySet()) {
                String sender = sms.getKey();
                String body = sms.getValue().toString();
                OtpForwarder.OtpPayload otp =
                        forwardOtp ? OtpForwarder.extractOtp(sender, body, now) : null;
                if (relayTexts) {
                    int subId = intent.getIntExtra(
                            SubscriptionManager.EXTRA_SUBSCRIPTION_INDEX,
                            SubscriptionManager.INVALID_SUBSCRIPTION_ID);
                    if (!SubscriptionManager.isValidSubscriptionId(subId)) {
                        subId = intent.getIntExtra("subscription",
                                SubscriptionManager.INVALID_SUBSCRIPTION_ID);
                    }
                    SmsRelayManager.noteSim(sender, subId);
                    // The code travels with the text, so it doesn't buzz a second time.
                    sends.add(done -> SmsRelayManager.forwardIncoming(context, sender, body, otp, done));
                } else if (otp != null && !otpSent) {
                    otpSent = true;
                    sends.add(done -> OtpForwarder.forwardToSavedPeers(context, otp, done));
                }
                if (syncPlan) apply(context, VodafoneSmsParser.parse(sender, body), now);
            }
            if (!sends.isEmpty()) {
                PendingResult pending = goAsync();
                Runnable finish = PeerRelayClient.once(pending::finish);
                AtomicInteger left = new AtomicInteger(sends.size());
                Runnable done = () -> {
                    if (left.decrementAndGet() == 0) finish.run();
                };
                for (Consumer<Runnable> send : sends) {
                    try {
                        send.accept(done);
                    } catch (RuntimeException e) {
                        Log.w(TAG, "Could not relay SMS: " + e.getClass().getSimpleName());
                        done.run();
                    }
                }
            }
        } catch (RuntimeException e) {
            // Malformed messages must not crash the app. The exception class alone: its message
            // could quote the SMS.
            Log.w(TAG, "Could not read SMS: " + e.getClass().getSimpleName());
        }
    }

    private static Map<String, StringBuilder> bodiesBySender(Intent intent) {
        Map<String, StringBuilder> bodies = new LinkedHashMap<>();
        SmsMessage[] parts = Telephony.Sms.Intents.getMessagesFromIntent(intent);
        if (parts == null) return bodies;
        for (SmsMessage part : parts) {
            if (part == null) continue;
            String sender = part.getOriginatingAddress();
            String body = part.getMessageBody();
            if (sender == null || body == null) continue;
            bodies.computeIfAbsent(sender, k -> new StringBuilder()).append(body);
        }
        return bodies;
    }

    private static void apply(Context context, VodafoneSmsParser.ParsedSms parsed, long now) {
        // Reloaded per message, as an earlier one may have changed the plan.
        DataPlanTracker.PlanConfig cfg = DataPlanTracker.loadConfig(context);
        switch (parsed.type) {
            case RENEWED: {
                double totalGb = parsed.hasGb() ? parsed.gbValue : cfg.totalGb;
                if (totalGb <= 0.0) return;
                int cycleDays = parsed.hasCycleDays
                        ? parsed.cycleDays
                        : (cfg.cycleDays > 0 ? cfg.cycleDays : VodafoneSmsParser.DEFAULT_CYCLE_DAYS);
                DataPlanTracker.saveConfig(context, totalGb, totalGb,
                        cycleDays, cycleDays, now);
                record(context, "Auto-renewed " + formatGb(totalGb) + " for " + cycleDays
                        + (cycleDays == 1 ? " day" : " days") + " from Vodafone SMS", now);
                return;
            }
            case REMAINING_GB:
                syncRemaining(context, cfg, parsed.gbValue, now);
                return;
            case PERCENT_USED:
                syncRemaining(context, cfg,
                        cfg.totalGb * Math.max(0.0, (100 - parsed.percentUsed) / 100.0), now);
                return;
            default:
        }
    }

    private static void syncRemaining(Context context, DataPlanTracker.PlanConfig cfg,
                                      double gb, long now) {
        if (cfg.totalGb <= 0.0) return; // DataPlanTracker ignores it, so don't report a sync.
        DataPlanTracker.syncRemaining(context, gb, now);
        record(context, "Auto-synced " + formatGb(gb) + " from Vodafone SMS", now);
    }

    private static void record(Context context, String summary, long now) {
        prefs(context).edit()
                .putString(KEY_LAST_SUMMARY, summary)
                .putLong(KEY_LAST_TIME_MS, now)
                .apply();
    }

    /** "12.5 GB", "150 GB", "0.49 GB". */
    private static String formatGb(double gb) {
        return PeerUiModel.trimZero(gb) + " GB";
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
