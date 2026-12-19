#!/bin/sh
# Verify early mounting can release its lock and safely recheck at boot completion.
set -eu
. app/src/main/assets/root/module-info.sh
for function in apk_hash mounted_hashes_match package_snapshot_matches zygote_mounts_verified \
    read_redirect_layout record_pending_stop finish_verified_mount complete_verified_mount finish_boot_service; do
  eval "$(sed -n "/^$function() {/,/^}/p" app/src/main/assets/root/service.sh)"
done
fixture="$(mktemp -d)"
trap 'rm -rf "$fixture"' EXIT
MODDIR="$fixture"
transaction_dir="$fixture"
state_file="$fixture/state.env"
URV_PACKAGE=com.example.app
locked_package="$URV_PACKAGE"
URV_USER_ID=0
URV_STOCK_PATH=/data/app/base.apk
URV_VERSION_NAME=1.0
URV_VERSION_CODE=42
URV_ENABLED=1
URV_PRESERVE_STOCK=1
URV_PATCHED_SHA256=$(printf '%064d' 1)
URV_STOCK_SHADOW_SHA256=$(printf '%064d' 2)
URV_STOCK_SHADOW_PATH=/data/adb/module/stock.apk
log_status() { :; }
write_boot_status() { status="$1"; boot_status="$1"; }
notify_boot_result() { :; }
getprop() {
  if [ "$scenario" = already_booted ] ||
     { [ "$ticks" -ge 2 ] && [ "$scenario" != boot_timeout ]; }; then echo 1; else echo 0; fi
}
awk() {
  if [ "${2:-}" = /proc/uptime ]; then echo "$ticks"; else command awk "$@"; fi
}
sha256sum() {
  case "$1" in
    "$state_file") command sha256sum "$@" ;;
    "$URV_STOCK_SHADOW_PATH") echo "$URV_STOCK_SHADOW_SHA256" ;;
    *) [ "$scenario" != hash_unavailable ] || return 1; echo "$URV_PATCHED_SHA256" ;;
  esac
}
release_package_lock() { releases=$((releases + 1)); }
acquire_package_lock() {
  acquisitions=$((acquisitions + 1))
  [ "$scenario" != lock_busy ] || return 1
  [ "$scenario" != locked_active ] || : >"$transaction_dir/active.json"
}
load_state() { [ "$scenario" != locked_transaction ] || URV_TRANSACTION_ID=replacement; return 0; }
read_package_state() {
  installed_users=0
  current_path="$URV_STOCK_PATH"
  current_version_name=1.0
  current_version_code=42
  current_enabled=1
  split_compatible=1
  [ "$scenario" != identity_changed ] || current_version_code=43
}
root_mount_layout_valid() { [ "$scenario" != foreign ]; }
split_set_matches() { return 0; }
live_zygote_pids() { echo 123; }
validate_zygote() { return 0; }
namespace_splits_match() { return 0; }
remove_zygote_payload_mounts() { [ "$*" = "preflight rebind" ] || exit 1; }
namespace_matches_payload() { [ "$scenario" = healthy ] || [ "$namespace_repaired" = 1 ]; }
stop_and_wait() {
  [ "${1:-}" = "$URV_USER_ID" ] || exit 1
  echo stop >>"$fixture/calls"
  [ "$scenario" != stop_failure ]
}
mount_and_verify_zygotes() {
  echo zygote >>"$fixture/calls"
  [ "$scenario" != namespace_failure ] || return 1
  namespace_repaired=1
}
sleep() {
  [ "$boot_lock_held" = 0 ] || { echo 'Boot completion wait held the package lock'; exit 1; }
  ticks=$((ticks + 1))
  case "$scenario" in
    superseded) echo replacement >"$state_file" ;;
    active) : >"$transaction_dir/active.json" ;;
    disable|remove) : >"$MODDIR/$scenario" ;;
  esac
}
for scenario in completed healthy already_booted superseded active disable remove lock_busy locked_active locked_transaction foreign identity_changed stop_failure namespace_failure boot_timeout; do
  rm -f "$fixture/active.json" "$fixture/disable" "$fixture/remove"
  echo original >"$state_file"
  : >"$fixture/calls"
  ticks=0
  acquisitions=0
  releases=0
  namespace_repaired=0
  pending_bind_stop=''
  boot_lock_held=1
  URV_TRANSACTION_ID=original
  complete_verified_mount
  case "$scenario" in
    completed)
      [ "$status:$releases:$acquisitions:$namespace_repaired" = VERIFIED:1:1:1 ]
      [ "$(cat "$fixture/calls")" = "$(printf 'stop\nzygote\nstop')" ] ;;
    healthy) [ "$status:$releases:$acquisitions" = VERIFIED:1:1 ]; [ ! -s "$fixture/calls" ] ;;
    already_booted) [ "$status:$releases:$acquisitions" = VERIFIED:0:0 ] ;;
    foreign|identity_changed)
      [ "$status" = REPAIR_REQUIRED ]
      [ ! -s "$fixture/calls" ] ;;
    stop_failure|namespace_failure) [ "$status" = REPAIR_REQUIRED ] ;;
    boot_timeout) [ "$ticks:$acquisitions" = 300:0 ] ;;
    lock_busy) [ "$status:$boot_lock_held" = VERIFIED:0 ]; [ ! -s "$fixture/calls" ] ;;
    *) [ ! -s "$fixture/calls" ] ;;
  esac
  finish_boot_service
  case "$scenario" in
    completed|healthy|already_booted) [ "$(cat "$MODDIR/boot-result")" = VERIFIED ] ;;
    namespace_failure) [ "$(cat "$MODDIR/boot-result")" = "BIND_STOP_PENDING:$URV_TRANSACTION_ID" ] ;;
    foreign|identity_changed|stop_failure)
      [ "$(cat "$MODDIR/boot-result")" = REPAIR_REQUIRED ] ;;
    *) [ "$(cat "$MODDIR/boot-result")" = DEFERRED ] ;;
  esac
