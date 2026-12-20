#!/bin/sh
# Run the locked bind branches and their real retry loop with a separate child
# shell per pass. Only the fixture files and the service's arguments survive.
set -eu
service=app/src/main/assets/root/service.sh
fixture="$(mktemp -d)"
trap 'rm -rf "$fixture"' EXIT
for function in run_boot_recovery run_boot_recovery_attempt stop_and_wait record_pending_stop \
    read_redirect_layout root_mount_layout_valid \
    package_snapshot_matches read_apk_paths split_set_matches apk_hash mounted_hashes_match zygote_mounts_verified \
    valid_bind_inode namespace_matches_shadow mount_and_verify_zygotes nomount_state redirect_patched finish_verified_mount \
    complete_verified_mount finish_boot_service; do
  body="$(sed -n "/^$function() {/,/^}/p" "$service" | sed 's|/system/bin/sh |child |')"
  [ -n "$body" ]
  if [ "$function" = stop_and_wait ]; then body="service_$body"; fi
  eval "$body"
done
# Arm the failed read only after the real final stop has returned success.
# Its own target and Zygote checks must still pass first.
post_read=''
stop_and_wait() {
  service_stop_and_wait "$@" || return $?
  case "${3:-}:$scenario:$pass" in
    final:post_stop_*:1|final:pending_post_stop_*:2) post_read=${scenario##*_} ;;
  esac
}
# Use the actual EXIT trap: a Manager scan can acquire the lock immediately.
eval "$(sed -n '/^release_package_lock_after_checkpoint() {/,/^}/p' "$service")"
exit_trap=$(sed -n '/^trap .*finish_boot_service.* EXIT$/p' "$service" | tail -n 1)
[ -n "$exit_trap" ]
arguments="$(sed -n '/^boot_recovery_deadline=/,/^case "$boot_recovery_deadline"/p' "$service")"
bind="$(sed -n '/^read_redirect_layout || exit 0$/,/^stock_hash=/p' "$service" | sed '$d')"
fallback="$(sed -n '/^write_boot_status MOUNTING/,$p' "$service")"
[ -n "$arguments" ] && [ -n "$bind" ] && [ -n "$fallback" ] || exit 1
MODDIR=$fixture
transaction_dir=$fixture
state_file=$fixture/state.env
URV_USER_ID=10
URV_PACKAGE=com.example.app
locked_package=$URV_PACKAGE
URV_STOCK_PATH=/data/app/example/base.apk
URV_PATCHED_PATH=/data/adb/module/patched.apk
URV_PATCHED_SHA256=$(printf '%064d' 1)
URV_STOCK_SHADOW_PATH=/data/adb/module/stock.apk
URV_STOCK_SHADOW_SHA256=$(printf '%064d' 2)
URV_PRESERVE_STOCK=0
URV_TOPOLOGY=SINGLE
URV_STOCK_SPLITS=''
URV_VERSION_NAME=1.0
URV_VERSION_CODE=42
URV_ENABLED=1
expected_path_count=1
log_status() { :; }
record() { printf '%s ' "$1" >>"$fixture/actions"; }
boot_id=test-boot
boot_started_epoch=1
boot_started_uptime=0
for function in acquire_ready_package_lock check_bind_target write_boot_status notify_boot_result wait_for_feedback_user; do
  eval "$(sed -n "/^$function() {/,/^}/p" "$service")"
