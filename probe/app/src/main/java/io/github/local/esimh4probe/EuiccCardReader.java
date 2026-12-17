package io.github.local.esimh4probe;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.os.Looper;
import android.os.Process;
import android.telephony.TelephonyManager;
import android.telephony.UiccCardInfo;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Cached system property queries and dual-channel (IPC OMAPI + in-process RIL) probing of the
 * removable eUICC in physical slot 2 (SIM2). The APDU helpers are in {@link Apdu}, the ISD-R AIDs
 * in {@link IsdrAid}.
 */
final class EuiccCardReader {
    static final String PROP_ACTIVE = "sys.xiaomi_esim_h4.active";
    static final String PROBE_METHOD = "xiaomi_esim_h4_probe";
    /** Argument of {@link #PROBE_METHOD}: SIM2 was empty since the last probe, so drop cached state. */
    static final String PROBE_CARD_CHANGED = "card_changed";

    /** ISD-R selection set by action.sh: "auto" (default), "se0" or "se1" (eSTK.me). */
    static final String PROP_ISDR_SE = "sys.xiaomi_esim_h4.isdr_se";

    static final int RIL_STATUS_NO_ERROR = 1;
    static final int RIL_STATUS_MISSING_RESOURCE = 2;
    static final int RIL_STATUS_NO_SUCH_ELEMENT = 3;

    private static final byte[] GET_EID_APDU_BF3E = Apdu.fromHex("80E2910006BF3E035C015A00");
    private static final byte[] GET_EID_APDU_BF2E = Apdu.fromHex("80E2910006BF2E035C015A00");

    private static final Uri PROVIDER_URI = Uri.parse("content://com.miui.euicc.provider");
    private static final Pattern STATUS_PATTERN = Pattern.compile("status=([a-z]+)");
    private static final Pattern HASH_PATTERN = Pattern.compile("eid_hash=([0-9a-f]{64})");
    private static final Method SYS_PROP_GET;
    private static final Method TM_OPEN_CH;
    private static final Method TM_CLOSE_CH;
    private static final Method TM_TX_APDU;
    private static final Method RESP_GET_STATUS;
    private static final Method RESP_GET_CHANNEL;

    /** Reads something over an open ISD-R channel. */
    interface IsdrReader<T> {
        T read(Apdu.Transceiver tx) throws Exception;
    }

    static {
        Method propGet = null;
        try {
            propGet = Class.forName("android.os.SystemProperties").getMethod("get", String.class, String.class);
        } catch (Throwable ignored) {
        }
        SYS_PROP_GET = propGet;

        Method openCh = null;
        Method closeCh = null;
        Method txApdu = null;
        Method getStatus = null;
        Method getChannel = null;
        try {
            openCh = TelephonyManager.class.getMethod("iccOpenLogicalChannelBySlot", int.class, String.class, int.class);
            closeCh = TelephonyManager.class.getMethod("iccCloseLogicalChannelBySlot", int.class, int.class);
            txApdu = TelephonyManager.class.getMethod("iccTransmitApduLogicalChannelBySlot",
                    int.class, int.class, int.class, int.class, int.class, int.class, int.class, String.class);
            Class<?> respClass = Class.forName("android.telephony.IccOpenLogicalChannelResponse");
            getStatus = respClass.getMethod("getStatus");
            getChannel = respClass.getMethod("getChannel");
        } catch (Throwable ignored) {
        }
        TM_OPEN_CH = openCh;
        TM_CLOSE_CH = closeCh;
        TM_TX_APDU = txApdu;
        RESP_GET_STATUS = getStatus;
        RESP_GET_CHANNEL = getChannel;
    }

    private EuiccCardReader() {}

    /** Current ISD-R selection: "auto", "se0" or "se1". */
    static String isdrSePref() {
        if (SYS_PROP_GET == null) return IsdrAid.PREF_AUTO;
        try {
            String v = (String) SYS_PROP_GET.invoke(null, PROP_ISDR_SE, IsdrAid.PREF_AUTO);
            if (IsdrAid.PREF_SE0.equals(v) || IsdrAid.PREF_SE1.equals(v)) return v;
        } catch (Throwable ignored) {
        }
        return IsdrAid.PREF_AUTO;
    }

