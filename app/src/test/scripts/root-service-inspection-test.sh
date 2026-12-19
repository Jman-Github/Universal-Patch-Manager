#!/bin/sh
# Exercise locked decisions with Android commands replaced by local fixtures.
set -eu
service=app/src/main/assets/root/service.sh
fixture="$(mktemp -d)"
trap 'rm -rf "$fixture"' EXIT
MODDIR="$fixture"
transaction_dir="$fixture"
state_file="$fixture/state.env"
echo original >"$state_file"
for function in nomount_state redirect_handoff_allowed read_redirect_layout root_mount_layout_valid apk_hash mounted_hashes_match \
    read_apk_paths split_set_matches package_snapshot_matches record_pending_stop \
    read_package_state finish_verified_mount complete_verified_mount finish_boot_service \
    live_zygote_pids validate_zygote zygote_mounts_verified valid_bind_inode \
    namespace_matches_payload namespace_matches_shadow namespace_splits_match; do
  body="$(sed -n "/^$function() {/,/^}/p" "$service")"
  [ -n "$body" ]
  eval "$body"
done
cleanup="$(sed -n '/^write_boot_status VERIFYING$/,/^expected_path_count=1$/p' "$service")"
redirect="$(sed -n '/^# Always verify the installed stock file/,/^if \[ "$current_path" = /p' "$service" | sed '$d')"
bind="$(sed -n '/^read_redirect_layout || exit 0$/,/^stock_hash=/p' "$service" | sed '$d')"
stock="$(sed -n '/^stock_hash=/,/^# Manager must be able to detect/p' "$service")"
[ -n "$cleanup" ] && [ -n "$redirect" ] && [ -n "$bind" ] && [ -n "$stock" ] || exit 1
URV_PACKAGE=com.example.app
locked_package=$URV_PACKAGE
URV_TRANSACTION_ID=original
URV_USER_ID=0
URV_STOCK_PATH=/data/app/original/base.apk
moved=/data/app/new/base.apk
URV_PATCHED_PATH=/data/adb/module/app.apk
URV_STOCK_SHADOW_PATH=/data/adb/module/stock.apk
URV_STOCK_SHA256=$(printf '%064d' 1)
URV_PATCHED_SHA256=$(printf '%064d' 2)
URV_STOCK_SHADOW_SHA256=$(printf '%064d' 3)
URV_PREFER_NOMOUNT=1
URV_PRESERVE_STOCK=0
URV_VERSION_NAME=1.0
URV_VERSION_CODE=42
URV_ENABLED=1
URV_TOPOLOGY=SINGLE
URV_STOCK_SPLITS=''
expected_path_count=1
nm_bin=mock_nm
owned="$URV_STOCK_PATH -> $URV_PATCHED_PATH [UID: 0-4294967295 excl 1000]"
foreign="$moved -> /other/payload.apk"
log_status() { :; }
boot_id=test-boot
boot_started_epoch=1
boot_started_uptime=0
for function in check_bind_target write_boot_status notify_boot_result wait_for_feedback_user run_boot_recovery \
    acquire_ready_package_lock wait_for_package_manager; do
  eval "$(sed -n "/^$function() {/,/^}/p" "$service")"
