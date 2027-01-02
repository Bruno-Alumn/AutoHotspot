// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.widget.LinearLayout;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.textfield.TextInputLayout;

/** The data plan dialogs, identical on Home and in Settings. {@code onSaved} runs after a change. */
final class PlanDialogs {
    private PlanDialogs() {}

    static void showSync(KitActivity a, Runnable onSaved) {
        HotspotProtocol.HostStatus now = DataPlanTracker.buildLiveStatus(a, "");
        LinearLayout form = a.dialogForm();
        TextInputLayout gb = a.numberField("GB left", PeerUiModel.trimZero(now.remainingGb),
                "Copy it from your carrier's app. Your renewal date stays the same.", true);
        form.addView(gb, a.kit.fullWidth(4));
        androidx.appcompat.app.AlertDialog dialog = new MaterialAlertDialogBuilder(a)
                .setTitle("Sync GB left")
                .setView(a.scrolling(form))
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Sync", null)
                .create();
        a.showValidated(dialog, () -> {
            double value = UiKit.parseDecimal(KitActivity.fieldText(gb));
            gb.setError(remainingError(value));
            if (KitActivity.focusFirstError(gb)) return false;
            DataPlanTracker.syncRemaining(a, value, System.currentTimeMillis());
            onSaved.run();
            return true;
        });
        a.submitOnDone(dialog, gb, true);
        if (gb.getEditText() != null) gb.getEditText().selectAll();
    }

    static void showEdit(KitActivity a, Runnable onSaved) {
        DataPlanTracker.PlanConfig cfg = DataPlanTracker.loadConfig(a);
        boolean existing = cfg.enabled && cfg.totalGb > 0.0;
        HotspotProtocol.HostStatus live = DataPlanTracker.buildLiveStatus(a, "");

        LinearLayout form = a.dialogForm();
        TextInputLayout total = a.numberField("Plan size (GB)",
                cfg.totalGb > 0.0 ? PeerUiModel.trimZero(cfg.totalGb) : "",
                "What you get each renewal", true);
        TextInputLayout left = a.numberField("GB left now",
                existing ? PeerUiModel.trimZero(live.remainingGb) : "",
                "From your carrier's app", true);
        TextInputLayout days = a.numberField("Days until renewal",
                existing ? String.valueOf(live.daysLeft) : "", null, false);
        TextInputLayout cycle = a.numberField("Cycle length (days)",
                String.valueOf(cfg.cycleDays), "Vodafone Prepago renews every 28 days", false);
        form.addView(total, a.kit.fullWidth(4));
        form.addView(left, a.kit.fullWidth(10));
        form.addView(days, a.kit.fullWidth(10));
        form.addView(cycle, a.kit.fullWidth(10));

        MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(a)
                .setTitle(existing ? "Edit plan" : "Set up data plan")
                .setView(a.scrolling(form))
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save", null);
        if (existing) {
            builder.setNeutralButton("Stop tracking", (d, w) -> confirmStop(a, onSaved));
        }
        androidx.appcompat.app.AlertDialog editDialog = builder.create();
        a.showValidated(editDialog, () -> {
            double totalGb = UiKit.parseDecimal(KitActivity.fieldText(total));
            double leftGb = UiKit.parseDecimal(KitActivity.fieldText(left));
            double cycleDays = UiKit.parseDecimal(KitActivity.fieldText(cycle));
            double daysLeft = UiKit.parseDecimal(KitActivity.fieldText(days));
            boolean cycleOk = cycleDays >= 1 && cycleDays <= 365;
            total.setError(totalGb >= 0.1 ? null : "Enter your plan size in GB");
            left.setError(remainingError(leftGb));
            cycle.setError(cycleOk ? null : "Enter 1 to 365 days");
            int maxDays = cycleOk ? (int) cycleDays : 365;
            days.setError(daysLeft >= 1 && daysLeft <= maxDays ? null
                    : "Enter 1 to " + maxDays + " days");
            if (KitActivity.focusFirstError(total, left, days, cycle)) return false;
            long now = System.currentTimeMillis();
            if (existing && (int) daysLeft == live.daysLeft) {
                // "Days left" is rounded up, so re-deriving the renewal from an unchanged value
                // would push it later.
                DataPlanTracker.updateKeepingRenewal(a, totalGb, leftGb, (int) cycleDays, now);
            } else {
                DataPlanTracker.saveConfig(a, totalGb, leftGb, (int) daysLeft, (int) cycleDays, now);
            }
            onSaved.run();
            a.showFeedback("Data plan saved", false);
            return true;
        });
        a.submitOnDone(editDialog, cycle, false);
    }

    static void confirmStop(KitActivity a, Runnable onSaved) {
        a.show(new MaterialAlertDialogBuilder(a)
                .setTitle("Stop tracking data?")
                .setMessage("Your other phones will no longer see the GB left on this one.")
                .setNegativeButton("Keep tracking", null)
                .setPositiveButton("Stop tracking", (d, w) -> {
                    DataPlanTracker.clearConfig(a);
                    onSaved.run();
                })
                .create());
    }

    /** More than the plan size is fine: carriers add bonus and carried-over GB. */
    private static String remainingError(double value) {
        return Double.isNaN(value) ? "Enter a number, like 64.2" : null;
    }
}