done
# Failed checkpoint writes must neither lose an outstanding stop nor report
# an early success after the locked recheck finds a different owner.
(
  using_nomount=0
  boot_status=''
  pending_bind_stop=$URV_TRANSACTION_ID
  write_boot_status() { [ "$1" = VERIFIED ] || return 1; boot_status=$1; }
  finish_boot_service
  [ "$(cat "$MODDIR/boot-result")" = "BIND_STOP_PENDING:$URV_TRANSACTION_ID" ]
  pending_bind_stop=''
  boot_lock_held=1
  scenario=healthy
  ticks=0
  read_package_state() { installed_users=11; }
  complete_verified_mount || :
  finish_boot_service
  [ "$boot_status:$(cat "$MODDIR/boot-result")" = DEFERRED:DEFERRED ]
)
# A verified redirect is not a bind mount, even if the target app is running.
scenario=healthy
ticks=0
releases=0
acquisitions=0
namespace_repaired=0
using_nomount=1
boot_lock_held=1
URV_TRANSACTION_ID=original
: >"$fixture/calls"
printf '%s\n' "id=$URV_PACKAGE-revanced" 'name=Music UPM' 'version=1.0' 'versionCode=42' \
  'author=ReVanced' 'description=Old' >"$fixture/module.prop"
complete_verified_mount
[ "$status" = VERIFIED ] && [ ! -s "$fixture/calls" ] || exit 1
grep -Fx 'author=Universal Patch Manager' "$fixture/module.prop"
grep -Fx 'description=Last verified by UPM: NoMount redirect' "$fixture/module.prop"
grep -Fx 'name=Music UPM' "$fixture/module.prop"
grep -Fx 'versionCode=42' "$fixture/module.prop"
using_nomount=0
scenario=already_booted
complete_verified_mount
grep -Fx 'description=Last verified by UPM: bind mount' "$fixture/module.prop"
# Missing metadata must be restored without duplicating the remaining key.
for field in 'author=Old' 'description=Old' 'version=2'; do
  printf '%s\n' "id=$URV_PACKAGE-revanced" 'name=Music UPM' "$field" >"$fixture/module.prop"
  complete_verified_mount
  grep -Fx 'author=Universal Patch Manager' "$fixture/module.prop"
  grep -Fx 'description=Last verified by UPM: bind mount' "$fixture/module.prop"
  [ "$(grep -c '^author=' "$fixture/module.prop")" = 1 ]
  [ "$(grep -c '^description=' "$fixture/module.prop")" = 1 ]
