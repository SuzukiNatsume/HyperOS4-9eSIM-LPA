#!/system/bin/sh
MODDIR=${0%/*}
. "$MODDIR/common.sh"
ISDR_SE=auto
[ -f "$STATE/isdr_se" ] && . "$STATE/isdr_se"
case "$ISDR_SE" in se0|se1) ;; *) ISDR_SE=auto ;; esac
setprop sys.xiaomi_esim_h4.isdr_se "$ISDR_SE"
read_mode
if [ "$MODE" = on ]; then
  rm -f "$MODDIR/skip_mount"
  if [ -x /data/adb/ksud ]; then
    /data/adb/ksud resetprop -n ro.vendor.miui.support_esim true
  else
    resetprop -n ro.vendor.miui.support_esim true
  fi
  setprop sys.xiaomi_esim_h4.active 1
else
  touch "$MODDIR/skip_mount"
  setprop sys.xiaomi_esim_h4.active 0
  setprop sys.xiaomi_esim_h4.mount_ok 0
fi
