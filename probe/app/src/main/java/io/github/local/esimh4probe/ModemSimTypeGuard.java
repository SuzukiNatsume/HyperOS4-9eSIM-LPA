package io.github.local.esimh4probe;

import android.content.Context;
import android.content.Intent;
import android.os.Binder;
import android.os.Bundle;
import android.telephony.TelephonyManager;
import android.util.Log;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/**
 * 高通基带 EFS SIM2 通道类型检测与物理通道自愈守卫。
 *
 * <p>解决国行无内置 eSIM 高通机型（如 Xiaomi 17 Pro Max / Redmi warsaw）在 Xposed Hook 生效前的空窗期
 * 误触发原生 setEsimState(0) 后，导致基带 EFS 第二通道被锁死在空焊盘（CARDSTATE_ABSENT），
 * 随后又被 CompatModule 拦截外部 setEsimState(1) 而形成死锁的问题。
 *
 * <p>核心判定原则：以底层 QTI SIM 类型（QcAidlEsimInner.getCurrentSimType）和真实卡槽状态
 * （TelephonyManager.getSimState(1) / gsm.sim.state）为准，不以可能残留旧值的 isEsimEnabled 或
 * getEsimGPIOState 作为唯一成功/失败判据。
 */
final class ModemSimTypeGuard {
    private static final String TAG = "EsimH4Compat";

    /** 小米内部编码：0 表示 eSIM（内置空焊盘），1 表示物理 SIM2（[PHYSICAL, PHYSICAL]）。 */
    static final int MI_SIM_TYPE_ESIM = 0;
    static final int MI_SIM_TYPE_PHYSICAL = 1;
    static final int MI_SIM_TYPE_UNKNOWN = -1;

    /** 原生恢复物理卡槽 2 广播常量（extra_sim_type=0 表示切回物理 SIM）。 */
    static final String ACTION_SIM_TYPE_UPDATE = "com.android.euicc.service.SIM_TYPE_UPDATE_ACTION";
    static final String EXTRA_SLOT_ID = "com.android.euicc.service.extra_slot_id";
    static final String EXTRA_SIM_TYPE = "com.android.euicc.service.extra_sim_type";

    /**
     * 线程局部旁路标记：当需要通过外部 MiuiEsimManagerBase.setEsimState(1) 兜底恢复基带时，
     * 放行 CompatModule 的 setEsimState Hook 一次，避免自我拦截。
     */
    static final ThreadLocal<Boolean> BYPASS_SET_ESIM_HOOK = ThreadLocal.withInitial(() -> Boolean.FALSE);

    /**
     * 跨线程原生恢复放行窗口（5 秒，参考 PR #4 @Lucas04-nhr 思路）：
     * 防止小米原生 setEsimState(1) 内部切换到 Handler/Binder 线程回调其他被 Hook 方法时被误拦截。
     */
    static final long NATIVE_RESTORE_WINDOW_MS = 5000L;
    private static volatile long nativeRestoreUntilMs = 0L;

    private static volatile int lastRestoreRc = Integer.MIN_VALUE;
    private static volatile String lastRestorePath = "none";
    private static volatile long lastRestoreAtMs = 0L;

    /** 当前是否处于原生恢复放行期（同线程 ThreadLocal 或 5 秒跨线程窗口内）。 */
    static boolean isBypassActive() {
        return Boolean.TRUE.equals(BYPASS_SET_ESIM_HOOK.get())
                || System.currentTimeMillis() < nativeRestoreUntilMs;
    }

    /** 开启跨线程原生恢复放行窗口。 */
    static void openNativeRestoreWindow(long durationMs) {
        long deadline = System.currentTimeMillis() + Math.max(0L, durationMs);
        if (deadline > nativeRestoreUntilMs) {
            nativeRestoreUntilMs = deadline;
        }
    }

    /** 底层基带诊断快照（只读、脱敏）。 */
    static final class DiagnosticSnapshot {
        final int modemSimType;
        final String selectionArray;
        final int sim2State;
        final String gsmSimStateProp;
        final int lastSetSimTypeRc;
        final String lastRestorePath;
        final boolean mismatchDetected;

        DiagnosticSnapshot(
                int modemSimType,
                String selectionArray,
                int sim2State,
                String gsmSimStateProp,
                int lastSetSimTypeRc,
                String lastRestorePath,
                boolean mismatchDetected) {
            this.modemSimType = modemSimType;
            this.selectionArray = selectionArray;
            this.sim2State = sim2State;
            this.gsmSimStateProp = gsmSimStateProp;
            this.lastSetSimTypeRc = lastSetSimTypeRc;
            this.lastRestorePath = lastRestorePath;
            this.mismatchDetected = mismatchDetected;
        }

