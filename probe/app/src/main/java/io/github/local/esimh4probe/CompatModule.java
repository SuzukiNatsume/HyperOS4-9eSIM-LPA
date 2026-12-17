package io.github.local.esimh4probe;

import android.app.Application;
import android.content.Context;
import android.os.Binder;
import android.os.Build;
import android.util.Log;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam;
import java.lang.reflect.Method;

/**
 * Entry point of the LSPosed compatibility module for Xiaomi HyperOS 4 devices (e.g. MIX Flip 2 /
 * bixi, REDMI K90 Pro Max / myron, Android 15–17 / SDK 35+) with a removable eUICC
 * (ESTKme, EasyEUICC / 小白卡 / JoyTel / 9eSIM / Xesim / 5ber) in physical Slot 2 (SIM2).
 *
 * <p>{@link PhoneHooks} isolates OEM soldered-eSIM GPIO/radio mux switching in com.android.phone
 * and bridges SIM2's native or synthetic eUICC cardId. {@link LpaHooks} adapts Xiaomi MIUIEsimLPA
 * to communicate with SIM2 through {@link OmapiBridge}. This class holds what both share.
 */
public final class CompatModule extends XposedModule {
    private static final String TAG = "EsimH4Compat";
    private static final int MIN_SDK = 35;
    static final String MOCK_DOMAIN = "test.esim.local";
    static final String CTRL_METHOD = "xiaomi_esim_h4_ctrl";
    static final String MODULE_PKG = "io.github.suzukinatsume.esimh4probe";

    private static final Method CURRENT_APP_METHOD;

    static {
        Method m = null;
        try {
            m = Class.forName("android.app.ActivityThread").getMethod("currentApplication");
        } catch (Throwable ignored) {
        }
        CURRENT_APP_METHOD = m;
    }

    private boolean phoneInstalled = false;
    private boolean lpaInstalled = false;

    static boolean active() {
        return EuiccCardReader.isModuleActive();
    }

    static Application currentApp() {
        if (CURRENT_APP_METHOD == null) return null;
        try {
            return (Application) CURRENT_APP_METHOD.invoke(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static boolean isAuthorizedAppOrSystem(Context ctx, int callingUid) {
        if (callingUid == 0 || callingUid == 1000 || callingUid == 1001) {
            return true;
        }
        if (ctx == null) return false;
        long token = Binder.clearCallingIdentity();
        try {
            String[] pkgs = ctx.getPackageManager().getPackagesForUid(callingUid);
            if (pkgs != null) {
                for (String pkg : pkgs) {
                    if (MODULE_PKG.equals(pkg)) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            Binder.restoreCallingIdentity(token);
        }
        return false;
    }

    private static boolean isCompatibleEnvironment(PackageReadyParam param) {
        if (Build.VERSION.SDK_INT < MIN_SDK) {
            Log.w(TAG, "system SDK " + Build.VERSION.SDK_INT + " below minimum supported " + MIN_SDK + ", bypassing hook");
            return false;
        }
        String pkg = param.getPackageName();
        ClassLoader cl = param.getClassLoader();
        try {
            if ("com.android.phone".equals(pkg)) {
                cl.loadClass("com.android.phone.MiuiEsimManagerBase");
                return true;
            } else if ("com.miui.euicc".equals(pkg)) {
                cl.loadClass("com.miui.euicc.services.XmLPAService");
                return true;
            }
        } catch (Throwable t) {
            Log.w(TAG, "dynamic target detection skipped for " + pkg + ": " + t.getClass().getSimpleName());
            return false;
        }
        return true;
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        String pkg = param.getPackageName();
        Log.i(TAG, "package ready: " + pkg + "; device=" + Build.DEVICE + "; incremental=" + Build.VERSION.INCREMENTAL
                + "; sdk=" + Build.VERSION.SDK_INT + "; active=" + active());
        if (!isCompatibleEnvironment(param)) {
            return;
        }
        try {
            if ("com.miui.euicc".equals(pkg) && !lpaInstalled) {
                new LpaHooks(this).install(param.getClassLoader());
                lpaInstalled = true;
            } else if ("com.android.phone".equals(pkg) && !phoneInstalled) {
                new PhoneHooks(this).install(param.getClassLoader());
                phoneInstalled = true;
            } else if (!phoneInstalled && !lpaInstalled) {
                // Fallback if com.android.phone process started while LSPosed was reloading module scope
                // and only notified a co-hosted package in android.uid.phone.
                Application app = currentApp();
                if (app != null && "com.android.phone".equals(app.getPackageName())) {
                    new PhoneHooks(this).install(app.getClassLoader());
                    phoneInstalled = true;
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "compatibility setup failed for " + pkg, t);
        }
    }
}
