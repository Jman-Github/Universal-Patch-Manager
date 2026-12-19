#!/bin/sh
# Run from repository root. Production functions, mocked Android commands, no root.
set -eu
for function in installed_user_ids apk_hash package_snapshot_matches read_apk_paths split_set_matches read_package_state \
    wait_for_package_manager acquire_ready_package_lock read_redirect_layout record_pending_stop \
    write_boot_status wait_for_feedback_user notify_boot_result finish_boot_service; do
  eval "$(sed -n "/^$function() {/,/^}/p" app/src/main/assets/root/service.sh)"
done
# Exercise persisted opt-out, legacy state, and rejection of an invalid value.
(
  eval "$(sed -n '/^load_state() {/,/^}/p' app/src/main/assets/root/service.sh)"
  state_dir="$(mktemp -d)"
  trap 'rm -rf "$state_dir"' EXIT
  state_file="$state_dir/state.env"
  stat() {
    case "$2" in
      %a) echo 600 ;;
      %u:%g) echo 0:0 ;;
      *) return 1 ;;
    esac
  }
  log_status() { :; }
  printf '%s\n' URV_STATE_VERSION=1 URV_PREFER_NOMOUNT=0 >"$state_file"
  load_state
  [ "$URV_PREFER_NOMOUNT" = 0 ]
  printf '%s\n' URV_STATE_VERSION=1 >"$state_file"
  load_state
  [ "$URV_PREFER_NOMOUNT" = 1 ]
  printf '%s\n' URV_STATE_VERSION=1 URV_PREFER_NOMOUNT=invalid >"$state_file"
  if load_state; then exit 1; fi
)
# A broken installed CLI cannot authorize cleanup or bind fallback.
(
  for function in redirect_patched remove_nomount_rule root_mount_layout_valid; do
    eval "$(sed -n "/^$function() {/,/^}/p" app/src/main/assets/root/service.sh)"
  done
  nm_bin=''
  URV_PRESERVE_STOCK=0
  target_mount_counts() { echo 1:1; }
  target_payload_layer_counts() { echo 1:0; }
  target_matches_patched_inode() { return 0; }
  for outcome in absent old error malformed supported; do
    bin=/bin/true
    [ "$outcome" != absent ] || bin=/no-such-nm
    eval "$(sed -n '/^find_nomount() {/,/^}/p' app/src/main/assets/root/service.sh | sed "s|for nm in .*; do|for nm in $bin; do|")"
    timeout() {
      case "$outcome" in
        old) echo '21 (410)' ;;
        error) return 1 ;;
        malformed) echo 'unknown' ;;
        supported) echo '22 (605)' ;;
      esac
    }
    status=0
    find_nomount || status=$?
    case "$outcome" in
      absent|old) [ "$status" = 1 ]; root_mount_layout_valid ;;
      supported) [ "$status:$nm_bin" = "0:$bin" ] ;;
      *) [ "$status" = 2 ] || { echo "Probe treated $outcome as absent"; exit 1; }
         if remove_nomount_rule || root_mount_layout_valid; then exit 1; fi
         status=0; redirect_patched || status=$?
         [ "$status" = 3 ] ;;
    esac
  done
)
# Exercise the real rule classifier with representative NoMount CLI output.
(
  eval "$(sed -n '/^nomount_state() {/,/^}/p' app/src/main/assets/root/service.sh)"
  URV_STOCK_PATH=/stock.apk
  URV_PATCHED_PATH=/patched.apk
  timeout() { shift; "$@"; }
  nm_bin=mock_nm
  deleted=0
  mock_nm() {
    if [ "$1 $2" = 'rule del' ]; then deleted=1; sample=''; return 0; fi
    [ "$sample" != error ] && printf '%s\n' "$sample"
  }
  sample='/stock.apk -> /patched.apk [UID: 0-4294967295 excl 1000]'
  [ "$(nomount_state)" = owned ]
  sample='/stock.apk -> /patched.apk'
  [ "$(nomount_state)" = conflict ]
  sample='/other.apk -> /stock.apk'
  [ "$(nomount_state)" = clear ]
  sample='/stock.apk'
  if nomount_state; then echo 'Truncated target row was accepted' >&2; exit 1; fi
  sample="$(printf '%s\n%s' '/stock.apk -> /patched.apk [UID: 0-4294967295 excl 1000]' '/stock.apk')"
  if nomount_state; then echo 'Owned row with truncated row was accepted' >&2; exit 1; fi
  sample=error
  if nomount_state; then exit 1; fi
  for function in redirect_patched remove_nomount_rule root_mount_layout_valid; do
    eval "$(sed -n "/^$function() {/,/^}/p" app/src/main/assets/root/service.sh)"
  done
  find_nomount() { return 0; }
  log=/dev/null
  nomount_scope=scope
  # A truncated listing cannot authorize deleting an owned rule.
  sample='/stock.apk'
  status=0
  remove_nomount_rule || status=$?
  [ "$status" = 2 ] && [ "$deleted" = 0 ] || { echo 'Truncated listing authorized removal' >&2; exit 1; }
  sample="$(printf '%s\n%s' '/stock.apk -> /patched.apk [UID: 0-4294967295 excl 1000]' '/stock.apk')"
  status=0
  remove_nomount_rule || status=$?
  [ "$status" = 2 ] && [ "$deleted" = 0 ] || { echo 'Owned row with truncated listing authorized removal' >&2; exit 1; }
  sample='/stock.apk -> /patched.apk [UID: 0-4294967295 excl 1000]'
  remove_nomount_rule
  [ "$deleted" = 1 ]
  nomount_state() { printf '%s\n' "$state"; }
  mock_nm() { state=$after_add; return "$add_code"; }
  URV_PREFER_NOMOUNT=0
  state=clear; after_add=owned; add_code=0; status=0
  redirect_patched || status=$?
  [ "$status:$state" = "1:clear" ]
  state=conflict; status=0
  redirect_patched || status=$?
  [ "$status" = 2 ]
  unset URV_PREFER_NOMOUNT
  state=clear; after_add=owned; add_code=124
  redirect_patched
  for add_code in 0 124 137 143; do
    state=clear; after_add=clear; status=0
    redirect_patched || status=$?
    [ "$status" = 2 ]
  done
  state=clear; after_add=clear; add_code=1; status=0
  redirect_patched || status=$?
  [ "$status" = 1 ]
  state=clear; after_add=conflict; add_code=0; status=0
  redirect_patched || status=$?
  [ "$status" = 2 ]
  state=owned; after_add=clear; add_code=124
  remove_nomount_rule
  state=owned; after_add=owned
  if remove_nomount_rule; then exit 1; fi
  state=conflict
  using_nomount=0
  target_mount_counts() { echo 1:1; }
  target_payload_layer_counts() { echo 1:0; }
  target_matches_patched_inode() { return 0; }
  URV_PRESERVE_STOCK=0
  if root_mount_layout_valid; then exit 1; fi
  state=clear
  root_mount_layout_valid
)
URV_PACKAGE=com.example.app
URV_USER_ID=0
URV_TOPOLOGY=SINGLE
URV_STOCK_SPLITS=''
URV_STOCK_PATH=/data/app/example/base.apk
URV_VERSION_NAME=1.0
URV_VERSION_CODE=42
URV_ENABLED=1
boot_completed=1
getprop() { echo "$boot_completed"; }
scenario=ready
timeout() { shift; "$@"; }
am() { [ "$1" = broadcast ]; }
pm() {
  case "$*" in
    "list users")
      echo 'UserInfo{0:Owner:13} running'
      [ "$scenario" != users_failure ] || return 1 ;;
    "list packages --user "*)
      [ "$scenario" != packages_failure ] || return 1
      [ "$scenario" = absent ] || echo "package:$URV_PACKAGE" ;;
    "path "*)
      [ "$scenario" != path_failure ] || return 1
      [ "$scenario" != path_empty ] || return 0
      if [ "$scenario" = split_reordered ]; then
        echo 'package:/data/app/example/split.apk'
        echo 'package:/data/app/example/base.apk'
        return 0
      fi
      echo 'package:/data/app/example/base.apk'
      [ "$scenario" != split ] || echo 'package:/data/app/example/split.apk' ;;
    "list packages -d "*)
      [ "$scenario" != enabled_failure ] || return 1
      [ "$scenario" != disabled ] || echo "package:$URV_PACKAGE" ;;
    *) return 1 ;;
  esac
  return 0
}
dumpsys() {
  [ "$scenario" != version_failure ] || return 1
  [ "$scenario" != version_empty ] || return 0
  case "$scenario" in
    version_malformed) printf '  versionName=1.0\n  versionCode=4? minSdk=23\n' ;;
    version_trailing) printf '  versionName=1.0\n  versionCode=42x minSdk=23\n' ;;
    version_standalone) printf '  versionName=1.0\n  versionCode=42\n' ;;
    *) printf '  versionName=1.0\n  versionCode=42 minSdk=23\n' ;;
  esac
}
cmd() { echo 'Unexpected launcher query during mount readiness' >&2; exit 1; }
for scenario in ready split disabled; do
  read_package_state
  [ "$current_version_code" = 42 ]
  case "$scenario" in
    ready) [ "$path_count:$current_enabled" = 1:1 ] ;;
    split) [ "$path_count" = 2 ] ;;
    disabled) [ "$current_enabled" = 0 ] ;;
  esac