done
record() { printf '%s ' "$1" >>"$fixture/actions"; }
am() {
  case "$1" in
    get-started-user-state) echo RUNNING_UNLOCKED ;;
    broadcast) args="$*"; result=${args#*--es result }; record "broadcast:${result%% *}" ;;
    *) return 1 ;;
  esac
}
stop_and_wait() {
  if [ "$group" = cleanup ] || [ "$group" = user_cleanup ]; then
    [ "$1" = "$installed_users" ] && [ "$2" = cleanup ] || exit 1
  else
    [ "$1" = "$URV_USER_ID" ] && { [ "$#" = 1 ] || [ "$2" = bind ] || [ "$2" = stale ]; } || exit 1
  fi
  record stop
}
remove_target_mounts() { record remove; }
remove_zygote_payload_mounts() { [ "$1" = preflight ]; }
remove_nomount_rule() { record delete; }
mount_and_verify_zygotes() { record repair; }
disable_module() { record disable; }
find_nomount() { return 0; }
timeout() { shift; "$@"; }
mock_nm() {
  [ "$*" = 'rule list' ] || return 1
  case "$scenario" in
    moved_foreign|unknown_foreign|stale_truncated|stale_split|stale_duplicate|stale_reordered|shared_retry|shared_bad)
      echo "$foreign" ;;
    mixed|unknown_mixed|stale_user) printf '%s\n' "$owned" "$foreign" ;;
    unrelated) echo '/unrelated.apk -> /other/payload.apk' ;;
    bind_rule_failed) return 1 ;;
    clear|unknown_clear|stale_clear|stale_error|stale_empty|stale_relative|stale_ambiguous) : ;;
    bind_*) [ "$scenario" != bind_only ] || echo "$owned" ;;
    conflict) echo "$URV_STOCK_PATH -> /other/payload.apk" ;;
    version) [ "$group" = first ] && echo "$owned" || return 1 ;;
    list_failed|path|code|enabled|split_layout) echo "$owned"; return 1 ;;
    stock_failed|stock_partial|stock_blank|stock_invalid|stock_changed|stock_moved|stock_ok|stock_mount_race) : ;;
    stock_rule_race) echo "$owned" ;;
    stock_rule_failure) return 1 ;;
    *) echo "$owned" ;;
  esac
}
awk() {
  case "$*" in
    */proc/uptime) echo 1 ;;
    */proc/self/mountinfo) echo 1 ;;
    *) command awk "$@" ;;
  esac
}
installed_user_ids() {
  [ "$scenario" != bind_owners_failed ] || return 1
  case "$group" in
    cleanup) case "$scenario" in stale_*) echo 10 ;; *) printf '0\n10\n' ;; esac ;;
    *) echo 0 ;;
  esac
}
pm() {
  case "$1" in
    path)
      case "$scenario:$3" in
        stale_*:10) ;;
        stale_*:*) record wrong_owner; return 1 ;;
      esac
      case "$scenario" in
        stale_truncated|shared_bad) echo "package:${moved%k}" ;;
        stale_split) printf 'package:%s\npackage:/data/app/new/split.ap\n' "$moved" ;;
        stale_duplicate) printf 'package:%s\npackage:%s\n' "$moved" "$moved" ;;
        stale_error) printf 'package:%s\nError: unavailable\n' "$moved" ;;
        stale_empty) return 0 ;;
        stale_relative) echo 'package:base.apk' ;;
        stale_ambiguous) printf 'package:/data/app/new/a.apk\npackage:/data/app/new/b.apk\n' ;;
        stale_reordered) printf 'package:/data/app/new/split.apk\npackage:%s\n' "$moved" ;;
        stale_clear) echo "package:$moved" ;;
        shared_retry) [ "$3" = 10 ] || return 1; echo "package:$moved" ;;
        bind_split_*) printf 'package:%s\npackage:/data/app/original/split.apk\n' "$URV_STOCK_PATH" ;;
        unknown_*) echo "package:$URV_STOCK_PATH"; return 1 ;;
        partial_path) echo "package:$moved"; return 1 ;;
        path_truncated|bind_truncated) printf 'package:%s\npackage:\n' "$URV_STOCK_PATH" ;;
        locked_*)
          echo "package:$URV_STOCK_PATH"
          if [ "$boot_lock_held" = 1 ] && [ ! -e "$fixture/seen" ]; then
            : >"$fixture/seen"
            record invalid
            case "$scenario" in
              locked_duplicate) echo "package:$URV_STOCK_PATH" ;;
              locked_error) echo 'Error: incomplete output' ;;
              locked_partial) echo 'package:/data/app/original/split.' ;;
              *) echo 'package:' ;;
            esac
          fi ;;
        moved_*) echo "package:$moved" ;;
        path|mixed|unrelated|stale_user) echo "package:$moved" ;;
        split_*) [ ! -f "$fixture/seen" ] || return 1; : >"$fixture/seen"
                 printf 'package:%s\npackage:/data/app/original/extra.apk\n' "$URV_STOCK_PATH" ;;
        bind_refresh) return 1 ;;
        *) echo "package:$URV_STOCK_PATH" ;;
      esac ;;
    list) case "$scenario" in
            *_enabled_failed) return 1 ;;
            enabled) echo "package:$URV_PACKAGE" ;;
          esac ;;
    *) return 1 ;;
  esac
}
dumpsys() {
  case "$scenario" in
    *_dump_failed) return 1 ;;
    version|version_enabled_failed) echo versionName=2.0 ;;
    *) echo versionName=1.0 ;;
  esac
  if [ "$scenario" = code ]; then echo versionCode=43; else echo versionCode=42; fi
}
target_mount_counts() {
  case "$scenario" in
    counts_failed) echo 1:1; return 1 ;;
    counts_empty) return 0 ;;
    counts_invalid) echo '1:bad' ;;
    counts_impossible) echo 1:2 ;;
    counts_extra) echo 1:0:0 ;;
    bind_only) echo 0:0 ;;
    covered|covered_conflict|covered_dump_failed|bind_*) echo 1:1 ;;
    foreign_layer) echo 1:0 ;;
    stock_mount_race) echo 1:0 ;;
    *) echo 0:0 ;;
  esac
}
target_payload_layer_counts() { [ "$scenario" != bind_layout_failed ] || return 1; echo 1:0; }
target_matches_urv_inode() { return 0; }
target_matches_patched_inode() { return 0; }
pidof() {
  case "$scenario:$1" in
    bind_second_empty:zygote) return 0 ;;
    bind_second_blank:zygote) echo '  ' ;;
    bind_second_error:zygote|bind_drift_error:zygote) echo 'pidof: read failed' >&2; return 1 ;;
    bind_drift_unreadable:zygote) echo 456 ;;
    *:zygote) return 1 ;;
  esac
  [ "$1" = zygote64 ] || return 0
  case "$scenario" in
    bind_pid_failed) return 2 ;;
    bind_pid_empty) return 0 ;;
    bind_pid_partial) echo 123; return 1 ;;
    bind_pid_warning) echo 123; echo 'pidof: incomplete list' >&2 ;;
    bind_pid_malformed) echo '123 bad' ;;
    bind_pid_invalid) echo '123 456' ;;
    bind_pid_churn|bind_drift_churn)
      if [ -e "$fixture/seen" ]; then echo 456; else echo 123; : >"$fixture/seen"; fi ;;
    *) echo 123 ;;
  esac
}
cat() {
  case "$1" in
    /proc/*/cmdline)
      case "$scenario:$1" in
        bind_pid_invalid:/proc/456/*) return 1 ;;
        bind_pid_reused:*) [ ! -e "$fixture/seen" ] || return 1; : >"$fixture/seen" ;;
      esac
      echo zygote64 ;;
    *) command cat "$@" ;;
  esac
}
namespace_mount_ownership() { echo 1:1; }
stat() {
  case "$scenario:$3" in
    bind_bad_source:"$URV_PATCHED_PATH"|bind_split_source:*/split.apk|bad_source:"$URV_STOCK_SHADOW_PATH") echo 1: ;;
    *) echo 1:1 ;;
  esac
}
nsenter() {
  case "$3" in
    stat) [ "$scenario:$1" != 'bind_drift_unreadable:--mount=/proc/456/ns/mnt' ] || return 1
      case "$scenario:$6" in
        bind_bad_target:"$URV_STOCK_PATH"|bind_split_target:*/split.apk|bad_target:"$URV_STOCK_PATH") echo 1: ;;
        bind_drift*:*|bind_split_drift:*/split.apk|drift:*) echo 1:2 ;;
        *) echo 1:1 ;;
      esac ;;
    sha256sum) [ "$scenario" != bind_namespace_hash ] || return 1; echo "$URV_PATCHED_SHA256" ;;
    *) return 1 ;;
  esac
}
sha256sum() {
  case "$1" in
    "$state_file")
      case "$scenario" in
        state_failed) return 1 ;;
        state_blank) return 0 ;;
        state_invalid) echo bad; return 0 ;;
      esac
      echo "$URV_STOCK_SHA256"
      case "$scenario:$released" in state_partial:*|state_final_partial:1) return 1 ;; esac ;;
    /data/app/original/split.apk) echo "$URV_STOCK_SHA256" ;;
    "$URV_PATCHED_PATH") echo "$URV_PATCHED_SHA256" ;;
    "$URV_STOCK_SHADOW_PATH")
      case "$scenario" in
        redirect_shadow_failed) echo "$URV_STOCK_SHADOW_SHA256"; return 1 ;;
        redirect_shadow_changed) echo "$URV_STOCK_SHA256" ;;
        *) echo "$URV_STOCK_SHADOW_SHA256" ;;
      esac ;;
    "$URV_STOCK_PATH")
      case "$scenario" in
        redirect_hash_failed) return 1 ;;
        redirect_hash_changed) echo "$URV_STOCK_SHA256" ;;
        stock_failed|stock_moved|bind_hash) return 1 ;;
        bind_changed) echo "$URV_STOCK_SHA256" ;;
        stock_partial) echo "$URV_STOCK_SHA256"; return 1 ;;
        stock_blank) return 0 ;;
        stock_invalid) echo 1234 ;;
        stock_ok) echo "$URV_STOCK_SHA256" ;;
        bind_refresh_hash) [ ! -f "$fixture/seen" ] || return 1; : >"$fixture/seen"; echo "$URV_PATCHED_SHA256" ;;
        *) echo "$URV_PATCHED_SHA256" ;;
      esac ;;
    *) return 1 ;;
  esac
}
getprop() { echo "$released"; }
release_package_lock() { released=1; }
acquire_package_lock() { [ "$scenario" != busy ]; }
load_state() {
  [ "$scenario" != reload_failed ] || return 1
  [ "$scenario" != superseded ] || URV_TRANSACTION_ID=replacement
  if [ "$group" = first ] && [ "$scenario" != original ]; then
    [ "$boot_lock_held" = 1 ] || exit 1
    URV_TRANSACTION_ID=replacement
    [ "$scenario" != bind_only ] || URV_PREFER_NOMOUNT=0
  fi
}
update_module_info() { record "method:$3:$boot_lock_held:$released"; return 1; }
failures=0
check() {
  actual="$(head -n 1 "$fixture/boot-status"):$(head -n 1 "$fixture/boot-result"):$(cat "$fixture/actions")"
  transaction=original
  if [ "$group" = first ] && [ "$scenario" != original ]; then transaction=replacement; fi
  case "$scenario" in outer_replacement|startup_replacement) transaction=replacement ;; esac
  if [ "$actual" != "$1" ] || ! grep -Fxq "transaction_id=$transaction" "$fixture/boot-status"; then
    echo "FAIL $group/$scenario: '$actual', expected '$1'"
    failures=1
  else
    echo "PASS $group/$scenario"
  fi
}
reset_case() {
  : >"$fixture/actions"
  rm -f "$fixture/seen" "$fixture/boot-result"
  write_boot_status VERIFYING
  using_nomount=0
  boot_lock_held=1
  released=0
  current_path="$URV_STOCK_PATH"
  current_version_name=$URV_VERSION_NAME
  current_version_code=$URV_VERSION_CODE
  current_enabled=1
  path_count=1
  split_compatible=1
}
# Both users share a clear root. Only the second Zygote sees this bind.
(
  group=private_cleanup
  eval "$(sed -n '/^same_zygote_namespace() {/,/^remove_zygote_payload_mounts() {/p' "$service" | sed '$d')"
  for function in mountinfo_root_alias known_mount_sources target_matches_urv_inode namespace_mount_ownership \
      mount_namespace_id cleanup_namespaces remove_zygote_payload_mounts \
      prepare_mount_cleanup remove_target_mounts stop_and_wait; do
    body=$(sed -n "/^$function() {/,/^}/p" "$service")
    [ -n "$body" ] || exit 1
    eval "$body"
  done
  eval "$(sed -n '/^mountinfo_rows=/,/^target_mount_counts() {/p' "$service" | sed '$d')"
  root_row='1 0 0:1 / / ro - ext4 /dev/dm-1 ro'
  URV_PATCHED_PATH=$fixture/payload
  : >"$URV_PATCHED_PATH"
  find_nomount() { return 1; }
  remove_nomount_rule() { return 0; }
  umount() { record root_detach; return 1; }
  installed_user_ids() { printf '0\n10\n'; }
  pm() { echo "package:$URV_PACKAGE uid:$((100000 * $4 + 10123))"; }
  timeout() { shift; if [ "$1" = /system/bin/ps ]; then echo '0 init'; else "$@"; fi; }
  am() {
    case "$1" in
      force-stop) record "stop:$3" ;;
      get-started-user-state) echo RUNNING_UNLOCKED ;;
      broadcast) record "broadcast:$boot_status" ;;
      *) record unexpected; return 1 ;;
    esac
  }
  sleep() { [ "$1" = 0.2 ] || exit 1; }
  live_zygote_pids() { echo '123 456'; }
  validate_zygote() { [ "$1" = 123 ] || [ "$1" = 456 ]; }
  readlink() {
    case "$1" in
      /proc/456/ns/mnt) if [ -f "$fixture/switched" ]; then echo 'mnt:[3]'; else echo 'mnt:[2]'; fi ;;
      *) echo 'mnt:[1]' ;;
    esac
  }
  stat() {
    [ "$3" = "$URV_PATCHED_PATH" ] || { record wrong_source; return 1; }
    case "$scenario" in
      source_partial) echo 1:2; return 1 ;;
      source_bad) echo 1: ;;
      *) echo 1:2 ;;
    esac
  }
  nsenter() {
    [ "$1 $2" = '--mount=/proc/456/ns/mnt --' ] || { record wrong_namespace; return 1; }
    case "$3" in
      awk) [ "$7" = /proc/self/mountinfo ] || exit 1
           command awk "$4" "$5" "$6" "$fixture/private" ;;
      stat)
        [ "$4 $5 $6" = "-c %d:%i $URV_STOCK_PATH" ] || { record wrong_target; return 1; }
        case "$scenario" in
          foreign) echo 2:2 ;;
          target_partial) echo 1:2; return 1 ;;
          target_bad) echo 1: ;;
          switched) : >"$fixture/switched"; echo 1:2 ;;
          lazy) [ ! -e "$fixture/raced" ] || return 1; echo 1:2 ;;
          *) echo 1:2 ;;
        esac ;;
      umount)
        [ "$#" = 4 ] && [ "$4" = "$URV_STOCK_PATH" ] || { record unsafe_detach; return 1; }
        record private_detach
        if [ "$scenario" = lazy ]; then : >"$fixture/raced"; return 1; fi
        echo "$root_row" >"$fixture/private" ;;
      *) record unexpected_namespace; return 1 ;;
    esac
  }
  for scenario in alias foreign mixed stack source_partial source_bad source_directory target_partial target_bad switched lazy; do
    reset_case
    URV_PATCHED_PATH=$fixture/payload
    [ "$scenario" != source_directory ] || URV_PATCHED_PATH=$fixture
    rm -f "$fixture/switched" "$fixture/raced"
    printf '%s\n' "$root_row" "3 1 0:1 /other.apk $URV_STOCK_PATH ro - ext4 none ro" >"$fixture/private"
    case "$scenario" in
      mixed) echo "4 3 0:1 /adb/revanced/$URV_PACKAGE/$URV_PACKAGE.apk $URV_STOCK_PATH ro - ext4 none ro" >>"$fixture/private" ;;
      stack) echo "4 3 0:1 /another.apk $URV_STOCK_PATH ro - ext4 none ro" >>"$fixture/private" ;;
    esac
    cp "$fixture/private" "$fixture/before"
    ( trap finish_boot_service EXIT; installed_users=$(installed_user_ids); eval "$cleanup"; exit 1 ) || exit 1
    if [ "$scenario" = alias ]; then
      [ "$(cat "$fixture/private")" = "$root_row" ] || record stale_bind
    else
      cmp -s "$fixture/before" "$fixture/private" || record changed_stack
    fi
    case "$scenario" in
      alias) check 'REPATCH_REQUIRED:REPATCH_REQUIRED:stop:0 stop:10 private_detach disable broadcast:REPATCH_REQUIRED ' ;;
      foreign) check 'REPATCH_REQUIRED:REPATCH_REQUIRED:stop:0 stop:10 disable broadcast:REPATCH_REQUIRED ' ;;
      lazy) check 'DEFERRED:DEFERRED:stop:0 stop:10 private_detach ' ;;
      *) check 'DEFERRED:DEFERRED:' ;;
    esac
  done
  [ "$failures" = 0 ]
) || failures=1

