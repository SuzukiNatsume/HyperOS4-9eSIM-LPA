package io.github.local.esimh4probe;

import android.content.ContentProvider;
import android.content.Context;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.telephony.TelephonyManager;
import android.telephony.UiccCardInfo;
import android.telephony.euicc.DownloadableSubscription;
import android.util.Log;
import android.widget.Toast;
import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Hooks in MIUIEsimLPA (com.miui.euicc, v4.1.0.1): routes its ISD-R channels to SIM2 through
 * {@link OmapiBridge} and answers the EID probe and the card requests of the app.
 */
final class LpaHooks {
    private static final String TAG = "EsimH4Compat";
    private static final long SEND_NOTIFICATIONS_TIMEOUT_S = 60L;

    /** Provider argument: asks whether the hooks are loaded, without touching the card. */
    static final String ARG_PING = "ping";
    /** Provider argument: reads {@link EuiccInfo} for the app. */
    static final String ARG_EUICC_INFO = "euicc_info";
    /** Provider argument: lets the LPA send the pending notifications of the card. */
    static final String ARG_SEND_NOTIFICATIONS = "send_notifications";

    private static final ThreadLocal<Boolean> IN_RAW_PORT_CHECK = ThreadLocal.withInitial(() -> Boolean.FALSE);

    private final CompatModule module;

    // com.miui.euicc.profileassistant.util.SimCardUtil
    private Method getSimUtil;
    private Method getPorts;
    private Method isPortActive;
    private Method syncNickname;
    /** Stores the EID the LPA shows ({@code q4.b.q}); null when the LPA has no such method. */
    private Method saveEidMethod;

    LpaHooks(CompatModule module) {
        this.module = module;
    }

    private XposedInterface.HookBuilder hook(Executable target) {
        return module.hook(target);
    }

    private static boolean active() {
        return CompatModule.active();
    }

    void install(ClassLoader loader) throws Exception {
        Class<?> simUtilClass = loader.loadClass("com.miui.euicc.profileassistant.util.SimCardUtil");
        Class<?> serviceClass = loader.loadClass("com.miui.euicc.services.XmLPAService");

        // First, so that the app can still ask which of the other hooks failed.
        HookHealth.required("Card probe", () -> hookProvider(loader));
        HookHealth.required("SIM helper methods", () -> {
            getSimUtil = simUtilClass.getDeclaredMethod("h");
            getPorts = simUtilClass.getDeclaredMethod("g", Context.class);
            isPortActive = simUtilClass.getDeclaredMethod("t", Context.class, int.class);
            syncNickname = simUtilClass.getDeclaredMethod("y", String.class, String.class);
        });
        HookHealth.required("SIM2 ports", this::hookPorts);
        HookHealth.optional("Single-port mode (feature)", this::hookMepFeature);
        HookHealth.optional("Single-port mode (g4.a)", () -> hookFalse(
                loader.loadClass("g4.a").getDeclaredMethod("j", Context.class)));
        HookHealth.optional("Single-port mode (v3.b)", () -> {
            Class<?> devUtilClass = loader.loadClass("v3.b");
            hookFalse(devUtilClass.getDeclaredMethod("b"));
            hookFalse(devUtilClass.getDeclaredMethod("d"));
        });
        HookHealth.optional("EID dialog", () -> hookEidDialog(loader));
        HookHealth.required("EID reader", () -> hookEidReader(simUtilClass));
        HookHealth.required("EID service", () -> hookEidService(serviceClass));
        HookHealth.required("Profile download service", () -> hookDownloadService(serviceClass));
        HookHealth.required("ISD-R channels", this::hookChannels);
        HookHealth.optional("Mock download guard", () -> hookMockDownload(loader));
        HookHealth.optional("Profile nickname", () -> hookNickname(loader));

        Log.i(TAG, "LPA hooks ready; dual-channel OMAPI+RIL SIM2 bridge and 61XX/6CXX APDU support active");
    }

