#!/system/bin/sh
MODDIR=/data/adb/modules/XiaomiEsimLPAHyperOS4
STATE=/data/adb/xiaomi-esim-hyperos4
count=0
while [ "$(getprop sys.boot_completed)" != 1 ] && [ "$count" -lt 180 ]; do
  sleep 1
  count=$((count + 1))
done
[ "$(getprop sys.boot_completed)" = 1 ] || exit 0
if [ ! -d "$MODDIR" ] || [ -f "$MODDIR/disable" ] || [ -f "$MODDIR/remove" ]; then
  if [ -f "$STATE/originals.saved" ]; then
  restore_ctrl=$(content call --uri content://service-state --method xiaomi_esim_h4_ctrl --arg restore_physical_sim2 2>/dev/null)
  if ! echo "$restore_ctrl" | grep -q 'ok=true'; then
    if [ -f "$STATE/restore-helper.apk" ]; then
      CLASSPATH="$STATE/restore-helper.apk" app_process /system/bin io.github.local.esimh4probe.Sim2Control restore-physical >/dev/null 2>&1 || true
    else
      am broadcast -a com.android.euicc.service.SIM_TYPE_UPDATE_ACTION \
        --ei com.android.euicc.service.extra_slot_id 1 \
        --ei com.android.euicc.service.extra_sim_type 0 >/dev/null 2>&1 || true
    fi
  fi

    value=$(cat "$STATE/secure.original")
    case "$value" in
      null) settings --user 0 delete secure is_enable_esim_for_user >/dev/null ;;
      *) echo "$value" | grep -Eq '^-?[0-9]+$' && settings --user 0 put secure is_enable_esim_for_user "$value" ;;
    esac
    value=$(cat "$STATE/provisioned.original")
    case "$value" in
      null) settings delete global euicc_provisioned >/dev/null ;;
      *) echo "$value" | grep -Eq '^-?[0-9]+$' && settings put global euicc_provisioned "$value" ;;
    esac
  fi
  if dumpsys package com.miui.euicc 2>/dev/null | grep -Eq '(pkgFlags|flags)=\[([[:space:]]|[^]]*[[:space:]])?UPDATED_SYSTEM_APP([[:space:]]|\])'; then
    pm uninstall-system-updates com.miui.euicc >/dev/null 2>&1 || true
  fi
  if pm list packages -3 com.miui.euicc 2>/dev/null | grep -qx 'package:com.miui.euicc'; then
    pm uninstall com.miui.euicc >/dev/null 2>&1
  fi
  rm -f "$STATE/lpa.sha256"
  pm disable io.github.suzukinatsume.esimh4probe/io.github.local.esimh4probe.LpaBridgeActivity >/dev/null 2>&1
  pm uninstall io.github.local.esimh4probe >/dev/null 2>&1
  pm uninstall io.github.local.esimh4tester >/dev/null 2>&1
  rm -f "$STATE/tester.sha256"
  if [ -f "$STATE/sim2.original" ] && [ -f "$STATE/restore-helper.apk" ]; then
    value=$(cat "$STATE/sim2.original")
    card_key=$(cat "$STATE/sim2.card.original" 2>/dev/null)
    case "$value" in
      true|false) [ -n "$card_key" ] && CLASSPATH="$STATE/restore-helper.apk" app_process /system/bin io.github.local.esimh4probe.Sim2Control set "$value" "$card_key" >/dev/null 2>&1 ;;
    esac
  fi
  for key in xiaomi_esim_h4_sim2_sub_id xiaomi_esim_h4_verified_iccid xiaomi_esim_h4_verified_eid xiaomi_esim_h4_card_type xiaomi_esim_h4_carrier_bridge xiaomi_esim_h4_lpa_uri_bridge xiaomi_esim_h4_rewrite_text xiaomi_esim_h4_esim_suspended; do
    settings --user 0 delete secure "$key" >/dev/null
  done
  setprop sys.xiaomi_esim_h4.active 0
  setprop sys.xiaomi_esim_h4.mount_ok 0
fi
