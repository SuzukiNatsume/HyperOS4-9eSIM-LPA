package io.github.local.esimh4probe;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.telephony.TelephonyManager;
import com.android.phone.MiuiEsimManagerBase;
import java.util.ArrayList;
import java.util.List;

/**
 * 端到端故障复现与修复模拟测试（针对 Xiaomi 17 Pro Max / Redmi warsaw SIM2 失联问题）。
 *
 * <p>直接编译并执行生产类 ModemSimTypeGuard.java 的真实反射逻辑与恢复状态机。
 */
public final class ModemDeadlockSimulationTest {
    private static int passed = 0;
    private static int failed = 0;

    private static final class MockPhoneContext extends Context {
        final List<Intent> sentBroadcasts = new ArrayList<>();
        final TelephonyManager tm = new TelephonyManager() {
            @Override
            public int getSimState(int slotIndex) {
                if (slotIndex == 1) {
                    return (MiuiEsimManagerBase.modemEfsSimType == MiuiEsimManagerBase.EFS_PHYSICAL_SIM2
                            && MiuiEsimManagerBase.sim2PhysicalCardInserted)
                            ? TelephonyManager.SIM_STATE_LOADED
                            : TelephonyManager.SIM_STATE_ABSENT;
                }
                return TelephonyManager.SIM_STATE_LOADED;
            }
        };

        @Override
        @SuppressWarnings("unchecked")
        public <T> T getSystemService(Class<T> serviceClass) {
            if (serviceClass == TelephonyManager.class) {
                return (T) tm;
            }
            return null;
        }

        @Override
        public void sendBroadcast(Intent intent) {
            sentBroadcasts.add(intent);
            // 模拟系统接收原生广播后将高通基带 EFS 切回物理卡槽 2
            if (ModemSimTypeGuard.ACTION_SIM_TYPE_UPDATE.equals(intent.getAction())
                    && intent.getIntExtra(ModemSimTypeGuard.EXTRA_SLOT_ID, -1) == 1
                    && intent.getIntExtra(ModemSimTypeGuard.EXTRA_SIM_TYPE, -1) == 0) {
                MiuiEsimManagerBase.modemEfsSimType = MiuiEsimManagerBase.EFS_PHYSICAL_SIM2;
                MiuiEsimManagerBase.syncModemProps();
            }
        }
    }

    private static void assertTrue(String name, boolean cond, String detail) {
        if (cond) {
            passed++;
            System.out.println("  [PASS] " + name);
        } else {
            failed++;
            System.err.println("  [FAIL] " + name + " -> " + detail);
        }
    }

    private static void assertEquals(String name, Object expected, Object actual) {
        boolean eq = expected == null ? actual == null : expected.equals(actual);
        assertTrue(name, eq, "expected=" + expected + ", actual=" + actual);
    }

    public static void main(String[] args) {
        System.out.println("=== HyperOS 4 eSIM 高通基带 EFS 死锁复现与修复模拟测试 ===");
        testScenario1_ReproduceV061Deadlock();
        testScenario2_StartupAutoHealViaInnerClass();
        testScenario3_FallbackToOuterBypassWhenInnerMissing();
        testScenario4_FallbackToBroadcastWhenReflectionUnavailable();
        testScenario5_HealthyModemNoopOnStartup();
        testScenario6_RebootPersistenceAndCardRemovalGuard();
        testScenario7_CrossThreadNativeRestoreWindow();

        System.out.println("\n=== 测试汇总: PASS=" + passed + ", FAIL=" + failed + " ===");
        if (failed > 0) {
            System.exit(1);
        }
    }