done
# A confirmed ownership change must reach cleanup even if a later path query would fail.
(
  installed_user_ids() { printf '0\n10\n'; }
  scenario=path_failure
  read_package_state || { echo 'Path query hid the extra Android user'; exit 1; }
  [ "$installed_users" = "$(printf '0\n10')" ]
)
for scenario in users_failure packages_failure path_failure path_empty version_failure version_empty enabled_failure version_malformed version_trailing; do
  if read_package_state; then echo "Unexpected success: $scenario" >&2; exit 1; fi
done
scenario=version_standalone
read_package_state
[ "$current_version_code" = 42 ]
scenario=absent
read_package_state
[ -z "$installed_users" ]
# An incomplete boot registry must not prove removal or compatibility changes.
boot_completed=0
if read_package_state; then echo 'Early absence was accepted' >&2; exit 1; fi
scenario=ready
read_package_state
URV_VERSION_CODE=43
if read_package_state; then echo 'Early identity mismatch was accepted' >&2; exit 1; fi
URV_VERSION_CODE=42
boot_completed=1
# Verify the complete recorded split set, including same-version content changes.
scenario=split
URV_TOPOLOGY=SPLIT
fixture_hash=$(printf '%064d' 0)
URV_STOCK_SPLITS="split.apk:$fixture_hash"
sha256sum() { printf '%s  %s\n' "$fixture_hash" "$1"; }
read_package_state
[ "$split_compatible" = 1 ]
scenario=split_reordered
read_package_state
[ "$current_path" = /data/app/example/base.apk ]
[ "$split_compatible" = 1 ]
scenario=ready
if split_set_matches refresh; then echo 'Missing split was accepted' >&2; exit 1; fi
scenario=split
fixture_hash=$(printf '%064d' 1)
read_package_state
[ "$split_compatible" = 0 ]
URV_STOCK_SPLITS="split.apk:$fixture_hash split.apk:$fixture_hash"
read_package_state
[ "$split_compatible" = 0 ]
URV_STOCK_SPLITS="../split.apk:$fixture_hash"
read_package_state
[ "$split_compatible" = 0 ]
URV_STOCK_SPLITS="missing.apk:$fixture_hash"
read_package_state
[ "$split_compatible" = 0 ]
URV_STOCK_SPLITS=''
URV_TOPOLOGY=SINGLE
# A foreign split in a Zygote must fail preflight before any bind mount is attempted.
eval "$(sed -n '/^mount_and_verify_zygotes() {/,/^}/p' app/src/main/assets/root/service.sh)"
live_zygote_pids() { echo 123; }
validate_zygote() { return 0; }
namespace_splits_match() { return 1; }
nsenter() { echo 'Unexpected namespace mutation' >&2; exit 1; }
if mount_and_verify_zygotes; then echo 'Foreign split was accepted' >&2; exit 1; fi
# Virtual clock exercises retries without waiting five real minutes.
MODDIR="$(mktemp -d)"
transaction_dir="$MODDIR"
trap 'rm -rf "$MODDIR"' EXIT
ticks=0
attempts=0
awk() {
  case "$1" in
    *'printf "%.0f"'*) echo "$((ticks * 1000))" ;;
    *) echo "$ticks" ;;
  esac
}
sleep() { ticks=$((ticks + $1)); }
boot_id=test-boot
URV_TRANSACTION_ID=test-transaction
boot_started_epoch=1000
boot_started_uptime=0
log_status() { :; }
# An old checkpoint is replaced by a record for this boot.
printf 'INCOMPLETE_TRANSACTION\nboot_id=old-boot\n' >"$transaction_dir/boot-status"
write_boot_status WAITING_FOR_PACKAGE_MANAGER
[ "$(head -n 1 "$transaction_dir/boot-status")" = WAITING_FOR_PACKAGE_MANAGER ]
grep -Fx 'boot_id=test-boot' "$transaction_dir/boot-status" >/dev/null
ticks=15
write_boot_status VERIFIED
grep -Fx 'elapsed_seconds=15' "$transaction_dir/boot-status" >/dev/null
[ "$status_elapsed_ms" = 15000 ]
finish_boot_service
[ "$(head -n 1 "$transaction_dir/boot-status")" = VERIFIED ]
write_boot_status MOUNTING
finish_boot_service
[ "$(head -n 1 "$transaction_dir/boot-status")" = DEFERRED ]
# A failed checkpoint must stop the pass before it can change the redirect.
mount_start="$(sed -n '/^write_boot_status MOUNTING/,/^if redirect_patched; then/p' app/src/main/assets/root/service.sh | sed '$d')"
[ -n "$mount_start" ]
(
  write_boot_status() { return 1; }
  stop_and_wait() { : >"$MODDIR/stopped"; }
  chcon() { :; }
  URV_PRESERVE_STOCK=0
  URV_PATCHED_PATH=/patched.apk
  eval "$mount_start"
  : >"$MODDIR/reached-redirect"
) || exit 1
[ ! -e "$MODDIR/stopped" ] && [ ! -e "$MODDIR/reached-redirect" ] || exit 1
# Verify the actual post-add branch, including its handoff to the retry loop.
redirect_branch="$(sed -n '/^if redirect_patched; then$/,/^fi$/p' app/src/main/assets/root/service.sh)"
[ -n "$redirect_branch" ]
for rule in clear owned counts_failed; do
  (
    URV_STOCK_PATH=/stock.apk
    URV_USER_ID=10
    URV_PRESERVE_STOCK=0
    URV_PATCHED_SHA256=$(printf '%064d' 1)
    eval "$(sed -n '/^mounted_hashes_match() {/,/^}/p' app/src/main/assets/root/service.sh)"
    redirect_patched() { return 0; }
    target_is_mounted() { [ "$rule" != counts_failed ] || return 2; return 1; }
    target_mount_counts() { [ "$rule" != counts_failed ] || return 1; echo 0:0; }
    nomount_state() { [ "$rule" = clear ] && echo clear || echo owned; }
    installed_user_ids() { echo "$URV_USER_ID"; }
    sha256sum() { echo "$URV_PATCHED_SHA256"; }
    awk() { command awk "$@"; }
    split_set_matches() { return 0; }
    remove_failed_urv_mounts() { return 0; }
    disable_module() { : >"$MODDIR/disabled"; }
    stop_and_wait() { [ "${1:-}" = "$URV_USER_ID" ]; }
    complete_verified_mount() { write_boot_status VERIFIED; }
    notify_boot_result() { :; }
    trap finish_boot_service EXIT
    write_boot_status MOUNTING
    eval "$redirect_branch"
  )
  result="$(cat "$MODDIR/boot-result")"
  [ ! -f "$MODDIR/disabled" ] || { echo "Disabled module on $rule redirect"; exit 1; }
  case "$rule:$result" in
    clear:REPAIR_REQUIRED|owned:VERIFIED|counts_failed:NOMOUNT_HANDOFF) : ;;
    *) echo "Unexpected post-add outcome: $rule:$result"; exit 1 ;;
  esac