    static void rememberIsdrAid(String aid) {
        if (IsdrAid.remember(aid) && !IsdrAid.isStandard(aid)) {
            android.util.Log.i("EsimH4Compat", "ISD-R resolved via vendor AID " + aid);
        }
    }

    static boolean isModuleActive() {
        if (SYS_PROP_GET == null) return false;
        try {
            return "1".equals(SYS_PROP_GET.invoke(null, PROP_ACTIVE, "0"));
        } catch (Throwable ignored) {
            return false;
        }
    }

    static String identity(Context ctx) throws Exception {
        return identity(ctx, false);
    }

    /**
     * The EID hash of the eUICC in SIM2. {@code cardChanged} tells the LPA process that SIM2 was
     * empty since the last probe, so it must not answer from the previous card's cache.
     */
    static String identity(Context ctx, boolean cardChanged) throws Exception {
        if (cardChanged) IsdrAid.forget();
        String status = "unknown";
        String eidHash = null;

        if (ctx != null) {
            try {
                ContentResolver resolver = ctx.getContentResolver();
                if (resolver != null) {
                    Bundle out = resolver.call(PROVIDER_URI, PROBE_METHOD,
                            cardChanged ? PROBE_CARD_CHANGED : null, null);
                    if (out != null) {
                        status = out.getString("status", "unknown");
                        eidHash = out.getString("eid_hash");
                    }
                }
            } catch (Throwable ignored) {
                // Fall back to CLI content call or direct RIL probe below.
            }
        }

        int myUid = Process.myUid();
        if (eidHash == null && "unknown".equals(status) && myUid == 0) {
            try {
                java.lang.Process proc = new ProcessBuilder(
                        "/system/bin/content", "call",
                        "--uri", "content://com.miui.euicc.provider",
                        "--method", PROBE_METHOD
                ).start();
                if (!proc.waitFor(12, TimeUnit.SECONDS)) {
                    proc.destroyForcibly();
                } else {
                    String out = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                    Matcher stateMatcher = STATUS_PATTERN.matcher(out);
                    Matcher hashMatcher = HASH_PATTERN.matcher(out);
                    status = stateMatcher.find() ? stateMatcher.group(1) : "unknown";
                    eidHash = hashMatcher.find() ? hashMatcher.group(1) : null;
                }
            } catch (Throwable ignored) {
            }
        }

        // In-process fallback for com.android.phone (uid=1001) and root CLI (uid=0) when
        // com.miui.euicc IPC is unavailable/unmounted (status="unknown") or inactive during root restore.
        boolean allowDirectFallback = eidHash == null
                && ctx != null
                && (("unknown".equals(status) && (myUid == 1001 || myUid == 0))
                || ("disabled".equals(status) && myUid == 0));
        if (allowDirectFallback) {
            try {
                String directEid = readEidViaRil(ctx);
                if (Apdu.isValidEid(directEid)) {
                    eidHash = Apdu.hash(directEid);
                    status = "euicc";
                }
            } catch (NoSuchElementException normalSim) {
                // Fail-closed: ISD-R AID returned STATUS_NO_SUCH_ELEMENT (3) -> definitely an ordinary SIM!
                status = "normal";
            } catch (Throwable rilErr) {
                // Only when RIL did NOT report STATUS_NO_SUCH_ELEMENT (e.g. channel busy), check whether
                // the modem already populated a valid 32-digit EID on physical slot 1's UiccCardInfo.
                String cardInfoEid = readSlot1CardInfoEid(ctx);
                if (Apdu.isValidEid(cardInfoEid)) {
                    eidHash = Apdu.hash(cardInfoEid);
                    status = "euicc";
                }
            }
        }

        if (!"euicc".equals(status) || eidHash == null) {
            throw new IllegalStateException("eUICC probe is " + status);
        }
        return eidHash;
    }