    /** 场景 1：完整复现 v0.6.1 在空窗期触发原生 setEsimState(0) 后形成的永久死锁。 */
    private static void testScenario1_ReproduceV061Deadlock() {
        System.out.println("\n[场景 1] 复现 v0.6.1 空窗期 EFS 误切与 Hook 拦截死锁");
        MiuiEsimManagerBase.resetSimulation(true);
        ModemSimTypeGuard.resetTrackingForTest();

        // 步骤 1：初始双卡正常
        assertEquals("初始 gsm.sim.state 为 LOADED,LOADED", "LOADED,LOADED", ProbeInspector.getProp("gsm.sim.state", ""));

        // 步骤 2：Xposed 尚未生效空窗期，用户触发原生开启 eSIM -> setEsimState(0)
        MiuiEsimManagerBase.compatHookBlockingOuterSetEsimState = false;
        int rcOpen = MiuiEsimManagerBase.getInstance().setEsimState(0);
        assertEquals("空窗期原生 setEsimState(0) 成功", 0, rcOpen);
        assertEquals("高通基带 EFS 被切到空焊盘 state=0", 0, MiuiEsimManagerBase.modemEfsSimType);
        assertEquals("物理 SIM2 立即失联变为 ABSENT", "LOADED,ABSENT", ProbeInspector.getProp("gsm.sim.state", ""));

        // 步骤 3：随后 v0.6.1 CompatModule Hook 生效，拦截外部 setEsimState(1)
        MiuiEsimManagerBase.compatHookBlockingOuterSetEsimState = true;
        int rcClose = MiuiEsimManagerBase.getInstance().setEsimState(1);
        assertEquals("v0.6.1 Hook 返回伪成功 rc=0", 0, rcClose);
        assertEquals("外部 setEsimState(1) 被拦截计数=1", 1, MiuiEsimManagerBase.outerInterceptedCount);
        assertEquals("基带 EFS 仍卡死在 state=0", 0, MiuiEsimManagerBase.modemEfsSimType);
        assertEquals("SIM2 仍为 ABSENT（即使上层显示已关闭）", "LOADED,ABSENT", ProbeInspector.getProp("gsm.sim.state", ""));
    }

    /** 场景 2：v0.6.2-fix 启动自动自愈，通过真实反射调用未拦截的 QcAidlEsimInner.setEsimState(1)。 */
    private static void testScenario2_StartupAutoHealViaInnerClass() {
        System.out.println("\n[场景 2] 验证 v0.6.2-fix 初始化自愈（真实反射调用 QcAidlEsimInner.setEsimState(1)）");
        MiuiEsimManagerBase.resetSimulation(true);
        ModemSimTypeGuard.resetTrackingForTest();

        // 构造已死锁状态（含实机残留 isEsimEnabled=true & getEsimGPIOState=-4）
        MiuiEsimManagerBase.getInstance().setEsimState(0);
        MiuiEsimManagerBase.compatHookBlockingOuterSetEsimState = true;

        MockPhoneContext ctx = new MockPhoneContext();
        ModemSimTypeGuard.ModemBackend backend =
                ModemSimTypeGuard.createPhoneBackend(ctx, ModemDeadlockSimulationTest.class.getClassLoader());

        // 先验证只读诊断能准确识别死锁失配
        ModemSimTypeGuard.DiagnosticSnapshot beforeSnap = ModemSimTypeGuard.inspect(backend);
        assertEquals("诊断识别 modemSimType=0", 0, beforeSnap.modemSimType);
        assertEquals("诊断识别 selectionArray=[PHYSICAL, ESIM]", "[PHYSICAL, ESIM]", beforeSnap.selectionArray);
        assertTrue("诊断标记 mismatchDetected=true", beforeSnap.mismatchDetected, "expected mismatch=true");

        // 执行初始化自动自愈
        ModemSimTypeGuard.RestoreResult res = ModemSimTypeGuard.reconcileOnStartup(backend);
        assertTrue("初始化自愈成功 ok=true", res.ok, res.message);
        assertEquals("通过内部类 QcAidlEsimInner 恢复", "inner_setEsimState(1)", res.path);
        assertEquals("内部类调用次数=1", 1, MiuiEsimManagerBase.innerCallCount);
        assertEquals("外部 Hook 未被误触发拦截", 0, MiuiEsimManagerBase.outerInterceptedCount);
        assertEquals("基带 EFS 已恢复 state=1", 1, MiuiEsimManagerBase.modemEfsSimType);
        assertEquals("gsm.sim.state 已恢复 LOADED,LOADED", "LOADED,LOADED", ProbeInspector.getProp("gsm.sim.state", ""));

        // 验证即使 isEsimEnabled=true / getEsimGPIOState=-4 残留，也不误判为失败
        assertTrue("模拟残留 isEsimEnabled=true", MiuiEsimManagerBase.stickyIsEsimEnabled, "sticky flag");
        assertEquals("模拟残留 getEsimGPIOState=-4", -4, MiuiEsimManagerBase.stickyGpioState);

        // 验证恢复后的诊断快照与 Bundle 序列化
        ModemSimTypeGuard.DiagnosticSnapshot afterSnap = ModemSimTypeGuard.inspect(backend);
        Bundle b = new Bundle();
        afterSnap.writeToBundle(b);
        assertEquals("恢复后 modem_sim_type=1", 1, b.getInt("modem_sim_type", -1));
        assertEquals("恢复后 modem_selection_array=[PHYSICAL, PHYSICAL]", "[PHYSICAL, PHYSICAL]", b.getString("modem_selection_array", ""));
        assertTrue("恢复后 modem_mismatch=false", !b.getBoolean("modem_mismatch", true), "expected mismatch=false");
        assertEquals("恢复后 last_set_sim_type_rc=0", 0, b.getInt("last_set_sim_type_rc", -1));
    }