    private void hookProvider(ClassLoader loader) throws Exception {
        Class<?> providerClass = loader.loadClass("com.miui.euicc.provider.XMEuiccProvider");
        hook(providerClass.getDeclaredMethod("call", String.class, String.class, Bundle.class)).intercept(chain -> {
            if (!EuiccCardReader.PROBE_METHOD.equals(chain.getArg(0))) {
                return chain.proceed();
            }
            Bundle result = new Bundle();
            int uid = Binder.getCallingUid();
            Context ctx = ((ContentProvider) chain.getThisObject()).getContext();
            Object arg = chain.getArg(1);
            boolean appRequest = ARG_PING.equals(arg) || ARG_EUICC_INFO.equals(arg)
                    || ARG_SEND_NOTIFICATIONS.equals(arg);
            if (appRequest ? !CompatModule.isAuthorizedAppOrSystem(ctx, uid) : uid != 0 && uid != 1001) {
                result.putString("status", "denied");
                return result;
            }
            if (ARG_PING.equals(arg)) {
                result.putString("status", active() ? "ok" : "disabled");
                result.putBoolean("lpa_hook", true);
                HookHealth.writeTo(result);
                return result;
            }
            if (!active()) {
                result.putString("status", "disabled");
                return result;
            }
            long token = Binder.clearCallingIdentity();
            try {
                OmapiBridge.setContext(ctx);
                if (ARG_EUICC_INFO.equals(arg)) {
                    writeEuiccInfo(result);
                } else if (ARG_SEND_NOTIFICATIONS.equals(arg)) {
                    sendNotifications(loader, result);
                } else {
                    probeCard(ctx, uid, arg, result);
                }
            } finally {
                Binder.restoreCallingIdentity(token);
            }
            return result;
        });
    }

    private void probeCard(Context ctx, int uid, Object arg, Bundle result) {
        try {
            if (EuiccCardReader.PROBE_CARD_CHANGED.equals(arg)) {
                OmapiBridge.resetForNewCard();
            }
            result.putString("eid_hash", Apdu.hash(OmapiBridge.readEid(true)));
            result.putString("status", "euicc");
            if (uid == 0 && "diagnostics".equals(arg)) {
                Object utilInst = getSimUtil.invoke(null);
                List<?> ports = (List<?>) getPorts.invoke(utilInst, ctx);
                result.putInt("lpa_port_count", ports != null ? ports.size() : 0);
                IN_RAW_PORT_CHECK.set(true);
                try {
                    result.putBoolean("lpa_port0_active", (boolean) isPortActive.invoke(utilInst, ctx, 0));
                } finally {
                    IN_RAW_PORT_CHECK.set(false);
                }
            }
        } catch (Throwable e) {
            e = EuiccCardReader.unwrap(e);
            result.putString("status", (!OmapiBridge.isBusy() && e instanceof NoSuchElementException) ? "normal" : "unknown");
            Log.i(TAG, "read-only SIM2 probe: " + e.getClass().getSimpleName());
        }
    }

    /** Card details for the app. Never add the EID or an ICCID here. */
    private static void writeEuiccInfo(Bundle result) {
        if (OmapiBridge.isBusy()) {
            result.putString("status", "busy");
            return;
        }
        try {
            EuiccInfoIpc.write(OmapiBridge.readEuiccInfo(), result);
            result.putString(EuiccInfoIpc.KEY_ISDR_AID, IsdrAid.resolved());
            result.putString("status", "ok");
        } catch (Throwable t) {
            Throwable cause = EuiccCardReader.unwrap(t);
            Log.w(TAG, "eUICC details unavailable: " + cause.getClass().getSimpleName());
            result.putString("status", cause instanceof NoSuchElementException ? "normal" : "error");
            result.putString("error", cause.getClass().getSimpleName());
        }
    }

