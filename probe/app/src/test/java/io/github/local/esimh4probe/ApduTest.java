package io.github.local.esimh4probe;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import org.junit.Test;

public class ApduTest {
    private final List<String> sent = new ArrayList<>();

    /** A card that gives the answers in order and records the commands. */
    private Apdu.Transceiver card(String... answers) {
        Iterator<String> next = Arrays.asList(answers).iterator();
        return command -> {
            sent.add(Apdu.toHexUpper(command));
            return Apdu.fromHex(next.next());
        };
    }

    private String run(String command, String... answers) throws Exception {
        return Apdu.toHexUpper(Apdu.transceive(card(answers), Apdu.fromHex(command)));
    }

    @Test
    public void completeAnswerIsPassedThrough() throws Exception {
        assertEquals("01029000", run("80E2910003BF220000", "01029000"));
        assertEquals(1, sent.size());
    }

    @Test
    public void segmentsAreJoined() throws Exception {
        assertEquals("AABBCC9000", run("80E2910003BF220000", "AA6102", "BB6101", "CC9000"));
        assertEquals(Arrays.asList("80E2910003BF220000", "00C0000002", "00C0000001"), sent);
    }

    @Test
    public void wrongLengthReplacesLeOrAppendsIt() throws Exception {
        run("80E2910003BF220000", "6C20", "9000");
        assertEquals("80E2910003BF220020", sent.get(1));
        sent.clear();
        run("80E2910003BF2200", "6C20", "9000");
        assertEquals("80E2910003BF220020", sent.get(1));
        sent.clear();
        run("00A40400", "6C20", "9000");
        assertEquals("00A4040020", sent.get(1));
    }

    @Test
    public void getResponseFromTheCallerIsNotExpanded() throws Exception {
        assertEquals("AA6102", run("00C0000002", "AA6102"));
        assertEquals(1, sent.size());
    }

    @Test
    public void endlessSegmentsAreStopped() {
        assertThrows(IllegalStateException.class,
                () -> Apdu.transceive(command -> Apdu.fromHex("AA61FF"), Apdu.fromHex("80E2910003BF220000")));
    }

    @Test
    public void incompleteAnswers() {
        assertTrue(Apdu.isIncomplete(Apdu.fromHex("6110")));
        assertTrue(Apdu.isIncomplete(Apdu.fromHex("AA6110")));
        assertTrue(Apdu.isIncomplete(Apdu.fromHex("6C10")));
        assertFalse(Apdu.isIncomplete(Apdu.fromHex("9000")));
        // 6CXX after data is data, not a status that asks for a retry
        assertFalse(Apdu.isIncomplete(Apdu.fromHex("AA6C10")));
        assertFalse(Apdu.isIncomplete(null));
    }

    @Test
    public void buildFollowsTheTelephonyArguments() {
        assertArrayEquals(Apdu.fromHex("80E2910003BF2200"), Apdu.build(0x80, 0xE2, 0x91, 0, 3, "BF2200"));
        assertArrayEquals(Apdu.fromHex("80E2910003BF220000"), Apdu.build(0x80, 0xE2, 0x91, 0, 3, "BF220000"));
        assertArrayEquals(Apdu.fromHex("00C0000010"), Apdu.build(0, 0xC0, 0, 0, 0x10, ""));
        assertArrayEquals(Apdu.fromHex("00700000"), Apdu.build(0, 0x70, 0, 0, -1, null));
    }

    @Test
    public void eidIsReadFromItsTagOnly() {
        String eid = "89049032000000000000000000000001";
        assertEquals(eid, Apdu.extractEid(Apdu.fromHex("BF3E125A10" + eid + "9000")));
        assertNull(Apdu.extractEid(Apdu.fromHex("BF3E125A10" + eid + "6A88")));
        assertNull(Apdu.extractEid(Apdu.fromHex("BF3E125A10" + "8904903200000000000000000000000F" + "9000")));
        assertNull(Apdu.extractEid(Apdu.fromHex("9000")));
    }

    @Test
    public void invalidHexDoesNotLeakTheInput() {
        IllegalArgumentException error =
                assertThrows(IllegalArgumentException.class, () -> Apdu.fromHex("8904ZZ"));
        assertFalse(error.getMessage().contains("8904"));
        assertThrows(IllegalArgumentException.class, () -> Apdu.fromHex("123"));
    }
}