done
# A successful empty owner list needs a cleanup retry. A failed list proves nothing.
failures=0
for owner in absent unavailable absent_during_refresh; do
  (
    URV_PRESERVE_STOCK=0
    URV_PATCHED_SHA256=$(printf '%064d' 1)
    eval "$(sed -n '/^mounted_hashes_match() {/,/^}/p' app/src/main/assets/root/service.sh)"
    redirect_patched() { return 0; }
    target_is_mounted() { return 1; }
    target_mount_counts() { echo 0:0; }
    nomount_state() { echo owned; }
    sha256sum() { echo "$URV_PATCHED_SHA256"; }
    awk() { command awk "$@"; }
    split_set_matches() { [ "$owner" != absent_during_refresh ] || return 2; }
    installed_user_ids() { [ "$owner" != unavailable ]; }
    eval "$(sed -n '/^stop_and_wait() {/,/^}/p' app/src/main/assets/root/service.sh)"
    notify_boot_result() { :; }
    trap finish_boot_service EXIT
    write_boot_status MOUNTING
    eval "$redirect_branch"
  )
  result="$(cat "$MODDIR/boot-result")"
  case "$owner:$result" in
    absent:REPAIR_REQUIRED|absent_during_refresh:REPAIR_REQUIRED|unavailable:NOMOUNT_HANDOFF) : ;;
    *) echo "Unexpected post-add ownership outcome: $owner:$result"; failures=1 ;;
  esac