# Manager can restore the same transaction and acknowledge the checkpoint
# while the service waits. Activation alone never establishes process exit.
(
  group=handoff
  original_transaction=$URV_TRANSACTION_ID
  ack=$fixture/nomount-stop-ack
  activation=$fixture/nomount-activation
  manager_restore() {
    case "$scenario" in
      previous_boot|other_transaction)
        if [ "$scenario" = previous_boot ]; then old='s/^boot_id=.*/boot_id=previous/'
        else old='s/^transaction_id=.*/transaction_id=other/'; fi
        sed "$old" "$fixture/boot-status" >"$fixture/old" && mv "$fixture/old" "$fixture/boot-status" || exit 1 ;;
    esac
    cp "$fixture/boot-status" "$fixture/observed" || exit 1
    case "$scenario" in
      incomplete) ;;
      stale) sed 's/^updated_epoch_seconds=.*/updated_epoch_seconds=0/' "$fixture/observed" >"$ack" ;;
      *) cp "$fixture/observed" "$ack" || exit 1 ;;
    esac
    [ "$scenario" = remount ] || printf 'boot_id=%s\ntransaction_id=%s\n' "$boot_id" "$URV_TRANSACTION_ID" >"$activation"
  }
  acquire_package_lock() {
    [ -e "$fixture/observed" ] || manager_restore
  }
  installed_user_ids() {
    echo 0
    if [ "$boot_lock_held" = 1 ]; then
      case "$scenario" in
        extra_owner) echo 10 ;;
        retry) if [ ! -e "$fixture/seen" ]; then : >"$fixture/seen"; return 1; fi ;;
      esac
    fi
    return 0
  }
  sleep() { [ "$1" = 1 ] || exit 1; record retry; }
  stop_and_wait() { record "stop:$2"; }
  for scenario in locked waiting retry incomplete stale previous_boot other_transaction extra_owner remount; do
    rm -f "$ack" "$activation" "$fixture/observed"
    reset_case
    (
      boot_lock_held=0
      released=1
      write_boot_status WAITING_FOR_PACKAGE_MANAGER || exit 1
      trap 'boot_lock_held=0; finish_boot_service' EXIT
      [ "$scenario" != waiting ] || manager_restore
      acquire_ready_package_lock || exit 1
      eval "$cleanup"
      eval "$redirect"
      [ "$scenario" = remount ] || exit 1
      write_boot_status MOUNTING || exit 1
      [ ! -e "$ack" ] || record inherited_ack
      record_pending_stop 3
    ) || exit 1
    case "$scenario" in
      locked|waiting|retry)
        cmp -s "$fixture/observed" "$fixture/boot-status" && cmp -s "$fixture/observed" "$ack" || record lost_ack ;;
      *) if cmp -s "$fixture/boot-status" "$ack"; then record false_ack; fi ;;
    esac
    case "$scenario" in
      locked) check 'WAITING_FOR_LOCK:NOMOUNT_HANDOFF:' ;;
      waiting) check 'WAITING_FOR_PACKAGE_MANAGER:NOMOUNT_HANDOFF:' ;;
      retry) check 'WAITING_FOR_LOCK:NOMOUNT_HANDOFF:retry ' ;;
      incomplete|stale|previous_boot|other_transaction)
        if ! grep -Fxq "boot_id=$boot_id" "$fixture/boot-status"; then record wrong_boot; fi
        check 'DEFERRED:NOMOUNT_HANDOFF:' ;;
      extra_owner) check 'REPATCH_REQUIRED:REPATCH_REQUIRED:stop:cleanup remove disable broadcast:REPATCH_REQUIRED ' ;;
      remount) check 'DEFERRED:DEFERRED:stop:stale delete ' ;;
    esac
  done
  rm -f "$ack" "$activation" "$fixture/observed"
  [ "$failures" = 0 ]
) || failures=1