        void writeToBundle(Bundle out) {
            if (out == null) return;
            out.putInt("modem_sim_type", modemSimType);
            out.putString("modem_selection_array", selectionArray);
            out.putInt("sim2_sim_state", sim2State);
            out.putString("gsm_sim_state", gsmSimStateProp);
            out.putInt("last_set_sim_type_rc", lastSetSimTypeRc);
            out.putString("last_restore_path", lastRestorePath);
            out.putBoolean("modem_mismatch", mismatchDetected);
        }
    }

    /** 恢复操作结果。 */
    static final class RestoreResult {
        final boolean ok;
        final int rc;
        final String path;
        final int simTypeBefore;
        final int simTypeAfter;
        final int sim2StateAfter;
        final String message;

        RestoreResult(
                boolean ok,
                int rc,
                String path,
                int simTypeBefore,
                int simTypeAfter,
                int sim2StateAfter,
                String message) {
            this.ok = ok;
            this.rc = rc;
            this.path = path;
            this.simTypeBefore = simTypeBefore;
            this.simTypeAfter = simTypeAfter;
            this.sim2StateAfter = sim2StateAfter;
            this.message = message;
        }

        void writeToBundle(Bundle out) {
            if (out == null) return;
            out.putBoolean("ok", ok);
            out.putInt("rc", rc);
            out.putString("restore_path", path);
            out.putInt("modem_sim_type_before", simTypeBefore);
            out.putInt("modem_sim_type_after", simTypeAfter);
            out.putInt("sim2_sim_state", sim2StateAfter);
            out.putString("message", message);
        }
    }

    /** 可替换的基带通道访问适配器，便于实机反射与本地 JVM 模拟测试共享核心决策逻辑。 */
    interface ModemBackend {
        int queryCurrentSimType();
        int invokeInnerSetEsimState(int state);
        int invokeOuterSetEsimStateBypassed(int state);
        boolean sendPhysicalRestoreBroadcast();
        int getSim2State();
        String getGsmSimStateProp();
    }

    private ModemSimTypeGuard() {}

    /** 根据小米内部编码返回人类可读的选择数组描述。 */
    static String describeSelectionArray(int simType) {
        if (simType == MI_SIM_TYPE_PHYSICAL) {
            return "[PHYSICAL, PHYSICAL]";
        }
        if (simType == MI_SIM_TYPE_ESIM) {
            return "[PHYSICAL, ESIM]";
        }
        return "UNKNOWN";
    }

    /** 检查当前是否存在“基带误停留在内置 eSIM 空焊盘”的失配状态。 */
    static boolean isModemLockedToEsim(int simType) {
        return simType == MI_SIM_TYPE_ESIM;
    }

    /** 采集只读基带诊断快照。 */
    static DiagnosticSnapshot inspect(ModemBackend backend) {
        int simType = backend.queryCurrentSimType();
        int sim2State = backend.getSim2State();
        String gsmProp = backend.getGsmSimStateProp();
        if (gsmProp == null) gsmProp = "";
        boolean mismatch = isModemLockedToEsim(simType);
        return new DiagnosticSnapshot(
                simType,
                describeSelectionArray(simType),
                sim2State,
                gsmProp,
                lastRestoreRc,
                lastRestorePath,
                mismatch);
    }

    /**
     * 模块初始化或重新启用时的自动防呆自愈。
     * 若检测到高通基带 EFS 仍停留在 state=0（内置 eSIM 空焊盘），立即调用未拦截路径切回物理 SIM2。
     */
    static RestoreResult reconcileOnStartup(ModemBackend backend) {
        int before = backend.queryCurrentSimType();
        if (!isModemLockedToEsim(before)) {
            return new RestoreResult(
                    true,
                    0,
                    "noop",
                    before,
                    before,
                    backend.getSim2State(),
                    before == MI_SIM_TYPE_PHYSICAL
                            ? "Modem SIM2 already in physical mode"
                            : "Modem SIM type unavailable or non-QTI; skipped");
        }
        Log.w(TAG, "Detected QTI modem EFS locked to built-in eSIM (state=0); auto-restoring physical SIM2");
        return forceRestorePhysicalSim2(backend, "startup_auto");
    }