done
# Check ownership before multi-user cleanup can stop either user's app.
cleanup="$(sed -n '/^write_boot_status VERIFYING$/,/^expected_path_count=1$/p' app/src/main/assets/root/service.sh)"
[ -n "$cleanup" ]
for rule in conflict unreadable owned; do
  : >"$MODDIR/actions"
  (
    installed_user_ids() { printf '0\n10\n'; }
    scenario=path_failure
    read_package_state
    find_nomount() { return 0; }
    nomount_state() { [ "$rule" != unreadable ] || return 1; echo "$rule"; }
    stop_and_wait() { echo stop >>"$MODDIR/actions"; }
    target_mount_counts() { echo 0:0; }
    remove_zygote_payload_mounts() { [ "$1" = preflight ]; }
    remove_target_mounts() { echo cleanup >>"$MODDIR/actions"; }
    disable_module() { echo disable >>"$MODDIR/actions"; }
    eval "$cleanup"
    exit 1
  )
  if [ "$rule" = owned ]; then
    [ "$(cat "$MODDIR/actions")" = "$(printf 'stop\ncleanup\ndisable')" ] || exit 1
  elif [ -s "$MODDIR/actions" ]; then
    echo "Cross-user cleanup mutated a $rule target"; failures=1
  fi
done
[ "$failures" = 0 ]
# Readiness allows an immediate attempt, with no startup settling delay.
ticks=0
read_package_state() { attempts=$((attempts + 1)); return 0; }
wait_for_package_manager
[ "$attempts:$ticks" = 1:0 ]
attempts=0
read_package_state() { attempts=$((attempts + 1)); [ "$attempts" -ge 4 ]; }
wait_for_package_manager
[ "$attempts:$ticks" = 4:3 ]
read_package_state() { return 1; }
ticks=0
if wait_for_package_manager; then exit 1; fi
[ "$ticks" = 300 ]
for marker in disable remove active.json; do
  : >"$MODDIR/$marker"
  ticks=0
  if wait_for_package_manager; then exit 1; fi
  [ "$ticks" = 0 ]
  rm "$MODDIR/$marker"
