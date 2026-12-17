package io.github.local.esimh4probe;

import java.util.EnumMap;
import java.util.Map;

/**
 * The checks of the troubleshooting page, in the order they depend on each other. No Android
 * imports, so the JVM unit tests cover it.
 */
final class Troubleshooting {
    enum Step { MODULE, METAMODULE, LPA_MOUNT, PHONE_HOOK, LPA_HOOK, CARD, ESIM_SWITCH }

    enum State {
        OK,
        FAILED,
        /** Not enough information, for example without root or while the card is being read. */
        UNKNOWN,
        /** Not working, but an earlier step has to be fixed first. */
        BLOCKED
    }

    /** What is known about the phone. */
    static final class Facts {
        boolean moduleActive;
        /** The saved switch of the module; null until it was read with root. */
        Boolean modeOn;
        /** Whether KernelSU lacks a metamodule; null until it was checked with root. */
        Boolean metamoduleMissing;
        boolean lpaMounted;
        boolean phoneHook;
        boolean lpaHook;
        /** As {@code CardTypeGuard.KEY_CARD_TYPE}: 1 eUICC, 0 none or an ordinary SIM, -1 unknown. */
        int cardType = -1;
        int esimSwitch = -1;
    }

    private Troubleshooting() {}

    static Map<Step, State> evaluate(Facts facts) {
        Map<Step, State> out = new EnumMap<>(Step.class);
        boolean blocked = false;
        for (Step step : Step.values()) {
            State state = check(step, facts);
            if (blocked && state != State.OK) state = State.BLOCKED;
            if (state == State.FAILED) blocked = true;
            out.put(step, state);
        }
        return out;
    }

    /** The step to fix next: the failed one, otherwise the first unknown one, or null. */
    static Step nextProblem(Map<Step, State> states) {
        Step unknown = null;
        for (Map.Entry<Step, State> entry : states.entrySet()) {
            if (entry.getValue() == State.FAILED) return entry.getKey();
            if (entry.getValue() == State.UNKNOWN && unknown == null) unknown = entry.getKey();
        }
        return unknown;
    }

    private static State check(Step step, Facts facts) {
        switch (step) {
            case MODULE:
                // The bridge can be switched on and still be inactive because the mount failed.
                return state(facts.moduleActive || Boolean.TRUE.equals(facts.modeOn));
            case METAMODULE:
                if (facts.lpaMounted) return State.OK;
                return facts.metamoduleMissing == null ? State.UNKNOWN : state(!facts.metamoduleMissing);
            case LPA_MOUNT:
                return state(facts.lpaMounted);
            case PHONE_HOOK:
                return state(facts.phoneHook);
            case LPA_HOOK:
                return state(facts.lpaHook);
            case CARD:
                return facts.cardType == -1 ? State.UNKNOWN : state(facts.cardType == 1);
            case ESIM_SWITCH:
                // Switched on, but the card is still being read: the card step covers it.
                if (facts.cardType == -1 && facts.esimSwitch == 1) return State.UNKNOWN;
                return state(facts.cardType == 1 && facts.esimSwitch == 1);
            default:
                throw new AssertionError(step);
        }
    }

    private static State state(boolean ok) {
        return ok ? State.OK : State.FAILED;
    }
}