done
getprop() { echo "$completed"; }
release_package_lock() {
  completed=1
  if [ "$scenario:$pass" = ack_release:1 ] && [ -e "$fixture/repaired" ]; then
    # Natural exit, acknowledgement of the bytes visible at unlock, then relaunch.
    record "unlock:$(head -n 1 "$fixture/boot-status")"
    rm -f "$fixture/survivor"
    cp "$fixture/boot-status" "$fixture/previous"
    cp "$fixture/previous" "$fixture/nomount-stop-ack"
    echo 456 >"$fixture/survivor"
  fi
}
wait_for_package_manager() { return 0; }
acquire_package_lock() {
  case "$scenario:$pass" in
    ack_busy:2) return 1 ;;
    ack_late:2)
      # Manager observed natural exit while this pass was waiting for the lock.
      cmp -s "$fixture/previous" "$fixture/boot-status" || record overwritten
      cp "$fixture/previous" "$fixture/nomount-stop-ack"
      echo 456 >"$fixture/survivor" ;;
  esac
  return 0
}
load_state() { :; }
read_package_state() {
  current_path=$URV_STOCK_PATH
  current_version_name=$URV_VERSION_NAME
  current_version_code=$URV_VERSION_CODE
  current_enabled=$URV_ENABLED
  path_count=1
  split_compatible=1
  installed_users=$URV_USER_ID
}
update_module_info() { :; }
nm_bin=mock_nm
find_nomount() {
  [ -e "$fixture/repaired" ] && [ "$pass" = 1 ] || return 1
  case "$scenario" in rule_probe) return 2 ;; rule_*) return 0 ;; *) return 1 ;; esac
}
mock_nm() {
  [ "$*" = 'rule list' ] || { record unexpected_rule; return 1; }
  case "$scenario" in
    rule_owned) echo "$URV_STOCK_PATH -> $URV_PATCHED_PATH [UID: 0-4294967295 excl 1000]" ;;
    rule_foreign) echo "$URV_STOCK_PATH -> /other/payload.apk" ;;
    rule_read) return 1 ;;
    rule_clear) echo '/unrelated.apk -> /other/payload.apk' ;;
  esac
}
chcon() { :; }
remove_target_mounts() { record detach; }
remove_failed_urv_mounts() { remove_zygote_payload_mounts; record cleanup; }
remove_zygote_payload_mounts() {
  case "$*" in 'preflight rebind') return 0 ;; '') record unmount ;; *) record unexpected_namespace; return 1 ;; esac
}
disable_module() { record disable; }
awk() {
  case "$*" in
    */proc/uptime) echo "$ticks" ;;
    *) command awk "$@" ;;
  esac
}
target_mount_counts() {
  if [ "$group:$pass:${bound:-0}" = fallback:1:0 ]; then echo 0:0; return; fi
  case "$scenario:$pass" in
    exit_gone:1|pending_gone:2) [ ! -e "$fixture/raced" ] || { echo 0:0; return; } ;;
  esac
  if [ "${bound:-0}:$URV_PRESERVE_STOCK" = 1:1 ]; then echo 1:1; return; fi
  case "$scenario:$pass" in
    table:1) echo 1:1; return 1 ;;
    table_bad:1) echo 1:bad; return ;;
    table_changed:1) echo 1:0; return ;;
  esac
  if [ "$URV_PRESERVE_STOCK" = 1 ]; then echo 2:2; else echo 1:1; fi
}
target_matches_urv_inode() { return 0; }
target_payload_layer_counts() {
  [ "$post_read" != layout ] || { record layout; return 1; }
  [ "$scenario:$pass" != clean_retry:1 ] && [ "$scenario:$pass" != blocked_retry:2 ] || return 1
  [ "$scenario:$pass" != layout:1 ] || [ ! -e "$fixture/repaired" ] || return 1
  if [ "$URV_PRESERVE_STOCK" = 1 ]; then echo 1:1; else echo 1:0; fi
}
target_matches_patched_inode() { [ "$scenario:$pass" != inode:1 ] || return 2; }
sha256sum() {
  if [ "$1" = "$state_file" ]; then echo "$URV_PATCHED_SHA256"; return; fi
  if [ "$1" = "$URV_STOCK_SHADOW_PATH" ]; then
    case "$scenario:$pass" in shadow:1) return 1 ;; shadow_changed:1) echo "$URV_PATCHED_SHA256"; return ;; esac
    echo "$URV_STOCK_SHADOW_SHA256"; return
  fi
  [ "$post_read" != hash ] || { record hash; return 1; }
  case "$scenario:$pass" in
    final_hash:1) return 1 ;;
    partial_hash:1) echo "$URV_PATCHED_SHA256"; return 1 ;;
    bad_hash:1) echo malformed; return ;;
    hash_changed:1) echo "$URV_STOCK_SHADOW_SHA256"; return ;;
  esac
  [ "$scenario:$pass" != hash:1 ] || [ ! -e "$fixture/repaired" ] || return 1
  echo "$URV_PATCHED_SHA256"
}
live_zygote_pids() {
  echo 123
  case "$scenario:$pass" in ns_snapshot:1|ack_release:1) [ ! -e "$fixture/repaired" ] || return 2 ;; esac
}
validate_zygote() { return 0; }
namespace_splits_match() { [ "$scenario:$pass" != ns_split:1 ] || return 2; }
namespace_target_clear() { [ "$scenario:$pass" != ns_table:1 ] || return 2; }
namespace_matches_payload() {
  case "$scenario:$pass" in
    exit_private:1|pending_private:2) [ ! -e "$fixture/raced" ] || return 1 ;;
  esac
  [ "$scenario:$pass" != ns_read:1 ] || [ ! -e "$fixture/repaired" ] || return 2
  case "$scenario" in final_*|partial_hash|bad_hash|shadow*) return 0 ;; esac
  [ "$scenario" = healthy ] || [ "$scenario" = clean_retry ] ||
    [ "$group:$completed" = late:0 ] || [ -f "$fixture/repaired" ]
}
mount() {
  # Making the shadow private is a mount command but not a new APK layer.
  [ "$1" != -o ] || bound=$((${bound:-0} + 1))
  record bind
}
nsenter() {
  [ "$3 $4 $5" = 'mount -o bind' ] || return 1
  record repair
  : >"$fixture/repaired"
  : >"$fixture/survivor"
  [ "$scenario" != partial_repair ]
}
installed_user_ids() {
  if [ -e "$fixture/repaired" ]; then stage=after; else stage=before; fi
  [ "$waited" != "$stage" ] || stage=wait_$stage
  if [ "$scenario:$pass" = race_owner:1 ] && [ -e "$fixture/raced" ]; then printf '10\n11\n'; return; fi
  case "$scenario" in
    "${stage}_empty") return 0 ;;
    "${stage}_alternate") echo 11 ;;
    "${stage}_extra") printf '10\n11\n' ;;
    "${stage}_unavailable") echo 10; return 1 ;;
    *) echo 10 ;;
  esac
}
pm() {
  case "$1" in
    path)
      [ "$post_read" != split ] || { record split; return 1; }
      case "$scenario:$pass" in
        exit_move:1|pending_move:2) [ ! -e "$fixture/raced" ] || { echo package:/data/app/new/base.apk; return; } ;;
        exit_read:1|pending_read:2) [ ! -e "$fixture/raced" ] || return 1 ;;
        race_base:1) [ ! -e "$fixture/repaired" ] || { echo package:/data/app/new/base.apk; return; } ;;
        race_retry:2|race_survivor:1) [ ! -e "$fixture/raced" ] || { echo package:/data/app/new/base.apk; return; } ;;
      esac
      [ "$scenario:$pass" != split:1 ] || [ ! -e "$fixture/repaired" ] || return 1
      if [ "${bound:-0}" != 0 ]; then
        [ "$scenario:$pass" != final_split:1 ] || return 1
        [ "$scenario:$pass" != split_changed:1 ] || echo package:/data/app/example/extra.apk
      fi
      echo "package:$URV_STOCK_PATH" ;;
    list)
      case "$scenario:$pass" in
        race_retry:2|race_owner:1) [ ! -e "$fixture/repaired" ] || : >"$fixture/raced" ;;
      esac
      echo "package:$URV_PACKAGE uid:${4}10123" ;;
    *) return 1 ;;
  esac
}
timeout() {
  shift
  if [ "$1" = /system/bin/ps ]; then
    echo '0 init'
    if [ -f "$fixture/survivor" ]; then
      case "$scenario:$pass" in blocked_retry:1|replaced:1|race_retry:1|pending_*:1) return 1 ;; esac
      echo '1010123 custom'
    fi
  else
    "$@"
  fi
}
am() {
  case "$1" in
    get-started-user-state) echo RUNNING_UNLOCKED; return 0 ;;
    broadcast) args="$*"; result=${args#*--es result }; echo "${result%% *}" >>"$fixture/feedback"; return 0 ;;
  esac
  [ "$1 $2" = 'force-stop --user' ] || return 1
  record "stop:$3"
  case "$scenario:$pass" in
    exit_*:1|pending_*:2) [ ! -f "$fixture/survivor" ] || : >"$fixture/raced" ;;
    during_stop:1) echo "$other" >>"$fixture/private" ;;
  esac
  if [ "$scenario:$pass" = race_survivor:1 ] && [ -e "$fixture/survivor" ] && [ ! -e "$fixture/raced" ]; then
    : >"$fixture/raced"
    return 0
  fi
  case "$scenario:$pass" in
    ack_*:1) [ ! -f "$fixture/survivor" ] || echo 123 >"$fixture/survivor" ;;
    persistent:*) ;;
    *) rm -f "$fixture/survivor" ;;
  esac
}
sleep() {
  case "$1" in
    0.2)
      if [ "$scenario:$pass" = race_survivor:1 ] && [ -e "$fixture/survivor" ]; then
        ticks=$((ticks + 1))
      else
        ticks=$((ticks + 15))
      fi
      if [ -f "$fixture/repaired" ]; then waited=after; else waited=before; fi ;;
    5) record retry; ticks=$((ticks + 5)) ;;
    *) exit 1 ;;
  esac
}
child() {
  pass=$((pass + 1))
  [ "$pass" -le 3 ] || exit 1
  : >"$fixture/feedback"
  (
    shift
    unset pending_bind_stop original_transaction pending_redirect
    eval "$arguments"
    eval "$exit_trap"
    boot_lock_held=0
    using_nomount=0
    URV_TRANSACTION_ID=original
    if [ "$scenario:$pass" = replaced:2 ]; then URV_TRANSACTION_ID=new; rm -f "$fixture/survivor"; fi
    original_transaction=${original_transaction:-$URV_TRANSACTION_ID}
    completed=1
    case "$group:$scenario:$pass" in late:*:1|private:late_mixed:1) completed=0 ;; esac
    waited=none
    # Freeze both clocks so a previous stop can have byte-identical diagnostics.
    case "$scenario" in ack_*) date() { echo 42; } ;; esac
    if [ "$scenario:$pass" = ack_read:2 ]; then cmp() { return 2; }; fi
    if [ "$scenario:$pass" = ack_repeat:1 ]; then
      write_boot_status DEFERRED
      cp "$fixture/boot-status" "$fixture/nomount-stop-ack"
    fi
    write_boot_status WAITING_FOR_PACKAGE_MANAGER
    acquire_ready_package_lock || exit 0
    write_boot_status VERIFYING
    eval "$bind"
    eval "$fallback"
  )
  # Inspect every child before the following retry can overwrite its result.
  status=$(head -n 1 "$fixture/boot-status")
  result=$(head -n 1 "$fixture/boot-result")
  [ "$(sed -n '2p' "$fixture/boot-result")" = original ] || record lost_transaction
  feedback=$(cat "$fixture/feedback")
  checkpoint="$status:$result:$feedback"
  if [ "$group" = private ]; then
    record "$checkpoint"
    [ "$(cat "$fixture/root")" = "$root_row" ] || record root_left
  fi
  case "$scenario:$pass" in
    post_stop_*:1|pending_post_stop_*:2)
      wanted='DEFERRED:DEFERRED:'
      # The user relaunches between passes without a Manager acknowledgement.
      [ ! -f "$fixture/survivor" ] || record not_stopped
      echo 456 >"$fixture/survivor" ;;
    *_changed:1) wanted='VERIFY_FAILED:VERIFY_FAILED:VERIFY_FAILED' ;;
    table:1|table_bad:1|inode:1|final_*:1|bad_hash:1|partial_hash:1|shadow:1|ns_*:1|\
    ack_*:1|ack_busy:2|ack_read:2|blocked_retry:1|blocked_retry:2|replaced:1|persistent:*|after_unavailable:*|wait_after_unavailable:*)
      wanted='DEFERRED:BIND_STOP_PENDING:original:' ;;
    exit_*:1|pending_*:1|pending_*:2|split:1|race_retry:1|race_retry:2|race_survivor:1|race_base:1|rule_foreign:1|rule_owned:1|rule_read:1|rule_probe:1)
      wanted='DEFERRED:BIND_STOP_PENDING:original:' ;;
    race_owner:1) wanted='REPAIR_REQUIRED:BIND_STOP_PENDING:original:REPAIR_REQUIRED' ;;
    layout:1|hash:1) wanted='DEFERRED:DEFERRED:' ;;
    after_*|wait_after_*) wanted='REPAIR_REQUIRED:BIND_STOP_PENDING:original:REPAIR_REQUIRED' ;;
    *) wanted=$checkpoint ;;
  esac
  [ "$checkpoint" = "$wanted" ] || record "pass$pass:$checkpoint"
  case "$scenario:$pass" in
    ack_release:1)
      cmp -s "$fixture/previous" "$fixture/boot-status" || record overwritten ;;
    ack_*:1)
      [ "$(cat "$fixture/survivor")" = 123 ] || record missing_survivor
      # Natural exit, then Manager acknowledges the exact observed bytes. A new
      # process on the same transaction must not inherit the previous stop.
      rm -f "$fixture/survivor"
      cp "$fixture/boot-status" "$fixture/previous"
      case "$scenario" in
        ack_late) ;;
        ack_repeat|ack_missing) echo 456 >"$fixture/survivor" ;;
        *)
          cp "$fixture/previous" "$fixture/nomount-stop-ack"
          case "$scenario" in
            ack_stale) sed 's/^updated_epoch_seconds=.*/updated_epoch_seconds=41/' "$fixture/previous" >"$fixture/nomount-stop-ack" ;;
            ack_extra) printf '\n' >>"$fixture/nomount-stop-ack" ;;
          esac
          echo 456 >"$fixture/survivor" ;;
      esac
      if [ "$scenario" = ack_repeat ] && cmp -s "$fixture/previous" "$fixture/nomount-stop-ack"; then record inherited_ack; fi ;;
  esac
  if [ "$result" = VERIFIED ]; then
    [ "$checkpoint" = VERIFIED:VERIFIED:VERIFIED ] || record false_success
    case "$scenario" in
      post_stop_*|pending_post_stop_*)
        [ -f "$fixture/survivor" ] && [ "$(cat "$fixture/survivor")" = 456 ] || record interrupted ;;
      ack_exact|ack_late|ack_busy|ack_read|ack_release)
        [ -f "$fixture/survivor" ] && [ "$(cat "$fixture/survivor")" = 456 ] || record interrupted
        cmp -s "$fixture/previous" "$fixture/nomount-stop-ack" || record changed_ack ;;
      *) [ ! -f "$fixture/survivor" ] || record false_success ;;
    esac
  fi
  # Cap the simulated deadline after the planned number of passes.
  [ "$pass" -lt "$limit" ] || ticks=600
}
failures=0
check() {
  scenario=$1
  limit=$2
  expected=$3
  rm -f "$fixture/repaired" "$fixture/survivor" "$fixture/boot-status" "$fixture/raced" "$fixture/nomount-stop-ack"
  : >"$fixture/actions"
  ticks=0
  pass=0
  run_boot_recovery
  case "$result" in REPAIR_REQUIRED|DEFERRED|BIND_STOP_PENDING:*) status=pending ;; esac
  actual="$pass:$status:$(cat "$fixture/actions")"
  if [ "$actual" = "$expected" ]; then
    echo "PASS $group/$scenario"
  else
    echo "FAIL $group/$scenario: '$actual', expected '$expected'"
    failures=1
  fi
}
for group in early late fallback; do
  prefix='stop:10 '
  if [ "$group" = fallback ]; then
    prefix='stop:10 bind '
    for read in table table_bad inode ns_read ns_snapshot; do check "$read" 2 "2:VERIFIED:${prefix}repair retry stop:10 "; done
    for read in final_hash partial_hash bad_hash final_split; do check "$read" 2 "2:VERIFIED:${prefix}retry stop:10 "; done
    for read in ns_split ns_table; do check "$read" 2 "2:VERIFIED:${prefix}retry stop:10 repair stop:10 "; done
    for mismatch in hash_changed split_changed; do check "$mismatch" 1 "1:VERIFY_FAILED:${prefix}unmount cleanup disable "; done
    check table_changed 1 "1:VERIFY_FAILED:${prefix}repair unmount cleanup disable "
    URV_PRESERVE_STOCK=1
    check shadow 2 "2:VERIFIED:${prefix}bind bind retry stop:10 "
    check shadow_changed 1 "1:VERIFY_FAILED:${prefix}bind bind unmount cleanup disable "
    URV_PRESERVE_STOCK=0
  else
    check healthy 1 '1:VERIFIED:'
    check clean_retry 2 '2:VERIFIED:retry '
    check split 2 "2:VERIFIED:${prefix}repair retry stop:10 "
    for read in layout hash; do check "$read" 2 "2:VERIFIED:${prefix}repair stop:10 retry "; done
  fi
  if [ "$group" = late ]; then check partial_repair 2 '2:VERIFIED:stop:10 repair retry stop:10 '; fi
  # A completed stop must not be repeated just because a later read failed.
  for read in layout split hash; do
    check "post_stop_$read" 2 "2:VERIFIED:${prefix}repair stop:10 $read retry "
    if [ "$group" = early ]; then
      # Fail the first process query after repair. Pass two owes the stop, not pass three.
      check "pending_post_stop_$read" 3 "3:VERIFIED:${prefix}repair retry stop:10 $read retry "
    fi
  done
  # A pending stop can outlive the mutation, or the first ActivityManager attempt.
  for race in race_base race_owner rule_foreign rule_owned rule_read rule_probe; do
    check "$race" 2 "2:VERIFIED:${prefix}repair retry stop:10 "
  done
  check race_retry 3 "3:VERIFIED:${prefix}repair retry retry stop:10 "
  check race_survivor 2 "2:VERIFIED:${prefix}repair stop:10 retry stop:10 "
  check rule_clear 1 "1:VERIFIED:${prefix}repair stop:10 "
  check repair 1 "1:VERIFIED:${prefix}repair stop:10 "
  check blocked_retry 3 "3:VERIFIED:${prefix}repair retry retry stop:10 "
  # Boot is complete. Neither a successful stop nor an idle process listing
  # proves that a bind survived the wait. The next child sees a stable bind.
  for change in move gone read private; do
    if [ "$group" = fallback ] || [ "$change" = private ]; then
      check "exit_$change" 2 "2:VERIFIED:${prefix}repair stop:10 retry stop:10 "
    fi
    if [ "$group" = early ]; then
      check "pending_$change" 3 "3:VERIFIED:${prefix}repair retry stop:10 retry stop:10 "
    fi
  done
  check persistent 2 "2:pending:${prefix}repair stop:10 retry stop:10 "
  check replaced 2 "2:VERIFIED:${prefix}repair retry "
  check ack_release 2 "2:VERIFIED:${prefix}repair unlock:DEFERRED retry "
  for ack in ack_exact ack_late; do check "$ack" 2 "2:VERIFIED:${prefix}repair stop:10 retry "; done
  for ack in ack_busy ack_read; do check "$ack" 3 "3:VERIFIED:${prefix}repair stop:10 retry retry "; done
  for ack in ack_missing ack_stale ack_extra ack_repeat; do
    check "$ack" 2 "2:VERIFIED:${prefix}repair stop:10 retry stop:10 "
  done
  for owner in empty alternate extra unavailable; do
    check "before_$owner" 1 '1:pending:'
    check "wait_before_$owner" 1 '1:pending:stop:10 '
    check "after_$owner" 1 "1:pending:${prefix}repair "
    check "wait_after_$owner" 1 "1:pending:${prefix}repair stop:10 "
  done