    /**
     * Runs the LPA's own "send all notifications" job, which removes a notification only after
     * its server accepted it, and waits for the result.
     */
    private static void sendNotifications(ClassLoader loader, Bundle result) {
        if (OmapiBridge.isBusy()) {
            result.putString("status", "busy");
            return;
        }
        try {
            Object app = loader.loadClass("com.miui.euicc.LpaApplication").getDeclaredMethod("b").invoke(null);
            Object manager = app.getClass().getMethod("getEuiccManager").invoke(app);
            Class<?> managerClass = loader.loadClass("com.miui.euicc.core.EuiccManager");
            Class<?> callbackClass = loader.loadClass("com.miui.euicc.core.EuiccManager$b");
            CountDownLatch done = new CountDownLatch(1);
            String[] outcome = {"timeout"};
            Object callback = Proxy.newProxyInstance(loader, new Class<?>[]{callbackClass}, (proxy, method, args) -> {
                switch (method.getName()) {
                    case "a": // success
                        outcome[0] = "ok";
                        done.countDown();
                        return null;
                    case "b": // failure
                        outcome[0] = "error";
                        done.countDown();
                        return null;
                    case "hashCode":
                        return System.identityHashCode(proxy);
                    case "equals":
                        return proxy == args[0];
                    case "toString":
                        return "EsimH4NotificationCallback";
                    default: // c: progress
                        return null;
                }
            });
            managerClass.getMethod("sendAllNotifications", callbackClass, int.class).invoke(manager, callback, 1);
            boolean finished = done.await(SEND_NOTIFICATIONS_TIMEOUT_S, TimeUnit.SECONDS);
            result.putString("status", finished ? outcome[0] : "timeout");
        } catch (Throwable t) {
            Throwable cause = EuiccCardReader.unwrap(t);
            Log.w(TAG, "sending notifications failed: " + cause.getClass().getSimpleName());
            result.putString("status", "error");
            result.putString("error", cause.getClass().getSimpleName());
        }
    }

    private void hookPorts() {
        hook(getPorts).intercept(chain -> {
            if (!active()) return chain.proceed();
            Context ctx = (Context) chain.getArg(0);
            OmapiBridge.setContext(ctx);
            try {
                OmapiBridge.readEid(false);
                TelephonyManager tm = ctx.getSystemService(TelephonyManager.class);
                if (tm != null) {
                    List<UiccCardInfo> cards = tm.getUiccCardsInfo();
                    if (cards != null) {
                        for (UiccCardInfo card : cards) {
                            if (card != null && card.getPhysicalSlotIndex() == 1 && card.getPorts() != null) {
                                return new ArrayList<>(card.getPorts());
                            }
                        }
                    }
                }
            } catch (Throwable e) {
                Log.w(TAG, "verified SIM2 ports unavailable: " + e.getClass().getSimpleName());
            }
            return new ArrayList<>();
        });

        hook(isPortActive).intercept(chain -> {
            Object orig = chain.proceed();
            if (!active() || IN_RAW_PORT_CHECK.get() || Boolean.TRUE.equals(orig)) return orig;
            int portIdx = (int) chain.getArg(1);
            if (portIdx != 0) return orig;
            Context ctx = (Context) chain.getArg(0);
            if (ctx == null) return orig;
            OmapiBridge.setContext(ctx);
            try {
                TelephonyManager tm = ctx.getSystemService(TelephonyManager.class);
                if (tm != null) {
                    int simState = tm.getSimState(1);
                    if (simState != TelephonyManager.SIM_STATE_ABSENT
                            && simState != TelephonyManager.SIM_STATE_UNKNOWN) {
                        OmapiBridge.readEid(false);
                        return true;
                    }
                }
            } catch (Throwable ignored) {
            }
            return orig;
        });
    }

