#!/bin/sh
# Exercise the actual redirect, process check, checkpoint and feedback filter.
set -eu
service=app/src/main/assets/root/service.sh
for function in redirect_patched nomount_state read_redirect_layout apk_hash mounted_hashes_match \
    read_apk_paths split_set_matches check_bind_target stop_and_wait record_pending_stop \
    write_boot_status finish_boot_service notify_boot_result wait_for_feedback_user run_boot_recovery; do
  body="$(sed -n "/^$function() {/,/^}/p" "$service")"
  [ -n "$body" ]
  eval "$body"
done
branch="$(sed -n '/^if redirect_patched; then$/,/^fi$/p' "$service")"
start="$(sed -n '/^write_boot_status MOUNTING/,/^if redirect_patched; then/p' "$service" | sed '$d')"
preflight=$(sed -n '/^# Always verify the installed stock file/,/^if \[ "$current_path" = /p' "$service" | sed '$d')
[ -n "$branch" ] && [ -n "$start" ] && [ -n "$preflight" ] || exit 1
fixture="$(mktemp -d)"
trap 'rm -rf "$fixture"' EXIT
MODDIR=$fixture
transaction_dir=$fixture
log=$fixture/log
boot_id=test-boot
boot_started_epoch=1
boot_started_uptime=0
URV_TRANSACTION_ID=test-transaction
URV_PACKAGE=com.example.app
URV_USER_ID=0
URV_STOCK_PATH=/data/app/example/base.apk
URV_PATCHED_PATH=/data/adb/module/patched.apk
URV_STOCK_SHADOW_PATH=/data/adb/module/stock.apk
URV_STOCK_SHADOW_SHA256=$(printf '%064d' 3)
URV_PATCHED_SHA256=$(printf '%064d' 1)
URV_TOPOLOGY=SINGLE
URV_STOCK_SPLITS=''
URV_PRESERVE_STOCK=0
current_path=$URV_STOCK_PATH
nm_bin=mock_nm
nomount_scope=scope
log_status() { :; }
record() { printf '%s ' "$1" >>"$fixture/actions"; }
find_nomount() { return 0; }
chcon() { prepared=1; }
remove_zygote_payload_mounts() { [ "$*" = 'preflight rebind' ] || exit 1; }
mock_nm() {
  case "$1 $2" in
    'rule add') record add; added=1; [ "$scenario" != rejected ] ;;
    'rule list')
      if [ "$added" = 0 ]; then
        case "$scenario:$checked:$initial" in
          fresh_foreign:1:*|fresh_during_stop:1:1) echo "$URV_STOCK_PATH -> /other/payload.apk" ;;
          fresh_unknown:1:*) return 1 ;;
        esac
        return 0
      fi
      if [ -e "$fixture/raced" ]; then
        case "$scenario" in
          first_uid_rule|first_ps_rule) echo "$URV_STOCK_PATH -> /other/payload.apk"; return 0 ;;
          first_ps_clear) return 0 ;;
          first_ps_unknown) return 1 ;;
        esac
      fi
      if [ -f "$fixture/listed" ]; then
        case "$scenario" in
          list_failed|split_list_failed|owner_list_failed) return 1 ;;
          conflict|split_conflict) echo "$URV_STOCK_PATH -> /other/payload.apk"; return 0 ;;
          vanished) return 0 ;;
          retry_clear|retry_moved|exit_clear|deadline_clear|retry_clear_unreadable)
            [ "$ticks" = 0 ] || return 0 ;;
          retry_list_failed|retry_moved_unreadable) [ "$ticks" = 0 ] || return 1 ;;
        esac
      fi
      : >"$fixture/listed"
      [ "$scenario" != rejected ] || return 0
      echo "$URV_STOCK_PATH -> $URV_PATCHED_PATH [UID: 0-4294967295 excl 1000]"
      [ "$scenario" != first_list_failed ] ;;
    *) record unexpected_rule; return 1 ;;
  esac
}
installed_user_ids() {
  if [ "$added" = 0 ]; then echo 0; return; fi
  case "$scenario" in
    first_ps_owner) echo 0; [ ! -e "$fixture/raced" ] || echo 10 ;;
    owner_failed) return 1 ;;
    wait_unavailable) [ "$ticks" = 0 ] || return 1; echo 0 ;;
    wait_empty) [ "$ticks" != 0 ] || echo 0 ;;
    wait_alternate) if [ "$ticks" = 0 ]; then echo 0; else echo 10; fi ;;
    wait_extra|wait_survivor) echo 0; [ "$ticks" = 0 ] || echo 10 ;;
    owner_changed|owner_list_failed) printf '0\n10\n' ;;
    *) echo 0 ;;
  esac
}
pm() {
  case "$1" in
    path)
      if [ "$added" = 0 ]; then
        case "$scenario:$initial:$prepared" in
          fresh_moved:1:*|fresh_before_add:1:1) echo 'package:/data/app/new/base.apk' ;;
          fresh_failed:1:*) return 1 ;;
          *) echo "package:$current_path" ;;
        esac
        return
      fi
      case "$scenario" in
        exit_split|retry_split) [ "$ticks" = 0 ] || echo 'package:/data/app/example/extra.apk' ;;
        exit_split_read) [ "$ticks" = 0 ] || return 1 ;;
        path_failed*|path_layout_changed) return 1 ;;
        retry_moved|retry_moved_owned|retry_moved_unreadable|exit_moved)
          [ "$ticks" = 0 ] || { echo 'package:/data/app/new/base.apk'; return; } ;;
        retry_clear_unreadable) [ "$ticks" = 0 ] || return 1 ;;
        split_*) echo 'package:/data/app/example/extra.apk' ;;
      esac
      echo "package:$current_path"
      case "$scenario" in
        path_truncated*) echo 'package:' ;;
        path_relative) echo 'package:extra.apk' ;;
        path_error) echo 'Error: incomplete output' ;;
        path_duplicate) echo "package:$current_path" ;;
        path_incomplete) echo 'package:/data/app/example/split.' ;;
        path_blank) printf '\npackage:/data/app/example/extra.apk\n' ;;
      esac ;;
    list)
      [ "$added" = 0 ] || [ "$scenario" != uid_failed ] || return 1
      if [ "$added:$scenario" = 1:first_uid_rule ]; then : >"$fixture/raced"; fi
      echo "package:$URV_PACKAGE uid:10123" ;;
    *) return 1 ;;
  esac
}
sha256sum() {
  # Only the first idle snapshot after the redirect stop exposes these changes.
  if [ "$ticks" != 0 ]; then
    case "$scenario:$1" in
      exit_hash_failed:"$URV_STOCK_PATH") echo "$URV_PATCHED_SHA256"; return 1 ;;
      exit_shadow_failed:"$URV_STOCK_SHADOW_PATH") return 1 ;;
      exit_hash_changed:"$URV_STOCK_PATH"|exit_shadow_changed:"$URV_STOCK_SHADOW_PATH") printf '%064d\n' 2; return ;;
      exit_shadow_stable:"$URV_STOCK_SHADOW_PATH") record refreshed ;;
    esac
  fi
  if [ "$1" = "$URV_STOCK_SHADOW_PATH" ]; then echo "$URV_STOCK_SHADOW_SHA256"; return; fi
  case "$scenario" in
    hash_failed*|hash_layout_changed) return 1 ;;
    hash_changed*|path_failed_hash_changed|path_truncated_hash_changed) printf '%064d\n' 2 ;;
    *) echo "$URV_PATCHED_SHA256" ;;
  esac
}
target_mount_counts() {
  if [ "$added" = 0 ]; then
    if [ "$scenario" = fresh_root ]; then echo 1:0; else echo 0:0; fi
    return
  fi
  case "$scenario" in
    *_layout_failed) echo 0:0; return 1 ;;
    first_ps_cover) if [ -e "$fixture/raced" ]; then echo 1:1; else echo 0:0; fi ;;
    invalid_counts) echo '1:bad' ;;
    retry_covered) if [ "$ticks" = 0 ]; then echo 0:0; else echo 1:1; fi ;;
    *_layout_changed) echo 1:1 ;;
    *) echo 0:0 ;;
  esac
}
awk() { case "$*" in */proc/uptime) echo "$ticks" ;; *) command awk "$@" ;; esac; }
sleep() {
  [ "${added:-1}" = 1 ] || return 0
  # Only the first wait leaves time for a second stop on a survivor.
  case "$scenario:$ticks" in
    retry_*:0) ticks=1 ;;
    *) ticks=$((ticks + 15)) ;;
  esac
}
timeout() {
  shift
  if [ "$1" = /system/bin/ps ]; then
    echo '0 init'
    [ "$added" = 1 ] || return 0
    case "$scenario" in
      first_ps_*) : >"$fixture/raced" ;;
      ps_failed) return 1 ;;
      ps_after_stop_failed) [ "$ticks" = 0 ] || return 1 ;;
      survivor|wait_survivor|deadline_clear) echo '10123 custom' ;;
      retry_*) if [ "$ticks" = 1 ]; then echo '10123 custom'; fi ;;
    esac
  else
    "$@"
  fi
}
am() {
  case "$1" in
    force-stop)
      if [ "$added" = 1 ]; then record stop; else initial=1; record initial; fi ;;
    get-started-user-state) echo RUNNING_UNLOCKED ;;
    broadcast) args="$*"; result=${args#*--es result }; record "broadcast:${result%% *}" ;;
    *) return 1 ;;
  esac
}
complete_verified_mount() { write_boot_status VERIFIED; }
remove_failed_urv_mounts() { record remove; }
target_is_mounted() { return 1; }
disable_module() { record disable; : >"$MODDIR/disable"; }
# Stop the outer loop before the next locked pass. No recovery command can run here.
run_boot_recovery_attempt() {
  if [ "$boot_recovery_retry" = 1 ]; then
    record retry
    printf '%s\n' INCOMPLETE_TRANSACTION >"$MODDIR/boot-result"
    return 0
  fi
  (
    trap finish_boot_service EXIT
    added=0
    using_nomount=0
    checked=0 initial=0 prepared=0
    write_boot_status VERIFYING
    eval "$preflight"
    checked=1
    eval "$start"
    eval "$branch"
    record fallback
  )
  pass=$(cat "$MODDIR/boot-result")
}
failures=0
check() {
  actual="$(head -n 1 "$fixture/boot-status"):$pass:$(cat "$fixture/actions")"
  if [ "$actual" = "$1" ] && grep -Fxq 'source=service' "$fixture/boot-status" &&
      grep -Fxq "boot_id=$boot_id" "$fixture/boot-status" &&
      grep -Fxq "transaction_id=$URV_TRANSACTION_ID" "$fixture/boot-status"; then
    echo "PASS post_add/$scenario"
  else
    echo "FAIL post_add/$scenario: '$actual', expected '$1' with current checkpoint"
    failures=1
  fi
}
for scenario in first_uid_rule first_ps_rule first_ps_unknown first_ps_clear first_ps_cover first_ps_owner \
    exit_hash_changed exit_hash_failed exit_shadow_changed exit_shadow_failed exit_shadow_stable \
    split_layout_failed hash_changed_layout_failed path_layout_changed hash_layout_changed \
    path_failed_hash_changed split_list_failed owner_list_failed first_list_failed list_failed \
    owner_failed uid_failed ps_failed ps_after_stop_failed path_failed hash_failed read_layout_failed invalid_counts \
    wait_empty wait_alternate wait_extra wait_unavailable wait_survivor     path_truncated path_relative path_error path_duplicate path_incomplete path_blank path_truncated_hash_changed \
    retry_clear retry_moved retry_moved_owned retry_clear_unreadable retry_moved_unreadable retry_covered \
    retry_list_failed retry_owned exit_clear exit_moved deadline_clear exit_split retry_split exit_split_read \
    fresh_foreign fresh_unknown fresh_root fresh_during_stop fresh_moved fresh_before_add fresh_failed \
    owner_changed vanished conflict split_conflict survivor split_changed hash_changed rejected healthy; do
  rm -f "$fixture/listed" "$fixture/disable" "$fixture/boot-status" "$fixture/raced"
  case "$scenario" in exit_shadow_*) URV_PRESERVE_STOCK=1 ;; *) URV_PRESERVE_STOCK=0 ;; esac
  : >"$fixture/actions"
  ticks=0
  run_boot_recovery
  case "$scenario" in
    first_ps_unknown) check 'DEFERRED:NOMOUNT_HANDOFF:initial add ' ;;
    first_uid_rule|first_ps_*) check 'REPAIR_REQUIRED:REPAIR_REQUIRED:initial add broadcast:REPAIR_REQUIRED retry ' ;;
    exit_hash_failed|exit_shadow_failed) check 'DEFERRED:NOMOUNT_HANDOFF:initial add stop ' ;;
    exit_shadow_stable) check 'VERIFIED:VERIFIED:initial add stop refreshed broadcast:VERIFIED ' ;;
    healthy) check 'VERIFIED:VERIFIED:initial add stop broadcast:VERIFIED ' ;;
    fresh_foreign) check 'REPAIR_REQUIRED:REPAIR_REQUIRED:broadcast:REPAIR_REQUIRED retry ' ;;
    fresh_unknown|fresh_root) check 'DEFERRED:DEFERRED:retry ' ;;
    fresh_during_stop) check 'REPAIR_REQUIRED:REPAIR_REQUIRED:initial broadcast:REPAIR_REQUIRED retry ' ;;
    fresh_moved|fresh_before_add|fresh_failed) check 'DEFERRED:DEFERRED:initial retry ' ;;
    rejected) check 'DEFERRED:DEFERRED:initial add fallback retry ' ;;
    first_list_failed) check 'DEFERRED:DEFERRED:initial add retry ' ;;
    list_failed|owner_failed|uid_failed|ps_failed|path_failed|hash_failed|read_layout_failed|invalid_counts)
      check 'DEFERRED:NOMOUNT_HANDOFF:initial add ' ;;
    path_truncated|path_relative|path_error|path_duplicate|path_incomplete|path_blank)
      check 'DEFERRED:NOMOUNT_HANDOFF:initial add ' ;;
    ps_after_stop_failed|wait_unavailable) check 'DEFERRED:NOMOUNT_HANDOFF:initial add stop ' ;;
    retry_owned) check 'VERIFIED:VERIFIED:initial add stop stop broadcast:VERIFIED ' ;;
    retry_list_failed|exit_split_read) check 'DEFERRED:NOMOUNT_HANDOFF:initial add stop ' ;;
    wait_*|retry_*|exit_*|deadline_clear)
      check 'REPAIR_REQUIRED:REPAIR_REQUIRED:initial add stop broadcast:REPAIR_REQUIRED retry ' ;;
    conflict|split_conflict) check 'REPAIR_REQUIRED:NOMOUNT_HANDOFF:initial add broadcast:REPAIR_REQUIRED ' ;;
    survivor) check 'DEFERRED:NOMOUNT_HANDOFF:initial add stop ' ;;
    split_changed|hash_changed) check 'VERIFY_FAILED:VERIFY_FAILED:initial add remove disable broadcast:VERIFY_FAILED ' ;;
    *) check 'REPAIR_REQUIRED:REPAIR_REQUIRED:initial add broadcast:REPAIR_REQUIRED retry ' ;;
  esac