# Carry only the launcher's arguments and fixture files between locked passes.
# Exercise the actual cleanup preflight, stop, rule parser and feedback filter.
(
  group=locked_retry
  # Feed the real root reader a disposable mount table. Both Zygotes share it.
  root_reader=$(sed -n '/^mountinfo_rows=/,/^target_matches_urv_inode() {/p' "$service" |
    sed '$d; s|/proc/self/mountinfo|"$fixture/root"|')
  [ -n "$root_reader" ] || exit 1
  for function in mountinfo_root_alias known_mount_sources \
      mount_namespace_id cleanup_namespaces same_zygote_namespace \
      stop_and_wait remove_nomount_rule prepare_mount_cleanup remove_target_mounts remove_failed_urv_mounts redirect_patched; do
    body=$(sed -n "/^$function() {/,/^}/p" "$service")
    [ -n "$body" ] || exit 1
    eval "$body"
  done
  inode_reader=$(sed -n '/^target_matches_urv_inode() {/,/^}/p' "$service")
  [ -n "$inode_reader" ] || exit 1
  shared_ns=$(sed -n '/^remove_zygote_payload_mounts() {/,/^}/p' "$service")
  [ -n "$shared_ns" ] || exit 1
  root_row='1 0 0:1 / / ro - ext4 /dev/dm-1 ro'
  root_fixture() {
    eval "$root_reader"
    eval "$shared_ns"
    eval "$inode_reader"
    live_zygote_pids() { echo '123 456'; }
    validate_zygote() { [ "$1" = 123 ] || [ "$1" = 456 ]; }
    readlink() { echo 'mnt:[1]'; }
    nsenter() { record unexpected_namespace; return 1; }
    URV_PATCHED_PATH=$fixture/payload
    : >"$URV_PATCHED_PATH"
    owned="$URV_STOCK_PATH -> $URV_PATCHED_PATH [UID: 0-4294967295 excl 1000]"
    stat() {
      case "$scenario:$3" in
        shared_root_alias:*|*:"$URV_STOCK_PATH") echo 1:1 ;;
        *) echo 1:2 ;;
      esac
    }
    umount() {
      [ "$*" = "$URV_STOCK_PATH" ] || exit 1
      record detach
      echo "$root_row" >"$fixture/root"
    }
    if [ "$pass" = 1 ]; then
      echo "$root_row" >"$fixture/root"
      case "$scenario" in
        *_changed) ;;
        shared_root_owned) echo "$owned_row" >>"$fixture/root" ;;
        shared_root_foreign|shared_root_alias) echo "$other_row" >>"$fixture/root" ;;
        *) cp "$fixture/mixed" "$fixture/root" ;;
      esac
      case "$scenario" in
        *_changed) counts=0:0 ;;
        shared_root_alias|shared_root_foreign) counts=1:0 ;;
        shared_root_owned) counts=1:1 ;;
        *) counts=2:1 ;;
      esac
      [ "$(target_mount_counts)" = "$counts" ] || record bad_fixture
    elif [ "$scenario" = shared_root_healed ]; then
      printf '%s\n' "$root_row" "$owned_row" >"$fixture/root"
    fi
  }
  owned_row="2 1 0:1 /adb/urv/transactions/$URV_PACKAGE/backup/module/$URV_PACKAGE.apk $URV_STOCK_PATH ro - ext4 none ro"
  other_row="3 1 0:1 /other.apk $URV_STOCK_PATH ro - ext4 none ro"
  printf '%s\n' "$root_row" "$other_row" "4 3 ${owned_row#* 1 }" >"$fixture/mixed"
  fresh=$(sed -n '/^if redirect_patched; then$/,$p' "$service")
  [ -n "$fresh" ] || exit 1
  # A failed in-place repair can drop through to stock verification and a new mount.
  stock_read=$(sed -n '/^stock_hash=/,/^# An empty digest/p' "$service")
  mount_start=$(sed -n '/^# Do not repair a payload/,/^if redirect_patched; then/p' "$service" | sed '$d')
  [ -n "$stock_read" ] && [ -n "$mount_start" ] || exit 1
  repair_module_payloads() { return 0; }
  chcon() { :; }
  nomount_scope=scope
  log=$fixture/log
  live_zygote_pids() { echo 123; }
  acquire_package_lock() { record lock; }
  disable_module() { record disable; : >"$MODDIR/disable"; }
  installed_user_ids() {
    case "$scenario:$pass:$phase" in
      shared_owner_changed:*:cleanup) echo 0; [ -e "$fixture/raced" ] || echo 10 ;;
      shared_reverted:1:cleanup) echo 0 ;;
      shared_wait:1:cleanup) echo 0; [ "$waited" = 1 ] || echo 10 ;;
      shared_*) printf '0\n10\n' ;;
      removed_*) echo 10 ;;
      *) echo 0 ;;
    esac
  }
  pm() {
    case "$1:$2:${5:-}" in
      list:packages:-U)
        if [ "$scenario:$pass:$4" = shared_uid_conflict:1:10 ]; then : >"$fixture/raced"; fi
        if [ "$pass:$4" = 1:10 ]; then
          case "$scenario" in *_uid) record uid_failed; return 1 ;; esac
        fi
        echo "package:$URV_PACKAGE uid:$((100000 * $4 + 10123))" ;;
      path:*)
        case "$scenario:$pass:$phase" in
          removed_unknown:*) return 1 ;;
          shared_path_unreadable:*) [ ! -e "$fixture/raced" ] || return 1; echo "package:$moved" ;;
          shared_new_path:*)
            if [ -e "$fixture/raced" ]; then echo "package:$moved"; else echo "package:$URV_STOCK_PATH"; fi ;;
          exit_*:*)
            # Only move after the first force-stop. The process list is now idle.
            if [ -e "$fixture/raced" ]; then
              case "$scenario:$pass" in *_failed:1) return 1 ;; esac
              echo "package:$moved"
            else echo "package:$URV_STOCK_PATH"; fi ;;
          move_fresh:1:refresh|move_shadow:1:refresh)
            if [ -e "$fixture/bound" ]; then echo "package:$moved"; else echo "package:$URV_STOCK_PATH"; fi ;;
          shared_uid_conflict:*|removed_ps_conflict:*|shared_race:*|shared_unreadable:*|*_retry_*:*|removed_race:*|removed_unreadable:*|shared_confirm:*|removed_moved_ok:*|single_*:*) echo "package:$moved" ;;
          removed_config:1:*) echo 'package:/data/app/new/base.config.apk' ;;
          shared_feature:1:*) echo 'package:/mnt/expand/vol/app/new/feature.apk' ;;
          removed_config:*|shared_feature:*) echo "package:$moved" ;;
          move_repair:1:refresh|move_fallback:1:refresh|move_partial:1:refresh|\
          move_fallback_failed:1:refresh|move_patch_failed:1:refresh|move_isolate_failed:1:refresh)
            if [ -e "$fixture/repaired" ]; then echo "package:$moved"; else echo "package:$URV_STOCK_PATH"; fi ;;
          move_*:1:refresh|move_*:2:*) echo "package:$moved" ;;
          split_*:1:refresh|split_*:2:*) printf 'package:%s\npackage:/data/app/original/extra.apk\n' "$URV_STOCK_PATH" ;;
          *) echo "package:$URV_STOCK_PATH" ;;
        esac ;;
      list:packages:*) : ;;
      *) return 1 ;;
    esac
  }
  timeout() {
    shift
    if [ "$1" = /system/bin/ps ]; then
      echo 'UID ARGS'
      if [ "$scenario:$pass" = removed_ps_conflict:1 ]; then : >"$fixture/raced"; fi
      case "$scenario:$pass:$waited" in
        *_ps:1:0|*_after:1:1) record header; return 0 ;;
        *_retry_*:1:1|*_survivor:1:*) echo '1010123 custom' ;;
      esac
      echo '0 init'
    else
      "$@"
    fi
  }
  am() {
    case "$1" in
      force-stop)
        record "stop:$3"
        # The other manager claims the new target while the app is stopping.
        case "$scenario:$3" in
          shared_retry_race:0|shared_retry_unreadable:0) ;;
          exit_*_move:*|exit_*_failed:*) : >"$fixture/raced" ;;
          *_race:*|*_unreadable:*|removed_unknown:*|shared_new_path:*|shared_owner_changed:*) : >"$fixture/raced" ;;
          *_root_changed:*) cp "$fixture/mixed" "$fixture/root" ;;
        esac ;;
      get-started-user-state) echo RUNNING_UNLOCKED ;;
      broadcast) args="$*"; result=${args#*--es result }; record "broadcast:${result%% *}" ;;
      *) return 1 ;;
    esac
  }
  awk() { case "$*" in */proc/uptime) echo "$ticks" ;; *) command awk "$@" ;; esac; }
  sleep() {
    case "$1" in
      0.2)
        case "$scenario:$waited" in
          *_retry_*:0) waited=1; ticks=$((ticks + 1)) ;;
          *_retry_*:1) waited=2; ticks=$((ticks + 15)) ;;
          *) waited=1; ticks=$((ticks + 15)) ;;
        esac ;;
      5) record retry ;;
      *) exit 1 ;;
    esac
  }
  mock_nm() {
    case "$*" in
      'rule add '*) record add; : >"$fixture/rule" ;;
      'rule del '*)
        case "$scenario:$pass" in *_delete:1) record delete_failed; return 1 ;; esac
        record delete; rm -f "$fixture/rule"
        if [ "$scenario" = shared_confirm ]; then : >"$fixture/raced"; fi ;;
      'rule list')
        if [ -e "$fixture/rule" ]; then echo "$owned"; fi
        if [ -e "$fixture/raced" ]; then
          case "$scenario:$pass" in
            shared_path_unreadable:1) return 0 ;;
            *_unreadable:1) record unreadable; return 1 ;;
            shared_owner_changed:*) return 0 ;;
          esac
          echo "$foreign"
        fi
        case "$scenario:$pass" in
          move_unknown:2) record unreadable; return 1 ;;
          move_clear:*) : ;;
          move_*:*|removed_config:*|shared_feature:*) echo "$foreign" ;;
          hash_foreign:2) echo "$URV_STOCK_PATH -> /other/payload.apk" ;;
        esac ;;
      *) record unexpected; return 1 ;;
    esac
  }
  target_mount_counts() {
    case "$scenario:$pass:$phase" in
      *_table:1:refresh|hash_foreign:1:refresh|hash_recovered:1:refresh)
        if [ -e "$fixture/seen" ]; then record table_failed; return 1; fi
        : >"$fixture/seen" ;;
      unknown_layout:1:refresh) record table_failed; return 1 ;;
    esac
    if [ -e "$fixture/bound" ]; then echo 1:1; else echo 0:0; fi
  }
  remove_zygote_payload_mounts() {
    case "$scenario:$pass:${1:-}" in
      *_namespace:1:preflight) record namespace_failed; return 1 ;;
    esac
    return 0
  }
  sha256sum() {
    case "$scenario:$pass:$phase" in
      *_partial:1:refresh)
        if [ -f "$fixture/bound" ]; then echo "$URV_PATCHED_SHA256"; else echo "$URV_STOCK_SHA256"; fi ;;
      exit_bind_*:1:refresh|hash_*:1:refresh|hash_table:2:*|hash_namespace:2:*|hash_delete:2:*) echo "$URV_STOCK_SHA256" ;;
      *) echo "$URV_PATCHED_SHA256" ;;
    esac
  }
  umount() { record detach; rm -f "$fixture/bound"; }
  mount() {
    case "$scenario:$1" in
      move_isolate_failed:--make-private) return 1 ;;
      move_isolate_failed:-o)
        if [ "$2" = private ]; then record isolate_failed; : >"$fixture/repaired"; return 1; fi ;;
      move_shadow:--make-private|move_patch_failed:--make-private) return 0 ;;
      move_patch_failed:-o)
        if [ "$3" = "$URV_PATCHED_PATH" ]; then record patch_failed; : >"$fixture/repaired"; return 1; fi ;;
    esac
    record bind
    : >"$fixture/bound"
  }
  zygote_mounts_verified() { case "$scenario:$pass" in move_drift:1|move_repair:1|*_partial:1) return 1 ;; esac; }
  mount_and_verify_zygotes() {
    record repair
    : >"$fixture/repaired"
    case "$scenario" in *_partial|*_fallback_failed) return 1 ;; esac
  }
  complete_verified_mount() { write_boot_status VERIFIED; }
  run_boot_recovery_attempt() {
    pass=$((pass + 1))
    [ "$pass" -le 2 ] || exit 1
    (
      trap finish_boot_service EXIT
      boot_lock_held=0
      released=1
      waited=0
      original_transaction=${original_transaction:-original}
      phase=initial
      case "$scenario" in *_root_*) root_fixture ;; esac
      acquire_ready_package_lock || exit 1
      phase=cleanup
      eval "$cleanup"
      eval "$redirect"
      phase=refresh
      if [ "$pass" = 1 ]; then
        case "$scenario" in
          single_race|exit_rule_*) : ;;
          exit_bind_*) eval "$bind" ;;
          *_partial) eval "$bind"; eval "$stock_read"; eval "$mount_start" ;;
          move_bind|move_clear|move_unknown|move_drift|move_repair|single_bind_race) eval "$bind" ;;
          *)
            case "$scenario" in
              move_prebind|move_fresh|move_fallback|*_fallback_failed) URV_PREFER_NOMOUNT=0 ;;
              move_shadow|move_patch_failed|move_isolate_failed) URV_PREFER_NOMOUNT=0; URV_PRESERVE_STOCK=1 ;;
            esac
            write_boot_status MOUNTING
            eval "$fresh" ;;
        esac
      fi
      # No new redirect or bind is needed to observe the fallback stop.
      record proceed
    )
    if [ "$pass" = 1 ]; then
      record "$(head -n 1 "$fixture/boot-status"):$(head -n 1 "$fixture/boot-result")"
    else
      ticks=600
    fi
  }
  for scenario in shared_uid_conflict removed_ps_conflict shared_uid removed_uid shared_ps removed_ps shared_after removed_after shared_survivor \
      shared_root_mixed shared_root_owned shared_root_alias shared_root_foreign shared_root_healed single_root_mixed \
      shared_root_changed removed_root_changed single_root_changed shared_owner_changed shared_new_path shared_unreadable \
      shared_retry_race removed_retry_race single_retry_race shared_retry_ok shared_retry_unreadable shared_path_unreadable \
      shared_race removed_race removed_unreadable removed_unknown shared_confirm removed_moved_ok single_race single_bind_race \
      exit_rule_move exit_bind_move exit_rule_failed exit_bind_failed exit_rule_stable exit_bind_stable \
      shared_reverted shared_wait shared_delete shared_ok removed_ok removed_config shared_feature move_bind move_unknown move_clear \
      move_prebind move_shadow move_fallback_failed stable_fallback_failed move_patch_failed move_isolate_failed \
      move_drift move_repair move_fresh move_fallback move_partial stable_partial move_redirect split_table hash_table split_namespace hash_namespace hash_foreign \
      hash_delete hash_recovered unknown_layout healthy; do
    ticks=0
    reset_case
    pass=0
    rm -f "$fixture/rule" "$fixture/bound" "$fixture/disable" "$fixture/repaired" "$fixture/raced"
    case "$scenario" in
      shared_root_*) ;;
      shared_*|removed_*|single_race|single_retry_race|single_root_mixed|single_root_changed) : >"$fixture/rule" ;;
      exit_rule_*) : >"$fixture/rule" ;;
      single_bind_race|exit_bind_*) : >"$fixture/bound" ;;
      move_bind|move_clear|move_unknown|move_drift|move_repair|*_partial) : >"$fixture/bound" ;;
    esac
    run_boot_recovery
    retry='DEFERRED:DEFERRED retry lock '
    conflict='REPAIR_REQUIRED:REPAIR_REQUIRED:'
    clean='REPATCH_REQUIRED:REPATCH_REQUIRED:lock '
    conflict_retry='broadcast:REPAIR_REQUIRED REPAIR_REQUIRED:REPAIR_REQUIRED retry lock broadcast:REPAIR_REQUIRED '
    case "$scenario" in
      *_root_mixed|*_root_changed)
        cmp -s "$fixture/mixed" "$fixture/root" || record changed_stack
        case "$scenario" in shared_*) ;; *) [ -f "$fixture/rule" ] || record lost_rule ;; esac ;;
      shared_root_foreign)
        printf '%s\n' "$root_row" "$other_row" | cmp -s - "$fixture/root" || record changed_stack ;;
      shared_root_*) [ "$(cat "$fixture/root")" = "$root_row" ] || record stale_stack ;;
      shared_uid_conflict|removed_ps_conflict|shared_race|removed_race|*_unreadable|removed_unknown|single_race|*_retry_race|shared_new_path|shared_owner_changed)
        [ -f "$fixture/rule" ] || record lost_rule ;;
      exit_rule_move|exit_rule_failed) [ -f "$fixture/rule" ] || record lost_rule ;;
      single_bind_race|exit_bind_move|exit_bind_failed) [ -f "$fixture/bound" ] || record lost_bind ;;
    esac
    case "$scenario" in
      *_root_mixed|shared_root_foreign) check "DEFERRED:DEFERRED:lock $retry" ;;
      shared_root_owned|shared_root_alias)
        check "${clean}stop:0 stop:10 detach disable broadcast:REPATCH_REQUIRED REPATCH_REQUIRED:REPATCH_REQUIRED " ;;
      shared_root_healed) check "${clean}${retry}stop:0 stop:10 detach disable broadcast:REPATCH_REQUIRED " ;;
      shared_root_changed|single_root_changed|shared_owner_changed) check "DEFERRED:DEFERRED:lock stop:0 $retry" ;;
      removed_root_changed) check "DEFERRED:DEFERRED:lock stop:10 $retry" ;;
      shared_uid_conflict|removed_ps_conflict) check "${conflict}lock ${conflict_retry}" ;;
      shared_race|shared_new_path) check "${conflict}lock stop:0 ${conflict_retry}" ;;
      shared_path_unreadable) check "DEFERRED:DEFERRED:lock stop:0 $retry" ;;
      shared_retry_unreadable) check "${conflict}lock stop:0 stop:10 unreadable ${retry}broadcast:REPAIR_REQUIRED " ;;
      shared_unreadable) check "${conflict}lock stop:0 unreadable ${retry}broadcast:REPAIR_REQUIRED " ;;
      shared_retry_race) check "${conflict}lock stop:0 stop:10 ${conflict_retry}" ;;
      single_retry_race) check "${conflict}lock stop:0 ${conflict_retry}" ;;
      shared_retry_ok) check "${clean}stop:0 stop:10 stop:0 stop:10 delete disable broadcast:REPATCH_REQUIRED REPATCH_REQUIRED:REPATCH_REQUIRED " ;;
      shared_*|removed_*)
        stops='stop:10 '
        case "$scenario" in shared_*) stops="stop:0 $stops" ;; esac
        case "$scenario" in
          *_uid) first="uid_failed $retry" ;;
          *_ps) first="header $retry" ;;
          *_after) first="${stops}header $retry" ;;
          *_survivor|*_wait) first="$stops$retry" ;;
          *_delete) first="${stops}delete_failed broadcast:REPAIR_REQUIRED REPAIR_REQUIRED:REPAIR_REQUIRED retry lock " ;;
          *_reverted|removed_config|shared_feature) first=$retry ;;
          *) first='' ;;
        esac
        case "$scenario" in
          *_race) check "${conflict}lock ${stops}${conflict_retry}" ;;
          shared_confirm) check "${conflict}lock ${stops}delete ${conflict_retry}" ;;
          removed_unreadable) check "${conflict}lock ${stops}unreadable ${retry}broadcast:REPAIR_REQUIRED " ;;
          removed_unknown) check "DEFERRED:DEFERRED:lock ${stops}${retry}" ;;
          removed_config|shared_feature) check "${conflict}lock ${first}broadcast:REPAIR_REQUIRED " ;;
          *_ok) check "${clean}${stops}delete disable broadcast:REPATCH_REQUIRED REPATCH_REQUIRED:REPATCH_REQUIRED " ;;
          *) check "${clean}${first}${stops}delete disable broadcast:REPATCH_REQUIRED " ;;
        esac ;;
      single_race) check "${conflict}lock stop:0 ${conflict_retry}" ;;
      exit_rule_stable) check "DEFERRED:DEFERRED:lock stop:0 delete proceed ${retry}proceed " ;;
      exit_bind_stable) check "DEFERRED:DEFERRED:lock stop:0 detach proceed ${retry}proceed " ;;
      single_bind_race|exit_*) check "${conflict}lock stop:0 ${retry}broadcast:REPAIR_REQUIRED " ;;
      move_unknown) check "DEFERRED:DEFERRED:lock ${retry}unreadable " ;;
      move_clear) check "DEFERRED:DEFERRED:lock ${retry}proceed " ;;
      move_prebind) check "${conflict}lock ${retry}broadcast:REPAIR_REQUIRED " ;;
      move_fresh|move_shadow)
        [ -f "$fixture/bound" ] || record lost_bind
        check "REPAIR_REQUIRED:BIND_STOP_PENDING:original:lock bind DEFERRED:BIND_STOP_PENDING:original retry lock broadcast:REPAIR_REQUIRED " ;;
      stable_partial)
        check 'DEFERRED:BIND_STOP_PENDING:original:lock stop:0 repair detach stop:0 proceed DEFERRED:BIND_STOP_PENDING:original retry lock proceed ' ;;
      stable_fallback_failed)
        check 'VERIFY_FAILED:VERIFY_FAILED:lock bind repair detach disable broadcast:VERIFY_FAILED VERIFY_FAILED:VERIFY_FAILED ' ;;
      move_patch_failed|move_isolate_failed)
        [ -f "$fixture/bound" ] || record lost_bind
        check "REPAIR_REQUIRED:BIND_STOP_PENDING:original:lock bind ${scenario#move_} DEFERRED:BIND_STOP_PENDING:original retry lock broadcast:REPAIR_REQUIRED " ;;
      move_repair|move_fallback|move_partial|move_fallback_failed)
        case "$scenario" in move_fallback*) first=bind ;; *) first=stop:0 ;; esac
        [ -f "$fixture/bound" ] || record lost_bind
        check "REPAIR_REQUIRED:BIND_STOP_PENDING:original:lock $first repair DEFERRED:BIND_STOP_PENDING:original retry lock broadcast:REPAIR_REQUIRED " ;;
      move_redirect) check "${conflict}lock add ${retry}broadcast:REPAIR_REQUIRED " ;;
      move_*) check "${conflict}lock ${retry}broadcast:REPAIR_REQUIRED " ;;
      hash_foreign) check "${conflict}lock add table_failed ${retry}broadcast:REPAIR_REQUIRED " ;;
      hash_delete) check 'DEFERRED:DEFERRED:lock add delete_failed broadcast:REPAIR_REQUIRED REPAIR_REQUIRED:REPAIR_REQUIRED retry lock stop:0 delete proceed ' ;;
      hash_recovered) check "DEFERRED:NOMOUNT_HANDOFF:lock add table_failed $retry" ;;
      split_*|hash_*) check "DEFERRED:DEFERRED:lock add ${scenario#*_}_failed ${retry}stop:0 delete proceed " ;;
      unknown_layout) check 'DEFERRED:NOMOUNT_HANDOFF:lock add table_failed DEFERRED:NOMOUNT_HANDOFF ' ;;
      healthy) check 'VERIFIED:VERIFIED:lock add stop:0 broadcast:VERIFIED VERIFIED:VERIFIED ' ;;
    esac
  done
  rm -f "$fixture/disable"
  [ "$failures" = 0 ]
) || failures=1

