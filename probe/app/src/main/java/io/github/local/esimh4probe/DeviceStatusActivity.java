package io.github.local.esimh4probe;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.telephony.TelephonyManager;
import android.telephony.euicc.EuiccManager;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Device and eUICC status, opened from the settings tab. */
public final class DeviceStatusActivity extends InfoPageActivity {
    private static final String KEY_CARD_TYPE = "xiaomi_esim_h4_card_type";
    private static final String KEY_ENABLE_ESIM = "is_enable_esim_for_user";
    /** Probe target for the "LPA:// links" line; any activation code works. */
    private static final String SAMPLE_LPA_CODE = "LPA:1$test.esim.local$MOCK-TEST-001";

    @Override
    String pageTitle() {
        return getString(R.string.row_device_status);
    }

    @Override
    List<Section> load() {
        return read(this);
    }

    /** Reads the device lines and the live eUICC status. */
    static List<Section> read(Context ctx) {
        PackageManager pm = ctx.getPackageManager();
        String lpaVer;
        try {
            lpaVer = pm.getPackageInfo(ProbeInspector.LPA_PKG, 0).versionName;
        } catch (Throwable e) {
            lpaVer = ctx.getString(R.string.lpa_not_installed);
        }
        List<Line> device = Arrays.asList(
                new Line(ctx.getString(R.string.info_device), Build.MANUFACTURER + " " + Build.MODEL, null, false),
                new Line(ctx.getString(R.string.info_android),
                        ctx.getString(R.string.info_android_value, Build.VERSION.RELEASE, Build.VERSION.SDK_INT), null, true),
                new Line(ctx.getString(R.string.info_build), Build.DISPLAY, null, true),
                new Line(ctx.getString(R.string.info_module), ProbeInspector.MODULE_LABEL, null, true),
                new Line(ctx.getString(R.string.info_lpa), lpaVer, null, true));

        List<Line> status = new ArrayList<>();
        try {
            boolean lpaPrivMounted = ProbeInspector.isLpaPrivMounted(pm);
            boolean hasFeature = pm.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_EUICC);
            EuiccManager em = ctx.getSystemService(EuiccManager.class);
            boolean enabled = em != null && em.isEnabled();
            TelephonyManager tm = ctx.getSystemService(TelephonyManager.class);
            int defaultCardId = ProbeInspector.defaultEuiccCardId(tm);
            boolean lpaSchemeOk = pm.resolveActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(SAMPLE_LPA_CODE)), 0) != null;
            boolean startActOk = pm.resolveActivity(new Intent(EuiccManager.ACTION_START_EUICC_ACTIVATION), 0) != null;
            int cardType = Settings.Secure.getInt(ctx.getContentResolver(), KEY_CARD_TYPE, -1);

            status.add(new Line(ctx.getString(R.string.st_mount),
                    ctx.getString(lpaPrivMounted ? R.string.st_mount_ok : R.string.st_mount_bad), lpaPrivMounted, false));
            status.add(new Line(ctx.getString(R.string.st_feature),
                    ctx.getString(hasFeature ? R.string.st_feature_yes : R.string.st_feature_no), hasFeature, false));
            status.add(new Line(ctx.getString(R.string.st_enabled),
                    ctx.getString(enabled ? R.string.st_enabled_yes : R.string.st_enabled_no), enabled, false));
            status.add(new Line(ctx.getString(R.string.st_card_id),
                    defaultCardId >= 0 ? String.valueOf(defaultCardId) : "—", defaultCardId >= 0, true));
            status.add(new Line(ctx.getString(R.string.st_card),
                    describeCard(ctx, cardType, lpaPrivMounted, tm), cardType == 1, false));
            status.add(new Line(ctx.getString(R.string.st_lpa_scheme),
                    ctx.getString(lpaSchemeOk ? R.string.st_lpa_scheme_on : R.string.st_lpa_scheme_off), lpaSchemeOk, false));
            status.add(new Line(ctx.getString(R.string.st_activation),
                    ctx.getString(startActOk ? R.string.st_activation_ok : R.string.st_activation_bad), startActOk, false));
        } catch (Throwable t) {
            status.clear();
            status.add(new Line(ctx.getString(R.string.st_mount),
                    ctx.getString(R.string.st_error, String.valueOf(t.getMessage())), false, false));
        }
        Section deviceSection = new Section(ctx.getString(R.string.section_device));
        deviceSection.lines.addAll(device);
        Section statusSection = new Section(ctx.getString(R.string.tester_status_title));
        statusSection.lines.addAll(status);
        return Arrays.asList(deviceSection, statusSection);
    }

    private static String describeCard(Context ctx, int cardType, boolean lpaPrivMounted, TelephonyManager tm) {
        int esimSwitch = Settings.Secure.getInt(ctx.getContentResolver(), KEY_ENABLE_ESIM, -1);
        int sim2State = TelephonyManager.SIM_STATE_UNKNOWN;
        if (tm != null) {
            try {
                sim2State = tm.getSimState(1);
            } catch (Throwable ignored) {
            }
        }
        if (cardType == 1) {
            if (sim2State == TelephonyManager.SIM_STATE_READY || sim2State == 10) {
                return ctx.getString(R.string.card_esim_active);
            }
            return ctx.getString(esimSwitch == 0 ? R.string.card_esim_switch_off : R.string.card_esim_empty);
        }
        if (cardType == 0) {
            return ctx.getString(sim2State == TelephonyManager.SIM_STATE_ABSENT ? R.string.card_absent : R.string.card_regular);
        }
        return ctx.getString(lpaPrivMounted ? R.string.card_detecting : R.string.card_wait_mount);
    }
}