    // On HyperOS 4 devices whose stock vendor ROM declares android.hardware.telephony.euicc.mep
    // (such as REDMI K90 Pro Max / myron), keep MIUIEsimLPA in SEP (port 0, logical slot 1, direct
    // ISD-R APDU) mode whenever our removable SIM2 eUICC module is active so LPA never routes ES10x
    // jobs into frameworkEs10xExecute (v3.b.d) or attempts ESIM_DUAL / port-1 slot remapping (g4.a.j).
    private void hookMepFeature() throws Exception {
        Class<?> appPmClass = Class.forName("android.app.ApplicationPackageManager");
        hookMepFeature(appPmClass.getDeclaredMethod("hasSystemFeature", String.class));
        hookMepFeature(appPmClass.getDeclaredMethod("hasSystemFeature", String.class, int.class));
    }

    private void hookMepFeature(Method hasSystemFeature) {
        hook(hasSystemFeature).intercept(chain -> {
            if (active() && "android.hardware.telephony.euicc.mep".equals(chain.getArg(0))) {
                return false;
            }
            return chain.proceed();
        });
    }

    private void hookFalse(Method method) {
        hook(method).intercept(chain -> active() ? Boolean.FALSE : chain.proceed());
    }

    private void hookEidDialog(ClassLoader loader) throws Exception {
        Method saveMethod = loader.loadClass("q4.b").getDeclaredMethod("q", String.class);
        saveMethod.setAccessible(true);
        saveEidMethod = saveMethod;

        Class<?> h3n = loader.loadClass("h3.n");
        Method showEidDialog = h3n.getDeclaredMethod("r", Context.class, String.class);
        showEidDialog.setAccessible(true);
        hook(h3n.getDeclaredMethod("k", Context.class)).intercept(chain -> {
            if (!active()) return chain.proceed();
            Context ctx = (Context) chain.getArg(0);
            OmapiBridge.setContext(ctx);
            try {
                String eid = OmapiBridge.readEid(false);
                saveEid(eid);
                return showEidDialog.invoke(null, ctx, eid);
            } catch (Throwable e) {
                saveEid(null);
                toast(ctx, R.string.lpa_eid_unavailable);
                return null;
            }
        });
    }

    /** Keeps the EID that the LPA shows in step with SIM2; null clears it. */
    private void saveEid(String eid) {
        if (saveEidMethod == null) return;
        try {
            saveEidMethod.invoke(null, eid);
        } catch (Throwable ignored) {
        }
    }

    /** Shows a string of this module inside the LPA, in the language the LPA uses. */
    private static void toast(Context ctx, int text) {
        if (ctx == null) return;
        try {
            Context moduleCtx = ctx.createPackageContext(CompatModule.MODULE_PKG, 0)
                    .createConfigurationContext(ctx.getResources().getConfiguration());
            Toast.makeText(ctx, moduleCtx.getString(text), Toast.LENGTH_LONG).show();
        } catch (Throwable t) {
            Log.w(TAG, "module text unavailable: " + t.getClass().getSimpleName());
        }
    }

    /** The EID of SIM2 for the LPA, or null when it has no readable eUICC. */
    private String readAndSaveEid() {
        try {
            String eid = OmapiBridge.readEid(false);
            saveEid(eid);
            return eid;
        } catch (Throwable e) {
            saveEid(null);
            return null;
        }
    }

    private void hookEidReader(Class<?> simUtilClass) throws Exception {
        hook(simUtilClass.getDeclaredMethod("e", Context.class, int.class)).intercept(chain -> {
            int slot = (int) chain.getArg(1);
            if (!active() || (slot != 1 && slot >= 0)) return chain.proceed();
            OmapiBridge.setContext((Context) chain.getArg(0));
            return readAndSaveEid();
        });
    }

    private void hookEidService(Class<?> serviceClass) throws Exception {
        hook(serviceClass.getDeclaredMethod("onGetEid", int.class)).intercept(chain -> {
            int slot = (int) chain.getArg(0);
            if (!active() || (slot != 1 && slot >= 0)) return chain.proceed();
            return readAndSaveEid();
        });
    }