    /**
     * 强制将高通基带 SIM2 通道切回物理卡槽（[PHYSICAL, PHYSICAL]）。
     *
     * <p>三级恢复链路：
     * 1. 直接调用未被 CompatModule 拦截的内部类 QcAidlEsimInner.setEsimState(1) / setEsimStateEx(1)；
     * 2. 使用 BYPASS_SET_ESIM_HOOK 临时放行调用外部 MiuiEsimManagerBase.setEsimState(1)；
     * 3. 兜底发送原生 SIM_TYPE_UPDATE_ACTION 广播（slot=1, sim_type=0）。
     */
    static RestoreResult forceRestorePhysicalSim2(ModemBackend backend, String reason) {
        int before = backend.queryCurrentSimType();
        int rc = -1;
        String usedPath = "failed";

        openNativeRestoreWindow(NATIVE_RESTORE_WINDOW_MS);
        rc = backend.invokeInnerSetEsimState(MI_SIM_TYPE_PHYSICAL);
        if (rc == 0) {
            usedPath = "inner_setEsimState(1)";
        } else {
            int outerRc = backend.invokeOuterSetEsimStateBypassed(MI_SIM_TYPE_PHYSICAL);
            if (outerRc == 0) {
                rc = 0;
                usedPath = "outer_setEsimState_bypassed(1)";
            } else {
                if (rc == Integer.MIN_VALUE) {
                    rc = outerRc;
                }
                if (backend.sendPhysicalRestoreBroadcast()) {
                    rc = 0;
                    usedPath = "broadcast_SIM_TYPE_UPDATE_ACTION";
                }
            }
        }

        int after = backend.queryCurrentSimType();
        int sim2After = backend.getSim2State();
        boolean physicalConfirmed = (after == MI_SIM_TYPE_PHYSICAL)
                || (sim2After != TelephonyManager.SIM_STATE_ABSENT
                && sim2After != TelephonyManager.SIM_STATE_UNKNOWN);
        boolean ok = (rc == 0) && (after != MI_SIM_TYPE_ESIM);

        lastRestoreRc = rc;
        lastRestorePath = reason + ":" + usedPath;
        lastRestoreAtMs = System.currentTimeMillis();

        String msg;
        if (ok && physicalConfirmed) {
            msg = "Physical SIM2 channel restored via " + usedPath;
        } else if (ok) {
            msg = "Restore command accepted via " + usedPath + "; awaiting card state refresh";
        } else {
            msg = "Physical SIM2 restore failed (rc=" + rc + ", before=" + before + ", after=" + after + ")";
        }
        Log.i(TAG, "Modem physical SIM2 restore [" + reason + "]: ok=" + ok
                + ", rc=" + rc + ", path=" + usedPath
                + ", type=" + before + "->" + after + ", sim2State=" + sim2After);
        return new RestoreResult(ok, rc, usedPath, before, after, sim2After, msg);
    }

    /** 重置测试或进程内缓存状态。 */
    static void resetTrackingForTest() {
        lastRestoreRc = Integer.MIN_VALUE;
        lastRestorePath = "none";
        lastRestoreAtMs = 0L;
        nativeRestoreUntilMs = 0L;
    }

    /** 创建面向真实 com.android.phone 进程的反射后端。 */
    static ModemBackend createPhoneBackend(Context ctx, ClassLoader loader) {
        return new ReflectionPhoneBackend(ctx, loader);
    }

    /** 面向 com.android.phone 进程的 QTI/小米 TeleService 反射适配器。 */
    private static final class ReflectionPhoneBackend implements ModemBackend {
        private final Context ctx;
        private final ClassLoader loader;

        ReflectionPhoneBackend(Context ctx, ClassLoader loader) {
            this.ctx = ctx;
            this.loader = loader;
        }

        private Object resolveManagerInstance() {
            if (loader == null) return null;
            String[] candidates = {
                "com.android.phone.MiuiEsimManagerBase",
                "com.android.phone.QcMiuiEsimManager",
                "com.android.phone.MiuiEsimManager"
            };
            for (String clsName : candidates) {
                try {
                    Class<?> cls = loader.loadClass(clsName);
                    Method getInst = cls.getDeclaredMethod("getInstance");
                    getInst.setAccessible(true);
                    Object inst = getInst.invoke(null);
                    if (inst != null) return inst;
                } catch (Throwable ignored) {
                }
            }
            return null;
        }

