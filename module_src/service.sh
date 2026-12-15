#!/system/bin/sh
MODDIR=${0%/*}
. "$MODDIR/common.sh"
count=0
while [ "$(getprop sys.boot_completed)" != 1 ] && [ "$count" -lt 180 ]; do
  sleep 1
  count=$((count + 1))
done
[ "$(getprop sys.boot_completed)" = 1 ] || exit 0
cleanup_legacy_probe_pkg
sync_apk_if_needed io.github.jabe1122.esimh4probe "$MODDIR/compat.apk" "$STATE/compat.sha256"
refresh_lsposed_index
cleanup_unprivileged_lpa
read_mode
if [ "$MODE" = on ] && [ "$(getprop sys.xiaomi_esim_h4.active)" = 1 ]; then
  if check_lpa_mount_ok; then
    apply_mode_on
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
