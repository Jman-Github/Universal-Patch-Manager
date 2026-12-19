#!/bin/sh
# A sleeping launcher keeps its old function definitions after service.sh changes.
set -eu
service=app/src/main/assets/root/service.sh
fixture=$(mktemp -d)
trap 'rm -rf "$fixture"' EXIT
MODDIR=$fixture
transaction_dir=$fixture
boot_id=test-boot
boot_started_epoch=1
boot_started_uptime=0
URV_TRANSACTION_ID=original
URV_PACKAGE=com.example.app
URV_USER_ID=10
URV_STOCK_PATH=/data/app/example/base.apk
path_count=1
expected_path_count=1
# Frozen launcher from 3e213e17, with only /system/bin/sh replaced by child.
run_boot_recovery_attempt() {
  child "$MODDIR/service.sh" --urv-recovery-attempt "$recovery_deadline"
}

# Boot Binder services can fail transiently even after a readiness probe succeeds.
# Retry the complete, locked verification pass without launching Manager. Terminal
# incompatibility and active transactions stay with the existing recovery policy.
run_boot_recovery() {
  recovery_deadline=$(($(awk '{print int($1)}' /proc/uptime) + 600))
  while :; do
    [ ! -f "$MODDIR/disable" ] && [ ! -f "$MODDIR/remove" ] || return 0
    recovery_now="$(awk '{print int($1)}' /proc/uptime)" || return 1
    [ "$recovery_now" -lt "$recovery_deadline" ] || {
      log_status "Boot recovery retry deadline reached; leaving recovery for Manager"
      return 0
    }
    rm -f "$MODDIR/boot-result"
    run_boot_recovery_attempt
    [ -f "$MODDIR/boot-result" ] || {
      log_status "Boot recovery stopped before a safe state could be loaded"
      return 1
    }
    recovery_status="$(head -n 1 "$MODDIR/boot-result" 2>/dev/null)"
    case "$recovery_status" in
      VERIFIED|REPATCH_REQUIRED|VERIFY_FAILED|INCOMPLETE_TRANSACTION) return 0 ;;
    esac
    [ ! -f "$MODDIR/disable" ] && [ ! -f "$MODDIR/remove" ] || return 0
    recovery_now="$(awk '{print int($1)}' /proc/uptime)" || return 1
    [ "$recovery_now" -lt "$recovery_deadline" ] || {
      log_status "Boot recovery retry deadline reached; leaving recovery for Manager"
      return 0
    }
    log_status "Temporary boot recovery failure; retrying independently of Manager"
    sleep 5
  done
}

entry=$(sed -n '/^run_boot_recovery_attempt() {/,/^disable_module() {/p' "$service" |
  sed '$d; s|/system/bin/sh |child |')
bind=$(sed -n '/^read_redirect_layout || exit 0$/,/^stock_hash=/p' "$service" | sed '$d')
redirect=$(sed -n '/^if redirect_patched; then$/,/^fi$/p' "$service")
[ -n "$entry" ] && [ -n "$bind" ] && [ -n "$redirect" ] || exit 1
for function in write_boot_status finish_boot_service notify_boot_result wait_for_feedback_user record_pending_stop; do
  body=$(sed -n "/^$function() {/,/^}/p" "$service")
  [ -n "$body" ]
  eval "$body"
