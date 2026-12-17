package io.github.local.esimh4probe;

import android.app.Activity;
import android.app.Application;
import android.app.Instrumentation;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.ContentProvider;
import android.content.Context;
import android.content.Intent;
import android.content.res.Resources;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;
import android.telephony.UiccCardInfo;
import android.telephony.euicc.DownloadableSubscription;
import android.util.Log;
import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Hooks in com.android.phone: keeps the modem on the physical cards, reports SIM2 as the default
 * eUICC and answers the control IPC of the app and the module scripts.
 */
final class PhoneHooks {
    private static final String TAG = "EsimH4Compat";

    private static final ThreadLocal<Boolean> IN_GET_CARDS = ThreadLocal.withInitial(() -> Boolean.FALSE);
    private static final ThreadLocal<Boolean> IN_NATIVE_RESTORE = ThreadLocal.withInitial(() -> Boolean.FALSE);
    private static final long NATIVE_RESTORE_WINDOW_MS = 5000L;

    // Native Xiaomi eSIM manager entry used to put the modem back to [PHYSICAL, PHYSICAL]
    // (MiuiEsimManagerBase.setEsimState(1) -> QTI setSimType) when SIM2 is pulled while bridged.
    private static volatile Class<?> esimBaseClass;
    private static volatile Method nativeSetEsimState;
    private static volatile Object esimManagerInstance;
    private static volatile long nativeRestoreUntil = 0L;

    private final CompatModule module;
    /** {@code MiuiEsimManagerBase.mContext}, or null when the ROM has no such field. */
    private Field phoneCtxField;
    private final Set<Method> hookedMethods = new HashSet<>();

    PhoneHooks(CompatModule module) {
        this.module = module;
    }

    private XposedInterface.HookBuilder hook(Executable target) {
        return module.hook(target);
    }

    private static boolean active() {
        return CompatModule.active();
    }

    private Context resolvePhoneContext() {
        if (phoneCtxField != null) {
            try {
                Context ctx = (Context) phoneCtxField.get(null);
                if (ctx != null) return ctx;
            } catch (Throwable ignored) {
            }
        }
        return CompatModule.currentApp();
    }

    private static Method findDeclaredMethodUpwards(Class<?> startClass, String name, Class<?>... params) {
        Class<?> curr = startClass;
        while (curr != null && curr != Object.class) {
            try {
                Method m = curr.getDeclaredMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
                curr = curr.getSuperclass();
            }
        }
        return null;
    }

    private static boolean inNativeRestore() {
        return ModemSimTypeGuard.isBypassActive() || IN_NATIVE_RESTORE.get() || SystemClock.elapsedRealtime() < nativeRestoreUntil;
    }

    private static void rememberEsimManager(Object thiz) {
        Class<?> base = esimBaseClass;
        if (thiz != null && esimManagerInstance == null && base != null && base.isInstance(thiz)) {
            esimManagerInstance = thiz;
        }
    }

    private static Object resolveEsimManager() {
        Object inst = esimManagerInstance;
        if (inst != null) return inst;
        Class<?> base = esimBaseClass;
        if (base == null) return null;
        try {
            Method getInstance = base.getDeclaredMethod("getInstance");
            if (Modifier.isStatic(getInstance.getModifiers())) {
                getInstance.setAccessible(true);
                inst = getInstance.invoke(null);
                if (inst != null) esimManagerInstance = inst;
            }
        } catch (Throwable ignored) {
        }
        return inst;
    }

