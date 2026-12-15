package io.github.local.esimh4probe;

import android.annotation.SuppressLint;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.os.SystemClock;
import android.se.omapi.Channel;
import android.se.omapi.Reader;
import android.se.omapi.SEService;
import android.se.omapi.Session;
import android.telephony.TelephonyManager;
import android.util.Log;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Thread-safe OMAPI + RIL fallback session/channel manager for physical Slot 2 (SIM2) ISD-R APDU
 * communication. It lives in the LPA process; {@link LpaHooks} routes the LPA's calls here.
 */
final class OmapiBridge {
    private static final String TAG = "EsimH4Compat";
    private static final long EID_CACHE_MS = 10000L;

    /** Set while this module itself uses the telephony APDU methods, so its own hooks stay out. */
    static final ThreadLocal<Boolean> IN_DIRECT_RIL = ThreadLocal.withInitial(() -> Boolean.FALSE);

    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "EsimH4-Omapi");
        t.setDaemon(true);
        return t;
    });
    private static final ExecutorService BIND_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "EsimH4-OmapiBind");
        t.setDaemon(true);
        return t;
    });
    private static final Map<Integer, Channel> CHANNELS = new HashMap<>();
    private static final Map<Integer, Session> SESSIONS = new HashMap<>();
    private static final Set<Integer> RIL_CHANNELS = new HashSet<>();

    private static final Constructor<?> RESP_CTOR;
    private static final Method RESP_GET_STATUS;
    private static final Method RESP_GET_CHANNEL;

    static {
        Constructor<?> ctor = null;
        Method getStatus = null;
        Method getChannel = null;
        try {
            Class<?> respClass = Class.forName("android.telephony.IccOpenLogicalChannelResponse");
            ctor = respClass.getConstructor(int.class, int.class, byte[].class);
            getStatus = respClass.getMethod("getStatus");
            getChannel = respClass.getMethod("getChannel");
        } catch (Throwable ignored) {
        }
        RESP_CTOR = ctor;
        RESP_GET_STATUS = getStatus;
        RESP_GET_CHANNEL = getChannel;
    }

    private static SEService seService;
    private static Context fallbackContext;
    private static int nextChannelId = 12000;
    private static String cachedEid;
    private static long cachedEidAt;
    private static boolean observingCard;

    private OmapiBridge() {}

    static synchronized void setContext(Context ctx) {
        if (ctx != null) {
            fallbackContext = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        }
    }

    private static synchronized Context resolveContext() {
        Context ctx = CompatModule.currentApp();
        if (ctx == null) ctx = fallbackContext;
        if (ctx != null) observeCard(ctx);
        return ctx;
    }

    /** Drops the cached card state as soon as SIM2 is removed. */
    private static synchronized void observeCard(Context ctx) {
        if (observingCard) return;
        observingCard = true;
        IntentFilter filter = new IntentFilter("android.intent.action.SIM_STATE_CHANGED");
        filter.addAction("android.telephony.action.SIM_CARD_STATE_CHANGED");
        Context appCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        try {
            appCtx.registerReceiver(new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    // The lock can be held during a slow OMAPI bind, so never take it on this thread.
                    new Thread(() -> {
                        if (isSim2Absent()) onSim2Absent();
                    }, "EsimH4-CardState").start();
                }
            }, filter, Context.RECEIVER_EXPORTED);
        } catch (Throwable t) {
            observingCard = false;
            Log.w(TAG, "SIM2 state receiver unavailable: " + t.getClass().getSimpleName());
        }
    }

    private static boolean isSim2Absent() {
        Context ctx = CompatModule.currentApp();
        TelephonyManager tm = ctx != null ? ctx.getSystemService(TelephonyManager.class) : null;
        return tm != null && tm.getSimState(1) == TelephonyManager.SIM_STATE_ABSENT;
    }

    private static void clearEid() {
        cachedEid = null;
        cachedEidAt = 0L;
    }

    private static synchronized void onSim2Absent() {
        // A card reset can look like a removal for a moment; keep channels that OMAPI still serves.
        if (isReaderPresent()) {
            clearEid();
        } else {
            resetForNewCard();
        }
    }

    /**
     * Forgets everything that belongs to the previous card: EID, ISD-R AID and dead channels.
     * Channels that outlive their card would make {@link #readEid} answer with the old EID forever.
     */
    static synchronized void resetForNewCard() {
        if (cachedEid != null || isBusy()) {
            Log.i(TAG, "SIM2 card changed; cached EID and stale channels dropped");
        }
        clearEid();
        IsdrAid.forget();
        RIL_CHANNELS.clear();
        for (Map.Entry<Integer, Channel> entry : new ArrayList<>(CHANNELS.entrySet())) {
            try {
                // A card reset after a profile switch can look like a removal, so leave a channel
                // that still works to the LPA. Those of a removed card are closed by now.
                if (!entry.getValue().isOpen()) close(entry.getKey());
            } catch (Throwable ignored) {
                // The card is gone, so closing can fail; close() already removed the entry.
            }
        }
    }

    static synchronized boolean owns(int id) {
        return CHANNELS.containsKey(id);
    }

    static synchronized void onRilOpen(int id) {
        RIL_CHANNELS.add(id);
        resolveContext(); // starts observing the card
    }

    static synchronized void onRilClose(int id) {
        RIL_CHANNELS.remove(id);
    }

    static synchronized boolean isBusy() {
        return !CHANNELS.isEmpty() || !RIL_CHANNELS.isEmpty();
    }

    static int getResponseStatus(Object response) throws Exception {
        return (int) RESP_GET_STATUS.invoke(response);
    }

    static int getResponseChannel(Object response) throws Exception {
        return (int) RESP_GET_CHANNEL.invoke(response);
    }

    private static Reader findSim2Reader() {
        Reader[] readers = seService != null ? seService.getReaders() : null;
        if (readers == null) return null;
        for (Reader reader : readers) {
            if (reader != null && reader.getName() != null
                    && "SIM2".equalsIgnoreCase(reader.getName().replace(" ", ""))) {
                return reader;
            }
        }
        return null;
    }

    private static boolean isReaderPresent() {
        try {
            if (seService == null || !seService.isConnected()) return false;
            Reader sim2 = findSim2Reader();
            return sim2 != null && sim2.isSecureElementPresent();
        } catch (Throwable t) {
            return false;
        }
    }

    private static synchronized Reader getSim2Reader() throws Exception {
        if (seService == null || !seService.isConnected()) {
            if (seService != null) {
                try {
                    seService.shutdown();
                } catch (Throwable ignored) {
                }
                seService = null;
            }
            Context ctx = resolveContext();
            if (ctx == null) throw new IllegalStateException("Application context unavailable");
            Context baseCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
            // Android 15–17 SEService calls context.getApplicationContext(), then either:
            // 1) checks ServiceManager("android.se.omapi.ISecureElementService/default") synchronously and
            //    bounces listener.onConnected() via mContext.getMainExecutor(), or
            // 2) falls back to 3-arg mContext.bindService(...) which dispatches onto Main Looper by default.
            // Overriding getApplicationContext(), getMainExecutor(), and bindService(...) keeps every path off
            // Main Looper so LpaApplication.onCreate() / Main Thread can never self- or AB-BA-deadlock.
            Context bindCtx = new ContextWrapper(baseCtx) {
                @Override
                public Context getApplicationContext() {
                    return this;
                }

                @Override
                public Executor getMainExecutor() {
                    return BIND_EXECUTOR;
                }

                @Override
                public boolean bindService(Intent service, ServiceConnection conn, int flags) {
                    return super.bindService(service, flags, BIND_EXECUTOR, conn);
                }

                @SuppressLint("NewApi")
                @Override
                public boolean bindService(Intent service, ServiceConnection conn, Context.BindServiceFlags flags) {
                    return super.bindService(service, flags, BIND_EXECUTOR, conn);
                }
            };
            CountDownLatch latch = new CountDownLatch(1);
            SEService candidate = new SEService(bindCtx, EXECUTOR, latch::countDown);
            boolean connected = false;
            try {
                connected = candidate.isConnected()
                        || (latch.await(8, TimeUnit.SECONDS) && candidate.isConnected());
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            } catch (Throwable t) {
                try {
                    candidate.shutdown();
                } catch (Throwable ignored) {
                }
                if (t instanceof Exception) throw (Exception) t;
                throw new RuntimeException(t);
            }
            if (!connected) {
                try {
                    candidate.shutdown();
                } catch (Throwable ignored) {
                }
                throw new IllegalStateException("OMAPI connection timed out");
            }
            seService = candidate;
        }
        Reader sim2 = findSim2Reader();
        if (sim2 == null || !sim2.isSecureElementPresent()) {
            clearEid();
            throw new IllegalStateException("SIM2 secure element unavailable");
        }
        return sim2;
    }

    /**
     * Opens an OMAPI channel on SIM2. A request for the standard ISD-R AID also tries vendor
     * ISD-R AIDs (eSTK.me, 5ber, ...); NoSuchElementException is thrown only if none exists.
     */
    static synchronized Object open(String aid, int p2) throws Exception {
        if (!IsdrAid.isStandard(aid)) {
            return openExact(aid, p2);
        }
        Exception otherErr = null;
        String pref = EuiccCardReader.isdrSePref();
        for (String candidate : IsdrAid.order(pref)) {
            if (otherErr != null && !IsdrAid.mayTryAfterError(pref, candidate)) continue;
            try {
                Object resp = openExact(candidate, p2);
                EuiccCardReader.rememberIsdrAid(candidate);
                return resp;
            } catch (Exception e) {
                if (!(EuiccCardReader.unwrap(e) instanceof NoSuchElementException) && otherErr == null) {
                    otherErr = e;
                }
            }
        }
        if (otherErr != null) throw otherErr;
        throw new NoSuchElementException("ISD-R AID not found on SIM2 via OMAPI (standard and vendor AIDs)");
    }

    private static Object openExact(String aid, int p2) throws Exception {
        Reader sim2 = getSim2Reader();
        Session session = sim2.openSession();
        Channel channel = null;
        int id = -1;
        try {
            channel = session.openLogicalChannel(Apdu.fromHex(aid), (byte) p2);
            if (channel == null) {
                throw new IllegalStateException("OMAPI logical channel unavailable");
            }
            id = nextChannelId++;
            CHANNELS.put(id, channel);
            SESSIONS.put(id, session);
            Log.i(TAG, "OMAPI SIM2 channel opened: id=" + id);
            if (RESP_CTOR == null) {
                throw new IllegalStateException("IccOpenLogicalChannelResponse constructor unavailable");
            }
            return RESP_CTOR.newInstance(id, EuiccCardReader.RIL_STATUS_NO_ERROR, channel.getSelectResponse());
        } catch (Throwable e) {
            if (id >= 0) {
                CHANNELS.remove(id);
                SESSIONS.remove(id);
            }
            if (channel != null) {
                try {
                    channel.close();
                } catch (Throwable ignored) {
                }
            }
            try {
                session.close();
            } catch (Throwable ignored) {
            }
            if (e instanceof Exception) throw (Exception) e;
            throw new RuntimeException(e);
        }
    }

    static synchronized Object openSafe(String aid, int p2, Object rilFallback) {
        try {
            return open(aid, p2);
        } catch (Throwable e) {
            e = EuiccCardReader.unwrap(e);
            Log.w(TAG, "OMAPI open fallback unavailable: " + e.getClass().getSimpleName());
            if (e instanceof NoSuchElementException && RESP_CTOR != null) {
                try {
                    return RESP_CTOR.newInstance(-1, EuiccCardReader.RIL_STATUS_NO_SUCH_ELEMENT, null);
                } catch (Throwable ignored) {
                }
            }
            if (rilFallback != null) {
                return rilFallback;
            }
            try {
                return RESP_CTOR.newInstance(-1, EuiccCardReader.RIL_STATUS_MISSING_RESOURCE, null);
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    static synchronized void close(int id) {
        Channel channel = CHANNELS.remove(id);
        Session session = SESSIONS.remove(id);
        try {
            if (channel != null) channel.close();
        } finally {
            if (session != null) session.close();
        }
    }

    static synchronized String transmit(int id, int cla, int ins, int p1, int p2, int p3, String data) throws Exception {
        Channel ch = CHANNELS.get(id);
        if (ch == null) {
            throw new IllegalStateException("OMAPI channel not open: " + id);
        }
        // SecureElement Terminal.transmit normally resolves 6CXX/61XX and returns 9000;
        // transceive is a zero-cost pass-through on 9000 and safely finishes 6CXX/61XX
        // if any vendor SE HAL returns raw 6CXX/61XX, preventing LPA double-fetch or chunk loss.
        return Apdu.toHexUpper(Apdu.transceive(ch::transmit, Apdu.build(cla, ins, p1, p2, p3, data)));
    }

    /** Finishes a 6CXX or 61XX answer that the telephony RIL returned to the LPA unresolved. */
    static String completeRilApdu(TelephonyManager tm, int channel, byte[] command, String initialHex) {
        if (tm == null || initialHex == null || initialHex.length() < 4) {
            return initialHex;
        }
        IN_DIRECT_RIL.set(true);
        try {
            byte[] resp = Apdu.fromHex(initialHex.trim());
            if (!Apdu.isIncomplete(resp)) {
                return initialHex;
            }
            return Apdu.toHexUpper(Apdu.complete(
                    cmd -> EuiccCardReader.transmitRilApdu(tm, 1, channel, cmd), command, resp));
        } catch (IllegalStateException brokenChain) {
            throw brokenChain;
        } catch (Throwable t) {
            Log.w(TAG, "RIL 61XX/6CXX completion fallback skipped: " + t.getClass().getSimpleName());
            return initialHex;
        } finally {
            IN_DIRECT_RIL.set(false);
        }
    }

    private static <T> T readViaOmapi(EuiccCardReader.IsdrReader<T> reader) throws Exception {
        Object response = open(IsdrAid.STANDARD, 0);
        int id = getResponseChannel(response);
        Channel ch = CHANNELS.get(id);
        if (ch == null) {
            throw new IllegalStateException("OMAPI channel not registered: " + id);
        }
        try {
            return reader.read(ch::transmit);
        } finally {
            close(id);
        }
    }

    private static <T> T readViaRil(Context ctx, EuiccCardReader.IsdrReader<T> reader) throws Exception {
        IN_DIRECT_RIL.set(true);
        try {
            return EuiccCardReader.readViaRil(ctx, reader);
        } finally {
            IN_DIRECT_RIL.set(false);
        }
    }

    /**
     * The EID of the card in SIM2. While the LPA has a channel open the cached value is returned
     * even with {@code forceRefresh}, because a second ISD-R session could disturb its work.
     */
    static synchronized String readEid(boolean forceRefresh) throws Exception {
        if (cachedEid != null) {
            if (isSim2Absent()) {
                onSim2Absent();
            } else if (isBusy()
                    || (!forceRefresh && SystemClock.elapsedRealtime() - cachedEidAt < EID_CACHE_MS)) {
                return cachedEid;
            }
        }

        Exception omapiError;
        try {
            String eid = readViaOmapi(EuiccCardReader::readEid);
            if (eid != null) return rememberEid(eid, "OMAPI");
            omapiError = new IllegalStateException("EID TLV missing on both BF3E and BF2E over OMAPI");
        } catch (Exception e) {
            if (EuiccCardReader.unwrap(e) instanceof NoSuchElementException) {
                clearEid();
                throw e;
            }
            omapiError = e;
        }

        // Fallback to direct Telephony RIL logical channel (iccOpenLogicalChannelBySlot(1, ISDR_AID, 0))
        // when OMAPI fails with SecurityException (ARA-M) or SEService unavailability.
        Context ctx = resolveContext();
        if (ctx != null) {
            try {
                String eid = readViaRil(ctx, EuiccCardReader::readEid);
                if (eid != null) return rememberEid(eid, "RIL fallback");
            } catch (NoSuchElementException normalSim) {
                clearEid();
                throw normalSim;
            } catch (Throwable rilErr) {
                Log.w(TAG, "RIL EID fallback unavailable: " + rilErr.getClass().getSimpleName());
            }
        }
        throw omapiError;
    }

    private static String rememberEid(String eid, String source) {
        cachedEid = eid;
        cachedEidAt = SystemClock.elapsedRealtime();
        Log.i(TAG, "real EID read from SIM2 via " + source + " (value omitted)");
        return eid;
    }

    /** Reads the card details over a channel of its own; check {@link #isBusy} first. */
    static synchronized EuiccInfo readEuiccInfo() throws Exception {
        if (isBusy()) throw new IllegalStateException("The LPA is using the card");
        try {
            return readViaOmapi(EuiccInfo::read);
        } catch (Exception e) {
            Context ctx = resolveContext();
            if (ctx == null || EuiccCardReader.unwrap(e) instanceof NoSuchElementException) throw e;
            Log.w(TAG, "OMAPI eUICC details unavailable: " + EuiccCardReader.unwrap(e).getClass().getSimpleName());
            return readViaRil(ctx, EuiccInfo::read);
        }
    }
}
