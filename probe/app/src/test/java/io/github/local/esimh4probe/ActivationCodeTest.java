package io.github.local.esimh4probe;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ActivationCodeTest {
    @Test
    public void recognizesCodes() {
        assertTrue(ActivationCode.isActivationCode("LPA:1$smdp.example$ID"));
        assertTrue(ActivationCode.isActivationCode(" lpa:1$smdp.example$ID "));
        assertTrue(ActivationCode.isActivationCode("1$smdp.example$ID"));
        assertFalse(ActivationCode.isActivationCode("https://example.com"));
        assertFalse(ActivationCode.isActivationCode(null));
    }

    @Test
    public void readsTheServerAddress() {
        assertEquals("smdp.example", ActivationCode.address("LPA:1$smdp.example$ID"));
        assertEquals("smdp.example", ActivationCode.address("1$smdp.example$ID$1.3.6$1"));
        assertEquals("", ActivationCode.address("LPA:1$$ID"));
        assertEquals("", ActivationCode.address(null));
    }

    @Test
    public void marksCharactersThatCouldMislead() {
        assertEquals("smdp?.example", ActivationCode.address("LPA:1$smdp\u202E.example$ID"));
        assertEquals("a?b", ActivationCode.address("LPA:1$a\nb$ID"));
    }

    @Test
    public void redactedCodeHasNoMatchingId() {
        assertEquals("LPA:1$smdp.example$***", ActivationCode.redact("LPA:1$smdp.example$SECRET$$1"));
        assertEquals("LPA:***", ActivationCode.redact("SECRET"));
    }
}
