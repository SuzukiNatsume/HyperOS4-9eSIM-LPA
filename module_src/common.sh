#!/system/bin/sh
MODDIR=${MODDIR:-${0%/*}}
STATE=/data/adb/xiaomi-esim-hyperos4
LPA_OVERLAY_APK=/product/priv-app/MIUIEsimLPA/MIUIEsimLPA.apk
LPA_PRIV_XML=/product/etc/permissions/privapp-permissions-euicc.xml

logmsg() {
  echo "$1"
  log -t XiaomiEsimH4 "$1"
}

read_mode() {
  MODE=$(cat "$MODDIR/config" 2>/dev/null)
  MODE=${MODE#MODE=}
  [ "$MODE" = on ] || MODE=off
}

read_umount_guard() {
  UG=$(cat "$STATE/umount_guard" 2>/dev/null)
  UG=${UG#UMOUNT_GUARD=}
  [ "$UG" = off ] && UMOUNT_GUARD=off || UMOUNT_GUARD=on
}

valid_value() {
  [ "$1" = null ] || echo "$1" | grep -Eq '^-?[0-9]+$'
}

is_ksu_env() {
  if [ "$KSU" = true ] || [ "$KSU" = 1 ] || [ "$SUKISU" = true ] || [ "$SUKISU" = 1 ] \
     || [ -n "$KSU_VER_CODE" ] || [ -n "$KSU_KERNEL_VER_CODE" ] || [ -n "$SUKISU_VER_CODE" ]; then
    return 0
  fi
  if [ -x /data/adb/ksud ] && [ -z "$MAGISK_VER_CODE" ] && [ ! -d /data/adb/magisk ] \
     && [ "$APATCH" != true ] && [ "$APATCH" != 1 ] && [ ! -d /data/adb/ap ]; then
    return 0
  fi
  return 1
}

is_ksu_missing_metamodule() {
  is_ksu_env || return 1
  ksu_code=${KSU_VER_CODE:-${SUKISU_VER_CODE:-$KSU_KERNEL_VER_CODE}}
  if [ -n "$ksu_code" ] && [ "$ksu_code" -lt 20000 ] 2>/dev/null; then
    return 1
  fi
  if [ -e /data/adb/metamodule ] \
     && [ ! -f /data/adb/metamodule/disable ] \
     && [ ! -f /data/adb/metamodule/remove ]; then
    return 1
  fi
  if [ -f "$LPA_OVERLAY_APK" ] && [ -f "$LPA_PRIV_XML" ]; then
    return 1
  fi
  return 0
}

is_lpa_system_pkg() {
  pm path com.miui.euicc >/dev/null 2>&1 || return 1
  if pm list packages -s com.miui.euicc 2>/dev/null | grep -qx 'package:com.miui.euicc'; then
    return 0
  fi
  dumpsys package com.miui.euicc 2>/dev/null | grep -Eq '(pkgFlags|flags)=\[([[:space:]]|[^]]*[[:space:]])?SYSTEM([[:space:]]|\])'
}

is_lpa_updated_system_pkg() {
  dumpsys package com.miui.euicc 2>/dev/null | grep -Eq '(pkgFlags|flags)=\[([[:space:]]|[^]]*[[:space:]])?UPDATED_SYSTEM_APP([[:space:]]|\])'
}

is_lpa_unprivileged_user_pkg() {
  pm path com.miui.euicc >/dev/null 2>&1 || return 1
  if pm list packages -3 com.miui.euicc 2>/dev/null | grep -qx 'package:com.miui.euicc'; then
    return 0
  fi
  pkg_dump=$(dumpsys package com.miui.euicc 2>/dev/null)
  [ -n "$pkg_dump" ] || return 1
  echo "$pkg_dump" | grep -Eq '(pkgFlags|flags)=\[' || return 1
  echo "$pkg_dump" | grep -Eq '(pkgFlags|flags)=\[([[:space:]]|[^]]*[[:space:]])?SYSTEM([[:space:]]|\])' && return 1
  return 0
}

cleanup_unprivileged_lpa() {
  if is_lpa_unprivileged_user_pkg; then
    logmsg "Removing unprivileged /data/app com.miui.euicc (missing SYSTEM flag)."
    pm uninstall com.miui.euicc >/dev/null 2>&1
    rm -f "$STATE/lpa.sha256"
    return 0
  fi
  return 1
}

strip_lpa_updates() {
  if is_lpa_updated_system_pkg; then
    pm uninstall-system-updates com.miui.euicc >/dev/null 2>&1 || true
  fi
  rm -f "$STATE/lpa.sha256"
}

sync_lpa_umount_guard() {
  # App-launched root shells may inherit an unmounted namespace. Check the
  # package manager's filesystem view before rejecting a valid system mount.
  guard_overlay_apk="$LPA_OVERLAY_APK"
  guard_priv_xml="$LPA_PRIV_XML"
  if ! { [ -f "$guard_overlay_apk" ] && [ -f "$guard_priv_xml" ]; }; then
    system_server_pid=$(pidof system_server 2>/dev/null)
    case "$system_server_pid" in
      ''|*[!0-9]*)
        logmsg "Cannot sync LPA: cannot identify the system_server mount namespace."
        return 1
        ;;
    esac
    guard_overlay_apk="/proc/$system_server_pid/root$LPA_OVERLAY_APK"
    guard_priv_xml="/proc/$system_server_pid/root$LPA_PRIV_XML"
  fi
  if [ ! -f "$guard_overlay_apk" ]; then
    logmsg "Cannot sync LPA: privileged APK is not accessible at $guard_overlay_apk."
    return 1
  fi
  if [ ! -f "$guard_priv_xml" ]; then
    logmsg "Cannot sync LPA: privilege XML is not accessible at $guard_priv_xml."
    return 1
  fi
  if ! is_lpa_system_pkg; then
    logmsg "Cannot sync LPA: package manager does not report com.miui.euicc as a SYSTEM app."
    return 1
  fi
  mkdir -p "$STATE"
  chmod 700 "$STATE"
  read_umount_guard
  if [ "$UMOUNT_GUARD" = off ]; then
    if is_lpa_updated_system_pkg; then
      logmsg "Stripping UPDATED_SYSTEM_APP layer for com.miui.euicc (umount_guard=off)."
      # Some Android builds print Success but return a nonzero exit status.
      # Verify package state instead of treating that status as a failure.
      pm uninstall-system-updates com.miui.euicc 2>&1 || logmsg "Checking package state after nonzero uninstall exit status."
      if ! is_lpa_system_pkg; then
        logmsg "Cannot verify the system LPA after removing updates."
        return 1
      fi
      if ! guard_pkg_dump=$(dumpsys package com.miui.euicc 2>&1); then
        logmsg "Cannot read LPA package flags after removing updates."
        return 1
      fi
      if ! echo "$guard_pkg_dump" | grep -Eq '(pkgFlags|flags)=\['; then
        logmsg "LPA package flags are missing after removing updates."
        return 1
      fi
      if echo "$guard_pkg_dump" | grep -Eq '(pkgFlags|flags)=\[([[:space:]]|[^]]*[[:space:]])?UPDATED_SYSTEM_APP([[:space:]]|\])'; then
        logmsg "LPA still has an UPDATED_SYSTEM_APP layer after removal."
        return 1
      fi
      rm -f "$STATE/lpa.sha256"
    fi
    return 0
  fi
  src_apk="$MODDIR/system/product/priv-app/MIUIEsimLPA/MIUIEsimLPA.apk"
  [ -f "$src_apk" ] || src_apk="$guard_overlay_apk"
  [ -f "$src_apk" ] || { logmsg "LPA source APK is missing."; return 1; }
  apk_sha=$(sha256sum "$src_apk" 2>/dev/null | cut -d ' ' -f 1)
  if is_lpa_updated_system_pkg && [ -n "$apk_sha" ] && [ "$(cat "$STATE/lpa.sha256" 2>/dev/null)" = "$apk_sha" ]; then
    return 0
  fi
  staged="/data/local/tmp/.esim_h4_com.miui.euicc.apk"
  rm -f "$staged"
  if ! cp "$src_apk" "$staged" 2>&1; then
    rm -f "$staged"
    logmsg "Failed to stage the LPA APK."
    return 1
  fi
  chmod 0644 "$staged"
  restorecon "$staged" >/dev/null 2>&1 || true
  if ! pm install -r "$staged" 2>&1; then
    rm -f "$staged"
    logmsg "Failed to install the LPA update layer."
    return 1
  fi
  rm -f "$staged"
  if ! is_lpa_updated_system_pkg; then
    logmsg "LPA installation completed without an UPDATED_SYSTEM_APP layer."
    return 1
  fi
  [ -n "$apk_sha" ] && echo "$apk_sha" > "$STATE/lpa.sha256"
  logmsg "Synced com.miui.euicc UPDATED_SYSTEM_APP layer (SukiSU/KernelSU umount immunity active)."
  return 0
}

check_lpa_mount_ok() {
  if [ -f "$LPA_OVERLAY_APK" ] && [ -f "$LPA_PRIV_XML" ]; then
    try=0
    while [ "$try" -lt 5 ]; do
      if is_lpa_system_pkg; then
        setprop sys.xiaomi_esim_h4.mount_ok 1
        return 0
      fi
      try=$((try + 1))
      sleep 1
    done
  fi
  setprop sys.xiaomi_esim_h4.mount_ok 0
  return 1
}

sim2_get() {
  CLASSPATH="$MODDIR/compat.apk" app_process /system/bin io.github.local.esimh4probe.Sim2Control get 2>/dev/null | sed -n 's/^SIM2=//p' | tail -n 1
}

sim2_set() {
  card_key=$(cat "$STATE/sim2.card.original" 2>/dev/null)
  [ -n "$card_key" ] || return 1
  CLASSPATH="$MODDIR/compat.apk" app_process /system/bin io.github.local.esimh4probe.Sim2Control set "$1" "$card_key" >/dev/null 2>&1
}

save_sim2_original() {
  card_key=$(CLASSPATH="$MODDIR/compat.apk" app_process /system/bin io.github.local.esimh4probe.Sim2Control probe 2>/dev/null | sed -n 's/^CARD_KEY=//p' | tail -n 1)
  echo "$card_key" | grep -Eq '^[0-9a-f]{64}$' || return 1
  saved_card=$(cat "$STATE/sim2.card.original" 2>/dev/null)
  saved_val=$(cat "$STATE/sim2.original" 2>/dev/null)
  if [ "$saved_card" = "$card_key" ] && { [ "$saved_val" = true ] || [ "$saved_val" = false ]; }; then
    return 0
  fi
  cur_val=${1:-$(sim2_get)}
  case "$cur_val" in
    true|false) value=$cur_val ;;
    empty) value=true ;;
    *) return 1 ;;
  esac
  echo "$card_key" > "$STATE/sim2.card.original"
  echo "$value" > "$STATE/sim2.original"
  return 0
}

restore_sim2() {
  [ -f "$STATE/sim2.original" ] || return 0
  value=$(cat "$STATE/sim2.original")
  case "$value" in
    true|false)
      cur=$(sim2_get)
      case "$cur" in
        "$value"|empty|none|null) return 0 ;;
        *) sim2_set "$value" ;;
      esac
      ;;
    *) return 1 ;;
  esac
}

save_originals() {
  mkdir -p "$STATE"
  chmod 700 "$STATE"
  if [ -f "$STATE/originals.saved" ]; then
    valid_value "$(cat "$STATE/secure.original")" && valid_value "$(cat "$STATE/provisioned.original")"
    return $?
  fi
  secure=$(settings --user 0 get secure is_enable_esim_for_user 2>/dev/null) || return 1
  provisioned=$(settings get global euicc_provisioned 2>/dev/null) || return 1
  valid_value "$secure" && valid_value "$provisioned" || return 1
  echo "$secure" > "$STATE/secure.original"
  echo "$provisioned" > "$STATE/provisioned.original"
  getprop ro.vendor.miui.support_esim > "$STATE/vendor-prop.original"
  touch "$STATE/originals.saved"
}

sync_apk_if_needed() {
  pkg=$1
  apk_path=$2
  sha_file=$3
  [ "$pkg" = com.miui.euicc ] && return 0
  [ -f "$apk_path" ] || return 0
  apk_sha=$(sha256sum "$apk_path" | cut -d ' ' -f 1)
  installed_path=$(pm path "$pkg" 2>/dev/null | head -n 1 | cut -d : -f 2)
  if [ -n "$installed_path" ] && [ "$(sha256sum "$installed_path" 2>/dev/null | cut -d ' ' -f 1)" = "$apk_sha" ]; then
    echo "$apk_sha" > "$sha_file"
    return 0
  fi
  if [ "$(cat "$sha_file" 2>/dev/null)" != "$apk_sha" ] || ! pm path "$pkg" >/dev/null 2>&1; then
    staged="/data/local/tmp/.esim_h4_${pkg}.apk"
    rm -f "$staged"
    if cp "$apk_path" "$staged" 2>/dev/null; then
      chmod 0644 "$staged"
      restorecon "$staged" >/dev/null 2>&1 || true
      if pm install -r "$staged" >/dev/null 2>&1; then
        echo "$apk_sha" > "$sha_file"
      fi
      rm -f "$staged"
    fi
  fi
}

cleanup_legacy_probe_pkg() {
  if pm path io.github.local.esimh4probe >/dev/null 2>&1; then
    logmsg "Removing legacy v0.4.0 package io.github.local.esimh4probe."
    pm uninstall io.github.local.esimh4probe >/dev/null 2>&1
  fi
  # Older versions shipped the mock tester as a separate app; it is now the Test tab of the compat app.
  if pm path io.github.local.esimh4tester >/dev/null 2>&1; then
    logmsg "Removing legacy tester package io.github.local.esimh4tester."
    pm uninstall io.github.local.esimh4tester >/dev/null 2>&1
  fi
  rm -f "$STATE/tester.sha256" "$STATE/tester_enabled"
}

refresh_lsposed_index() {
  [ -x /data/adb/modules/zygisk_lsposed/lspctl ] && /data/adb/modules/zygisk_lsposed/lspctl module show --user=0 io.github.suzukinatsume.esimh4probe >/dev/null 2>&1 || true
  [ -x /data/adb/modules/riru_lsposed/lspctl ] && /data/adb/modules/riru_lsposed/lspctl module show --user=0 io.github.suzukinatsume.esimh4probe >/dev/null 2>&1 || true
}

sync_lpa_bridge_on() {
  uri_pref=$(settings --user 0 get secure xiaomi_esim_h4_lpa_uri_bridge 2>/dev/null)
  if [ "$uri_pref" = 0 ]; then
    pm disable io.github.suzukinatsume.esimh4probe/io.github.local.esimh4probe.LpaBridgeActivity >/dev/null 2>&1
  else
    pm enable io.github.suzukinatsume.esimh4probe/io.github.local.esimh4probe.LpaBridgeActivity >/dev/null 2>&1
  fi
}

sync_lpa_bridge_off() {
  pm disable io.github.suzukinatsume.esimh4probe/io.github.local.esimh4probe.LpaBridgeActivity >/dev/null 2>&1
  cleanup_legacy_probe_pkg
}

sim2_slot_state() {
  getprop gsm.sim.state | cut -d , -f 2
}

# Fail-safe: SIM2 was removed (or the bridge stopped) while the eSIM switch was on. Remember the
# switch, turn it off so Xiaomi's native logic does not replace SIM2 with the soldered eSIM.
suspend_esim_switch() {
  if [ "$(settings --user 0 get secure is_enable_esim_for_user 2>/dev/null)" = 1 ]; then
    settings --user 0 put secure xiaomi_esim_h4_esim_suspended 1
    settings --user 0 put secure is_enable_esim_for_user 0
  fi
}

# Fail-safe: if SIM2 reads ABSENT while the bridge had the eSIM switch on, ask the native Xiaomi
# eSIM manager (through the phone-process hook) to select the physical card on both slots, so the
# modem is not left on the soldered eSIM (SIM2 ABSENT / NO_ATR after reinserting the card).
restore_physical_sim() {
  case "$(sim2_slot_state)" in
    ABSENT|UNKNOWN) ;;
    *) return 0 ;;
  esac
  if [ "$(settings --user 0 get secure is_enable_esim_for_user 2>/dev/null)" != 1 ] \
     && [ "$(settings --user 0 get secure xiaomi_esim_h4_esim_suspended 2>/dev/null)" != 1 ]; then
    return 0
  fi
  out=$(content call --uri content://service-state --method xiaomi_esim_h4_ctrl --arg restore_physical 2>/dev/null)
  case "$out" in
    *ok=true*)
      logmsg "SIM2 empty while bridged: native physical SIM selection restored."
      return 0
      ;;
  esac
  logmsg "SIM2 empty while bridged: native physical SIM restore unavailable."
  return 1
}

apply_mode_on() {
  sync_lpa_umount_guard
  sync_lpa_bridge_on
  requested=$(settings --user 0 get secure is_enable_esim_for_user)
  case "$requested" in
    0|1) ;;
    *) requested=1; settings --user 0 put secure is_enable_esim_for_user 1 ;;
  esac
  suspended=$(settings --user 0 get secure xiaomi_esim_h4_esim_suspended 2>/dev/null)
  [ "$suspended" = 1 ] && requested=1
  if [ "$requested" = 1 ]; then desired=true; else desired=false; fi
  current=$(sim2_get)
  case "$current" in
    true|false|empty|none|null)
      if [ "$suspended" = 1 ]; then
        settings --user 0 put secure is_enable_esim_for_user 1
        settings --user 0 put secure xiaomi_esim_h4_esim_suspended 0
      fi
      ;;
  esac
  case "$current" in
    true|false)
      settings --user 0 put secure xiaomi_esim_h4_card_type 1 >/dev/null
      if save_sim2_original "$current"; then
        [ "$current" = "$desired" ] || sim2_set "$desired"
      else
        logmsg "SIM2 backup unavailable; activation left unchanged."
      fi
      ;;
    empty|none|null)
      settings --user 0 put secure xiaomi_esim_h4_card_type 1 >/dev/null
      save_sim2_original "$current" >/dev/null 2>&1 || true
      logmsg "Verified empty or inactive eUICC in SIM2; logical eSIM switch ready."
      ;;
    *)
      if [ "$(sim2_slot_state)" = ABSENT ]; then
        suspend_esim_switch
        restore_physical_sim
      fi
      logmsg "No verified eUICC in SIM2; SIM2 activation left unchanged."
      ;;
  esac
}

restore_modem_physical_sim2() {
  # Restore SIM2 before reverting the feature property.
  ctrl_out=$(content call --uri content://service-state --method xiaomi_esim_h4_ctrl --arg restore_physical_sim2 2>/dev/null)
  if echo "$ctrl_out" | grep -q 'ok=true'; then
    logmsg "Modem SIM2 physical channel restored via phone control hook."
    return 0
  fi
  helper_apk="$MODDIR/compat.apk"
  [ -f "$helper_apk" ] || helper_apk="$STATE/restore-helper.apk"
  if [ -f "$helper_apk" ]; then
    cli_out=$(CLASSPATH="$helper_apk" app_process /system/bin io.github.local.esimh4probe.Sim2Control restore-physical 2>/dev/null)
    if echo "$cli_out" | grep -q 'RESTORE_PHYSICAL_OK=true'; then
      logmsg "Modem SIM2 physical channel restored via Sim2Control."
      return 0
    fi
  fi
  am broadcast -a com.android.euicc.service.SIM_TYPE_UPDATE_ACTION \
    --ei com.android.euicc.service.extra_slot_id 1 \
    --ei com.android.euicc.service.extra_sim_type 0 >/dev/null 2>&1 || true
  logmsg "Modem SIM2 physical channel restore broadcast dispatched (fallback)."
  return 0
}

restore_settings() {
  if [ -f "$STATE/originals.saved" ]; then
    restore_modem_physical_sim2
  fi
  strip_lpa_updates
  cleanup_unprivileged_lpa
  sync_lpa_bridge_off
  [ -f "$STATE/originals.saved" ] || return 0
  value=$(cat "$STATE/secure.original")
  valid_value "$value" || return 1
  if [ "$value" = null ]; then
    settings --user 0 delete secure is_enable_esim_for_user >/dev/null
  else
    settings --user 0 put secure is_enable_esim_for_user "$value"
  fi
  value=$(cat "$STATE/provisioned.original")
  valid_value "$value" || return 1
  if [ "$value" = null ]; then
    settings delete global euicc_provisioned >/dev/null
  else
    settings put global euicc_provisioned "$value"
  fi
  restore_sim2
  for key in xiaomi_esim_h4_sim2_sub_id xiaomi_esim_h4_verified_iccid xiaomi_esim_h4_verified_eid xiaomi_esim_h4_card_type xiaomi_esim_h4_carrier_bridge xiaomi_esim_h4_lpa_uri_bridge xiaomi_esim_h4_rewrite_text xiaomi_esim_h4_esim_suspended; do
    settings --user 0 delete secure "$key" >/dev/null
  done
}

reset_property() {
  value=$(cat "$STATE/vendor-prop.original" 2>/dev/null)
  if [ -x /data/adb/ksud ]; then
    /data/adb/ksud resetprop -n ro.vendor.miui.support_esim "$value"
  else
    resetprop -n ro.vendor.miui.support_esim "$value"
  fi
}