done
# An unsupported CLI at the first locked check is not cached. The second
# probe can fail, or discover a driver with a real conflicting rule.
discovery=$(sed -n '/^find_nomount() {/,/^}/p' "$service" | sed 's|for nm in .*; do|for nm in /bin/true; do|')
[ -n "$preflight" ] && [ -n "$discovery" ] && [ -x /bin/true ] || exit 1
eval "$discovery"
timeout() {
  shift
  if [ "$1" = /bin/true ]; then
    shift
    case "$1" in
      version)
        record probe
        if [ "$round" = 1 ]; then
          if [ ! -f "$fixture/probed" ]; then : >"$fixture/probed"; echo 21; return 0; fi
          case "$scenario" in
            probe_failed) return 1 ;;
            probe_bad) echo malformed; return 0 ;;
            probe_old) echo 21; return 0 ;;
          esac
        fi
        echo 22 ;;
      rule)
        if [ "$scenario:$round" = probe_conflict:1 ]; then
          echo "$URV_STOCK_PATH -> /other/payload.apk"
        else
          mock_nm "$@"
        fi ;;
      *) return 1 ;;
    esac
  elif [ "$1" = /system/bin/ps ]; then
    echo '0 init'
  else
    "$@"
  fi
}
run_boot_recovery_attempt() {
  round=$((round + 1))
  [ "$round" -le 2 ] || exit 1
  (
    trap finish_boot_service EXIT
    using_nomount=0
    added=0
    nm_bin=''
    checked=0 initial=0 prepared=0
    write_boot_status VERIFYING
    eval "$preflight"
    checked=1
    eval "$start"
    eval "$branch"
    record fallback
  )
  pass=$(cat "$MODDIR/boot-result")
  if [ "$round" = 1 ]; then record "$(head -n 1 "$fixture/boot-status"):$pass"; fi
}
for scenario in probe_failed probe_bad probe_conflict probe_old; do
  rm -f "$fixture/probed" "$fixture/listed" "$fixture/disable" "$fixture/boot-status"
  : >"$fixture/actions"
  round=0
  ticks=0
  run_boot_recovery
  case "$scenario" in
    probe_conflict) first='broadcast:REPAIR_REQUIRED REPAIR_REQUIRED:REPAIR_REQUIRED' ;;
    probe_old) first='initial probe probe probe fallback DEFERRED:DEFERRED' ;;
    *) first='DEFERRED:DEFERRED' ;;
  esac
  check "VERIFIED:VERIFIED:probe probe $first probe initial add stop broadcast:VERIFIED "
done
[ "$failures" = 0 ]
