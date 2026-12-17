#!/system/bin/sh
MODDIR=${0%/*}
. "$MODDIR/common.sh"
# The LPA may have started before LSPosed indexed the module. A stock provider
# returns null for ping. Never restart on a busy card, denied IPC or disabled bridge.
lpa_ping() {
  timeout 8 content call --user 0 --uri content://com.miui.euicc.provider \
    --method xiaomi_esim_h4_probe --arg ping 2>/dev/null
}

recover_stale_lpa() {
  first=$(lpa_ping) || return 0
  [ "$first" = "Result: null" ] || return 0
  phone=$(timeout 8 content call --user 0 --uri content://service-state \
    --method xiaomi_esim_h4_ctrl --arg status 2>/dev/null) || return 0
  case "$phone" in *phone_hook=true*) ;; *) return 0 ;; esac
  case "$phone" in *module_active=true*) ;; *) return 0 ;; esac
  sleep 3
  second=$(lpa_ping) || return 0
  [ "$second" = "Result: null" ] || return 0
  [ "$(getprop sys.xiaomi_esim_h4.active)" = 1 ] || return 0
  # ActivityManager only reclaims processes safe to kill. Never force-stop
  # a foreground profile download, restart the phone process or change SIM state.
  am kill --user 0 com.miui.euicc >/dev/null 2>&1 || return 0
  sleep 2
  result=$(lpa_ping) || return 0
  case "$result" in *lpa_hook=true*) ;; *) logmsg "LPA hook unavailable; check LSPosed scope."; return 0 ;; esac
  case "$result" in *status=ok*) ;; *) return 0 ;; esac
  timeout 8 content call --user 0 --uri content://service-state \
    --method xiaomi_esim_h4_ctrl --arg reprobe >/dev/null 2>&1 || return 0
  logmsg "LPA hook recovered; requested fresh SIM2 verification."
}

count=0
while [ "$(getprop sys.boot_completed)" != 1 ] && [ "$count" -lt 180 ]; do
  sleep 1
  count=$((count + 1))
done
[ "$(getprop sys.boot_completed)" = 1 ] || exit 0
cleanup_legacy_probe_pkg
sync_apk_if_needed io.github.suzukinatsume.esimh4probe "$MODDIR/compat.apk" "$STATE/compat.sha256"
refresh_lsposed_index
cleanup_unprivileged_lpa
read_mode
if [ "$MODE" = on ] && [ "$(getprop sys.xiaomi_esim_h4.active)" = 1 ]; then
  if check_lpa_mount_ok; then
    apply_mode_on
    recover_stale_lpa
    logmsg "ON: LPA system privilege mount & umount guard verified; eSIM management enabled; SIM2 activation synced."
  else
    setprop sys.xiaomi_esim_h4.active 0
    sync_lpa_bridge_on
    suspend_esim_switch
    restore_physical_sim
    logmsg "ERROR: MODE=on but LPA system overlay is NOT mounted (mount_ok=0). Install/enable Hybrid Mount or meta-overlayfs and reboot."
  fi
else
  restore_settings
  setprop sys.xiaomi_esim_h4.active 0
  setprop sys.xiaomi_esim_h4.mount_ok 0
  logmsg "OFF: saved settings restored."
fi