# Run the real readers against raw rows, not precomputed counts. Damage only
# one observation so an unsafe fallback can see a healthy table on its retry.
(
  eval "$(sed -n '/^mountinfo_root_alias() {/,/^stop_and_wait() {/p' "$service" | sed '$d')"
  eval "$(sed -n '/^namespace_mount_ownership() {/,/^}/p' "$service")"
  competing=$(sed -n '/^clear_competing_mounts() (/,/^  for info in /p' "$service" | sed '1d;$d')
  [ -n "$competing" ]
  root_row='1 0 0:1 / / ro shared:7 - ext4 /dev/dm-1 ro,seclabel'
  original_path=$URV_STOCK_PATH
  installed_user_ids() { echo 0; }
  find_nomount() { case "$group" in redirect*|owned|valid_redirect) return 0 ;; *) return 1 ;; esac; }
  mock_nm() { echo "$URV_STOCK_PATH -> $URV_PATCHED_PATH [UID: 0-4294967295 excl 1000]"; }
  remove_zygote_payload_mounts() { [ "${1:-}" = preflight ] || record cleanup; }
  umount() { record detach; return 1; }
  target_matches_urv_inode() { return 0; }
  table() {
    bind_row="12 1 0:1 $URV_PATCHED_PATH $target_field ro - ext4 /dev/dm-1 ro"
    case "$group" in competing) bind_row="12 1 0:1 $legacy $target_field ro - ext4 /dev/dm-1 ro" ;; esac
    if [ "$group" = closing ] && [ ! -e "$fixture/hashed" ]; then
      : # Only damage the root recheck after observing the mounted APK.
    elif [ "$1" = "$damage" ] && [ ! -e "$fixture/seen" ]; then
      : >"$fixture/seen"
      case "$scenario" in
        empty) return 0 ;;
        rootless) echo '2 1 0:2 / /system ro - ext4 /dev/dm-2 ro'; return ;;
        no_root) printf '%s\n' "$bind_row"; return ;;
        truncated) printf '%s\n' "$root_row" '2 1 0:2 / /system ro - ext4 none'; return ;;
        malformed) printf '%s\n' "$root_row" "$bind_row" 'bad row'; return ;;
        duplicate) printf '%s\n' "$root_row" "$bind_row" "$root_row"; return ;;
        invalid_id) printf '%s\n' "$root_row" "bad ${bind_row#* }"; return ;;
        invalid_device) printf '%s\n' "$root_row" '3 1 bad / /other ro - ext4 none ro'; return ;;
        relative) printf '%s\n' "$root_row" '3 1 0:1 / app ro - ext4 none ro'; return ;;
        invalid_options) printf '%s\n' "$root_row" '3 1 0:1 / /other ro - ext4 none r'; return ;;
        blank) printf '%s\n' "$root_row" "$bind_row" ''; return ;;
      esac
    fi
    printf '%s\n' "$root_row"
    case "$group" in redirect*|owned|valid_redirect|user_cleanup|cleanup*|failed_cleanup) return ;; esac
    printf '%s\n' "$bind_row"
  }
  awk() {
    case "$*" in
      */proc/uptime) echo 1 ;;
      */proc/self/mountinfo)
        case "$*" in *'-v patched='*) table payload ;; *) table root ;; esac >"$fixture/root"
        # Replace only the final /proc path. Keep all arguments quoted.
        n=$#
        while [ "$n" -gt 1 ]; do set -- "$@" "$1"; shift; n=$((n - 1)); done
        shift
        command awk "$@" "$fixture/root" ;;
      *) command awk "$@" ;;
    esac
  }
  nsenter() {
    case "$3" in
      awk) table namespace >"$fixture/ns"; command awk "$4" "$5" "$6" "$fixture/ns" ;;
      stat) echo 1:1 ;;
      sha256sum) echo "$URV_PATCHED_SHA256" ;;
      *) record unexpected; return 1 ;;
    esac
  }
  pm() {
    [ "$1" = path ] || return 0
    case "$group:$scenario" in
      readiness:*|refresh:*)
        case "$scenario" in
          ambiguous) printf 'package:/data/app/a/split_a.apk\npackage:/data/app/a/split_b.apk\n' ;;
          prefix) printf 'package:/data/app/a/base_other.apk\npackage:/data/app/a/split_b.apk\n' ;;
          single_split) echo 'package:/data/app/a/split_config.en.apk' ;;
          single_config) echo 'package:/data/app/a/base.config.apk' ;;
          single_feature) echo 'package:/data/app/a/feature.apk' ;;
          single_adopted) echo 'package:/mnt/expand/vol/app/a/split_config.en.apk' ;;
          adopted_config) echo 'package:/mnt/expand/vol/app/a/base.config.apk' ;;
          adopted_feature) echo 'package:/mnt/expand/vol/app/a/feature.apk' ;;
          duplicate) printf 'package:%s\npackage:%s\n' "$URV_STOCK_PATH" "$URV_STOCK_PATH" ;;
          split_duplicate) printf 'package:%s\npackage:/data/app/original/a.apk\npackage:/data/app/original/a.apk\n' "$URV_STOCK_PATH" ;;
          two_bases) printf 'package:%s\npackage:/other/base.apk\n' "$URV_STOCK_PATH" ;;
          other_dir) printf 'package:/data/app/elsewhere/split.apk\npackage:%s\n' "$URV_STOCK_PATH" ;;
          unsafe_split) printf 'package:%s\npackage:/data/app/original/-bad.apk\n' "$URV_STOCK_PATH" ;;
          space_split) printf 'package:%s\npackage:/data/app/original/bad split.apk\n' "$URV_STOCK_PATH" ;;
          colon) echo 'package:/data/app/a:b/base.apk' ;;
          tab) printf 'package:/data/app/a\tb/base.apk\n' ;;
          traversal) echo 'package:/data/app/../base.apk' ;;
          empty_segment) echo 'package:/data/app//base.apk' ;;
          incomplete) printf 'package:%s\npackage:/data/app/original/split.ap\n' "$URV_STOCK_PATH" ;;
        esac ;;
      *:spaced_split|*:adopted_split) printf 'package:%s/split.apk\npackage:%s\n' "${URV_STOCK_PATH%/*}" "$URV_STOCK_PATH" ;;
      *) echo "package:$URV_STOCK_PATH" ;;
    esac
  }
  sha256sum() {
    [ "$group" != closing ] || : >"$fixture/hashed"
    [ "$group" != redirect ] || record hash
    case "$1" in */split.apk) echo "$URV_STOCK_SHA256  $1" ;; *) echo "$URV_PATCHED_SHA256  $1" ;; esac
  }
  run_table() (
    damage=$1
    target_field=$(printf '%s\n' "$URV_STOCK_PATH" | sed 's/ /\\040/g')
    released=1
    original_transaction=previous
    trap finish_boot_service EXIT
    case "$group" in
      late_*) released=0; complete_verified_mount; exit 0 ;;
      namespace_cleanup)
        if stack=$(namespace_mount_ownership 123 cleanup); then record "$stack"; fi
        exit 0 ;;
      cleanup|failed_cleanup)
        if [ "$group" = cleanup ]; then
          if remove_target_mounts; then record clear; elif [ "$?" != 2 ]; then record wrong_status; fi
        else
          if remove_failed_urv_mounts; then record clear; elif [ "$?" != 2 ]; then record wrong_status; fi
        fi
        exit 0 ;;
      user_cleanup) installed_users=10; eval "$cleanup"; exit 1 ;;
      competing)
        eval "$competing"
        table competing >"$fixture/candidate"
        if command awk -v target="$URV_STOCK_PATH" -v legacy="$legacy" -v other="$other" \
            "$ownership_check" "$fixture/candidate"; then record candidate; fi
        exit 0 ;;
      owned) original_transaction=original; eval "$redirect"; exit 0 ;;
      redirect*) eval "$redirect"; exit 0 ;;
      readiness)
        if ! read_package_state; then [ "$package_drift" = 0 ] || record drift; exit 0; fi ;;
      valid|valid_redirect)
        sleep() { record wait; exit 0; }
        wait_for_package_manager || exit 1
        if [ "$group" = valid_redirect ]; then eval "$redirect"; exit 0; fi ;;
    esac
    remove_target_mounts() { record remove; }
    eval "$bind"
    eval "$stock"
    record proceed
  )
  for group in root payload namespace late_root late_payload late_namespace; do
    for scenario in empty rootless no_root truncated malformed duplicate; do
      reset_case
      run_table "${group#late_}"
      [ -e "$fixture/seen" ] || record missed
      case "$group" in late_*) check 'VERIFIED:DEFERRED:method:0:1:0 ' ;; *) check 'DEFERRED:DEFERRED:' ;; esac
    done
  done
  # The next pass must use a fresh, healthy table without a repair stop.
  group=retry_table
  for scenario in root payload namespace; do
    reset_case
    ( scenario_read=$scenario; scenario=empty; run_table "$scenario_read" )
    [ -e "$fixture/seen" ] || record missed
    run_table "$scenario"
    check 'VERIFIED:VERIFIED:method:0:1:1 broadcast:VERIFIED '
  done
  group=closing
  for scenario in empty rootless malformed; do
    rm -f "$fixture/hashed"
    reset_case; run_table root; check 'DEFERRED:DEFERRED:'
  done
  group=namespace_cleanup
  for scenario in empty rootless no_root malformed duplicate healthy; do
    reset_case; run_table namespace
    if [ "$scenario" = healthy ]; then check 'DEFERRED:DEFERRED:owned '; else check 'DEFERRED:DEFERRED:'; fi
  done
  group=root
  for scenario in invalid_id invalid_device invalid_options relative blank; do
    reset_case; run_table root; check 'DEFERRED:DEFERRED:'
  done
  for group in cleanup failed_cleanup user_cleanup owned redirect competing; do
    for scenario in empty rootless no_root malformed healthy; do
      reset_case
      if [ "$group" = competing ]; then run_table competing; else run_table root; fi
      case "$group:$scenario" in
        redirect:healthy) check 'DEFERRED:NOMOUNT_HANDOFF:hash ' ;;
        redirect:*) check 'DEFERRED:NOMOUNT_HANDOFF:' ;;
        owned:healthy) check 'DEFERRED:DEFERRED:stop delete ' ;;
        user_cleanup:healthy) check 'REPATCH_REQUIRED:REPATCH_REQUIRED:stop delete cleanup disable broadcast:REPATCH_REQUIRED ' ;;
        cleanup:healthy|failed_cleanup:healthy) check 'DEFERRED:DEFERRED:delete cleanup clear ' ;;
        competing:healthy) check 'DEFERRED:DEFERRED:candidate ' ;;
        *) check 'DEFERRED:DEFERRED:' ;;
      esac
    done
  done
  for group in readiness refresh; do
    for scenario in ambiguous prefix single_split single_config single_feature single_adopted adopted_config adopted_feature \
        duplicate split_duplicate two_bases other_dir unsafe_split space_split colon tab traversal empty_segment incomplete; do
      reset_case; run_table none; check 'DEFERRED:DEFERRED:'
    done
  done
  for group in valid valid_redirect; do
    for scenario in plain spaced spaced_split adopted adopted_split monolithic named system_split; do
      URV_STOCK_PATH=$original_path
      URV_TOPOLOGY=SINGLE
      URV_STOCK_SPLITS=''
      expected_path_count=1
      case "$scenario" in
        spaced*) URV_STOCK_PATH='/data/app/example app/base.apk' ;;
        adopted*) URV_STOCK_PATH='/mnt/expand/vol/app/example app/base.apk' ;;
        monolithic) URV_STOCK_PATH=/system/app/Example/Example.apk ;;
        named) URV_STOCK_PATH='/system/app/Example/Example App.apk' ;;
        system_split) URV_STOCK_PATH=/system/app/Example/split_example.apk ;;
      esac
      if [ "$scenario" = spaced_split ] || [ "$scenario" = adopted_split ]; then
        URV_TOPOLOGY=SPLIT
        URV_STOCK_SPLITS="split.apk:$URV_STOCK_SHA256"
        expected_path_count=2
      fi
      reset_case; run_table none
      if [ "$group" = valid ]; then check 'VERIFIED:VERIFIED:method:0:1:1 broadcast:VERIFIED '
      else check 'DEFERRED:NOMOUNT_HANDOFF:'; fi
    done
  done
  [ "$failures" = 0 ]
) || failures=1