done
record() { printf '%s ' "$1" >>"$fixture/actions"; }
log_status() { :; }
awk() {
  case "$*" in
    */proc/uptime) cat "$fixture/ticks" ;;
    *) command awk "$@" ;;
  esac
}
sleep() {
  [ "$1" = 5 ] || exit 1
  ticks=$(cat "$fixture/ticks")
  [ "$ticks" -lt 605 ] || exit 1
  echo "$((ticks + 5))" >"$fixture/ticks"
}
timeout() { shift; "$@"; }
am() {
  case "$1" in
    get-started-user-state) echo RUNNING_UNLOCKED ;;
    broadcast) args="$*"; result=${args#*--es result }; record "feedback:${result%% *}" ;;
    *) exit 1 ;;
  esac
}
target_mount_counts() { echo 1:1; }
target_matches_urv_inode() { return 0; }
root_mount_layout_valid() { return 0; }
mounted_hashes_match() { return 0; }
package_snapshot_matches() { return 0; }
split_set_matches() { return 0; }
zygote_mounts_verified() { [ "$scenario" = healthy ] || [ -f "$fixture/repaired" ]; }
mount_and_verify_zygotes() { record repair; : >"$fixture/repaired"; }
redirect_patched() { record add; return 0; }
nomount_state() { echo owned; }
read_redirect_layout() { if [ "$scenario" = handoff ]; then redirect_layout=0:0; else redirect_layout=1:1; fi; }
complete_verified_mount() { write_boot_status VERIFIED; }
stop_and_wait() {
  [ "$1" = 10 ] || exit 1
  record stop
  [ "$scenario" != handoff ] || return 3
  [ -e "$fixture/repaired" ] || return 0
  [ "$scenario" = recover ] && [ "$(cat "$fixture/ticks")" = 595 ] || return 1
}
child() (
  [ "$1" = "$MODDIR/service.sh" ] && [ "$2" = --urv-recovery-attempt ] && [ "$3" = 600 ] || exit 1
  shift
  # The update lands during the old launcher's first sleep, near its deadline.
  if [ "$(cat "$fixture/ticks")" = 0 ]; then
    echo 585 >"$fixture/ticks"
    echo DEFERRED >"$fixture/boot-result"
    exit 0
  fi
  unset pending_bind_stop original_transaction pending_redirect
  eval "$entry"
  using_nomount=0
  if [ "$scenario" = replaced ] && [ -e "$fixture/repaired" ]; then URV_TRANSACTION_ID=replacement; fi
  original_transaction=${original_transaction:-$URV_TRANSACTION_ID}
  trap finish_boot_service EXIT
  write_boot_status VERIFYING
  if [ "$scenario" = handoff ]; then eval "$redirect"; else eval "$bind"; fi
)
failures=0
check() {
  scenario=$1
  rm -f "$fixture/repaired" "$fixture/boot-result" "$fixture/boot-status"
  : >"$fixture/actions"
  echo 0 >"$fixture/ticks"
  run_boot_recovery
  actual="$(head -n 1 "$fixture/boot-status"):$(head -n 1 "$fixture/boot-result"):$(cat "$fixture/ticks"):$(cat "$fixture/actions")"
  if [ "$actual" = "$2" ]; then
    echo "PASS legacy/$scenario"
  else
    echo "FAIL legacy/$scenario: '$actual', expected '$2'"
    failures=1
  fi
}
check persistent 'DEFERRED:INCOMPLETE_TRANSACTION:600:stop repair stop stop '
check recover 'VERIFIED:VERIFIED:595:stop repair stop stop feedback:VERIFIED '
check replaced 'VERIFIED:VERIFIED:595:stop repair stop feedback:VERIFIED '
check handoff 'DEFERRED:INCOMPLETE_TRANSACTION:590:add stop '
check healthy 'VERIFIED:VERIFIED:590:feedback:VERIFIED '
# The intermediate launcher supplied a retry bit and a pending bind ID. It
# must still get one pass, not a second launcher or a transaction named 1.
rm -f "$fixture/boot-result"
echo 590 >"$fixture/ticks"
(
  set -- --urv-recovery-attempt 600 1 original
  eval "$entry"
  printf '%s\n' "$pending_bind_stop:$original_transaction:$pending_redirect" >"$fixture/arguments"
)
if [ ! -f "$fixture/boot-result" ] && [ "$(cat "$fixture/arguments")" = 'original::' ]; then
  echo 'PASS legacy/retry_bit'
else
  echo 'FAIL legacy/retry_bit: retry arguments did not reach one pass'
  failures=1
fi
[ "$failures" = 0 ]