    /** 场景 3：内部类不可反射时，自动通过 BYPASS_SET_ESIM_HOOK 放行外部 setEsimState(1)。 */
    private static void testScenario3_FallbackToOuterBypassWhenInnerMissing() {
        System.out.println("\n[场景 3] 验证二级回退（内部类不可见 -> BYPASS_SET_ESIM_HOOK 放行外部 setEsimState(1)）");
        MiuiEsimManagerBase.resetSimulation(true);
        ModemSimTypeGuard.resetTrackingForTest();

        MiuiEsimManagerBase.getInstance().setEsimState(0);
        MiuiEsimManagerBase.hideInnerClass = true;
        MiuiEsimManagerBase.recreateInstanceWithCurrentFlags();
        MiuiEsimManagerBase.compatHookBlockingOuterSetEsimState = true;

        MockPhoneContext ctx = new MockPhoneContext();
        ModemSimTypeGuard.ModemBackend backend =
                ModemSimTypeGuard.createPhoneBackend(ctx, ModemDeadlockSimulationTest.class.getClassLoader());

        ModemSimTypeGuard.RestoreResult res = ModemSimTypeGuard.forceRestorePhysicalSim2(backend, "manual_ctrl");
        assertTrue("二级旁路恢复成功 ok=true", res.ok, res.message);
        assertEquals("命中旁路路径 outer_setEsimState_bypassed(1)", "outer_setEsimState_bypassed(1)", res.path);
        assertEquals("基带 EFS 恢复为物理通道 state=1", 1, MiuiEsimManagerBase.modemEfsSimType);
        assertEquals("SIM2 恢复为 LOADED,LOADED", "LOADED,LOADED", ProbeInspector.getProp("gsm.sim.state", ""));
        assertTrue("BYPASS 标记已正确归位 false", !Boolean.TRUE.equals(ModemSimTypeGuard.BYPASS_SET_ESIM_HOOK.get()), "threadlocal leak");
    }

    /** 场景 4：内部类与外部类反射均不可用时，自动降级为原生 SIM_TYPE_UPDATE_ACTION 广播兜底。 */
    private static void testScenario4_FallbackToBroadcastWhenReflectionUnavailable() {
        System.out.println("\n[场景 4] 验证三级兜底（反射均失败 -> 发送 SIM_TYPE_UPDATE_ACTION 广播）");
        MiuiEsimManagerBase.resetSimulation(true);
        ModemSimTypeGuard.resetTrackingForTest();

        MiuiEsimManagerBase.getInstance().setEsimState(0);
        MiuiEsimManagerBase.hideInnerClass = true;
        MiuiEsimManagerBase.failOuterNativeCall = true;
        MiuiEsimManagerBase.recreateInstanceWithCurrentFlags();
        MiuiEsimManagerBase.compatHookBlockingOuterSetEsimState = true;

        MockPhoneContext ctx = new MockPhoneContext();
        ModemSimTypeGuard.ModemBackend backend =
                ModemSimTypeGuard.createPhoneBackend(ctx, ModemDeadlockSimulationTest.class.getClassLoader());

        ModemSimTypeGuard.RestoreResult res = ModemSimTypeGuard.forceRestorePhysicalSim2(backend, "manual_ctrl");
        assertTrue("三级广播兜底恢复成功 ok=true", res.ok, res.message);
        assertEquals("命中广播兜底路径", "broadcast_SIM_TYPE_UPDATE_ACTION", res.path);
        assertEquals("已发送 1 次广播", 1, ctx.sentBroadcasts.size());
        Intent sent = ctx.sentBroadcasts.get(0);
        assertEquals("广播 Action 正确", ModemSimTypeGuard.ACTION_SIM_TYPE_UPDATE, sent.getAction());
        assertEquals("广播 extra_slot_id=1", 1, sent.getIntExtra(ModemSimTypeGuard.EXTRA_SLOT_ID, -1));
        assertEquals("广播 extra_sim_type=0（物理 SIM）", 0, sent.getIntExtra(ModemSimTypeGuard.EXTRA_SIM_TYPE, -1));
        assertEquals("SIM2 恢复为 LOADED,LOADED", "LOADED,LOADED", ProbeInspector.getProp("gsm.sim.state", ""));
    }

