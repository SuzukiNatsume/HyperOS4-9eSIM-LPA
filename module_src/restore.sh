#!/system/bin/sh
MODDIR=${0%/*}
. "$MODDIR/common.sh"
echo MODE=off > "$MODDIR/config"
touch "$MODDIR/skip_mount"
restore_settings
setprop sys.xiaomi_esim_h4.active 0
setprop sys.xiaomi_esim_h4.mount_ok 0
reset_property
logmsg "原有设置已还原。重启后完成卸载系统能力声明。卡内配置未修改。"