# A completed stop survives a failed late query. A confirmed change still needs
# another locked pass even if a subsequent rule or split query cannot complete.
group=late
for scenario in redirect_shadow_failed redirect_shadow_changed redirect_hash_failed redirect_hash_changed \
    path version code enabled split_layout split_refresh list_failed busy superseded healthy \
    moved_dump_failed moved_enabled_failed split_dump_failed split_enabled_failed version_enabled_failed \
    same_dump_failed same_enabled_failed partial_path counts_failed counts_empty counts_invalid counts_extra \
    counts_impossible covered foreign_layer covered_dump_failed clear state_failed state_partial state_blank \
    state_invalid state_final_partial reload_failed path_truncated; do
  reset_case
  ( using_nomount=1; URV_PRESERVE_STOCK=1; complete_verified_mount; finish_boot_service )
  case "$scenario" in
    redirect_*_failed|list_failed|busy|superseded|same_*|partial_path|counts_*|state_*|reload_failed|path_truncated)
      check 'VERIFIED:NOMOUNT_HANDOFF:method:1:1:0 ' ;;
    healthy) check 'VERIFIED:VERIFIED:method:1:1:0 broadcast:VERIFIED ' ;;
    *) check 'REPAIR_REQUIRED:REPAIR_REQUIRED:method:1:1:0 broadcast:REPAIR_REQUIRED ' ;;
  esac