    /**
     * Fail-safe: asks the native Xiaomi eSIM manager to select the physical card on both slots
     * (setEsimState(1) -> QTI setSimType([PHYSICAL, PHYSICAL])), bypassing this module's hooks.
     * Used when SIM2 is removed while the bridge is active, so the modem cannot stay on the
     * soldered eSIM and leave SIM2 reporting ABSENT / NO_ATR after the card is reinserted.
     *
     * @return the native result (0 on success), or -1 if the native path is unavailable
     */
    static int restoreNativePhysicalSim(String reason) {
        Method method = nativeSetEsimState;
        Object inst = method != null && Modifier.isStatic(method.getModifiers()) ? null : resolveEsimManager();
        if (method == null || (inst == null && !Modifier.isStatic(method.getModifiers()))) {
            Log.w(TAG, "physical SIM restore unavailable (" + reason + "): native eSIM manager not resolved");
            return -1;
        }
        boolean prev = IN_NATIVE_RESTORE.get();
        IN_NATIVE_RESTORE.set(true);
        nativeRestoreUntil = SystemClock.elapsedRealtime() + NATIVE_RESTORE_WINDOW_MS;
        long token = Binder.clearCallingIdentity();
        try {
            Object rc = method.invoke(inst, 1);
            int result = rc instanceof Integer ? (Integer) rc : -1;
            Log.i(TAG, "physical SIM restore (" + reason + "): native setEsimState(1) returned " + result);
            return result;
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            Log.w(TAG, "physical SIM restore failed (" + reason + "): " + cause.getClass().getSimpleName());
            return -1;
        } finally {
            Binder.restoreCallingIdentity(token);
            IN_NATIVE_RESTORE.set(prev);
        }
    }

    private static Object defaultReturn(Class<?> type) {
        if (type == int.class) return -1;
        if (type == boolean.class) return false;
        if (type == long.class) return -1L;
        return null;
    }