    private void hookDownloadService(Class<?> serviceClass) throws Exception {
        Constructor<?> metaResultCtor = Class.forName("android.service.euicc.GetDownloadableSubscriptionMetadataResult")
                .getConstructor(int.class, DownloadableSubscription.class);
        Constructor<?> dlResultCtor = Class.forName("android.service.euicc.DownloadSubscriptionResult")
                .getConstructor(int.class, int.class, int.class);

        for (Method m : serviceClass.getDeclaredMethods()) {
            if ("onGetDownloadableSubscriptionMetadata".equals(m.getName())) {
                hook(m).intercept(chain -> {
                    if (!active()) return chain.proceed();
                    for (Object arg : chain.getArgs()) {
                        if (arg instanceof DownloadableSubscription) {
                            DownloadableSubscription sub = (DownloadableSubscription) arg;
                            String code = sub.getEncodedActivationCode();
                            if (code != null && !code.isEmpty()) {
                                return metaResultCtor.newInstance(0, sub);
                            }
                            break;
                        }
                    }
                    return chain.proceed();
                });
            } else if ("onDownloadSubscription".equals(m.getName())) {
                final boolean returnsInt = (m.getReturnType() == int.class);
                hook(m).intercept(chain -> {
                    if (!active()) return chain.proceed();
                    Object[] args = chain.getArgs().toArray();
                    DownloadableSubscription sub = null;
                    int subIdx = -1;
                    for (int idx = 0; idx < args.length; idx++) {
                        if (args[idx] instanceof DownloadableSubscription) {
                            sub = (DownloadableSubscription) args[idx];
                            subIdx = idx;
                            break;
                        }
                    }
                    String code = sub != null ? sub.getEncodedActivationCode() : null;
                    if (code != null && code.contains(CompatModule.MOCK_DOMAIN)) {
                        return returnsInt ? 0 : dlResultCtor.newInstance(0, 0, -1);
                    }
                    if (code != null && code.regionMatches(true, 0, "LPA:", 0, 4) && subIdx >= 0) {
                        DownloadableSubscription.Builder builder = new DownloadableSubscription.Builder(code.substring(4));
                        builder.setConfirmationCode(sub.getConfirmationCode());
                        args[subIdx] = builder.build();
                    }
                    // XmLPAService.onDownloadSubscription (4-arg, 5-arg, and 6-arg overloads) always takes
                    // slotIndex/slotId (1 for SIM2) as arg[0], never cardId.
                    if (args.length > 0 && args[0] instanceof Integer) {
                        args[0] = 1;
                    }
                    if (args.length == 6 && args[1] instanceof Integer && (int) args[1] < 0) {
                        args[1] = 0;
                    }
                    return chain.proceed(args);
                });
            }
        }
    }