        private Object resolveInnerInstance(Object manager) {
            if (manager == null) return null;
            Class<?> curr = manager.getClass();
            while (curr != null && curr != Object.class) {
                for (Field f : curr.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers())) continue;
                    Class<?> fieldType = f.getType();
                    if (fieldType.isPrimitive()) continue;
                    String typeName = fieldType.getName();
                    if (typeName.startsWith("java.")) continue;
                    String fieldName = f.getName();
                    if (typeName.contains("QcAidlEsimInner")
                            || typeName.contains("EsimInner")
                            || fieldName.toLowerCase(java.util.Locale.ROOT).contains("inner")) {
                        try {
                            f.setAccessible(true);
                            Object val = f.get(manager);
                            if (val != null
                                    && (findMethodUpwards(val.getClass(), "getCurrentSimType") != null
                                    || findMethodUpwards(val.getClass(), "setEsimState", int.class) != null
                                    || findMethodUpwards(val.getClass(), "setEsimStateEx", int.class) != null)) {
                                return val;
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                }
                curr = curr.getSuperclass();
            }
            return null;
        }

        private Method findMethodUpwards(Class<?> startClass, String name, Class<?>... params) {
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

        @Override
        public int queryCurrentSimType() {
            long token = Binder.clearCallingIdentity();
            try {
                Object mgr = resolveManagerInstance();
                Object inner = resolveInnerInstance(mgr);
                if (inner != null) {
                    Method m = findMethodUpwards(inner.getClass(), "getCurrentSimType");
                    if (m != null) {
                        Object res = m.invoke(inner);
                        if (res instanceof Integer) {
                            return (Integer) res;
                        }
                    }
                }
                if (mgr != null) {
                    Method m = findMethodUpwards(mgr.getClass(), "getCurrentSimType");
                    if (m != null) {
                        Object res = m.invoke(mgr);
                        if (res instanceof Integer) {
                            return (Integer) res;
                        }
                    }
                }
            } catch (Throwable t) {
                Log.d(TAG, "queryCurrentSimType unavailable: " + t.getClass().getSimpleName());
            } finally {
                Binder.restoreCallingIdentity(token);
            }
            return MI_SIM_TYPE_UNKNOWN;
        }

        @Override
        public int invokeInnerSetEsimState(int state) {
            long token = Binder.clearCallingIdentity();
            try {
                Object mgr = resolveManagerInstance();
                Object inner = resolveInnerInstance(mgr);
                if (inner == null) return Integer.MIN_VALUE;
                String[] methodNames = {"setEsimState", "setEsimStateEx"};
                for (String name : methodNames) {
                    Method m = findMethodUpwards(inner.getClass(), name, int.class);
                    if (m != null) {
                        Object res = m.invoke(inner, state);
                        if (res instanceof Integer) {
                            return (Integer) res;
                        }
                        return 0;
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "invokeInnerSetEsimState failed: " + t.getClass().getSimpleName() + ": " + t.getMessage());
                return -1;
            } finally {
                Binder.restoreCallingIdentity(token);
            }
            return Integer.MIN_VALUE;
        }

        @Override
        public int invokeOuterSetEsimStateBypassed(int state) {
            long token = Binder.clearCallingIdentity();
            boolean prev = BYPASS_SET_ESIM_HOOK.get();
            BYPASS_SET_ESIM_HOOK.set(true);
            try {
                Object mgr = resolveManagerInstance();
                if (mgr == null) return Integer.MIN_VALUE;
                Method m = findMethodUpwards(mgr.getClass(), "setEsimState", int.class);
                if (m == null) return Integer.MIN_VALUE;
                Object res = m.invoke(mgr, state);
                if (res instanceof Integer) {
                    return (Integer) res;
                }
                return 0;
            } catch (Throwable t) {
                Log.w(TAG, "invokeOuterSetEsimStateBypassed failed: " + t.getClass().getSimpleName());
                return -1;
            } finally {
                BYPASS_SET_ESIM_HOOK.set(prev);
                Binder.restoreCallingIdentity(token);
            }
        }

        @Override
        public boolean sendPhysicalRestoreBroadcast() {
            if (ctx == null) return false;
            long token = Binder.clearCallingIdentity();
            try {
                Intent intent = new Intent(ACTION_SIM_TYPE_UPDATE);
                intent.putExtra(EXTRA_SLOT_ID, 1);
                intent.putExtra(EXTRA_SIM_TYPE, 0);
                ctx.sendBroadcast(intent);
                return true;
            } catch (Throwable t) {
                Log.w(TAG, "sendPhysicalRestoreBroadcast failed: " + t.getClass().getSimpleName());
                return false;
            } finally {
                Binder.restoreCallingIdentity(token);
            }
        }

        @Override
        public int getSim2State() {
            if (ctx == null) return TelephonyManager.SIM_STATE_UNKNOWN;
            try {
                TelephonyManager tm = ctx.getSystemService(TelephonyManager.class);
                if (tm != null) {
                    return tm.getSimState(1);
                }
            } catch (Throwable ignored) {
            }
            return TelephonyManager.SIM_STATE_UNKNOWN;
        }

        @Override
        public String getGsmSimStateProp() {
            return ProbeInspector.getProp("gsm.sim.state", "");
        }
    }
}
