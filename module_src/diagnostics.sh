#!/system/bin/sh
MODDIR=${0%/*}
. "$MODDIR/common.sh"
read_mode
read_umount_guard
echo "version=v@VERSION_NAME@"
echo "mode=$MODE"
echo "umount_guard=$UMOUNT_GUARD"
echo "build=$(getprop ro.build.version.incremental)"
echo "active=$(getprop sys.xiaomi_esim_h4.active)"
echo "mount_ok=$(getprop sys.xiaomi_esim_h4.mount_ok)"
echo "property=$(getprop ro.vendor.miui.support_esim)"
echo "secure=$(settings --user 0 get secure is_enable_esim_for_user)"
echo "card_type=$(settings --user 0 get secure xiaomi_esim_h4_card_type)"
echo "esim_suspended=$(settings --user 0 get secure xiaomi_esim_h4_esim_suspended)"
echo "lpa_overlay_apk=$([ -f /product/priv-app/MIUIEsimLPA/MIUIEsimLPA.apk ] && echo true || echo false)"
echo "lpa_priv_xml=$([ -f /product/etc/permissions/privapp-permissions-euicc.xml ] && echo true || echo false)"
echo "lpa_system_pkg=$(is_lpa_system_pkg && echo true || echo false)"
echo "lpa_updated_system_pkg=$(is_lpa_updated_system_pkg && echo true || echo false)"
echo "metamodule=$([ -e /data/adb/metamodule ] && echo present || echo absent)"
echo "metamodule_missing=$(is_ksu_missing_metamodule && echo true || echo false)"
pm list features | grep telephony.euicc
pm path com.miui.euicc
pm path io.github.suzukinatsume.esimh4probe
if [ -f "$MODDIR/compat.apk" ]; then
  CLASSPATH="$MODDIR/compat.apk" app_process /system/bin io.github.local.esimh4probe.Sim2Control modem-status 2>/dev/null || true
fi
service list | grep -i euicc
echo "sim_state=$(getprop gsm.sim.state)"