done
# An invalid snapshot under lock must release and retry before deciding
# whether to stop a healthy replacement or mark an installation incompatible.
group=locked
for scenario in locked_truncated locked_error locked_partial locked_duplicate locked_stock; do
  reset_case
  (
    original_transaction=previous
    boot_lock_held=0
    released=1
    sleep() { [ "$1" = 1 ] && [ "$boot_lock_held" = 0 ] || exit 1; record retry; }
    trap finish_boot_service EXIT
    acquire_ready_package_lock
    write_boot_status VERIFYING
    if [ "$scenario" = locked_stock ]; then
      scenario=stock_ok
      eval "$stock"
      record proceed
    else
      eval "$redirect"
    fi
  )
  if [ "$scenario" = locked_stock ]; then
    check 'DEFERRED:DEFERRED:invalid retry proceed '
  else
    check 'DEFERRED:NOMOUNT_HANDOFF:invalid retry '
  fi
done
# A replacement can commit during the very first readiness wait.
group=first
for scenario in original replacement bind_only covered counts_invalid conflict version; do
  reset_case
  (
    original_transaction=$URV_TRANSACTION_ID
    boot_lock_held=0
    released=1
    trap finish_boot_service EXIT
    acquire_ready_package_lock
    write_boot_status VERIFYING
    eval "$redirect"
  )
  case "$scenario" in
    replacement|counts_invalid) check 'DEFERRED:NOMOUNT_HANDOFF:' ;;
    conflict) check 'REPAIR_REQUIRED:REPAIR_REQUIRED:broadcast:REPAIR_REQUIRED ' ;;
    *) check 'DEFERRED:DEFERRED:stop delete ' ;;
  esac
done
# A conflict that appears before the next pass must prevent a stop and deletion.
group=outer
scenario=covered_conflict
reset_case
sleep() { [ "$1" = 5 ] || exit 1; record retry; }
run_boot_recovery_attempt() {
  pass=$((pass + 1))
  [ "$pass" -le 2 ] || { echo INCOMPLETE_TRANSACTION >"$fixture/boot-result"; return; }
  (
    trap finish_boot_service EXIT
    if [ "$pass" = 1 ]; then
      using_nomount=1
      complete_verified_mount
    else
      scenario=conflict
      released=1
      boot_lock_held=0
      acquire_ready_package_lock
      [ "$boot_lock_held" = 1 ] && record locked
      write_boot_status VERIFYING
      eval "$redirect"
    fi
  )
}
pass=0
run_boot_recovery
check 'REPAIR_REQUIRED:INCOMPLETE_TRANSACTION:method:1:1:0 broadcast:REPAIR_REQUIRED retry locked broadcast:REPAIR_REQUIRED retry '
group=cleanup
for scenario in moved_foreign mixed stale_user unknown_foreign unknown_mixed unknown_clear unknown_owned unrelated \
    stale_truncated stale_split stale_duplicate stale_error stale_empty stale_relative stale_ambiguous \
    shared_bad shared_retry stale_reordered stale_clear; do
  reset_case
  ( trap finish_boot_service EXIT; released=1; read_package_state; eval "$cleanup"; exit 1 )
  case "$scenario" in
    unknown_clear|unknown_owned|unrelated|stale_clear) check 'REPATCH_REQUIRED:REPATCH_REQUIRED:stop remove disable broadcast:REPATCH_REQUIRED ' ;;
    unknown_*|stale_truncated|stale_split|stale_duplicate|stale_error|stale_empty|stale_relative|stale_ambiguous|shared_bad)
      check 'DEFERRED:DEFERRED:' ;;
    *) check 'REPAIR_REQUIRED:REPAIR_REQUIRED:broadcast:REPAIR_REQUIRED ' ;;
  esac
done
# Manager committed a replacement between passes.
group=retry
original_transaction=previous
for scenario in list_failed owned conflict; do
  reset_case
  ( trap finish_boot_service EXIT; eval "$redirect" )
  case "$scenario" in
    list_failed) check 'DEFERRED:DEFERRED:' ;;
    owned) check 'DEFERRED:NOMOUNT_HANDOFF:' ;;
    conflict) check 'REPAIR_REQUIRED:REPAIR_REQUIRED:broadcast:REPAIR_REQUIRED ' ;;
  esac
done
group=bind
for scenario in bind_refresh bind_truncated bind_hash bind_refresh_hash bind_namespace_hash bind_rule_failed bind_layout_failed \
    bind_mixed_refresh bind_too_many bind_changed; do
  reset_case
  (
    trap finish_boot_service EXIT
    complete_verified_mount() { write_boot_status VERIFIED; }
    case "$scenario" in
      bind_mixed_refresh)
        target_mount_counts() {
          if [ -e "$fixture/seen" ]; then echo 2:1; else : >"$fixture/seen"; echo 2:2; fi
        } ;;
      bind_too_many) target_mount_counts() { echo 17:17; } ;;
    esac
    eval "$bind"
  )
  case "$scenario" in
    bind_changed) check 'DEFERRED:DEFERRED:stop remove ' ;;
    *) check 'DEFERRED:DEFERRED:' ;;
  esac
done
# A failed package query must not turn a verified bind into a repair alert.
group=late_bind
for scenario in bind_owners_failed bind_refresh bind_dump_failed bind_enabled_failed; do
  reset_case
  ( complete_verified_mount; finish_boot_service )
  check 'VERIFIED:DEFERRED:method:0:1:0 '
done
# PID discovery, validation and a stable second snapshot are prerequisites for
# repair in both the existing-bind and the boot-completion paths.
for group in bind late_bind; do
  for scenario in bind_pid_failed bind_pid_empty bind_pid_partial bind_pid_malformed bind_pid_invalid \
      bind_pid_reused bind_pid_churn bind_drift_churn bind_second_empty bind_second_blank bind_drift_unreadable \
      bind_pid_warning bind_second_error bind_drift_error \
      bind_bad_source bind_bad_target bind_drift bind_ok bind_split_source bind_split_target bind_split_drift bind_split_ok; do
    reset_case
    case "$scenario" in
      bind_split_*)
        URV_STOCK_SPLITS="split.apk:$URV_STOCK_SHA256"
        URV_TOPOLOGY=SPLIT
        path_count=2
        expected_path_count=2 ;;
    esac
    if [ "$group" = bind ]; then
      ( trap finish_boot_service EXIT; complete_verified_mount() { write_boot_status VERIFIED; }; eval "$bind" )
      case "$scenario" in
        bind_ok|bind_split_ok) check 'VERIFIED:VERIFIED:broadcast:VERIFIED ' ;;
        bind_drift|bind_split_drift) check 'VERIFIED:VERIFIED:stop repair stop broadcast:VERIFIED ' ;;
        *) check 'DEFERRED:DEFERRED:' ;;
      esac
    else
      ( complete_verified_mount; finish_boot_service )
      case "$scenario" in
        bind_ok|bind_split_ok) check 'VERIFIED:VERIFIED:method:0:1:0 broadcast:VERIFIED ' ;;
        bind_drift|bind_split_drift) check 'VERIFIED:VERIFIED:method:0:1:0 stop repair stop broadcast:VERIFIED ' ;;
        *) check 'VERIFIED:DEFERRED:method:0:1:0 ' ;;
      esac
    fi
  done
  URV_STOCK_SPLITS=''
  URV_TOPOLOGY=SINGLE
  expected_path_count=1
