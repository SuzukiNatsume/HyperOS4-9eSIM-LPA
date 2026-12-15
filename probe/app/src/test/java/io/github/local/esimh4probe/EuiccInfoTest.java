package io.github.local.esimh4probe;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class EuiccInfoTest {
    private static final String INFO2 = "BF221E"
            + "8103020301" + "8203020202" + "8303040600"
            + "840D" + "810108" + "820400064000" + "83021F40"
            + "9000";
    // "a.test" and "b.test"
    private static final String CONFIGURED = "BF3C10" + "8006612E74657374" + "8106622E74657374" + "9000";
    private static final String NOTIFICATIONS = "BF2820A01E"
            + "BF2F1B" + "800105" + "81020480" + "0C06612E74657374" + "5A0A98010000000000000010"
            + "9000";

    private static Apdu.Transceiver card(String info2, String configured, String notifications) {
        return command -> {
            switch (Apdu.toHexUpper(command, 5, 2)) {
                case "BF22":
                    return Apdu.fromHex(info2);
                case "BF3C":
                    return Apdu.fromHex(configured);
                case "BF28":
                    return Apdu.fromHex(notifications);
                default:
                    throw new AssertionError("Unexpected command");
            }
        };
    }

    @Test
    public void readsAllValues() throws Exception {
        EuiccInfo info = EuiccInfo.read(card(INFO2, CONFIGURED, NOTIFICATIONS));
        assertEquals("2.3.1", info.profileVersion);
        assertEquals("2.2.2", info.svn);
        assertEquals("4.6.0", info.firmware);
        assertEquals(409600L, info.freeNonVolatile);
        assertEquals(8000L, info.freeVolatile);
        assertEquals("a.test", info.defaultSmdp);
        assertEquals("b.test", info.rootSmds);
        assertEquals(1, info.notifications.size());
        assertEquals(EuiccInfo.EVENT_INSTALL, info.notifications.get(0).event);
        assertEquals("a.test", info.notifications.get(0).address);
    }

    @Test
    public void optionalPartsMayFail() throws Exception {
        EuiccInfo info = EuiccInfo.read(card(INFO2, "6A88", "6A88"));
        assertEquals("4.6.0", info.firmware);
        assertNull(info.defaultSmdp);
        assertNull(info.notifications);
    }

    @Test
    public void emptyNotificationListIsNotAnError() throws Exception {
        EuiccInfo info = EuiccInfo.read(card(INFO2, CONFIGURED, "BF2802A0009000"));
        assertTrue(info.notifications.isEmpty());
    }

    @Test
    public void brokenInfoIsRejected() {
        assertThrows(IllegalStateException.class, () -> EuiccInfo.read(card("6A88", CONFIGURED, NOTIFICATIONS)));
        // The length says 30 bytes, but the data ends early
        assertThrows(IllegalStateException.class,
                () -> EuiccInfo.read(card("BF221E81030203019000", CONFIGURED, NOTIFICATIONS)));
    }
}
