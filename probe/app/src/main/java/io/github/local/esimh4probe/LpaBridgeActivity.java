package io.github.local.esimh4probe;

import android.app.Activity;
import android.app.Dialog;
import android.content.ComponentName;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.telephony.euicc.DownloadableSubscription;
import android.widget.Toast;
import io.github.local.esimh4ui.ThemeConfig;
import io.github.local.esimh4ui.UiKit;

/**
 * Translucent dispatcher activity that bridges standard LPA: activation URIs
 * and START_EUICC_ACTIVATION intents to Xiaomi's native MIUIEsimLPA UI.
 *
 * <p>Any app or web page can send such a link, so a request that carries an activation code is
 * shown with its server address first and goes on only after the user agrees.
 */
public final class LpaBridgeActivity extends Activity {
    private static final String LPA_PACKAGE = "com.miui.euicc";
    private static final String ACTIVE_STATUS_ACTIVITY = "com.miui.euicc.ui.active.ActiveStatusActivity";
    private static final String CAPTURE_ACTIVITY = "com.miui.euicc.ui.active.CaptureActivity";
    private static final String EXTRA_DOWNLOADABLE_SUB =
            "android.telephony.euicc.extra.EMBEDDED_SUBSCRIPTION_DOWNLOADABLE_SUBSCRIPTION";

    private Dialog confirmDialog;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        boolean waiting = false;
        try {
            int cardType = Settings.Secure.getInt(getContentResolver(), CardTypeGuard.KEY_CARD_TYPE, -2);
            if (cardType == -2) {
                Bundle status = ProbeInspector.callPhoneCtrl(this, "status", null);
                if (status != null && status.getBoolean("ok", false)) {
                    cardType = status.getInt("card_type", 0);
                } else {
                    cardType = 0;
                }
            }
            if (!EuiccCardReader.isModuleActive() || cardType != 1) {
                String msg = (EuiccCardReader.isModuleActive() && cardType == -1)
                        ? getString(R.string.bridge_toast_detecting)
                        : getString(R.string.bridge_toast_unavailable);
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
                setResult(Activity.RESULT_CANCELED);
                return;
            }

            String code = extractActivationCode(getIntent());
            if (code != null && !code.isEmpty()) {
                waiting = confirm(code);
                return;
            }
            openLpa(null);
        } catch (Throwable t) {
            showLaunchError(t);
        } finally {
            if (!waiting) finish();
        }
    }

    /** Asks before the code reaches the LPA; returns false when the dialog could not be shown. */
    private boolean confirm(String code) {
        setResult(Activity.RESULT_CANCELED);
        ThemeConfig.load(this);
        String address = ActivationCode.address(code);
        String server = address.isEmpty() ? getString(R.string.bridge_confirm_no_address) : address;
        confirmDialog = UiKit.showDialog(
                this,
                UiKit.Palette.resolve(this),
                getString(R.string.bridge_confirm_title),
                getString(R.string.bridge_confirm_message, server),
                false,
                getString(R.string.bridge_confirm_continue),
                () -> {
                    try {
                        openLpa(code);
                    } catch (Throwable t) {
                        showLaunchError(t);
                    }
                },
                getString(io.github.local.esimh4ui.R.string.ui_cancel));
        if (confirmDialog == null) return false;
        confirmDialog.setOnDismissListener(dialog -> finish());
        return true;
    }

    @Override
    protected void onDestroy() {
        if (confirmDialog != null) {
            confirmDialog.setOnDismissListener(null);
            confirmDialog.dismiss();
            confirmDialog = null;
        }
        super.onDestroy();
    }

    private void showLaunchError(Throwable t) {
        Toast.makeText(this, getString(R.string.bridge_toast_launch_failed, t.getClass().getSimpleName()),
                Toast.LENGTH_SHORT).show();
        setResult(Activity.RESULT_CANCELED);
    }

    /** Opens the installer with {@code code}, or the QR scanner when it is null. */
    private void openLpa(String code) {
        Intent target = new Intent();
        if (code != null) {
            target.setComponent(new ComponentName(LPA_PACKAGE, ACTIVE_STATUS_ACTIVITY));
            target.putExtra("com.miui.euicc.extra.ACTIVATE_TYPE", "activate_manual");
            target.putExtra("com.miui.euicc.extra.ACTIVATE_CODE", code);
            target.putExtra("com.miui.euicc.extra.ACTIVATE_CHANNEL", "lpa");
            target.putExtra("com.miui.euicc.extra.OPERATE_TYPE", "manual");
        } else {
            target.setComponent(new ComponentName(LPA_PACKAGE, CAPTURE_ACTIVITY));
        }
        target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        startActivity(target);
        setResult(Activity.RESULT_OK);
    }

    @SuppressWarnings("deprecation")
    private static String extractActivationCode(Intent intent) {
        if (intent == null) return null;
        Uri data = intent.getData();
        if (data != null) {
            String raw = data.toString();
            if (ActivationCode.isActivationCode(raw)) {
                return raw.trim();
            }
        }
        String extra = intent.getStringExtra("com.miui.euicc.extra.ACTIVATE_CODE");
        if (extra != null && !extra.trim().isEmpty()) {
            return extra.trim();
        }
        extra = intent.getStringExtra(Intent.EXTRA_TEXT);
        if (ActivationCode.isActivationCode(extra)) {
            return extra.trim();
        }
        try {
            DownloadableSubscription sub = Build.VERSION.SDK_INT >= 33
                    ? intent.getParcelableExtra(EXTRA_DOWNLOADABLE_SUB, DownloadableSubscription.class)
                    : (DownloadableSubscription) intent.getParcelableExtra(EXTRA_DOWNLOADABLE_SUB);
            if (sub != null) {
                String encoded = sub.getEncodedActivationCode();
                if (encoded != null && !encoded.trim().isEmpty()) {
                    return encoded.trim();
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }
}