    private void hookChannels() throws Exception {
        Method openChMethod = TelephonyManager.class.getDeclaredMethod("iccOpenLogicalChannelBySlot", int.class, String.class, int.class);
        Method closeChMethod = TelephonyManager.class.getDeclaredMethod("iccCloseLogicalChannelBySlot", int.class, int.class);
        Method transmitApduMethod = TelephonyManager.class.getDeclaredMethod("iccTransmitApduLogicalChannelBySlot",
                int.class, int.class, int.class, int.class, int.class, int.class, int.class, String.class);

        hook(openChMethod).intercept(chain -> {
            if (!active() || OmapiBridge.IN_DIRECT_RIL.get() || (int) chain.getArg(0) != 1) return chain.proceed();
            String reqAid = (String) chain.getArg(1);
            boolean isdr = IsdrAid.isStandard(reqAid);
            String pref = EuiccCardReader.isdrSePref();
            String[] aids = isdr ? IsdrAid.order(pref) : new String[]{reqAid};
            Object result = null;        // first non-NO_SUCH_ELEMENT failure, passed to OMAPI fallback
            Object noSuchResult = null;  // last NO_SUCH_ELEMENT response
            boolean otherFailure = false;
            for (String aid : aids) {
                if (otherFailure && !IsdrAid.mayTryAfterError(pref, aid)) continue;
                Object r = null;
                try {
                    Object[] a = chain.getArgs().toArray();
                    a[1] = aid;
                    r = chain.proceed(a);
                } catch (Throwable rilOpenErr) {
                    Log.w(TAG, "RIL open channel threw " + rilOpenErr.getClass().getSimpleName() + "; trying next AID / OMAPI");
                }
                if (r != null) {
                    int status = OmapiBridge.getResponseStatus(r);
                    if (status == EuiccCardReader.RIL_STATUS_NO_ERROR) {
                        int chId = OmapiBridge.getResponseChannel(r);
                        if (chId >= 0) {
                            OmapiBridge.onRilOpen(chId);
                            if (isdr) EuiccCardReader.rememberIsdrAid(aid);
                            return r;
                        }
                    } else if (status == EuiccCardReader.RIL_STATUS_NO_SUCH_ELEMENT) {
                        noSuchResult = r;
                        continue;
                    }
                }
                otherFailure = true;
                if (result == null) result = r;
            }
            if (!otherFailure && noSuchResult != null) {
                return noSuchResult;
            }
            return OmapiBridge.openSafe(reqAid, (int) chain.getArg(2), result);
        });

        final boolean closeReturnsBoolean = (closeChMethod.getReturnType() == boolean.class);
        hook(closeChMethod).intercept(chain -> {
            if (!active() || OmapiBridge.IN_DIRECT_RIL.get()) return chain.proceed();
            int slot = (int) chain.getArg(0);
            if (slot != 1) {
                return chain.proceed();
            }
            int id = (int) chain.getArg(1);
            if (!OmapiBridge.owns(id)) {
                OmapiBridge.onRilClose(id);
                return chain.proceed();
            }
            OmapiBridge.close(id);
            return closeReturnsBoolean ? Boolean.TRUE : null;
        });

        hook(transmitApduMethod).intercept(chain -> {
            if (!active() || OmapiBridge.IN_DIRECT_RIL.get() || (int) chain.getArg(0) != 1) return chain.proceed();
            int id = (int) chain.getArg(1);
            int cla = (int) chain.getArg(2);
            int ins = (int) chain.getArg(3);
            int p1 = (int) chain.getArg(4);
            int p2 = (int) chain.getArg(5);
            int p3 = (int) chain.getArg(6);
            String data = (String) chain.getArg(7);
            if (OmapiBridge.owns(id)) {
                return OmapiBridge.transmit(id, cla, ins, p1, p2, p3, data);
            }
            boolean isCase4 = p3 > 0 && data != null && data.length() == (p3 + 1) * 2;
            String effectiveData = data;
            Object rawObj = null;
            Throwable proceedErr = null;
            try {
                rawObj = chain.proceed();
            } catch (Throwable t) {
                if (!isCase4) {
                    throw t;
                }
                proceedErr = t;
            }
            String rawStr = (rawObj instanceof String) ? ((String) rawObj).trim() : null;
            if (isCase4 && (rawStr == null || rawStr.length() < 4
                    || "6700".equalsIgnoreCase(rawStr) || "6F00".equalsIgnoreCase(rawStr))) {
                String case3Data = data.substring(0, p3 * 2);
                TelephonyManager tm = (TelephonyManager) chain.getThisObject();
                OmapiBridge.IN_DIRECT_RIL.set(true);
                try {
                    rawStr = EuiccCardReader.invokeRilTx(tm, 1, id, cla, ins, p1, p2, p3, case3Data);
                    rawObj = rawStr;
                    effectiveData = case3Data;
                    proceedErr = null;
                } finally {
                    OmapiBridge.IN_DIRECT_RIL.set(false);
                }
            }
            if (proceedErr != null) {
                throw proceedErr;
            }
            if (!(rawObj instanceof String) || (ins & 0xFF) == 0xC0) {
                return rawObj;
            }
            return OmapiBridge.completeRilApdu((TelephonyManager) chain.getThisObject(), id,
                    Apdu.build(cla, ins, p1, p2, p3, effectiveData), (String) rawObj);
        });
    }

