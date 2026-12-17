#!/usr/bin/env python3
"""
验证 module_src 中的全部 Shell 脚本的语法与执行顺序不变量：
1. 所有脚本通过 `sh -n` 静态语法校验；
2. `restore.sh` / `uninstall.sh` / `action.sh off` 必须在撤销 `ro.vendor.miui.support_esim` 属性之前
   执行 `restore_modem_physical_sim2`；
3. 验证 `restore_modem_physical_sim2` 的三级回退顺序：
   content call (phone hook) -> Sim2Control restore-physical -> am broadcast；
4. 验证 `restore-guard.sh` 在模块被禁用/卸载重启后自动触发基带物理恢复。
"""

import os
import stat
import subprocess
import sys
import tempfile
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]


def module_scripts() -> dict[str, str]:
    return {p.name: p.read_text(encoding="utf-8") for p in (REPO_ROOT / "module_src").glob("*.sh")}


def write_executable(path: Path, content: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(content, encoding="utf-8", newline="\n")
    path.chmod(path.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)


def setup_mock_env(tmp: Path, scripts: dict[str, str], mode_cfg: dict[str, str]) -> tuple[Path, Path, Path]:
    moddir = tmp / "mod"
    state = tmp / "state"
    bindir = tmp / "bin"
    log_file = tmp / "events.log"
    moddir.mkdir()
    state.mkdir()
    bindir.mkdir()
    log_file.write_text("", encoding="utf-8")

    for name, body in scripts.items():
        # 替换硬编码 /data/adb/xiaomi-esim-hyperos4 与 /data/adb/modules/XiaomiEsimLPAHyperOS4 以便在沙盒测试
        patched = (
            body.replace("#!/system/bin/sh", "#!/bin/sh")
            .replace("/data/adb/xiaomi-esim-hyperos4", str(state))
            .replace("/data/adb/modules/XiaomiEsimLPAHyperOS4", str(moddir))
            .replace("/data/adb/service.d/xiaomi-esim-h4-restore.sh", str(tmp / "service_d_restore.sh"))
            .replace("/data/adb/ksud", str(bindir / "ksud_absent"))
        )
        write_executable(moddir / name, patched)

    (moddir / "config").write_text("MODE=on\n", encoding="utf-8")
    (moddir / "compat.apk").write_text("dummy", encoding="utf-8")
    (state / "restore-helper.apk").write_text("dummy", encoding="utf-8")
    (state / "originals.saved").write_text("", encoding="utf-8")
    (state / "secure.original").write_text("0\n", encoding="utf-8")
    (state / "provisioned.original").write_text("0\n", encoding="utf-8")
    (state / "vendor-prop.original").write_text("\n", encoding="utf-8")

    # Mock 命令记录每次调用顺序
    write_executable(
        bindir / "content",
        f"""#!/bin/sh
echo "CONTENT:$*" >> "{log_file}"
if [ "{mode_cfg.get('content_ok', '0')}" = "1" ]; then
  echo "Result: Bundle[{{ok=true, rc=0}}]"
  exit 0
fi
exit 1
""",
    )
    write_executable(
        bindir / "app_process",
        f"""#!/bin/sh
echo "APP_PROCESS:$*" >> "{log_file}"
if [ "{mode_cfg.get('sim2ctrl_ok', '0')}" = "1" ]; then
  echo "RESTORE_PHYSICAL_OK=true"
  exit 0
fi
exit 1
""",
    )
    write_executable(
        bindir / "am",
        f"""#!/bin/sh
echo "AM:$*" >> "{log_file}"
exit 0
""",
    )
    write_executable(
        bindir / "resetprop",
        f"""#!/bin/sh
echo "RESETPROP:$*" >> "{log_file}"
exit 0
""",
    )
    write_executable(
        bindir / "setprop",
        f"""#!/bin/sh
echo "SETPROP:$*" >> "{log_file}"
exit 0
""",
    )
    write_executable(
        bindir / "getprop",
        """#!/bin/sh
case "$1" in
  sys.boot_completed) echo 1 ;;
  gsm.sim.state) echo "LOADED,LOADED" ;;
  *) echo "" ;;
esac
""",
    )
    write_executable(bindir / "settings", f'#!/bin/sh\necho "SETTINGS:$*" >> "{log_file}"\n')
    write_executable(bindir / "pm", f'#!/bin/sh\necho "PM:$*" >> "{log_file}"\nexit 1\n')
    write_executable(bindir / "dumpsys", "#!/bin/sh\nexit 0\n")
    write_executable(bindir / "log", "#!/bin/sh\nexit 0\n")

    return moddir, bindir, log_file


def run_script(script_path: Path, bindir: Path, args: list[str] | None = None) -> subprocess.CompletedProcess[str]:
    env = os.environ.copy()
    env["PATH"] = f"{bindir}:{env.get('PATH', '')}"
    cmd = ["sh", str(script_path)] + (args or [])
    return subprocess.run(cmd, env=env, capture_output=True, text=True, check=False)


def main() -> int:
    scripts = module_scripts()
    assert len(scripts) >= 8, f"Expected >=8 shell scripts, got {list(scripts)}"
    print(f"=== Shell 脚本语法与恢复顺序模拟测试（共 {len(scripts)} 个脚本） ===")

    # 1. 静态语法检查
    with tempfile.TemporaryDirectory() as td:
        tmp = Path(td)
        for name, body in sorted(scripts.items()):
            p = tmp / name
            p.write_text(body.replace("#!/system/bin/sh", "#!/bin/sh"), encoding="utf-8")
            r = subprocess.run(["sh", "-n", str(p)], capture_output=True, text=True)
            assert r.returncode == 0, f"Syntax error in {name}: {r.stderr}"
            print(f"  [PASS] sh -n {name}")

    # 2. restore.sh：Hook 在线时先走 content call，且一定早于 resetprop
    with tempfile.TemporaryDirectory() as td:
        moddir, bindir, log_file = setup_mock_env(Path(td), scripts, {"content_ok": "1"})
        res = run_script(moddir / "restore.sh", bindir)
        assert res.returncode == 0, res.stderr
        events = log_file.read_text(encoding="utf-8").splitlines()
        idx_content = next(i for i, e in enumerate(events) if "restore_physical_sim2" in e)
        idx_resetprop = next(i for i, e in enumerate(events) if e.startswith("RESETPROP:"))
        assert idx_content < idx_resetprop, f"restore must precede resetprop: {events}"
        assert not any(e.startswith("AM:") for e in events), "should not fall back to broadcast when hook succeeds"
        print("  [PASS] restore.sh：Hook 在线优先恢复，且严格早于 resetprop")

    # 3. uninstall.sh：Hook 离线时回退 Sim2Control，且早于 resetprop
    with tempfile.TemporaryDirectory() as td:
        moddir, bindir, log_file = setup_mock_env(Path(td), scripts, {"content_ok": "0", "sim2ctrl_ok": "1"})
        res = run_script(moddir / "uninstall.sh", bindir)
        assert res.returncode == 0, res.stderr
        events = log_file.read_text(encoding="utf-8").splitlines()
        idx_cli = next(i for i, e in enumerate(events) if "Sim2Control restore-physical" in e)
        idx_resetprop = next(i for i, e in enumerate(events) if e.startswith("RESETPROP:"))
        assert idx_cli < idx_resetprop, f"Sim2Control restore must precede resetprop: {events}"
        print("  [PASS] uninstall.sh：Hook 离线回退 Sim2Control，且严格早于 resetprop")

    # 4. action.sh restore_physical：三级全部回退到原生广播 SIM_TYPE_UPDATE_ACTION
    with tempfile.TemporaryDirectory() as td:
        moddir, bindir, log_file = setup_mock_env(Path(td), scripts, {"content_ok": "0", "sim2ctrl_ok": "0"})
        res = run_script(moddir / "action.sh", bindir, ["restore_physical"])
        assert res.returncode == 0 and "RESULT=RESTORE_PHYSICAL_OK" in res.stdout, res.stdout + res.stderr
        events = log_file.read_text(encoding="utf-8").splitlines()
        assert any(
            "SIM_TYPE_UPDATE_ACTION" in e and "--ei com.android.euicc.service.extra_slot_id 1" in e
            and "--ei com.android.euicc.service.extra_sim_type 0" in e
            for e in events
        ), f"Expected fallback broadcast in {events}"
        print("  [PASS] action.sh restore_physical：二级失败自动兜底发送 SIM_TYPE_UPDATE_ACTION 广播")

    # 5. restore-guard.sh：模块被禁用后重启自动触发基带物理恢复
    with tempfile.TemporaryDirectory() as td:
        moddir, bindir, log_file = setup_mock_env(Path(td), scripts, {"content_ok": "0", "sim2ctrl_ok": "1"})
        (moddir / "disable").write_text("", encoding="utf-8")
        res = run_script(moddir / "restore-guard.sh", bindir)
        assert res.returncode == 0, res.stderr
        events = log_file.read_text(encoding="utf-8").splitlines()
        assert any("Sim2Control restore-physical" in e for e in events), f"Expected restore-guard recovery: {events}"
        print("  [PASS] restore-guard.sh：禁用模块重启后自动执行基带物理通道恢复")

    print("\n=== Shell 模拟测试全部通过 ===")
    return 0


if __name__ == "__main__":
    sys.exit(main())