done
# A partially installed shadow has no patched layer yet. Its comparison still
# distinguishes an unreadable inode from a confirmed mismatch.
URV_PRESERVE_STOCK=1
for scenario in bad_source bad_target drift healthy; do
  status=0
  namespace_matches_shadow 123 || status=$?
  case "$scenario" in healthy) wanted=0 ;; drift) wanted=1 ;; *) wanted=2 ;; esac
  if [ "$status" = "$wanted" ]; then
    echo "PASS shadow/$scenario"
  else
    echo "FAIL shadow/$scenario: status $status, expected $wanted"
    failures=1
  fi
done
URV_PRESERVE_STOCK=0
group=stock
for scenario in stock_failed stock_partial stock_blank stock_invalid stock_changed stock_moved stock_ok stock_rule_race stock_rule_failure stock_mount_race; do
  reset_case
  [ "$scenario" != stock_moved ] || current_path="$moved"
  ( trap finish_boot_service EXIT; eval "$stock"; record proceed )
  case "$scenario" in
    stock_ok) check 'DEFERRED:DEFERRED:proceed ' ;;
    stock_changed|stock_moved) check 'REPATCH_REQUIRED:REPATCH_REQUIRED:disable broadcast:REPATCH_REQUIRED ' ;;
    *) check 'DEFERRED:DEFERRED:' ;;
  esac
done
# Keep only the child argument vector and fixture files between recovery passes.
# Run the real locked preflight, initial stop, rule removal and stock comparison.
group=continuity
ticks=0
for function in run_boot_recovery_attempt stop_and_wait remove_nomount_rule redirect_patched; do
  eval "$(sed -n "/^$function() {/,/^}/p" "$service" | sed 's|/system/bin/sh |child |')"
done
arguments="$(sed -n '/^boot_recovery_deadline=/,/^case "$boot_recovery_deadline"/p' "$service")"
initial_state="$(sed -n '/^load_state || exit 0$/,/^locked_package=/p' "$service")"
identity="$(sed -n '/^boot_pid=/,/^}$/p' "$service")"
[ -n "$arguments" ] && [ -n "$initial_state" ] && [ -n "$identity" ] || exit 1
nomount_scope=scope
log=$fixture/log
activation=$transaction_dir/nomount-activation
awk() {
  case "$*" in
    */proc/uptime) echo "$ticks" ;;
    */proc/*/stat) return 0 ;;
    *) command awk "$@" ;;
  esac
}
sleep() { case "$1" in 1) record relock ;; 5) record retry ;; 0.2) : ;; *) exit 1 ;; esac; }
acquire_package_lock() { record lock; }
load_state() { [ "$initial_load" = 1 ] || [ "$boot_lock_held" = 1 ]; }
read_package_state() {
  if [ "$boot_lock_held" = 0 ]; then
    case "$scenario" in
      activation_*)
        printf 'boot_id=%s\ntransaction_id=%s\n' test-boot original >"$activation"
        case "$scenario" in
          activation_previous) printf 'boot_id=old\ntransaction_id=original\n' >"$activation" ;;
          activation_wrong) printf 'boot_id=test-boot\ntransaction_id=other\n' >"$activation" ;;
          activation_extra) printf '\n' >>"$activation" ;;
          activation_truncated) printf 'boot_id=test-boot\ntransaction_id=original' >"$activation" ;;
          activation_unknown) boot_id='' ;;
          activation_bind) URV_PREFER_NOMOUNT=0 ;;
        esac ;;
    esac
  elif [ "$released" = 0 ]; then
    case "$scenario" in locked_*) return 1 ;; esac
  fi
  return 0
}
live_zygote_pids() { echo 123; }
cmp() {
  [ "$boot_lock_held" = 1 ] || { record unlocked; return 2; }
  [ "$scenario" != activation_unreadable ] || return 2
  command cmp "$@"
}
mock_nm() {
  case "$1 $2" in
    'rule list')
      [ ! -f "$fixture/deleted" ] || return 0
      if [ "$scenario" = post_add ] && [ "$pass" = 1 ]; then
        [ ! -f "$fixture/added" ] || return 1
        return 0
      fi
      echo "$owned"
      case "$scenario:$pass" in
        outer_*:1) return 1 ;;
        recheck_failed:1) [ ! -e "$fixture/stopped" ] || return 1 ;;
      esac ;;
    'rule del') record delete; : >"$fixture/deleted" ;;
    'rule add') record add; : >"$fixture/added" ;;
    *) exit 1 ;;
  esac
}
installed_user_ids() { echo 0; [ "$scenario" != owner_changed ] || echo 10; }
pm() {
  if [ "$1" = path ]; then echo "package:$URV_STOCK_PATH"; return; fi
  [ "$1" = list ] && [ "$5" = -U ] || return 1
  echo "package:$URV_PACKAGE uid:10123"
  [ "$scenario:$pass" != uid_failed:1 ]
}
timeout() {
  shift
  if [ "$1" = /system/bin/ps ]; then
    echo '0 init'
    [ "$scenario:$pass" != ps_failed:1 ]
  else
    "$@"
  fi
}
am() {
  case "$1" in
    force-stop) record stop; : >"$fixture/stopped" ;;
    get-started-user-state) echo RUNNING_UNLOCKED ;;
    broadcast) args="$*"; result=${args#*--es result }; record "broadcast:${result%% *}" ;;
    *) return 1 ;;
  esac
}
sha256sum() {
  if [ "$1" = "$URV_STOCK_PATH" ] && [ -f "$fixture/deleted" ]; then
    record stock
    case "$scenario" in *_changed) echo "$URV_PATCHED_SHA256" ;; *) echo "$URV_STOCK_SHA256" ;; esac
  elif [ "$scenario:$pass:$1" = "post_add:1:$URV_STOCK_PATH" ] ||
       [ "$scenario:$1" = "activation_hash:$URV_STOCK_PATH" ]; then echo "$URV_STOCK_SHA256"
  else echo "$URV_PATCHED_SHA256"; fi
}
target_mount_counts() { if [ "$scenario" = activation_layer ]; then echo 1:1; else echo 0:0; fi; }
child() {
  pass=$((pass + 1))
  [ "$pass" -le "$limit" ] || exit 1
  (
    shift
    unset original_transaction pending_redirect pending_bind_stop
    # A service replaced while its old launcher sleeps still receives a retry bit.
    [ "$scenario" != legacy_retry ] || set -- --urv-recovery-attempt 600 1 ''
    eval "$arguments"
    case "$scenario:$pass" in outer_replacement:2|startup_replacement:2) URV_TRANSACTION_ID=replacement ;; esac
    boot_lock_held=0
    initial_load=1
    eval "$initial_state"
    initial_load=0
    trap finish_boot_service EXIT
    if [ "$scenario:$pass" = startup_replacement:1 ]; then eval "$identity"; exit 1; fi
    acquire_ready_package_lock
    write_boot_status VERIFYING
    eval "$redirect"
    eval "$stock"
    if [ "$scenario" = post_add ]; then
      write_boot_status MOUNTING
      redirect_patched || [ "$?" = 3 ] || exit 1
    else
      record proceed
    fi
  )
  [ "$pass" -lt "$limit" ] || ticks=600
}
for scenario in strict strict_changed legacy_retry locked_ok locked_changed outer_ok outer_changed outer_replacement \
    startup_replacement uid_failed ps_failed recheck_failed owner_changed post_add activation_current activation_previous activation_wrong \
    activation_extra activation_truncated activation_unknown activation_unreadable activation_hash activation_layer activation_bind; do
  reset_case
  rm -f "$activation" "$fixture/deleted" "$fixture/added" "$fixture/stopped"
  ticks=0
  pass=0
  limit=1
  prefix='lock '
  case "$scenario" in
    locked_*) prefix='lock relock lock ' ;;
    outer_*|uid_failed|ps_failed) limit=2; prefix='lock retry lock ' ;;
    startup_replacement) limit=2; prefix='retry lock ' ;;
    recheck_failed) limit=2; prefix='lock stop retry lock ' ;;
    post_add) limit=2; prefix='lock add retry lock ' ;;
  esac
  run_boot_recovery
  case "$scenario" in
    outer_replacement|startup_replacement|activation_current|post_add) check "DEFERRED:NOMOUNT_HANDOFF:$prefix" ;;
    activation_unknown|activation_unreadable) check "DEFERRED:DEFERRED:$prefix" ;;
    owner_changed) check "REPAIR_REQUIRED:REPAIR_REQUIRED:${prefix}broadcast:REPAIR_REQUIRED " ;;
    *_changed) check "REPATCH_REQUIRED:REPATCH_REQUIRED:${prefix}stop delete stock disable broadcast:REPATCH_REQUIRED " ;;
    *) check "DEFERRED:DEFERRED:${prefix}stop delete stock proceed " ;;
  esac
done
[ "$failures" = 0 ]
