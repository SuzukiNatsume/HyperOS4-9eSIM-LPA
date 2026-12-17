"""Simulate the boot-only LPA handshake without a phone or root."""
from pathlib import Path
import subprocess

script = (Path(__file__).resolve().parents[2] / 'module_src/service.sh').read_text()
functions = script[script.index('lpa_ping()'):script.index('count=0')]
for replies, active, expected in [
    (['Bundle[{lpa_hook=true, status=ok}]'], 'true', []),
    (['Bundle[{status=busy}]'], 'true', []),
    (['null'], 'false', []),
    (['null', 'Bundle[{lpa_hook=true, status=ok}]'], 'true', []),
    (['null', 'null', 'null'], 'true', ['kill']),
    (['null', 'null', 'Bundle[{lpa_hook=true, status=ok}]'], 'true', ['kill', 'reprobe']),
]:
    harness = """
sleep() { :; }
getprop() { echo 1; }
logmsg() { :; }
am() { [ "$*" = 'kill --user 0 com.miui.euicc' ] || exit 1; echo kill >&3; }
timeout() {
  case "$*" in
    *'--arg ping') read -r reply; echo "Result: $reply" ;;
    *'--arg status') echo "phone_hook=true, module_active=$ACTIVE" ;;
    *'--arg reprobe') echo reprobe >&3 ;;
    *) exit 1 ;;
  esac
}
exec 3>&1
recover_stale_lpa
"""
    result = subprocess.run(['sh', '-c', functions + harness], env={'ACTIVE': active},
                            input='\n'.join(replies) + '\n', text=True, capture_output=True, check=True)
    assert result.stdout.splitlines() == expected, (replies, result)
