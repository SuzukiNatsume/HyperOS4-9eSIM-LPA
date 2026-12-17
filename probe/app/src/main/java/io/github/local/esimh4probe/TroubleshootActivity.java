package io.github.local.esimh4probe;

import android.os.Bundle;
import android.telephony.TelephonyManager;
import io.github.local.esimh4probe.Troubleshooting.State;
import io.github.local.esimh4probe.Troubleshooting.Step;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Checks everything the bridge depends on in order and says how to fix the first problem. It also
 * lists the hooks that no longer fit the ROM or the LPA.
 */
public final class TroubleshootActivity extends InfoPageActivity {
    private final AboutLogExport logExport = new AboutLogExport(this);
    // Known only after "Check with root"; null before.
    private volatile Boolean modeOn;
    private volatile Boolean metamoduleMissing;

    @Override
    String pageTitle() {
        return getString(R.string.row_troubleshoot);
    }

    @Override
    List<Section> load() {
        Bundle phone = ProbeInspector.callPhoneCtrl(this, "status", null);
        boolean phoneHook = phone != null && phone.getBoolean("phone_hook", false);
        Bundle lpa = EuiccInfoIpc.call(this, LpaHooks.ARG_PING);

        Troubleshooting.Facts facts = new Troubleshooting.Facts();
        facts.moduleActive = EuiccCardReader.isModuleActive();
        facts.modeOn = modeOn;
        facts.metamoduleMissing = metamoduleMissing;
        facts.lpaMounted = ProbeInspector.isLpaPrivMounted(getPackageManager());
        facts.phoneHook = phoneHook;
        facts.lpaHook = lpa != null && lpa.getBoolean("lpa_hook", false);
        facts.cardType = ProbeInspector.readSecureInt(this, CardTypeGuard.KEY_CARD_TYPE, -1);
        facts.esimSwitch = ProbeInspector.readSecureInt(this, CardTypeGuard.KEY_ENABLE_ESIM, -1);
        if (phoneHook) {
            facts.cardType = phone.getInt("card_type", facts.cardType);
            facts.esimSwitch = phone.getInt("esim_switch", facts.esimSwitch);
        }

        Map<Step, State> states = Troubleshooting.evaluate(facts);
        List<Section> out = new ArrayList<>();
        out.add(new Section(getString(R.string.ts_section_next))
                .note(getString(remedy(Troubleshooting.nextProblem(states), facts)))
                .action(getString(R.string.ts_check_root), this::checkWithRoot)
                .action(getString(R.string.ts_export_logs), logExport::export));
        Section steps = new Section(getString(R.string.ts_section_steps));
        for (Map.Entry<Step, State> entry : states.entrySet()) {
            State state = entry.getValue();
            steps.line(getString(stepName(entry.getKey())), getString(stateName(state)),
                    state == State.OK ? Boolean.TRUE : state == State.FAILED ? Boolean.FALSE : null, false);
        }
        out.add(steps);

        Section hooks = new Section(getString(R.string.ts_section_hooks));
        boolean failed = addHooks(hooks, getString(R.string.ts_hooks_phone), HookHealth.readFrom(phone));
        failed |= addHooks(hooks, getString(R.string.ts_hooks_lpa), HookHealth.readFrom(lpa));
        if (failed) hooks.note(getString(R.string.ts_hooks_note));
        out.add(hooks);
        return out;
    }

    /** Adds how many hooks of a process are installed and one line per failure. */
    private boolean addHooks(Section section, String process, List<HookHealth.Result> results) {
        if (results.isEmpty()) {
            section.line(process, getString(R.string.ts_hooks_unknown), null, false);
            return false;
        }
        List<Line> failures = new ArrayList<>();
        for (HookHealth.Result result : results) {
            if (!result.error.isEmpty()) failures.add(new Line(result.name, result.error, false, true));
        }
        section.line(process, getString(R.string.ts_hooks_count, results.size() - failures.size(), results.size()),
                failures.isEmpty(), false);
        section.lines.addAll(failures);
        return !failures.isEmpty();
    }

    private void checkWithRoot() {
        toast(R.string.ts_checking);
        runInBackground(() -> {
            RootShell.Result result = RootShell.run("sh " + RootShell.MODULE_DIR + "/diagnostics.sh");
            boolean answered = result.output.contains("\nmode=");
            if (answered) {
                modeOn = result.output.contains("\nmode=on\n");
                metamoduleMissing = result.output.contains("\nmetamodule_missing=true\n");
            }
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (!answered) {
                    toast(result.status == RootShell.Status.TIMEOUT
                            ? R.string.dialog_root_timeout_title : R.string.ts_root_failed);
                }
                refresh(false);
            });
        });
    }

    private int remedy(Step step, Troubleshooting.Facts facts) {
        if (step == null) return R.string.ts_all_ok;
        switch (step) {
            case MODULE:
                return R.string.ts_fix_module;
            case METAMODULE:
                return R.string.ts_fix_metamodule;
            case LPA_MOUNT:
                return R.string.ts_fix_mount;
            case PHONE_HOOK:
                return R.string.ts_fix_phone_hook;
            case LPA_HOOK:
                return R.string.ts_fix_lpa_hook;
            case CARD:
                if (facts.cardType == -1) return R.string.ts_fix_card_detecting;
                return isSim2Absent() ? R.string.ts_fix_card_absent : R.string.ts_fix_card_regular;
            default:
                return R.string.ts_fix_switch;
        }
    }

    private boolean isSim2Absent() {
        TelephonyManager tm = getSystemService(TelephonyManager.class);
        return tm != null && tm.getSimState(1) == TelephonyManager.SIM_STATE_ABSENT;
    }

    private static int stepName(Step step) {
        switch (step) {
            case MODULE:
                return R.string.row_master;
            case METAMODULE:
                return R.string.ts_step_metamodule;
            case LPA_MOUNT:
                return R.string.tile_mount;
            case PHONE_HOOK:
                return R.string.tile_phone_hook;
            case LPA_HOOK:
                return R.string.tile_lpa_hook;
            case CARD:
                return R.string.ts_step_card;
            default:
                return R.string.row_system_esim;
        }
    }

    private static int stateName(State state) {
        switch (state) {
            case OK:
                return R.string.ts_ok;
            case FAILED:
                return R.string.ts_failed;
            case UNKNOWN:
                return R.string.ts_unknown;
            default:
                return R.string.ts_blocked;
        }
    }
}
