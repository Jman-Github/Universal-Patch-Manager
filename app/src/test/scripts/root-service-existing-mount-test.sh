#!/bin/sh
# Test the real existing-mount branch: failed app quiescence must preserve verified mounts.
set -eu
fixture="$(mktemp -d)"
trap 'rm -rf "$fixture"' EXIT
sed -n '/^read_redirect_layout || exit 0$/,/^stock_hash=/p' app/src/main/assets/root/service.sh |
  sed '$d' >"$fixture/branch.sh"
[ -s "$fixture/branch.sh" ]
URV_STOCK_PATH=/data/app/base.apk
URV_USER_ID=0
URV_TRANSACTION_ID=original
URV_PATCHED_SHA256=$(printf '%064d' 1)
URV_PRESERVE_STOCK=0
service=app/src/main/assets/root/service.sh
for function in apk_hash mounted_hashes_match package_snapshot_matches redirect_handoff_allowed read_redirect_layout record_pending_stop; do
  eval "$(sed -n "/^$function() {/,/^}/p" "$service")"
done
URV_VERSION_NAME=1.0
URV_VERSION_CODE=42
URV_ENABLED=1
current_path="$URV_STOCK_PATH"
current_version_name=1.0
current_version_code=42
current_enabled=1
expected_path_count=1
path_count=1
split_compatible=1
target_mount_counts() { echo 2:2; }
target_matches_urv_inode() { return 0; }
root_mount_layout_valid() { return 0; }
split_set_matches() { return 0; }
sha256sum() { echo "$URV_PATCHED_SHA256"; }
log_status() { :; }
write_boot_status() { echo "$1" >"$fixture/status"; }
disable_module() { echo 'Unexpected disable' >&2; exit 1; }
remove_target_mounts() { echo 'Unexpected unmount of a busy app' >&2; exit 1; }
complete_verified_mount() { write_boot_status VERIFIED; [ "$stop_checks" = 0 ]; }
zygote_mounts_verified() { [ "$scenario" = healthy ]; }
for scenario in healthy repaired; do
  namespace_checks=0
  stop_checks=0
  mount_and_verify_zygotes() {
    namespace_checks=$((namespace_checks + 1))
    [ "$scenario" = repaired ]
  }
  stop_and_wait() {
    [ "${1:-}" = "$URV_USER_ID" ] || exit 1
    stop_checks=$((stop_checks + 1))
    [ "$scenario" = repaired ] && [ "$stop_checks" = 1 ]
  }
  # Production exit statements terminate only this subshell.
  ( . "$fixture/branch.sh" )
  case "$scenario" in
    healthy) [ "$(cat "$fixture/status")" = VERIFIED ]; echo 'PASS existing/healthy' ;;
    repaired) [ "$(cat "$fixture/status")" = DEFERRED ] || { echo 'FAIL existing/unconfirmed_stop'; exit 1; }
              echo 'PASS existing/unconfirmed_stop' ;;
  esac
done
# Manager can establish a redirect after a transient failure releases the lock.
sed -n '/^# Always verify the installed stock file/,/^if \[ "$current_path" = /p' "$service" | sed '$d' >"$fixture/redirect.sh"
[ -s "$fixture/redirect.sh" ]
eval "$(sed -n '/^finish_boot_service() {/,/^}/p' "$service")"
MODDIR="$fixture"
URV_PREFER_NOMOUNT=1
URV_PRESERVE_STOCK=0
URV_PATCHED_PATH=/data/adb/module/payload.apk
original_transaction=previous
transaction_dir=$fixture
boot_status=VERIFYING
using_nomount=0
find_nomount() { return 0; }
nomount_state() { echo owned; }
target_mount_counts() { echo 0:0; }
notify_boot_result() { :; }
write_boot_status() { boot_status="$1"; echo "$1" >"$fixture/status"; }
stop_and_wait() { [ "${1:-}" = "$URV_USER_ID" ] || exit 1; echo stop >>"$fixture/mutations"; }
remove_nomount_rule() { echo remove >>"$fixture/mutations"; }
for scenario in healthy unreadable_hash bind_only changed; do
  sha256sum() { [ "$scenario" != unreadable_hash ] || return 1; echo "$URV_PATCHED_SHA256"; }
  : >"$fixture/mutations"
  URV_PREFER_NOMOUNT=1
  current_version_code=42
  [ "$scenario" != bind_only ] || URV_PREFER_NOMOUNT=0
  [ "$scenario" != changed ] || current_version_code=43
  ( trap finish_boot_service EXIT; . "$fixture/redirect.sh" )
  if [ "$scenario" = healthy ] || [ "$scenario" = unreadable_hash ]; then
    [ ! -s "$fixture/mutations" ] || { echo "Retry tore down redirect: $scenario"; exit 1; }
    [ "$(head -n 1 "$fixture/boot-result")" = NOMOUNT_HANDOFF ]
    [ "$(cat "$fixture/status")" = DEFERRED ]
  else
    [ "$(cat "$fixture/mutations")" = "$(printf 'stop\nremove')" ]
  fi
done
# A single unrecognized source may still alias our payload. Exercise the
# actual inode reader, then stop at the next independent layout inspection.
for function in valid_bind_inode target_matches_urv_inode; do
  eval "$(sed -n "/^$function() {/,/^}/p" "$service")"
done
URV_PACKAGE=com.example.app
URV_PATCHED_PATH=$fixture/patched
URV_STOCK_SHADOW_PATH=''
: >"$URV_PATCHED_PATH"
target_mount_counts() { echo 1:0; }
disable_module() { echo disable >>"$fixture/mutations"; }
root_mount_layout_valid() { echo inspected >>"$fixture/mutations"; return 2; }
stat() {
  case "$scenario:$3" in
    target_failed:"$URV_STOCK_PATH") return 1 ;;
    target_partial:"$URV_STOCK_PATH") echo 1: ;;
    source_failed:"$URV_PATCHED_PATH") echo 1:2; return 1 ;;
    source_partial:"$URV_PATCHED_PATH") echo 1: ;;
    foreign:"$URV_STOCK_PATH") echo 1:3 ;;
    *) echo 1:2 ;;
  esac
}
failures=0
for scenario in target_failed target_partial source_failed source_partial foreign alias; do
  : >"$fixture/mutations"
  ( trap finish_boot_service EXIT; . "$fixture/branch.sh" )
  actual="$(cat "$fixture/status"):$(head -n 1 "$fixture/boot-result"):$(cat "$fixture/mutations")"
  case "$scenario" in
    foreign) expected=REPAIR_REQUIRED:REPAIR_REQUIRED:disable ;;
    alias) expected=DEFERRED:DEFERRED:inspected ;;
    *) expected=DEFERRED:DEFERRED: ;;
  esac
  if [ "$actual" = "$expected" ]; then
    echo "PASS existing/$scenario"
  else
    echo "FAIL existing/$scenario: '$actual', expected '$expected'"
    failures=1
  fi
done
[ "$failures" = 0 ]
echo 'Root service busy existing-mount tests passed'