done
# A failed fresh bind must not strand a root layer and repeatedly stop the app.
# Keep the service's namespace classifier, cleanup and retry decisions intact.
(
  for function in mountinfo_root_alias known_mount_sources target_matches_urv_inode namespace_mount_ownership namespace_matches_payload \
      namespace_target_clear mount_namespace_id cleanup_namespaces same_zygote_namespace resolve_zygote_stack remove_zygote_payload_mounts \
      remove_nomount_rule prepare_mount_cleanup remove_target_mounts remove_failed_urv_mounts; do
    body=$(sed -n "/^$function() {/,/^}/p" "$service")
    [ -n "$body" ] || exit 1
    eval "$body"
  done
  for function in target_payload_layer_counts target_matches_patched_inode read_bind_payload_inode; do
    body=$(sed -n "/^$function() {/,/^}/p" "$service" | sed 's|/proc/self/mountinfo|"$fixture/root"|')
    [ -n "$body" ] || exit 1
    eval "$body"
  done
  layout=$(sed -n '/^mountinfo_rows=/,/^target_matches_urv_inode() {/p' "$service" |
    sed '$d; s|/proc/self/mountinfo|"$fixture/root"|')
  [ -n "$layout" ] || exit 1
  eval "$layout"
  root_row='1 0 0:1 / / ro - ext4 /dev/dm-1 ro'
  live_zygote_pids() {
    case "$scenario" in existing_*|late_mixed) echo '456 123' ;; *) echo 123 ;; esac
  }
  stat() {
    case "$3" in
      "$URV_STOCK_SHADOW_PATH") echo 1:2 ;;
      "$URV_STOCK_PATH"|"$URV_PATCHED_PATH") echo 1:1 ;;
      *) return 1 ;;
    esac
  }
  readlink() {
    case "$1" in
      /proc/self/ns/mnt) echo 'mnt:[1]' ;;
      /proc/123/ns/mnt) echo 'mnt:[2]' ;;
      /proc/456/ns/mnt) echo 'mnt:[3]' ;;
      *) return 1 ;;
    esac
  }
  nsenter() {
    case "$1" in
      --mount=/proc/123/ns/mnt) table=$fixture/private ;;
      --mount=/proc/456/ns/mnt) table=$fixture/healthy ;;
      *) record unexpected_namespace; return 1 ;;
    esac
    # Boot completion replaces just the second private namespace.
    [ "$completed" = 1 ] || table=$fixture/healthy
    case "$3" in
      awk)
        [ "$7" = /proc/self/mountinfo ] || exit 1
        if [ "$table" = "$fixture/private" ] && [ "${URV_NS_MODE:-}" = cleanup ]; then
          case "$scenario" in foreign|shadow_foreign|mixed|partial|existing_mixed|late_mixed|existing_foreign|existing_partial) record preflight ;; esac
        fi
        command awk "$4" "$5" "$6" "$table" || return 1
        case "$scenario:$table:${URV_NS_MODE:-}" in partial:*/private:cleanup|existing_partial:*/private:cleanup) return 1 ;; esac ;;
      stat)
        # A foreign private bind has a different inode from the patched root.
        if [ "$table" = "$fixture/private" ] && grep -Fxq "$other" "$table"; then echo 2:1; return; fi
        case "$scenario" in shadow_current|shadow_rollback) echo 1:2; return ;; esac
        if [ "$table" = "$fixture/private" ] && [ "$scenario" = existing_shadow ] && [ ! -e "$fixture/repaired" ]; then
          echo 1:2
        else echo 1:1; fi ;;
      sha256sum) echo "$URV_PATCHED_SHA256" ;;
      mount)
        [ "$table" = "$fixture/private" ] || { record wrong_namespace; return 1; }
        case "$4" in
          --make-private) record isolate ;;
          -o) [ "$5 $6 $7" = "bind $URV_PATCHED_PATH $URV_STOCK_PATH" ] || { record wrong_bind; return 1; }
              record repair
              cp "$fixture/healthy" "$table"
              : >"$fixture/repaired"
              : >"$fixture/survivor" ;;
          *) record wrong_bind; return 1 ;;
        esac ;;
      *) record "private:$3"; return 1 ;;
    esac
  }
  mount() {
    [ "$1" != --make-private ] || return 0
    [ "$1 $2" = '-o bind' ] && [ "$4" = "$URV_STOCK_PATH" ] || exit 1
    record bind
    layer_id=$((layer_id + 1))
    echo "$layer_id 1 0:1 $3 $4 ro - ext4 none ro" >>"$fixture/root"
    # Preserve real cleanup coverage for a race *after* the preflight.
    case "$scenario:$3" in
      during_bind:"$URV_PATCHED_PATH"|during_patch:"$URV_PATCHED_PATH") echo "$other" >>"$fixture/private" ;;
    esac
  }
  umount() {
    [ "$*" = "$URV_STOCK_PATH" ] || exit 1
    record detach
    sed '$d' "$fixture/root" >"$fixture/remaining" && mv "$fixture/remaining" "$fixture/root"
  }
  disable_module() { record disable; : >"$MODDIR/disable"; }
  group=private
  other="2 1 0:1 /other.apk $URV_STOCK_PATH ro - ext4 none ro"
  for scenario in foreign shadow_foreign mixed partial during_stop during_bind during_patch; do
    rm -f "$MODDIR/disable"
    layer_id=10
    echo "$root_row" >"$fixture/root"
    echo "$root_row" >"$fixture/private"
    URV_PRESERVE_STOCK=0
    case "$scenario" in
      during_bind) check "$scenario" 3 '1:VERIFY_FAILED:stop:10 bind detach disable VERIFY_FAILED:VERIFY_FAILED:VERIFY_FAILED ' ;;
      during_patch)
        URV_PRESERVE_STOCK=1
        check "$scenario" 3 '1:VERIFY_FAILED:stop:10 bind bind detach detach disable VERIFY_FAILED:VERIFY_FAILED:VERIFY_FAILED ' ;;
      during_stop)
        check "$scenario" 2 '2:pending:stop:10 DEFERRED:DEFERRED: retry DEFERRED:DEFERRED: ' ;;
      *)
        echo "$other" >>"$fixture/private"
        [ "$scenario" != shadow_foreign ] || URV_PRESERVE_STOCK=1
        if [ "$scenario" = mixed ]; then
          echo "3 2 0:1 $URV_PATCHED_PATH $URV_STOCK_PATH ro - ext4 none ro" >>"$fixture/private"
        fi
        blocked='preflight DEFERRED:DEFERRED: '
        check "$scenario" 3 "3:pending:${blocked}retry ${blocked}retry $blocked" ;;
    esac
    grep -Fxq "$other" "$fixture/private" || failures=1
  done
  # A healthy first Zygote cannot authorize repair of a mixed second one.
  # Use the same root and private tables across all child invocations.
  patched="3 2 0:1 $URV_PATCHED_PATH $URV_STOCK_PATH ro - ext4 none ro"
  shadow="2 1 0:1 $URV_STOCK_SHADOW_PATH $URV_STOCK_PATH ro - ext4 none ro"
  for scenario in existing_mixed late_mixed existing_foreign existing_partial existing_clear existing_shadow; do
    rm -f "$MODDIR/disable"
    URV_PRESERVE_STOCK=0
    echo "$root_row" >"$fixture/healthy"
    echo "$root_row" >"$fixture/private"
    case "$scenario" in
      existing_shadow)
        URV_PRESERVE_STOCK=1
        echo "$shadow" >>"$fixture/healthy"
        echo "$shadow" >>"$fixture/private" ;;
      existing_foreign) echo "$other" >>"$fixture/private" ;;
      *_mixed) printf '%s\n' "$other" "$patched" >>"$fixture/private" ;;
    esac
    if [ "$URV_PRESERVE_STOCK" = 1 ]; then echo "$patched"; else echo "3 1 ${patched#* 2 }"; fi >>"$fixture/healthy"
    cp "$fixture/healthy" "$fixture/root"
    cp "$fixture/private" "$fixture/before"
    blocked='preflight DEFERRED:DEFERRED: root_left '
    case "$scenario" in
      existing_clear|existing_shadow)
        isolate=''
        [ "$scenario" != existing_shadow ] || isolate='isolate '
        check "$scenario" 2 "1:VERIFIED:stop:10 ${isolate}repair stop:10 VERIFIED:VERIFIED:VERIFIED root_left "
        cmp -s "$fixture/private" "$fixture/healthy" || failures=1 ;;
      *)
        first=$blocked
        [ "$scenario" != late_mixed ] || first='preflight VERIFIED:DEFERRED: root_left '
        check "$scenario" 3 "3:pending:${first}retry ${blocked}retry $blocked"
        cmp -s "$fixture/private" "$fixture/before" || failures=1 ;;
    esac
    cmp -s "$fixture/root" "$fixture/healthy" || failures=1
  done
  # Cleanup may recognize a rollback or backup layer, but a healthy Zygote
  # needs this transaction's patch and, when requested, its stock shadow.
  group=layout
  completed=1
  pass=1
  rollback="${MODDIR%/*}/.$URV_PACKAGE-revanced.urv-rollback/$URV_PACKAGE-stock.apk"
  backup="/data/adb/urv/transactions/$URV_PACKAGE/backup/module/$URV_PACKAGE-stock.apk"
  for scenario in dual aliases duplicate_patch duplicate_shadow rollback backup plain stale_patch shadow_current shadow_rollback; do
    : >"$fixture/actions"
    echo "$root_row" >"$fixture/private"
    URV_PRESERVE_STOCK=1
    wanted=1
    lower=$URV_STOCK_SHADOW_PATH
    upper=$URV_PATCHED_PATH
    case "$scenario" in
      dual) wanted=0 ;;
      aliases) wanted=0; lower=${lower#/data}; upper=${upper#/data} ;;
      duplicate_patch) lower=$upper ;;
      duplicate_shadow) upper=$lower ;;
      rollback|shadow_rollback) lower=$rollback ;;
      shadow_current) wanted=0 ;;
      backup) lower=${backup#/data} ;;
      plain) URV_PRESERVE_STOCK=0; wanted=0 ;;
      stale_patch) URV_PRESERVE_STOCK=0; upper="/data/adb/revanced/$URV_PACKAGE/$URV_PACKAGE.apk" ;;
    esac
    parent=1
    if [ "$URV_PRESERVE_STOCK" = 1 ]; then
      # MODDIR can contain spaces, encoded by the kernel as \040.
      lower=$(printf '%s\n' "$lower" | sed 's/ /\\040/g')
      printf '2 1 0:1 %s %s ro - ext4 none ro\n' "$lower" "$URV_STOCK_PATH" >>"$fixture/private"
      parent=2
    fi
    status=0
    case "$scenario" in
      shadow_current|shadow_rollback) namespace_matches_shadow 123 || status=$? ;;
      *)
        echo "3 $parent 0:1 $upper $URV_STOCK_PATH ro - ext4 none ro" >>"$fixture/private"
        zygote_mounts_verified || status=$? ;;
    esac
    removable=$(namespace_mount_ownership 123 cleanup) || removable=error
    if [ "$status:$removable" = "$wanted:owned" ] && [ ! -s "$fixture/actions" ]; then
      echo "PASS layout/$scenario"
    else
      echo "FAIL layout/$scenario: got $status:$removable, expected $wanted:owned without mutation"
      failures=1
    fi
  done
  [ "$failures" = 0 ]
) || failures=1
[ "$failures" = 0 ]
