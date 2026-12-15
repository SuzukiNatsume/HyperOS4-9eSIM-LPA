package io.github.local.esimh4probe;

/**
 * The ISD-R AIDs of removable eUICCs and the order to try them in. No Android imports, so the JVM
 * unit tests cover it.
 */
final class IsdrAid {
    static final String STANDARD = "A0000005591010FFFFFFFF8900000100";
    static final String ESTK_SE0 = "A06573746B6D65FFFF4953442D522030";
    static final String ESTK_SE1 = "A06573746B6D65FFFF4953442D522031";

    static final String PREF_AUTO = "auto";
    static final String PREF_SE0 = "se0";
    static final String PREF_SE1 = "se1";

    /**
     * Tried in order when the standard GSMA AID is requested. Some removable eUICCs expose ISD-R
     * only under a vendor AID (eSTK.me is configurable; 5ber, Xesim and eSIM.me use customized COS
     * AIDs). Source: https://euicc-manual.osmocom.org/docs/lpa/applet-id-oem
     */
    private static final String[] CANDIDATES = {
            STANDARD,
            ESTK_SE0, // eSTK.me SE0
            ESTK_SE1, // eSTK.me SE1
            "A06573746B6D65FFFFFFFF4953442D52", // eSTK.me AUX (deprecated)
            "A0000005591010FFFFFFFF8900050500", // 5ber.eSIM
            "A0000005591010FFFFFFFF8900000177", // Xesim
            "A0000005591010000000008900000300", // eSIM.me
    };

    /** The AID that last worked in this process; valid for the inserted card only. */
    private static volatile String resolved;

    private IsdrAid() {}

    static boolean isStandard(String aid) {
        return STANDARD.equalsIgnoreCase(aid);
    }

    static String resolved() {
        return resolved;
    }

    /** Returns true when the AID differs from the one that worked before. */
    static boolean remember(String aid) {
        if (aid == null || aid.equalsIgnoreCase(resolved)) return false;
        resolved = aid;
        return true;
    }

    /** Call when the card was removed: the next card may use another AID. */
    static void forget() {
        resolved = null;
    }

    /** The candidates for the SE selection {@code pref}, starting with the AID that last worked. */
    static String[] order(String pref) {
        return order(pref, resolved);
    }

    /**
     * With an explicit eSTK.me SE selection that AID comes first (the standard AID may map to a
     * different SE). Otherwise the last AID that worked comes first.
     */
    static String[] order(String pref, String lastWorking) {
        String first = PREF_SE1.equals(pref) ? ESTK_SE1
                : PREF_SE0.equals(pref) ? ESTK_SE0
                : lastWorking;
        String[] out = new String[CANDIDATES.length];
        int i = 0;
        for (String aid : CANDIDATES) {
            if (aid.equalsIgnoreCase(first)) out[i++] = aid;
        }
        for (String aid : CANDIDATES) {
            if (!aid.equalsIgnoreCase(first)) out[i++] = aid;
        }
        return out;
    }

    /**
     * Whether {@code aid} may still be tried after another candidate failed for a reason other
     * than "no such element", for example a busy channel. The card may well have the AID that
     * failed, so moving on could silently select the other SE of an eSTK.me card: an explicit
     * selection stops here, and the automatic one never goes on to SE1. Other vendor AIDs stay
     * allowed because some modems report a missing AID as a general error.
     */
    static boolean mayTryAfterError(String pref, String aid) {
        if (PREF_SE0.equals(pref) || PREF_SE1.equals(pref)) return false;
        return !ESTK_SE1.equalsIgnoreCase(aid);
    }
}
