package com.android.phone;

import io.github.local.esimh4probe.ProbeInspector;

/**
 * 模拟小米 HyperOS 4 TeleService 中的 MiuiEsimManagerBase / QcMiuiEsimManager$QcAidlEsimInner
 * 及高通基带 EFS 持久化状态机（用于本地 JVM 故障复现与修复验证）。
 */
public class MiuiEsimManagerBase {
    public static final int EFS_ESIM_EMPTY_PAD = 0;
    public static final int EFS_PHYSICAL_SIM2 = 1;

    private static volatile MiuiEsimManagerBase instance;

    /** 模拟高通基带 EFS 持久状态（重刷 ROM / 重启手机均保留）。 */
    public static volatile int modemEfsSimType = EFS_PHYSICAL_SIM2;
    /** 模拟物理卡槽 2 是否插卡。 */
    public static volatile boolean sim2PhysicalCardInserted = true;
    /** 模拟原生残留的不可靠缓存值（参考 xiaomi17promax_.sim2.md 第 4.3 节）。 */
    public static volatile boolean stickyIsEsimEnabled = false;
    public static volatile int stickyGpioState = -4;

    /** 模拟 CompatModule 是否已对外部 setEsimState 生效拦截。 */
    public static volatile boolean compatHookBlockingOuterSetEsimState = false;
    /** 模拟测试开关：是否允许 BYPASS_SET_ESIM_HOOK 放行外部调用。 */
    public static volatile boolean supportBypassHook = true;
    /** 模拟测试开关：是否隐藏内部类以测试二级/三级回退路径。 */
    public static volatile boolean hideInnerClass = false;
    /** 模拟测试开关：是否让外部 setEsimState 也返回失败以测试广播兜底。 */
    public static volatile boolean failOuterNativeCall = false;

    public static volatile int innerCallCount = 0;
    public static volatile int outerNativeCallCount = 0;
    public static volatile int outerInterceptedCount = 0;

    @SuppressWarnings("unused")
    private QcAidlEsimInner mQcAidlEsimInner;

    public MiuiEsimManagerBase() {
        this.mQcAidlEsimInner = hideInnerClass ? null : new QcAidlEsimInner();
    }

    public static MiuiEsimManagerBase getInstance() {
        if (instance == null) {
            instance = new MiuiEsimManagerBase();
        }
        return instance;
    }

    public static void resetSimulation(boolean cardInserted) {
        modemEfsSimType = EFS_PHYSICAL_SIM2;
        sim2PhysicalCardInserted = cardInserted;
        stickyIsEsimEnabled = false;
        stickyGpioState = -4;
        compatHookBlockingOuterSetEsimState = false;
        supportBypassHook = true;
        hideInnerClass = false;
        failOuterNativeCall = false;
        innerCallCount = 0;
        outerNativeCallCount = 0;
        outerInterceptedCount = 0;
        instance = new MiuiEsimManagerBase();
        syncModemProps();
    }

    public static void recreateInstanceWithCurrentFlags() {
        instance = new MiuiEsimManagerBase();
    }

    /** 根据基带 EFS 通道与插卡状态同步 gsm.sim.state（国行无内置 eSIM 时 state=0 必报 ABSENT）。 */
    public static void syncModemProps() {
        String sim2 = (modemEfsSimType == EFS_PHYSICAL_SIM2 && sim2PhysicalCardInserted)
                ? "LOADED"
                : "ABSENT";
        ProbeInspector.PROPS.put("gsm.sim.state", "LOADED," + sim2);
    }

    /** 模拟外部 MiuiEsimManagerBase.setEsimState(int)（会被 CompatModule Hook 拦截）。 */
    public int setEsimState(int state) {
        boolean bypassed = supportBypassHook
                && Boolean.TRUE.equals(io.github.local.esimh4probe.ModemSimTypeGuardHelper.isBypassActive());
        if (compatHookBlockingOuterSetEsimState && !bypassed) {
            outerInterceptedCount++;
            // 模拟 v0.6.1 CompatModule.applySim2EsimSwitch：仅改上层设置，不下发基带
            return 0;
        }
        outerNativeCallCount++;
        if (failOuterNativeCall) {
            return -1;
        }
        return applyToModemEfs(state);
    }

    private static int applyToModemEfs(int state) {
        if (state == EFS_ESIM_EMPTY_PAD) {
            modemEfsSimType = EFS_ESIM_EMPTY_PAD;
            stickyIsEsimEnabled = true;
            stickyGpioState = -4;
            syncModemProps();
            return 0;
        }
        if (state == EFS_PHYSICAL_SIM2) {
            modemEfsSimType = EFS_PHYSICAL_SIM2;
            // 还原实机现象：恢复物理通道后 isEsimEnabled=true 和 getEsimGPIOState=-4 仍可能残留
            syncModemProps();
            return 0;
        }
        return -1;
    }

    /** 模拟内部类 QcMiuiEsimManager$QcAidlEsimInner（不被 CompatModule 外部 Hook 拦截）。 */
    public static final class QcAidlEsimInner {
        public int getCurrentSimType() {
            return modemEfsSimType;
        }

        public int setEsimState(int state) {
            innerCallCount++;
            return applyToModemEfs(state);
        }

        public int setEsimStateEx(int state) {
            innerCallCount++;
            return applyToModemEfs(state);
        }
    }
}
