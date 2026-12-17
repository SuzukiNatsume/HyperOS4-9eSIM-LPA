package io.github.local.esimh4probe;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class VersionsTest {
    @Test
    public void readsTheBuildNumberOfNightlies() {
        Versions.Nightly nightly = Versions.parseNightly("XiaomiEsimLPA-HyperOS4-v0.6.1-nightly.657.zip");
        assertEquals(657L, nightly.code);
        assertEquals("0.6.1(657)", nightly.label());
    }

    @Test
    public void ignoresOtherArtifacts() {
        assertNull(Versions.parseNightly("XiaomiEsimLPA-HyperOS4-v0.6.1-nightly-debug.657.zip"));
        assertNull(Versions.parseNightly("XiaomiEsimLPA-HyperOS4-v0.6.1-stable.601.zip"));
        assertNull(Versions.parseNightly("XiaomiEsimLPA-HyperOS4-v0.6.1-nightly.20261201.dad834a.zip"));
        assertNull(Versions.parseNightly("XiaomiEsimLPA-HyperOS4-v0.6.1-nightly.20261201.zip"));
        assertNull(Versions.parseNightly("Xiaomi-eSIM-mapping-v0.6.1-nightly.657.zip"));
    }

    @Test
    public void comparesVersionNames() {
        assertTrue(Versions.isNewer("v0.6.10", "0.6.9", 601));
        assertTrue(Versions.isNewer("v0.7", "0.6.1", 601));
        assertFalse(Versions.isNewer("v0.6.1", "0.6.1", 601));
        assertFalse(Versions.isNewer("v0.6", "0.6.0", 600));
    }

    @Test
    public void codedTagsCompareTheVersionCode() {
        assertTrue(Versions.isNewer("700-v0.7.0", "0.6.1", 657));
        assertFalse(Versions.isNewer("601-v0.6.1", "0.6.1", 657));
        assertEquals("0.7.0(700)", Versions.label("700-v0.7.0"));
        assertEquals("v0.7.0", Versions.label("v0.7.0"));
    }

    @Test
    public void unknownTagIsAnError() {
        assertThrows(IllegalArgumentException.class, () -> Versions.isNewer("nightly", "0.6.1", 601));
    }
}