    private void hookMockDownload(ClassLoader loader) throws Exception {
        Class<?> dpOpClass = loader.loadClass("com.miui.euicc.handlers.DpDownloadOperation");
        Field fCode = dpOpClass.getDeclaredField("i");
        fCode.setAccessible(true);
        Method getAppCtx = loader.loadClass("com.miui.euicc.LpaApplication").getDeclaredMethod("b");
        hook(dpOpClass.getDeclaredMethod("h")).intercept(chain -> {
            if (!active()) return chain.proceed();
            Object self = chain.getThisObject();
            String code = self != null ? (String) fCode.get(self) : null;
            if (code != null && code.contains(CompatModule.MOCK_DOMAIN)) {
                Log.i(TAG, "Mock LPA URI download safely intercepted in DpDownloadOperation (" + CompatModule.MOCK_DOMAIN + ")");
                new Handler(Looper.getMainLooper()).post(() -> {
                    try {
                        toast((Context) getAppCtx.invoke(null), R.string.tester_mock_uri_intercepted);
                    } catch (Throwable ignored) {
                    }
                });
                return null;
            }
            return chain.proceed();
        });
    }

    private void hookNickname(ClassLoader loader) throws Exception {
        // Adapt MIUIEsimLPA v4.1.0.1 ProfileManageFragment$f.b(String) nickname editing for removable SIM2 eUICC:
        // Always send the SGP.22 SetNickname APDU via AndroidProfile.u(str, cb, 1) and sync SubscriptionInfo if active.
        Class<?> pmFragClass = loader.loadClass("com.miui.euicc.ui.main.ProfileManageFragment");
        Class<?> nickDialogCbClass = loader.loadClass("com.miui.euicc.ui.main.ProfileManageFragment$f");
        Class<?> nickApduCbClass = loader.loadClass("com.miui.euicc.ui.main.ProfileManageFragment$f$a");
        Class<?> eCallbackInterface = loader.loadClass("com.miui.euicc.core.e$a");
        Class<?> androidProfileClass = loader.loadClass("com.miui.euicc.profileassistant.android.AndroidProfile");

        Field fProfile = pmFragClass.getDeclaredField("f");
        fProfile.setAccessible(true);
        Field fOuter = null;
        for (Field f : nickDialogCbClass.getDeclaredFields()) {
            if (f.getType() == pmFragClass) {
                fOuter = f;
                fOuter.setAccessible(true);
                break;
            }
        }
        final Field outerField = fOuter;
        Constructor<?> apduCbCtor = nickApduCbClass.getDeclaredConstructor(nickDialogCbClass, String.class);
        apduCbCtor.setAccessible(true);
        Method getProfileIccid = androidProfileClass.getMethod("f");
        Method setProfileNickname = androidProfileClass.getMethod("u", String.class, eCallbackInterface, int.class);

        hook(nickDialogCbClass.getDeclaredMethod("b", String.class)).intercept(chain -> {
            if (!active() || outerField == null) return chain.proceed();
            String nick = (String) chain.getArg(0);
            if (nick != null && nick.getBytes(StandardCharsets.UTF_8).length > 64) {
                return chain.proceed();
            }
            Object self = chain.getThisObject();
            Object frag = outerField.get(self);
            Object profile = frag != null ? fProfile.get(frag) : null;
            if (profile == null) return chain.proceed();
            try {
                String iccid = (String) getProfileIccid.invoke(profile);
                Object utilInst = getSimUtil.invoke(null);
                syncNickname.invoke(utilInst, nick, iccid);
            } catch (Throwable ignored) {
            }
            Object cb = apduCbCtor.newInstance(self, nick);
            setProfileNickname.invoke(profile, nick, cb, 1);
            return null;
        });
    }
}
