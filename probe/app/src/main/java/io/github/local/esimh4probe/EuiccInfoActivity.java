package io.github.local.esimh4probe;

import android.os.Bundle;
import android.text.format.Formatter;
import io.github.local.esimh4ui.UiKit;
import java.util.ArrayList;
import java.util.List;

/**
 * Details of the eUICC in SIM2 and its pending notifications, read through the LPA process
 * (see {@link LpaHooks}). It never shows or receives the EID or an ICCID.
 */
public final class EuiccInfoActivity extends InfoPageActivity {
    @Override
    String pageTitle() {
        return getString(R.string.row_euicc_info);
    }

    @Override
    List<Section> load() {
        List<Section> out = new ArrayList<>();
        Section card = new Section(getString(R.string.euicc_section_card));
        out.add(card);
        Bundle answer = EuiccInfoIpc.call(this, LpaHooks.ARG_EUICC_INFO);
        String status = answer != null ? answer.getString("status", "") : "";
        if (!"ok".equals(status)) {
            card.note(describeError(answer, status));
            return out;
        }

        EuiccInfo info = EuiccInfoIpc.read(answer);
        addText(card, R.string.euicc_svn, info.svn);
        addText(card, R.string.euicc_profile_version, info.profileVersion);
        addText(card, R.string.euicc_firmware, info.firmware);
        addSize(card, R.string.euicc_free_storage, info.freeNonVolatile);
        addSize(card, R.string.euicc_free_ram, info.freeVolatile);
        addText(card, R.string.euicc_isdr, answer.getString(EuiccInfoIpc.KEY_ISDR_AID));

        Section servers = new Section(getString(R.string.euicc_section_servers));
        servers.line(getString(R.string.euicc_smdp),
                info.defaultSmdp != null ? info.defaultSmdp : getString(R.string.euicc_not_set), null, false);
        servers.line(getString(R.string.euicc_smds),
                info.rootSmds != null ? info.rootSmds : getString(R.string.euicc_not_set), null, false);
        out.add(servers);
        out.add(notifications(info));
        return out;
    }

    private Section notifications(EuiccInfo info) {
        Section section = new Section(getString(R.string.euicc_section_notifications));
        if (info.notifications == null) return section.note(getString(R.string.notif_unreadable));
        if (info.notifications.isEmpty()) return section.note(getString(R.string.notif_none));
        section.note(getString(R.string.notif_note));
        for (EuiccInfo.Notification item : info.notifications) {
            section.line(getString(eventName(item.event)),
                    item.address.isEmpty() ? "—" : item.address, null, false);
        }
        return section.action(getString(R.string.notif_send), this::confirmSend);
    }

    private static int eventName(int event) {
        switch (event) {
            case EuiccInfo.EVENT_INSTALL:
                return R.string.notif_install;
            case EuiccInfo.EVENT_ENABLE:
                return R.string.notif_enable;
            case EuiccInfo.EVENT_DISABLE:
                return R.string.notif_disable;
            case EuiccInfo.EVENT_DELETE:
                return R.string.notif_delete;
            default:
                return R.string.notif_other;
        }
    }

    private void confirmSend() {
        UiKit.showDialog(this, palette, getString(R.string.notif_confirm_title),
                getString(R.string.notif_confirm_message), false,
                getString(R.string.notif_send), this::send,
                getString(io.github.local.esimh4ui.R.string.ui_cancel));
    }

    private void send() {
        toast(R.string.notif_sending);
        runInBackground(() -> {
            Bundle answer = EuiccInfoIpc.call(getApplicationContext(), LpaHooks.ARG_SEND_NOTIFICATIONS);
            String status = answer != null ? answer.getString("status", "") : "";
            runOnUiThread(() -> {
                switch (status) {
                    case "ok":
                        toast(R.string.notif_sent);
                        break;
                    case "busy":
                        toast(R.string.euicc_err_busy);
                        break;
                    case "timeout":
                        toast(R.string.notif_timeout);
                        break;
                    default:
                        toast(R.string.notif_failed);
                        break;
                }
                if (!isFinishing() && !isDestroyed()) refresh(false);
            });
        });
    }

    private String describeError(Bundle answer, String status) {
        if (answer == null) return getString(R.string.euicc_err_hook);
        switch (status) {
            case "disabled":
                return getString(R.string.euicc_err_disabled);
            case "busy":
                return getString(R.string.euicc_err_busy);
            case "normal":
                return getString(R.string.euicc_err_normal);
            case "denied":
                return getString(R.string.euicc_err_hook);
            default:
                return getString(R.string.euicc_err_read, answer.getString("error", "?"));
        }
    }

    private void addText(Section section, int label, String value) {
        section.line(getString(label), value != null ? value : "—", null, true);
    }

    private void addSize(Section section, int label, long bytes) {
        section.line(getString(label), bytes >= 0 ? Formatter.formatShortFileSize(this, bytes) : "—", null, false);
    }
}
