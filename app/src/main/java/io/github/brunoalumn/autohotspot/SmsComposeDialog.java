// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.provider.ContactsContract;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.textfield.TextInputLayout;

/**
 * "Send text": writes a text on this phone and sends it from another of the user's phones, over
 * whichever link reaches it. The contact comes from Android's own picker, which hands over the one
 * number that was tapped, so this phone needs no access to the address book. Nothing typed here
 * is kept once the dialog is gone.
 */
final class SmsComposeDialog {
    private static final String NUMBER_HELPER = "The number to text";

    private final KitActivity activity;
    private final ActivityResultLauncher<Intent> picker;

    private AlertDialog dialog;
    private TextInputLayout to;
    private TextInputLayout message;
    private TextView status;
    private MaterialButton pick;
    private Button send;
    private String mac = "";
    private String host = "";
    /** The number the picker gave, to say whose it is for as long as it stays unchanged. */
    private String pickedNumber = "";
    private boolean sending;
    /** A request nothing came back for. It may have got through, so a second try reuses its id. */
    private String unansweredKey = "";
    private String unansweredId = "";

    /** Made with the activity, since Android only hands a result to someone who was there first. */
    SmsComposeDialog(KitActivity activity) {
        this.activity = activity;
        picker = activity.registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> onPicked(result.getResultCode(), result.getData()));
    }

    @SuppressLint("ClickableViewAccessibility")
    void show(String peerMac, String peerName) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        AlertDialog previous = dialog;
        dialog = null;
        if (previous != null && previous.isShowing()) previous.dismiss();
        UiKit kit = activity.kit;
        mac = peerMac;
        host = peerName;
        pickedNumber = "";
        sending = false;
        unansweredKey = "";
        unansweredId = "";

        LinearLayout form = activity.dialogForm();
        to = activity.textField("To", "", NUMBER_HELPER);
        EditText number = to.getEditText();
        number.setInputType(InputType.TYPE_CLASS_PHONE);
        number.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_NEXT);
        number.addTextChangedListener(new AfterChange(() -> {
            // A changed number is no longer the contact's.
            if (!pickedNumber.isEmpty() && !pickedNumber.equals(KitActivity.fieldText(to))) {
                pickedNumber = "";
                to.setHelperText(NUMBER_HELPER);
            }
        }));
        form.addView(to, kit.fullWidth(0));

        pick = kit.button("Pick contact", UiKit.Style.TONAL, v -> pickContact());
        form.addView(pick, kit.wrap(0));

        message = activity.textField("Message", "", null);
        message.setCounterEnabled(true);
        message.setCounterMaxLength(SmsRelayManager.MAX_REPLY);
        EditText body = message.getEditText();
        body.setSingleLine(false);
        body.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        body.setMinLines(3);
        body.setMaxLines(6);
        body.setVerticalScrollBarEnabled(true);
        body.setOnTouchListener((v, event) -> {
            if (v.canScrollVertically(-1) || v.canScrollVertically(1)) {
                android.view.ViewParent parent = v.getParent();
                if (parent != null) {
                    int action = event.getActionMasked();
                    parent.requestDisallowInterceptTouchEvent(
                            action != android.view.MotionEvent.ACTION_UP
                                    && action != android.view.MotionEvent.ACTION_CANCEL);
                }
            }
            return false;
        });
        body.addTextChangedListener(new AfterChange(() -> {
            String parts = SmsCompose.partsLabel(KitActivity.fieldText(message));
            message.setHelperText(parts.isEmpty() ? null : parts);
        }));
        form.addView(message, kit.fullWidth(12));

        status = kit.text("", 14f, R.color.on_surface_variant, UiKit.MEDIUM);
        status.setVisibility(View.GONE);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        form.addView(status, kit.fullWidth(8));

        dialog = new MaterialAlertDialogBuilder(activity)
                .setTitle("Send text via " + host)
                .setView(activity.scrolling(form))
                .setNegativeButton("Close", null)
                .setPositiveButton("Send", null)
                .create();
        AlertDialog opened = dialog;
        // What was typed goes with the dialog.
        opened.setOnDismissListener(d -> {
            if (dialog != opened) return;
            dialog = null;
            pickedNumber = "";
            unansweredKey = "";
            unansweredId = "";
        });
        activity.show(dialog);
        send = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        // Set after showing, so a tap doesn't close the dialog before the text is on its way.
        if (send != null) send.setOnClickListener(this::send);
        number.requestFocus();
    }

    // ── Recipient ──

    private void pickContact() {
        try {
            picker.launch(new Intent(Intent.ACTION_PICK,
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI));
        } catch (RuntimeException e) {
            // No contacts app, as on some tablets.
            setStatus("No contacts app found. Type the number instead.", R.color.error);
        }
    }

    private void onPicked(int resultCode, Intent data) {
        Uri contact = data == null ? null : data.getData();
        AlertDialog shown = dialog;
        if (resultCode != Activity.RESULT_OK || contact == null || shown == null
                || !shown.isShowing()) return;
        Context app = activity.getApplicationContext();
        // Asking the address book is not for the main thread.
        PeerRelayClient.execute(() -> {
            String number = null;
            String name = null;
            // Android lets this app read this one row, and nothing else of the address book.
            try (Cursor c = app.getContentResolver().query(contact, new String[] {
                    ContactsContract.CommonDataKinds.Phone.NUMBER,
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME}, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    number = c.getString(0);
                    name = c.getString(1);
                }
            } catch (RuntimeException ignored) {
                // Shown below as a number that couldn't be read.
            }
            String pickedNow = number == null ? "" : RelayWire.clean(number, 60);
            String who = RelayWire.clean(name, RelayWire.MAX_NAME);
            activity.handler.post(() -> {
                if (activity.isDestroyed() || dialog != shown || !shown.isShowing()) return;
                if (pickedNow.isEmpty()) {
                    setStatus("That contact has no number to text.", R.color.error);
                    return;
                }
                pickedNumber = pickedNow;
                to.getEditText().setText(pickedNow);
                to.setError(null);
                to.setHelperText(!who.isEmpty() && !who.equals(pickedNow) ? who : NUMBER_HELPER);
                setStatus("", R.color.on_surface_variant);
                message.getEditText().requestFocus();
            });
        });
    }

    // ── Sending ──

    private void send(View button) {
        if (sending) return;
        String number = KitActivity.fieldText(to);
        String body = KitActivity.fieldText(message);
        to.setError(SmsCompose.numberError(number));
        message.setError(SmsCompose.bodyError(body));
        String key = SmsCompose.draftKey(number, body);
        String id = key.equals(unansweredKey) ? unansweredId : WifiCrypto.newId();
        String line = SmsCompose.request(id, number, body);
        if (KitActivity.focusFirstError(to, message) || line == null) {
            UiKit.result(button, false);
            return;
        }
        UiKit.tick(button);
        setSending(true);
        setStatus(SmsCompose.sendingStatus(host), R.color.on_surface_variant);

        Context app = activity.getApplicationContext();
        AlertDialog shown = dialog;
        String phone = host;
        String target = mac;
        PeerRelayClient.execute(() -> {
            PeerRelayClient.Result r;
            try {
                r = PeerRelayClient.exchange(app, target, line, true,
                        PeerRelayClient.ACTION_BUDGET_MS);
            } catch (RuntimeException e) {
                r = new PeerRelayClient.Result(null, PeerRelayClient.Route.NONE,
                        PeerRelayClient.Problem.UNREACHABLE);
            }
            PeerRelayClient.Result result = r;
            activity.handler.post(() -> onSent(shown, phone, key, id, result));
        });
    }

    private void onSent(AlertDialog shown, String phone, String key, String id,
                        PeerRelayClient.Result r) {
        if (activity.isDestroyed()) return;
        boolean ok = r.isOk();
        String text = ok ? SmsCompose.sentStatus(phone, r.route)
                : SmsCompose.failedStatus(phone, r.reply);
        if (dialog != shown || !shown.isShowing()) {
            // Closed while the text was on its way: the page says how it went.
            activity.showFeedback(text, !ok);
            return;
        }
        // Without an answer the text may still have left, and only the same id finds that out.
        unansweredKey = ok || r.reply != null ? "" : key;
        unansweredId = ok || r.reply != null ? "" : id;
        setSending(false);
        setStatus(text, ok ? R.color.success : R.color.error);
        UiKit.result(status, ok);
        if (ok) {
            // The recipient stays, for the next text to the same person.
            message.getEditText().setText("");
            message.setError(null);
        }
    }

    private void setSending(boolean on) {
        sending = on;
        send.setEnabled(!on);
        pick.setEnabled(!on);
        to.setEnabled(!on);
        message.setEnabled(!on);
    }

    private void setStatus(String text, int colorRes) {
        status.setTextColor(activity.kit.c(colorRes));
        UiKit.setTextOrGone(status, text);
    }

    private static final class AfterChange implements TextWatcher {
        private final Runnable action;

        AfterChange(Runnable action) {
            this.action = action;
        }

        @Override
        public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

        @Override
        public void onTextChanged(CharSequence s, int start, int before, int count) {}

        @Override
        public void afterTextChanged(Editable s) {
            action.run();
        }
    }
}
