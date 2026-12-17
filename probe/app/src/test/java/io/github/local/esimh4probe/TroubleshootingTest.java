package io.github.local.esimh4probe;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import io.github.local.esimh4probe.Troubleshooting.Facts;
import io.github.local.esimh4probe.Troubleshooting.State;
import io.github.local.esimh4probe.Troubleshooting.Step;
import java.util.Map;
import org.junit.Test;

public class TroubleshootingTest {
    private static Facts working() {
        Facts facts = new Facts();
        facts.moduleActive = true;
        facts.lpaMounted = true;
        facts.phoneHook = true;
        facts.lpaHook = true;
        facts.cardType = 1;
        facts.esimSwitch = 1;
        return facts;
    }

    private static Step next(Facts facts) {
        return Troubleshooting.nextProblem(Troubleshooting.evaluate(facts));
    }

    @Test
    public void nothingToDoWhenEverythingWorks() {
        assertNull(next(working()));
    }

    @Test
    public void laterStepsWaitForTheFirstProblem() {
        Facts facts = working();
        facts.phoneHook = false;
        facts.cardType = -1;
        facts.esimSwitch = 0;
        Map<Step, State> states = Troubleshooting.evaluate(facts);
        assertEquals(State.FAILED, states.get(Step.PHONE_HOOK));
        assertEquals(State.OK, states.get(Step.LPA_HOOK));
        assertEquals(State.BLOCKED, states.get(Step.CARD));
        assertEquals(State.BLOCKED, states.get(Step.ESIM_SWITCH));
        assertEquals(Step.PHONE_HOOK, Troubleshooting.nextProblem(states));
    }

    @Test
    public void rootCheckFindsTheMissingMetamodule() {
        Facts facts = new Facts();
        assertEquals(Step.MODULE, next(facts));
        facts.modeOn = true;
        assertEquals(Step.LPA_MOUNT, next(facts));
        facts.metamoduleMissing = true;
        assertEquals(Step.METAMODULE, next(facts));
        facts.metamoduleMissing = false;
        assertEquals(Step.LPA_MOUNT, next(facts));
    }

    @Test
    public void cardThatIsStillReadIsNotAFailure() {
        Facts facts = working();
        facts.cardType = -1;
        facts.esimSwitch = 1;
        assertEquals(State.UNKNOWN, Troubleshooting.evaluate(facts).get(Step.CARD));
        assertEquals(Step.CARD, next(facts));
        // Without power the card cannot be read, so the switch is the step to fix
        facts.esimSwitch = 0;
        assertEquals(Step.ESIM_SWITCH, next(facts));
    }
}