done
# The locked query can fail after the unlocked readiness probe succeeds.
locked_package="$URV_PACKAGE"
log_status() { :; }
load_state() { loads=$((loads + 1)); }
acquire_package_lock() {
  acquisitions=$((acquisitions + 1))
  [ "$scenario" != interrupted ] || [ "$acquisitions" != 2 ] ||
    : >"$transaction_dir/active.json"
}
release_package_lock() { releases=$((releases + 1)); }
sleep() {
  [ "$boot_lock_held" = 0 ] || { echo 'Retry slept with lock held' >&2; exit 1; }
  ticks=$((ticks + $1))
}
for scenario in transient persistent interrupted; do
  ticks=0
  attempts=0
  acquisitions=0
  releases=0
  loads=0
  boot_lock_held=0
  read_package_state() {
    attempts=$((attempts + 1))
    if [ "$scenario" = persistent ]; then
      [ "$boot_lock_held" = 0 ]
    else
      [ "$attempts" != 2 ]
    fi
  }
  if acquire_ready_package_lock; then
    [ "$scenario" = transient ]
    [ "$attempts:$acquisitions:$releases:$loads:$ticks:$boot_lock_held" = 4:2:1:2:1:1 ]
  else
    case "$scenario" in
      persistent)
        [ "$ticks:$acquisitions:$releases:$boot_lock_held" = 300:300:300:0 ] ;;
      interrupted)
        [ "$acquisitions:$loads" = 2:1 ]
        [ "$(head -n 1 "$transaction_dir/boot-status")" = INCOMPLETE_TRANSACTION ]
        rm "$transaction_dir/active.json" "$transaction_dir/boot-status" ;;
      *) exit 1 ;;
    esac
  fi
done
echo 'Root service readiness and locked retry tests passed'