done
# Correct fields followed by stale duplicates are not an unchanged module.
printf '%s\n' 'author=Old' 'description=Old' >>"$fixture/module.prop"
complete_verified_mount
[ "$(grep '^author=' "$fixture/module.prop")" = 'author=Universal Patch Manager' ]
[ "$(grep '^description=' "$fixture/module.prop")" = 'description=Last verified by UPM: bind mount' ]
printf '%s\n' 'id=unrelated' 'author=Someone else' 'description=Other' >"$fixture/module.prop"
complete_verified_mount
grep -Fx 'author=Someone else' "$fixture/module.prop"
printf '%s\n' "id=$URV_PACKAGE-revanced" >>"$fixture/module.prop"
complete_verified_mount
grep -Fx 'author=Someone else' "$fixture/module.prop"
[ "$status" = VERIFIED ]
# A deferred recheck must not restart a full boot pass over a live redirect.
(
  eval "$(sed -n '/^run_boot_recovery() {/,/^}/p' app/src/main/assets/root/service.sh)"
  scenario=lock_busy
  using_nomount=1
  ticks=0
  attempts=0
  boot_lock_held=1
  run_boot_recovery_attempt() {
    attempts=$((attempts + 1))
    [ "$attempts" = 1 ] || { echo 'Unexpected retry after verified redirect'; exit 1; }
    complete_verified_mount
    [ "$boot_lock_held:$boot_status" = 0:DEFERRED ]
    finish_boot_service
  }
  run_boot_recovery
  [ "$attempts" = 1 ] && [ ! -s "$fixture/calls" ] || exit 1
)
# Only positive evidence of a missing redirect should restart boot recovery.
(
  for function in run_boot_recovery root_mount_layout_valid; do
    eval "$(sed -n "/^$function() {/,/^}/p" app/src/main/assets/root/service.sh)"
  done
  nomount_state() {
    case "$rule" in unreadable) return 1 ;; counts_failed) echo owned ;; *) echo "$rule" ;; esac
  }
  target_mount_counts() { [ "$rule" != counts_failed ] || return 1; echo 0:0; }
  run_boot_recovery_attempt() {
    attempts=$((attempts + 1))
    if [ "$attempts" = 1 ]; then
      complete_verified_mount
      [ "$boot_lock_held" = 1 ]
      case "$rule" in
        unreadable|counts_failed)
          [ "$status:$boot_status" = VERIFIED:DEFERRED ] || {
            echo "Failed $rule check replaced the verified stop: $status:$boot_status"; exit 1;
          } ;;
        *) [ "$boot_status" = REPAIR_REQUIRED ] ;;
      esac
      boot_lock_held=0
    else
      [ "$attempts:$rule" = 2:clear ] || exit 1
      write_boot_status VERIFIED
    fi
    finish_boot_service
  }
  for rule in unreadable counts_failed conflict clear; do
    scenario=healthy
    using_nomount=1
    ticks=0
    attempts=0
    boot_lock_held=1
    run_boot_recovery
    if [ "$rule" = clear ]; then
      [ "$attempts" = 2 ] || { echo 'Missing redirect did not retry'; exit 1; }
    else
      [ "$attempts" = 1 ] || exit 1
    fi
    [ ! -s "$fixture/calls" ]
  done
)
# Recheck the rule even when the late PackageManager read fails. Do not turn
# a completed process stop into a failed one on an inconclusive recheck.
(
  eval "$(sed -n '/^root_mount_layout_valid() {/,/^}/p' app/src/main/assets/root/service.sh)"
  target_mount_counts() { echo 0:0; }
  nomount_state() { [ "$rule" != unreadable ] || return 1; echo "$rule"; }
  read_package_state() {
    [ "$scenario" != unavailable ] || return 1
    installed_users="$(printf '0\n10')"
  }
  notify_boot_result() {
    case "$boot_status" in REPAIR_REQUIRED|VERIFY_FAILED) echo failure >>"$fixture/calls" ;; esac
  }
  failures=0
  for pair in shared:owned unavailable:clear unavailable:owned unavailable:unreadable; do
    scenario=${pair%:*}
    rule=${pair#*:}
    using_nomount=1
    ticks=0
    boot_lock_held=1
    : >"$fixture/calls"
    complete_verified_mount
    finish_boot_service
    result="$(cat "$MODDIR/boot-result")"
    case "$pair" in
      unavailable:owned|unavailable:unreadable)
        [ "$status:$result" = VERIFIED:NOMOUNT_HANDOFF ] && [ ! -s "$fixture/calls" ] || {
          echo "Inconclusive recheck overwrote a completed stop: $status:$result"; failures=1;
        } ;;
      *) [ "$result" = REPAIR_REQUIRED ] || { echo "No recovery pass for $pair: $result"; failures=1; } ;;
    esac
  done
  [ "$failures" = 0 ]
)
# The late split refresh is a second query. A failed read is not a changed APK set.
(
  eval "$(sed -n '/^read_apk_paths() {/,/^}/p; /^split_set_matches() {/,/^}/p' app/src/main/assets/root/service.sh)"
  URV_STOCK_SPLITS=''
  URV_TOPOLOGY=SINGLE
  timeout() { shift; "$@"; }
  pm() {
    case "$scenario" in
      refresh_failed) return 1 ;;
      refresh_empty) return 0 ;;
      split_changed) echo 'package:/data/app/extra.apk' ;;
    esac
    echo "package:$URV_STOCK_PATH"
  }
  notify_boot_result() {
    case "$boot_status" in REPAIR_REQUIRED|VERIFY_FAILED) echo failure >>"$fixture/calls" ;; esac
  }
  failures=0
  for scenario in identity_changed split_changed refresh_failed refresh_empty hash_unavailable healthy; do
    using_nomount=1
    ticks=0
    boot_lock_held=1
    : >"$fixture/calls"
    complete_verified_mount
    finish_boot_service
    result="$(cat "$MODDIR/boot-result")"
    case "$scenario" in
      identity_changed|split_changed) expected=REPAIR_REQUIRED:REPAIR_REQUIRED ;;
      refresh_*|hash_unavailable) expected=VERIFIED:NOMOUNT_HANDOFF; [ ! -s "$fixture/calls" ] || failures=1 ;;
      healthy) expected=VERIFIED:VERIFIED ;;
    esac
    [ "$status:$result" = "$expected" ] || { echo "$scenario: $status:$result, expected $expected"; failures=1; }
  done
  [ "$failures" = 0 ]
)
echo 'Root service boot-completion recheck tests passed'