    private static int applySim2EsimSwitch(Context ctx, boolean enableSim2) {
        if (ctx == null) return -1;
        long token = Binder.clearCallingIdentity();
        try {
            ModemSimTypeGuard.reconcileOnStartup(modem(ctx));
            TelephonyManager telephony = ctx.getSystemService(TelephonyManager.class);
            if ((telephony != null && telephony.getSimState(1) == TelephonyManager.SIM_STATE_ABSENT)
                    || !CardTypeGuard.isEuiccForSwitch(ctx)) {
                if (!enableSim2) {
                    Settings.Secure.putInt(ctx.getContentResolver(), CardTypeGuard.KEY_ENABLE_ESIM, 0);
                    return 0;
                }
                Log.w(TAG, "eSIM switch rejected: no verified eUICC in SIM2; ordinary SIM left unchanged");
                return -1;
            }
            SubscriptionInfo subInfo = Sim2Subscription.resolveOrNull(ctx);
            String prevSetting = Settings.Secure.getString(ctx.getContentResolver(), CardTypeGuard.KEY_ENABLE_ESIM);
            if (!Settings.Secure.putInt(ctx.getContentResolver(), CardTypeGuard.KEY_ENABLE_ESIM, enableSim2 ? 1 : 0)) {
                return -1;
            }
            if (subInfo != null) {
                try {
                    Sim2Subscription.set(ctx, subInfo, enableSim2);
                } catch (Throwable t) {
                    Settings.Secure.putString(ctx.getContentResolver(), CardTypeGuard.KEY_ENABLE_ESIM, prevSetting);
                    Log.e(TAG, "SIM2 switch failed; logical state restored", t);
                    return -1;
                }
                Log.i(TAG, "eSIM switch=" + enableSim2 + "; SIM2 UICC applications=" + enableSim2);
            } else {
                Log.i(TAG, "eSIM switch=" + enableSim2 + "; verified SIM2 eUICC has no active profile yet (logical state updated)");
            }
            ctx.getContentResolver().notifyChange(Settings.Secure.getUriFor(CardTypeGuard.KEY_ENABLE_ESIM), null);
            return 0;
        } catch (Throwable t) {
            Log.e(TAG, "eSIM/SIM2 switch rejected", t);
            return -1;
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    private static int resolveSyntheticSlot1CardId(Iterable<?> cards) {
        int candidate = 1;
        if (cards == null) return candidate;
        while (true) {
            boolean collision = false;
            for (Object item : cards) {
                if (item instanceof UiccCardInfo) {
                    UiccCardInfo c = (UiccCardInfo) item;
                    if (c.getPhysicalSlotIndex() != 1 && c.getCardId() == candidate) {
                        collision = true;
                        break;
                    }
                }
            }
            if (!collision) return candidate;
            candidate++;
        }
    }

    private static int resolveSlot1CardId(Context ctx) {
        if (ctx == null) return 1;
        boolean prevInGetCards = IN_GET_CARDS.get();
        IN_GET_CARDS.set(true);
        try {
            TelephonyManager tm = ctx.getSystemService(TelephonyManager.class);
            if (tm != null) {
                List<UiccCardInfo> cards = tm.getUiccCardsInfo();
                if (cards != null) {
                    for (UiccCardInfo card : cards) {
                        if (card != null && card.getPhysicalSlotIndex() == 1) {
                            int nativeId = card.getCardId();
                            return nativeId >= 0 ? nativeId : resolveSyntheticSlot1CardId(cards);
                        }
                    }
                    return resolveSyntheticSlot1CardId(cards);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            IN_GET_CARDS.set(prevInGetCards);
        }
        return 1;
    }

    void install(ClassLoader loader) throws Exception {
        Class<?> baseClass = loader.loadClass("com.android.phone.MiuiEsimManagerBase");
        try {
            phoneCtxField = baseClass.getDeclaredField("mContext");
            phoneCtxField.setAccessible(true);
        } catch (Throwable ignored) {
            phoneCtxField = null;
        }
        esimBaseClass = baseClass;
        CardTypeGuard.setPhysicalRestorer(PhoneHooks::restoreNativePhysicalSim);

        // First, so that the app can still ask which of the other hooks failed.
        HookHealth.optional("Control IPC", () -> hookControlIpc(loader));
        HookHealth.required("SIM2 observer", this::hookApplicationStart);
        HookHealth.required("Settings text", () ->
                hookText(Resources.class.getDeclaredMethod("getText", int.class), false));
        HookHealth.optional("Settings text (default)", () ->
                hookText(Resources.class.getDeclaredMethod("getText", int.class, CharSequence.class), false));
        HookHealth.optional("Settings string", () ->
                hookText(Resources.class.getDeclaredMethod("getString", int.class), true));
        HookHealth.optional("Settings string (formatted)", () ->
                hookText(Resources.class.getDeclaredMethod("getString", int.class, Object[].class), true));
        HookHealth.required("eSIM switch and GPIO", () -> hookEsimManager(loader, baseClass));
        HookHealth.optional("Native setEsimState", () -> {
            if (nativeSetEsimState == null) throw new NoSuchMethodException("setEsimState(int)");
        });
        HookHealth.required("Soldered eSIM isolation", () -> hookNativeEsimSelection(loader));
        Class<?> uiccCtrl = loader.loadClass("com.android.internal.telephony.uicc.UiccController");
        HookHealth.required("Default eUICC card ID", () -> hookDefaultCardId(uiccCtrl));
        HookHealth.required("Card list", () -> hookCardList(uiccCtrl));
        HookHealth.optional("Activation entry", () -> hookActivationEntry(loader));
        Class<?> euiccCtrl = loader.loadClass("com.android.internal.telephony.euicc.EuiccController");
        HookHealth.required("Card ID to slot (controller)", () ->
                hookSlotFromCardId(euiccCtrl.getDeclaredMethod("getSlotIndexFromCardId", int.class)));
        HookHealth.required("Card ID to slot (connector)", () -> hookSlotFromCardId(
                loader.loadClass("com.android.internal.telephony.euicc.EuiccConnector")
                        .getDeclaredMethod("getSlotIdFromCardId", int.class)));
        HookHealth.required("Carrier app installs", () -> hookCarrierPrivilege(euiccCtrl));
        HookHealth.optional("Mock download guard", () -> hookMockDownload(euiccCtrl));

        Log.i(TAG, "phone hooks ready; OEM GPIO/radio switching isolated; eUICC cardId bridge active");
    }

    private static final java.util.concurrent.atomic.AtomicBoolean startupScheduled =
            new java.util.concurrent.atomic.AtomicBoolean();

    private static ModemSimTypeGuard.ModemBackend modem(Context ctx) {
        return ModemSimTypeGuard.createPhoneBackend(ctx, ctx.getClassLoader());
    }

    private static void startGuard(Application app) {
        CardTypeGuard.start(app);
        if (!active() || !startupScheduled.compareAndSet(false, true)) return;
        new Thread(() -> {
            try {
                if (active()) ModemSimTypeGuard.reconcileOnStartup(modem(app));
            } catch (Throwable e) {
                Log.w(TAG, "SIM2 startup check unavailable", e);
            }
        }, "SIM2-Reconcile").start();
    }

    private void hookApplicationStart() throws Exception {
        hook(Instrumentation.class.getDeclaredMethod("callApplicationOnCreate", Application.class)).intercept(chain -> {
            Object result = chain.proceed();
            Application app = (Application) chain.getArg(0);
            if (app != null && "com.android.phone".equals(app.getPackageName())) {
                try {
                    startGuard(app);
                } catch (Throwable e) {
                    Log.e(TAG, "SIM2 observer unavailable", e);
                }
            }
            return result;
        });

        Application existingApp = CompatModule.currentApp();
        if (existingApp != null && "com.android.phone".equals(existingApp.getPackageName())) {
            try {
                startGuard(existingApp);
            } catch (Throwable ignored) {
            }
        }
    }

    private void hookText(Method method, boolean asString) {
        hook(method).intercept(chain -> {
            Object original = chain.proceed();
            if (!active() || !CardTypeGuard.isRewriteTextEnabled() || !(original instanceof CharSequence)) {
                return original;
            }
            CharSequence rewritten = SimTextRewriter.rewrite((CharSequence) original);
            return asString ? rewritten.toString() : rewritten;
        });
    }

    private void hookEsimManager(ClassLoader loader, Class<?> baseClass) {
        String[] esimClasses = {
            "MiuiEsimManagerBase",
            "MiuiEsimManager",
            "QcMiuiEsimManager",
            "QcMiuiEsimManagerEx"
        };
        for (String simpleName : esimClasses) {
            Class<?> type;
            try {
                type = loader.loadClass("com.android.phone." + simpleName);
            } catch (ClassNotFoundException e) {
                Log.d(TAG, "optional manager class not present: " + simpleName);
                continue;
            }
            for (Method method : type.getDeclaredMethods()) {
                if (Modifier.isAbstract(method.getModifiers()) || !hookedMethods.add(method)) {
                    continue;
                }
                String mName = method.getName();
                if ("recoveryForInit".equals(mName) && method.getParameterCount() == 0) {
                    hook(method).intercept(chain -> active() ? null : chain.proceed());
                } else if (("isEsimActive".equals(mName) || "isSupportEsim".equals(mName) || "isEsimEnabled".equals(mName))
                        && method.getParameterCount() == 0 && method.getReturnType() == boolean.class) {
                    final boolean checkActiveState = "isEsimActive".equals(mName);
                    hook(method).intercept(chain -> {
                        rememberEsimManager(chain.getThisObject());
                        if (!active() || inNativeRestore()) return chain.proceed();
                        Context ctx = resolvePhoneContext();
                        if (ctx == null || !CardTypeGuard.isEuicc(ctx)) return false;
                        if (!checkActiveState) return true;
                        TelephonyManager tm = ctx.getSystemService(TelephonyManager.class);
                        int simState = tm != null ? tm.getSimState(1) : TelephonyManager.SIM_STATE_UNKNOWN;
                        if (simState == TelephonyManager.SIM_STATE_ABSENT
                                || simState == TelephonyManager.SIM_STATE_UNKNOWN) {
                            return false;
                        }
                        if (Settings.Secure.getInt(ctx.getContentResolver(), CardTypeGuard.KEY_ENABLE_ESIM, 0) != 1) {
                            return false;
                        }
                        if (simState == TelephonyManager.SIM_STATE_READY) {
                            return true;
                        }
                        // Brand-new empty eUICC (e.g. 小白卡) or eUICC with all SGP.22 profiles disabled may stay
                        // in SIM_STATE_NOT_READY without an active profile; keep eSIM logically active when
                        // enabled so Settings keeps "Manage eSIM" clickable for downloading the first profile.
                        SubscriptionInfo subInfo = Sim2Subscription.resolveOrNull(ctx);
                        return subInfo == null || Sim2Subscription.enabledSafe(subInfo);
                    });
                } else if ("setEsimState".equals(mName)
                        && method.getParameterCount() == 1
                        && method.getParameterTypes()[0] == int.class
                        && method.getReturnType() == int.class) {
                    if (nativeSetEsimState == null || method.getDeclaringClass() == baseClass) {
                        method.setAccessible(true);
                        nativeSetEsimState = method;
                    }
                    hook(method).intercept(chain -> {
                        rememberEsimManager(chain.getThisObject());
                        if (!active() || IN_NATIVE_RESTORE.get() || ModemSimTypeGuard.isBypassActive()) return chain.proceed();
                        int state = (int) chain.getArg(0);
                        if (state != 0 && state != 1) return chain.proceed();
                        Context ctx = resolvePhoneContext();
                        return applySim2EsimSwitch(ctx, state == 0);
                    });
                } else if ("getEsimGPIOState".equals(mName) && method.getParameterCount() == 0) {
                    hook(method).intercept(chain -> {
                        rememberEsimManager(chain.getThisObject());
                        if (!active() || inNativeRestore()) return chain.proceed();
                        Context ctx = resolvePhoneContext();
                        return ctx != null && Settings.Secure.getInt(ctx.getContentResolver(), CardTypeGuard.KEY_ENABLE_ESIM, 0) == 1 ? 0 : 1;
                    });
                }
            }
        }
    }

    private void hookNativeEsimSelection(ClassLoader loader) {
        // Fail-safe for hot removal: Xiaomi's native code can call the QTI layer directly
        // (QcMiuiEsimManager$QcAidlEsimInner.setEsimStateEx(0) -> setSimType([PHYSICAL, ESIM]))
        // when SIM2 disappears while is_enable_esim_for_user=1, bypassing setEsimState. While the
        // bridge is active, never let the modem switch SIM2 to the soldered eSIM.
        String[] exClasses = {
            "QcMiuiEsimManager",
            "QcMiuiEsimManager$QcAidlEsimInner",
            "QcMiuiEsimManagerEx",
            "QcMiuiEsimManagerEx$QcAidlEsimInner"
        };
        for (String simpleName : exClasses) {
            Class<?> type;
            try {
                type = loader.loadClass("com.android.phone." + simpleName);
            } catch (ClassNotFoundException e) {
                continue;
            }
            for (Method method : type.getDeclaredMethods()) {
                if (!"setEsimStateEx".equals(method.getName())
                        || method.getParameterCount() != 1
                        || method.getParameterTypes()[0] != int.class
                        || Modifier.isAbstract(method.getModifiers())
                        || !hookedMethods.add(method)) {
                    continue;
                }
                final Class<?> retType = method.getReturnType();
                hook(method).intercept(chain -> {
                    if (!active()) return chain.proceed();
                    int state = (int) chain.getArg(0);
                    if (state != 0) return chain.proceed();
                    Log.w(TAG, "blocked native setEsimStateEx(0): soldered eSIM selection is isolated while SIM2 bridge is active");
                    return defaultReturn(retType);
                });
            }
        }
    }

    private void hookDefaultCardId(Class<?> uiccCtrl) throws Exception {
        hook(uiccCtrl.getDeclaredMethod("getCardIdForDefaultEuicc")).intercept(chain -> {
            Object orig = chain.proceed();
            if (!active()) return orig;
            long token = Binder.clearCallingIdentity();
            try {
                Context ctx = resolvePhoneContext();
                if (ctx != null && CardTypeGuard.isEuicc(ctx)) {
                    return resolveSlot1CardId(ctx);
                }
            } finally {
                Binder.restoreCallingIdentity(token);
            }
            return orig;
        });
    }

    private void hookCardList(Class<?> uiccCtrl) throws Exception {
        Field fIsEuicc = UiccCardInfo.class.getDeclaredField("mIsEuicc");
        fIsEuicc.setAccessible(true);
        Field fCardId = UiccCardInfo.class.getDeclaredField("mCardId");
        fCardId.setAccessible(true);

        hook(uiccCtrl.getDeclaredMethod("getAllUiccCardInfos")).intercept(chain -> {
            Object orig = chain.proceed();
            if (!active() || IN_GET_CARDS.get() || !(orig instanceof ArrayList)) return orig;
            IN_GET_CARDS.set(true);
            long token = Binder.clearCallingIdentity();
            try {
                Context ctx = resolvePhoneContext();
                if (ctx == null || !CardTypeGuard.isEuicc(ctx)) return orig;
                ArrayList<?> list = (ArrayList<?>) orig;
                int syntheticCardId = resolveSyntheticSlot1CardId(list);
                for (Object item : list) {
                    if (item instanceof UiccCardInfo) {
                        UiccCardInfo card = (UiccCardInfo) item;
                        if (card.getPhysicalSlotIndex() == 1) {
                            fIsEuicc.setBoolean(card, true);
                            if (card.getCardId() < 0) {
                                fCardId.setInt(card, syntheticCardId);
                            }
                        }
                    }
                }
                return orig;
            } catch (Throwable t) {
                Log.w(TAG, "UiccCardInfo eUICC decoration skipped: " + t.getClass().getSimpleName());
                return orig;
            } finally {
                Binder.restoreCallingIdentity(token);
                IN_GET_CARDS.set(false);
            }
        });
    }

    private void hookActivationEntry(ClassLoader loader) throws Exception {
        Class<?> uiDisp = loader.loadClass("com.android.phone.euicc.EuiccUiDispatcherActivity");
        Method resolveUi = uiDisp.getDeclaredMethod("resolveEuiccUiIntent");
        resolveUi.setAccessible(true);
        hook(resolveUi).intercept(chain -> {
            Object orig = chain.proceed();
            if (!active() || !CardTypeGuard.isCarrierBridgeEnabled() || orig != null) return orig;
            long token = Binder.clearCallingIdentity();
            try {
                Context ctx = resolvePhoneContext();
                if (ctx == null || !CardTypeGuard.isEuicc(ctx)) return null;
                Activity act = (Activity) chain.getThisObject();
                Intent incoming = act != null ? act.getIntent() : null;
                if (incoming != null && "android.telephony.euicc.action.START_EUICC_ACTIVATION".equals(incoming.getAction())) {
                    Intent bridged = new Intent();
                    bridged.setComponent(new ComponentName("com.miui.euicc", "com.miui.euicc.ui.active.CaptureActivity"));
                    return bridged;
                }
            } catch (Throwable ignored) {
            } finally {
                Binder.restoreCallingIdentity(token);
            }
            return null;
        });
    }

    private void hookSlotFromCardId(Method method) {
        method.setAccessible(true);
        hook(method).intercept(chain -> {
            Object orig = chain.proceed();
            if (!active()) return orig;
            int requestedCardId = (int) chain.getArg(0);
            long token = Binder.clearCallingIdentity();
            try {
                Context ctx = resolvePhoneContext();
                if (ctx != null && CardTypeGuard.isEuicc(ctx)) {
                    int slot1CardId = resolveSlot1CardId(ctx);
                    if (requestedCardId == slot1CardId || requestedCardId < 0
                            || !(orig instanceof Integer) || (int) orig < 0) {
                        return 1;
                    }
                }
            } finally {
                Binder.restoreCallingIdentity(token);
            }
            return orig;
        });
    }

    private void hookCarrierPrivilege(Class<?> euiccCtrl) throws Exception {
        Method checkMeta = euiccCtrl.getDeclaredMethod("checkCarrierPrivilegeInMetadata", DownloadableSubscription.class, String.class);
        hook(checkMeta).intercept(chain -> {
            Object orig = chain.proceed();
            if (!active() || !CardTypeGuard.isCarrierBridgeEnabled() || Boolean.TRUE.equals(orig)) return orig;
            long token = Binder.clearCallingIdentity();
            try {
                Context ctx = resolvePhoneContext();
                if (ctx != null && CardTypeGuard.isEuicc(ctx)) return true;
            } finally {
                Binder.restoreCallingIdentity(token);
            }
            return orig;
        });
    }

    private void hookControlIpc(ClassLoader loader) throws Exception {
        Class<?> sspClass = loader.loadClass("com.android.phone.ServiceStateProvider");
        Method sspCall = findDeclaredMethodUpwards(sspClass, "call", String.class, String.class, Bundle.class);
        if (sspCall == null) throw new NoSuchMethodException("ServiceStateProvider.call");
        hook(sspCall).intercept(chain -> {
            if (!CompatModule.CTRL_METHOD.equals(chain.getArg(0))) {
                return chain.proceed();
            }
            Bundle out = new Bundle();
            int callingUid = Binder.getCallingUid();
            Context providerCtx = ((ContentProvider) chain.getThisObject()).getContext();
            Context ctx = providerCtx != null ? providerCtx : resolvePhoneContext();
            if (!CompatModule.isAuthorizedAppOrSystem(ctx, callingUid)) {
                return failure(out, "denied");
            }
            String subcmd = (String) chain.getArg(1);
            Bundle extras = (Bundle) chain.getArg(2);
            long token = Binder.clearCallingIdentity();
            try {
                handleControl(ctx, subcmd != null ? subcmd : "status", extras, out);
            } catch (Throwable t) {
                failure(out, t.getClass().getSimpleName());
            } finally {
                Binder.restoreCallingIdentity(token);
            }
            return out;
        });
    }

    private static Bundle failure(Bundle out, String error) {
        out.putBoolean("ok", false);
        out.putString("error", error);
        return out;
    }

    /** Runs one command of the control IPC; the caller has already been authorized. */
    private static void handleControl(Context ctx, String subcmd, Bundle extras, Bundle out) {
        switch (subcmd) {
            case "status":
                writeStatus(ctx, out);
                if (ctx != null) ModemSimTypeGuard.inspect(modem(ctx)).writeToBundle(out);
                break;
            case "restore_physical_sim2":
                if (ctx == null) failure(out, "phone_context_unavailable");
                else ModemSimTypeGuard.forceRestorePhysicalSim2(modem(ctx), "manual_ctrl").writeToBundle(out);
                break;
            case "set_esim_state": {
                if (!active()) {
                    failure(out, "module_inactive");
                    break;
                }
                boolean enable = extras != null && extras.getBoolean("enabled", false);
                out.putBoolean("ok", applySim2EsimSwitch(ctx, enable) == 0);
                if (ctx != null) {
                    out.putInt("esim_switch", Settings.Secure.getInt(
                            ctx.getContentResolver(), CardTypeGuard.KEY_ENABLE_ESIM, -1));
                }
                break;
            }
            case "set_pref": {
                String key = extras != null ? extras.getString("key") : null;
                boolean enable = extras == null || extras.getBoolean("enabled", true);
                if (CardTypeGuard.KEY_CARRIER_BRIDGE.equals(key)
                        || CardTypeGuard.KEY_LPA_URI_BRIDGE.equals(key)
                        || CardTypeGuard.KEY_REWRITE_TEXT.equals(key)) {
                    out.putBoolean("ok", CardTypeGuard.setFeaturePref(ctx, key, enable));
                } else {
                    failure(out, "invalid_key");
                }
                break;
            }
            case "restore_physical": {
                // Allowed even when the module is inactive: scripts call it while
                // turning the bridge off so the modem is left on [PHYSICAL, PHYSICAL].
                int rc = restoreNativePhysicalSim("ctrl");
                out.putBoolean("ok", rc == 0);
                out.putInt("rc", rc);
                break;
            }
            case "reprobe":
                CardTypeGuard.reprobeNow(ctx);
                out.putBoolean("ok", true);
                break;
            case "open_esim_manager":
                if (!active() || ctx == null) {
                    failure(out, "module_inactive");
                } else {
                    openEsimManager(ctx);
                    out.putBoolean("ok", true);
                }
                break;
            default:
                failure(out, "unknown_cmd");
                break;
        }
    }

    private static void writeStatus(Context ctx, Bundle out) {
        CardTypeGuard.refreshPrefs(ctx);
        out.putBoolean("ok", true);
        out.putBoolean("phone_hook", true);
        out.putBoolean("module_active", active());
        HookHealth.writeTo(out);
        if (ctx != null) {
            out.putInt("card_type", Settings.Secure.getInt(
                    ctx.getContentResolver(), CardTypeGuard.KEY_CARD_TYPE, -1));
            out.putInt("esim_switch", Settings.Secure.getInt(
                    ctx.getContentResolver(), CardTypeGuard.KEY_ENABLE_ESIM, -1));
            out.putBoolean("lpa_uri_bridge", Settings.Secure.getInt(
                    ctx.getContentResolver(), CardTypeGuard.KEY_LPA_URI_BRIDGE, 1) != 0);
            try {
                SubscriptionManager sm = ctx.getSystemService(SubscriptionManager.class);
                if (sm != null) {
                    SubscriptionInfo sub = sm.getActiveSubscriptionInfoForSimSlotIndex(1);
                    out.putBoolean("sim2_has_active_sub", sub != null);
                    if (sub != null && sub.getDisplayName() != null) {
                        String name = sub.getDisplayName().toString().trim();
                        if (!name.isEmpty()) {
                            out.putString("sim2_carrier_name", name);
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        out.putBoolean("carrier_bridge", CardTypeGuard.isCarrierBridgeEnabled());
        out.putBoolean("rewrite_text", CardTypeGuard.isRewriteTextEnabled());
    }

    private static void openEsimManager(Context ctx) {
        Intent intent = new Intent(android.telephony.euicc.EuiccManager.ACTION_MANAGE_EMBEDDED_SUBSCRIPTIONS);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        if (Build.VERSION.SDK_INT >= 34) {
            android.app.ActivityOptions opts = android.app.ActivityOptions.makeBasic();
            opts.setPendingIntentBackgroundActivityStartMode(
                    android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED);
            ctx.startActivity(intent, opts.toBundle());
        } else {
            ctx.startActivity(intent);
        }
    }

    private void hookMockDownload(Class<?> euiccCtrl) throws Exception {
        Method sendRes = euiccCtrl.getDeclaredMethod("sendResult", PendingIntent.class, int.class, Intent.class);
        sendRes.setAccessible(true);
        boolean found = false;
        for (Method m : euiccCtrl.getDeclaredMethods()) {
            if ("downloadSubscriptionPrivileged".equals(m.getName()) && m.getParameterCount() == 11) {
                found = true;
                m.setAccessible(true);
                hook(m).intercept(chain -> {
                    if (!active()) return chain.proceed();
                    DownloadableSubscription sub = (DownloadableSubscription) chain.getArg(3);
                    String code = sub != null ? sub.getEncodedActivationCode() : null;
                    if (code != null && code.contains(CompatModule.MOCK_DOMAIN)) {
                        PendingIntent pi = (PendingIntent) chain.getArg(8);
                        Intent res = new Intent();
                        res.putExtra("android.telephony.euicc.extra.EMBEDDED_SUBSCRIPTION_DOWNLOADABLE_SUBSCRIPTION", sub);
                        res.putExtra("io.github.local.esimh4.MOCK_INTERCEPTED", true);
                        Log.i(TAG, "Mock eSIM download safely intercepted after user consent (" + CompatModule.MOCK_DOMAIN + ")");
                        sendRes.invoke(chain.getThisObject(), pi, 0, res);
                        return null;
                    }
                    return chain.proceed();
                });
            }
        }
        if (!found) throw new NoSuchMethodException("downloadSubscriptionPrivileged");
    }
}