    static String readEidViaRil(Context ctx) throws Exception {
        String eid = readViaRil(ctx, EuiccCardReader::readEid);
        if (eid == null) {
            throw new IllegalStateException("RIL EID TLV missing on both BF3E and BF2E");
        }
        return eid;
    }

    /** The EID over an open ISD-R channel, or null when the card answers neither request. */
    static String readEid(Apdu.Transceiver tx) {
        for (byte[] command : new byte[][]{GET_EID_APDU_BF3E, GET_EID_APDU_BF2E}) {
            try {
                String eid = Apdu.extractEid(Apdu.transceive(tx, command));
                if (eid != null) return eid;
            } catch (Throwable t) {
                android.util.Log.d("EsimH4Compat", "GET EID attempt failed: " + t.getClass().getSimpleName());
            }
        }
        return null;
    }

    /**
     * Opens an ISD-R channel on SIM2 through the telephony RIL, runs {@code reader} and closes it.
     * Throws {@link NoSuchElementException} only when the card has none of the ISD-R AIDs.
     */
    static <T> T readViaRil(Context ctx, IsdrReader<T> reader) throws Exception {
        if (ctx == null) {
            throw new IllegalStateException("Context unavailable for RIL probe");
        }
        if (TM_OPEN_CH == null || TM_CLOSE_CH == null || TM_TX_APDU == null
                || RESP_GET_STATUS == null || RESP_GET_CHANNEL == null) {
            throw new IllegalStateException("Telephony RIL logical channel methods unavailable");
        }
        TelephonyManager tm = ctx.getSystemService(TelephonyManager.class);
        if (tm == null) {
            throw new IllegalStateException("TelephonyManager unavailable");
        }
        int simState = tm.getSimState(1);
        if (simState == TelephonyManager.SIM_STATE_ABSENT || simState == TelephonyManager.SIM_STATE_UNKNOWN) {
            throw new IllegalStateException("SIM2 not present (simState=" + simState + ")");
        }

        // Try the standard ISD-R AID first, then vendor AIDs. Fail closed (ordinary SIM) only when
        // every candidate reports STATUS_NO_SUCH_ELEMENT; any other failure is kept and rethrown.
        int channel = -1;
        Exception otherErr = null;
        String pref = isdrSePref();
        for (String aid : IsdrAid.order(pref)) {
            if (otherErr != null && !IsdrAid.mayTryAfterError(pref, aid)) continue;
            Object openResp;
            try {
                openResp = TM_OPEN_CH.invoke(tm, 1, aid, 0);
            } catch (InvocationTargetException ite) {
                Throwable cause = unwrap(ite);
                if (otherErr == null) {
                    otherErr = cause instanceof Exception ? (Exception) cause : new RuntimeException(cause);
                }
                continue;
            }
            if (openResp == null) {
                if (otherErr == null) otherErr = new IllegalStateException("Null IccOpenLogicalChannelResponse on SIM2");
                continue;
            }
            int status = (int) RESP_GET_STATUS.invoke(openResp);
            if (status == RIL_STATUS_NO_SUCH_ELEMENT) {
                continue;
            }
            int ch = (int) RESP_GET_CHANNEL.invoke(openResp);
            if (status != RIL_STATUS_NO_ERROR || ch < 0) {
                if (otherErr == null) {
                    otherErr = new IllegalStateException("RIL logical channel unavailable: status=" + status + ", ch=" + ch);
                }
                continue;
            }
            channel = ch;
            rememberIsdrAid(aid);
            break;
        }
        if (channel < 0) {
            if (otherErr != null) throw otherErr;
            throw new NoSuchElementException("ISD-R AID not found on SIM2 (standard and vendor AIDs)");
        }
        final int channelF = channel;

        try {
            return reader.read(cmd -> transmitRilApdu(tm, 1, channelF, cmd));
        } finally {
            try {
                TM_CLOSE_CH.invoke(tm, 1, channel);
            } catch (Throwable ignored) {
            }
        }
    }