    /** 场景 5：基带原本健康（state=1）时，启动自愈应保持零写入（noop）。 */
    private static void testScenario5_HealthyModemNoopOnStartup() {
        System.out.println("\n[场景 5] 验证基带健康时初始化零干扰（noop）");
        MiuiEsimManagerBase.resetSimulation(true);
        ModemSimTypeGuard.resetTrackingForTest();

        MockPhoneContext ctx = new MockPhoneContext();
        ModemSimTypeGuard.ModemBackend backend =
                ModemSimTypeGuard.createPhoneBackend(ctx, ModemDeadlockSimulationTest.class.getClassLoader());

        ModemSimTypeGuard.RestoreResult res = ModemSimTypeGuard.reconcileOnStartup(backend);
        assertTrue("健康状态返回 ok=true", res.ok, res.message);
        assertEquals("健康状态路径为 noop", "noop", res.path);
        assertEquals("未发生多余内部类调用", 0, MiuiEsimManagerBase.innerCallCount);
        assertEquals("未发生多余广播", 0, ctx.sentBroadcasts.size());
    }

    /** 场景 6：验证恢复后卸载重启持久性，以及拔卡/重新插卡场景下的行为。 */
    private static void testScenario6_RebootPersistenceAndCardRemovalGuard() {
        System.out.println("\n[场景 6] 验证拔卡 -> 重插 -> 卸载重启持久性");
        MiuiEsimManagerBase.resetSimulation(true);
        ModemSimTypeGuard.resetTrackingForTest();

        // 模拟死锁后恢复
        MiuiEsimManagerBase.getInstance().setEsimState(0);
        MockPhoneContext ctx = new MockPhoneContext();
        ModemSimTypeGuard.ModemBackend backend =
                ModemSimTypeGuard.createPhoneBackend(ctx, ModemDeadlockSimulationTest.class.getClassLoader());
        ModemSimTypeGuard.RestoreResult res = ModemSimTypeGuard.reconcileOnStartup(backend);
        assertTrue("恢复成功", res.ok, res.message);

        // 模拟拔出卡 2：应报 ABSENT，但 EFS 依然保持物理选择 state=1
        MiuiEsimManagerBase.sim2PhysicalCardInserted = false;
        MiuiEsimManagerBase.syncModemProps();
        assertEquals("拔卡后 SIM2 报 ABSENT", "LOADED,ABSENT", ProbeInspector.getProp("gsm.sim.state", ""));
        assertEquals("拔卡不改变 EFS 物理选择 state=1", 1, MiuiEsimManagerBase.modemEfsSimType);

        // 模拟重新插卡并卸载模块重启（关闭 Hook）：卡 2 依然直接恢复 LOADED
        MiuiEsimManagerBase.compatHookBlockingOuterSetEsimState = false;
        MiuiEsimManagerBase.sim2PhysicalCardInserted = true;
        MiuiEsimManagerBase.syncModemProps();
        assertEquals("重插并卸载模块后 SIM2 保持 LOADED,LOADED", "LOADED,LOADED", ProbeInspector.getProp("gsm.sim.state", ""));
    }

    /** 场景 7：验证 5 秒跨线程恢复窗口放行异步 Binder/Handler 回调。 */
    private static void testScenario7_CrossThreadNativeRestoreWindow() {
        System.out.println("\n[场景 7] 验证 5 秒跨线程恢复放行窗口（异步线程调用不被 Hook 拦截）");
        MiuiEsimManagerBase.resetSimulation(true);
        ModemSimTypeGuard.resetTrackingForTest();

        MiuiEsimManagerBase.getInstance().setEsimState(0);
        MiuiEsimManagerBase.compatHookBlockingOuterSetEsimState = true;

        // 开启跨线程原生恢复窗口，在全新后台线程调用外部 setEsimState(1)
        ModemSimTypeGuard.openNativeRestoreWindow(ModemSimTypeGuard.NATIVE_RESTORE_WINDOW_MS);
        final int[] workerRc = {-1};
        Thread worker = new Thread(() -> workerRc[0] = MiuiEsimManagerBase.getInstance().setEsimState(1), "Binder-Sim");
        worker.start();
        try {
            worker.join(3000L);
        } catch (InterruptedException ignored) {
        }
        assertEquals("跨线程调用原生 setEsimState(1) 返回 rc=0", 0, workerRc[0]);
        assertEquals("跨线程调用未被外部 Hook 拦截", 0, MiuiEsimManagerBase.outerInterceptedCount);
        assertEquals("基带 EFS 在跨线程回调中恢复为 state=1", 1, MiuiEsimManagerBase.modemEfsSimType);
        assertEquals("gsm.sim.state 恢复为 LOADED,LOADED", "LOADED,LOADED", ProbeInspector.getProp("gsm.sim.state", ""));
    }
}