    static byte[] transmitRilApdu(TelephonyManager tm, int slotIndex, int channel, byte[] apdu) throws Exception {
        if (apdu == null || apdu.length < 4) {
            throw new IllegalArgumentException("APDU too short");
        }
        if (TM_TX_APDU == null) {
            throw new IllegalStateException("iccTransmitApduLogicalChannelBySlot unavailable");
        }
        int cla = apdu[0] & 0xFF;
        int ins = apdu[1] & 0xFF;
        int p1 = apdu[2] & 0xFF;
        int p2 = apdu[3] & 0xFF;
        int p3 = apdu.length > 4 ? (apdu[4] & 0xFF) : 0;
        String data = apdu.length > 5 ? Apdu.toHexUpper(apdu, 5, apdu.length - 5) : "";

        boolean isCase4 = (apdu.length == 6 + p3 && p3 > 0);
        String raw = null;
        Exception firstErr = null;
        try {
            raw = invokeRilTx(tm, slotIndex, channel, cla, ins, p1, p2, p3, data);
        } catch (Exception e) {
            if (!isCase4) {
                throw e;
            }
            firstErr = e;
        }
        // If Case 4 APDU (5-byte header + Lc bytes + trailing Le) threw or was rejected with wrong length/error
        // by a strict Case-3 RIL, retry once as Case 3 (without trailing Le) so 61XX + GET RESPONSE fetches it.
        if (isCase4 && (raw == null || raw.length() < 4
                || "6700".equalsIgnoreCase(raw) || "6F00".equalsIgnoreCase(raw))) {
            String case3Data = Apdu.toHexUpper(apdu, 5, p3);
            raw = invokeRilTx(tm, slotIndex, channel, cla, ins, p1, p2, p3, case3Data);
        } else if (firstErr != null) {
            throw firstErr;
        }
        if (raw == null || raw.length() < 4) {
            throw new IllegalStateException("Invalid RIL APDU response");
        }
        return Apdu.fromHex(raw.trim());
    }

    static String invokeRilTx(
            TelephonyManager tm, int slotIndex, int channel,
            int cla, int ins, int p1, int p2, int p3, String data) throws Exception {
        try {
            return (String) TM_TX_APDU.invoke(tm, slotIndex, channel, cla, ins, p1, p2, p3, data);
        } catch (InvocationTargetException ite) {
            Throwable cause = unwrap(ite);
            if (cause instanceof Exception) throw (Exception) cause;
            throw new RuntimeException(cause);
        }
    }

    private static String readSlot1CardInfoEid(Context ctx) {
        try {
            TelephonyManager tm = ctx.getSystemService(TelephonyManager.class);
            if (tm == null) return null;
            int simState = tm.getSimState(1);
            if (simState == TelephonyManager.SIM_STATE_ABSENT || simState == TelephonyManager.SIM_STATE_UNKNOWN) {
                return null;
            }
            List<UiccCardInfo> cards = tm.getUiccCardsInfo();
            if (cards == null) return null;
            for (UiccCardInfo card : cards) {
                if (card == null || card.getPhysicalSlotIndex() != 1) continue;
                String eid = card.getEid();
                if (Apdu.isValidEid(eid)) {
                    return eid.trim();
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    static Throwable unwrap(Throwable t) {
        if (t == null) return null;
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        return t;
    }

    static Context createSystemContext() throws Exception {
        if (Looper.getMainLooper() == null) {
            Looper.prepareMainLooper();
        }
        Class<?> atClass = Class.forName("android.app.ActivityThread");
        Object thread = atClass.getMethod("systemMain").invoke(null);
        Class<?> tsmClass = Class.forName("android.os.TelephonyServiceManager");
        Class.forName("android.telephony.TelephonyFrameworkInitializer")
                .getMethod("setTelephonyServiceManager", tsmClass)
                .invoke(null, tsmClass.getConstructor().newInstance());
        return (Context) atClass.getMethod("getSystemContext").invoke(thread);
    }
}
