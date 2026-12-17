#!/system/bin/sh
# Late verification and fail-safe reconciliation for a committed UPM mount.
# Match Manager's FLAG_MOUNT_MASTER shell: a private root-manager namespace
# can disappear with this service and leave the global APK target unmounted.
if [ "$(readlink /proc/self/ns/mnt)" != "$(readlink /proc/1/ns/mnt)" ]; then
  exec nsenter --mount=/proc/1/ns/mnt -- /system/bin/sh "$0" "$@"
fi
MODDIR=${0%/*}
state_file="$MODDIR/state.env"
log="$MODDIR/log.txt"
exec >>"$log" 2>&1

log_status() {
  echo "$(date +%s 2>/dev/null || echo 0) [service] $*"
}

# Code adapted from Morphe, see third-party/NOTICE for more information.
# https://github.com/MorpheApp/morphe-manager/pull/1271
# NoMount redirects the stock APK to the patched one in the kernel for every UID
# but system_server, so the mount table stays clean and PackageManager keeps
# scanning the stock APK. UID scopes need protocol 22 from the loaded driver.
nomount_scope="--uid-range all --uid-excluded 1000-1000"
using_nomount=0
nm_bin=""

find_nomount() {
  # Once selected, a missing CLI is an inspection failure, not proof of no rules.
  [ -z "$nm_bin" ] || return 0
  # 1 means absent or unsupported. 2 means a probe failed and rules may be live.
  probe_status=1
  for nm in /data/adb/modules/nomount/bin/nm /data/adb/ksu/bin/nm /data/adb/ap/bin/nm; do
    [ -x "$nm" ] || continue
    protocol="$(timeout 10 "$nm" version 2>/dev/null)" || { probe_status=2; continue; }
    case "${protocol%% *}" in ''|*[!0-9]*) probe_status=2; continue ;; esac
    if [ "${protocol%% *}" -ge 22 ]; then
      nm_bin="$nm"
      return 0
    fi
  done
  return "$probe_status"
}

# Refuse mixed or foreign rules. A failed listing is not an empty listing.
nomount_state() {
  rules="$(timeout 15 "$nm_bin" rule list)" || return 1
  # An explicit empty current path means the package moved or became unreadable.
  # Only the committed rule is ours to remove. Check both targets in one listing.
  printf '%s\n' "$rules" | awk -v path="$URV_STOCK_PATH" -v payload="$URV_PATCHED_PATH" \
      -v current="${1-$URV_STOCK_PATH}" '
    function targets(line, prefix) {
      return line == prefix || (index(line, prefix) == 1 &&
        index(" \t", substr(line, length(prefix) + 1, 1)) > 0)
    }
    targets($0, path) {
      if ($0 == path) { uncertain=1; next }
      count++
      if ($0 == path " -> " payload " [UID: 0-4294967295 excl 1000]") owned++
      next
    }
    NF && current == "" { uncertain=1 }
    current != "" && $0 == current { uncertain=1 }
    current != "" && targets($0, current) { conflict=1 }
    END {
      if (conflict || count > 1 || count != owned) print "conflict"
      else if (uncertain) exit 1
      else print (owned ? "owned" : "clear")
    }
  '
}

remove_nomount_rule() {
  find_nomount || { [ "$?" = 1 ] && return 0; return 2; }
  # Repeat the locked check on both targets, including an explicitly unknown
  # owner path. Only the committed rule can ever be ours to delete.
  removal_rule="$(nomount_state "${current_path-}")" || return 2
  case "$removal_rule" in
    clear) return 0 ;;
    owned) timeout 30 "$nm_bin" rule del $nomount_scope "$URV_STOCK_PATH" || : ;;
    *) return 1 ;;
  esac
  removal_rule="$(nomount_state "${current_path-}")" || return 2
  [ "$removal_rule" = clear ]
}

redirect_patched() {
  # Only confirmed absence or an unsupported driver permits bind fallback.
  # A failed probe, like a failed listing, leaves verification pending.
  find_nomount || { [ "$?" = 1 ] && return 1; return 3; }
  redirect_rule="$(nomount_state)" || return 3
  [ "$redirect_rule" = clear ] || return 2
  [ "${URV_PREFER_NOMOUNT:-1}" = 1 ] || return 1
  add_status=0
  timeout 30 "$nm_bin" rule add $nomount_scope "$URV_STOCK_PATH" "$URV_PATCHED_PATH" 2>>"$log" || add_status=$?
  # The driver may install the rule before the CLI times out. The live rule
  # table decides whether to verify the redirect or allow a bind fallback.
  redirect_rule="$(nomount_state)" || {
    # We checked stock before this add. A successful or timed-out add can
    # leave a live redirect even if its first confirmation could not run.
    if [ "$add_status" = 0 ] || [ "$add_status" -ge 124 ]; then
      pending_redirect=$URV_TRANSACTION_ID
    fi
    return 3
  }
  case "$redirect_rule" in
    owned) return 0 ;;
    clear)
      # A timeout or signal leaves completion uncertain. Only an ordinary CLI
      # rejection permits falling back to a bind mount.
      [ "$add_status" -gt 0 ] && [ "$add_status" -lt 124 ] && return 1
      ;;
  esac
  return 2
}

run_boot_recovery_attempt() {
  /system/bin/sh "$MODDIR/service.sh" --urv-recovery-attempt "$recovery_deadline" \
    "$boot_recovery_retry" "$pending_bind_stop" "$original_transaction" "$pending_redirect"
}

# Boot Binder services can fail transiently even after a readiness probe succeeds.
# Retry the complete, locked verification pass without launching Manager. Terminal
# incompatibility and active transactions stay with the existing recovery policy.
run_boot_recovery() {
  boot_recovery_retry=0
  original_transaction=''
  pending_redirect=''
  pending_bind_stop=''
  recovery_status=''
  recovery_deadline="${1:-$(($(awk '{print int($1)}' /proc/uptime) + 600))}"
  while :; do
    [ ! -f "$MODDIR/disable" ] && [ ! -f "$MODDIR/remove" ] || return 0
    recovery_now="$(awk '{print int($1)}' /proc/uptime)" || return 1
    [ "$recovery_now" -lt "$recovery_deadline" ] || {
      log_status "Boot recovery retry deadline reached; leaving recovery for Manager"
      return 0
    }
    rm -f "$MODDIR/boot-result"
    run_boot_recovery_attempt
    boot_recovery_retry=1
    [ -f "$MODDIR/boot-result" ] || {
      log_status "Boot recovery stopped before a safe state could be loaded"
      return 1
    }
    # Retry count is not evidence that anyone replaced an existing redirect.
    {
      IFS= read -r recovery_status || return 1
      IFS= read -r original_transaction || original_transaction=''
      IFS= read -r pending_redirect || pending_redirect=''
    } <"$MODDIR/boot-result"
    pending_bind_stop=''
    case "$recovery_status" in
      BIND_STOP_PENDING:*) pending_bind_stop="${recovery_status#*:}" ;;
      VERIFIED|REPATCH_REQUIRED|VERIFY_FAILED|INCOMPLETE_TRANSACTION|NOMOUNT_HANDOFF) return 0 ;;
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

if [ "${1:-}" != --urv-recovery-attempt ]; then
  run_boot_recovery
  exit $?
fi
boot_recovery_deadline="${2:-0}"
# Older launchers pass a retry bit in $3. Never treat it as a transaction ID.
pending_bind_stop="${4:-}"
original_transaction="${5:-}"
pending_redirect="${6:-}"
case "$boot_recovery_deadline" in ''|*[!0-9]*) exit 1 ;; esac
rm -f "$MODDIR/boot-result" || exit 1
if [ "$#" = 2 ]; then
  # A launcher still running the old script forwards only its deadline. It
  # cannot carry pending stops between passes or recognize a NoMount handoff.
  # Own the remaining retries here. Our children always receive all six args.
  run_boot_recovery "$boot_recovery_deadline" || exit 1
  case "$recovery_status" in
    VERIFIED|REPATCH_REQUIRED|VERIFY_FAILED|INCOMPLETE_TRANSACTION) ;;
    *)
      # Stop the old loop without changing boot-status or sending feedback.
      (umask 077; echo INCOMPLETE_TRANSACTION >"$MODDIR/boot-result") || exit 1 ;;
  esac
  exit 0
fi

disable_module() {
  : >"$MODDIR/disable" || return 1
  sync
}

mountinfo_root_alias() {
  case "$1" in
    /data/*) printf '%s\n' "${1#/data}" ;;
    *) printf '%s\n' "$1" ;;
  esac
}

known_mount_sources() {
  rollback_path="${MODDIR%/*}/.$URV_PACKAGE-revanced.urv-rollback/$URV_PACKAGE.apk"
  backup_path="/data/adb/urv/transactions/$URV_PACKAGE/backup/module/$URV_PACKAGE.apk"
  rollback_shadow_path="${MODDIR%/*}/.$URV_PACKAGE-revanced.urv-rollback/$URV_PACKAGE-stock.apk"
  backup_shadow_path="/data/adb/urv/transactions/$URV_PACKAGE/backup/module/$URV_PACKAGE-stock.apk"
  legacy_path="/data/adb/revanced/$URV_PACKAGE/$URV_PACKAGE.apk"
  for source in "$URV_PATCHED_PATH" "$URV_STOCK_SHADOW_PATH" "$rollback_path" "$backup_path" \
      "$rollback_shadow_path" "$backup_shadow_path" "$legacy_path"; do
    [ -n "$source" ] || continue
    printf '%s\n' "$source"
    root_alias="$(mountinfo_root_alias "$source")" || return 1
    [ "$root_alias" = "$source" ] || printf '%s\n' "$root_alias"
  done
}

installed_user_ids() {
  user_dump="$(timeout 10 pm list users 2>/dev/null)" || return 1
  # Reject the entire snapshot if even one user or package row is unreadable.
  users="$(printf '%s\n' "$user_dump" | awk -F '[{:]' '
    /^[[:space:]]*Users:[[:space:]]*$/ || !NF { next }
    /^[[:space:]]*UserInfo[{][0-9]+:.*[}]([[:space:]].*)?$/ {
      if ($2 > 2147483647 || seen[$2]++) exit 1
      print $2
      next
    }
    { exit 1 }
  ')" || return 1
  [ -n "$users" ] || return 1
  for user in $users; do
    packages="$(timeout 10 pm list packages --user "$user" "$URV_PACKAGE" 2>/dev/null)" || return 1
    [ -n "$packages" ] || continue
    printf '%s\n' "$packages" | awk -v pkg="$URV_PACKAGE" -v user="$user" '
      $0 !~ /^package:[a-zA-Z][a-zA-Z0-9_]*([.][a-zA-Z][a-zA-Z0-9_]*)+$/ || !index($0, pkg) { exit 1 }
      $0 == "package:" pkg { if (found++) exit 1; print user }
    ' || return 1
  done
}

# Every reader must prove a complete namespace snapshot before counting a
# target. A malformed unrelated row can hide a layer. Keep the program in
# the awk argument, not a multiline -v value, for Toybox compatibility.
mountinfo_rows='
  NF < 10 || /^ |  | $|[[:cntrl:]]/ ||
    $1 !~ /^[0-9]+$/ || $2 !~ /^[0-9]+$/ || $1 > 2147483647 || $2 > 2147483647 ||
    $3 !~ /^[0-9]+:[0-9]+$/ || substr($4,1,1) != "/" || substr($5,1,1) != "/" ||
    $6 !~ /^r[ow](,|$)/ || $(NF-3) != "-" || $NF !~ /^r[ow](,|$)/ || seen[$1+0]++ {
      invalid=1; exit
    }
  {
    for (i=7; i<NF-3; i++) if ($i == "-") { invalid=1; exit }
    if ($5 == "/") has_root=1
    point=$5
    gsub(/\\040/, " ", point)
    if (point != target) next
    root=$4
    source=$(NF-1)
    gsub(/\\040/, " ", root)
    gsub(/\\040/, " ", source)
  }
'

target_mount_counts() {
  # Toybox awk rejects literal newlines in -v values.
  allowed_sources="$(known_mount_sources)" || return 1
  URV_ALLOWED_SOURCES="$allowed_sources" awk -v target="$URV_STOCK_PATH" "$mountinfo_rows"'
    BEGIN { count=split(ENVIRON["URV_ALLOWED_SOURCES"], candidates, "\n") }
    {
      total++
      sub(/ \(deleted\)$/, "", root)
      sub(/ \(deleted\)$/, "", source)
      for (candidate=1; candidate<=count; candidate++) {
        if (root == candidates[candidate] || source == candidates[candidate]) owned=1
      }
      if (owned) urv++
      owned=0
    }
    END { if (invalid || !has_root) exit 1; print total+0 ":" urv+0 }
  ' /proc/self/mountinfo
}

target_matches_urv_inode() {
  # Only the visible target is namespace-specific. Compare it with our own files.
  target_inode="$("$@" stat -c '%d:%i' "$URV_STOCK_PATH" 2>/dev/null)" && valid_bind_inode "$target_inode" || return 2
  inode_miss=1
  rollback_path="${MODDIR%/*}/.$URV_PACKAGE-revanced.urv-rollback/$URV_PACKAGE.apk"
  backup_path="/data/adb/urv/transactions/$URV_PACKAGE/backup/module/$URV_PACKAGE.apk"
  rollback_shadow_path="${MODDIR%/*}/.$URV_PACKAGE-revanced.urv-rollback/$URV_PACKAGE-stock.apk"
  backup_shadow_path="/data/adb/urv/transactions/$URV_PACKAGE/backup/module/$URV_PACKAGE-stock.apk"
  legacy_path="/data/adb/revanced/$URV_PACKAGE/$URV_PACKAGE.apk"
  for source in "$URV_PATCHED_PATH" "$URV_STOCK_SHADOW_PATH" "$rollback_path" "$backup_path" \
      "$rollback_shadow_path" "$backup_shadow_path" "$legacy_path"; do
    # A missing or unreadable current payload cannot prove a private layer foreign.
    if [ "$#" = 0 ] || [ "$source" != "$URV_PATCHED_PATH" ]; then
      [ -f "$source" ] || continue
    fi
    source_inode="$(stat -c '%d:%i' "$source" 2>/dev/null)" && valid_bind_inode "$source_inode" || {
      inode_miss=2
      continue
    }
    if [ "$source_inode" = "$target_inode" ]; then
      [ -f "$source" ] || return 2
      return 0
    fi
  done
  return "$inode_miss"
}

# A deleted layer can outlive its APK. Before stopping the app, require an
# exact listing with the surviving APK, or state.env if both APKs are gone.
deleted_bind_payload() {
  [ "$MODDIR" = "/data/adb/modules/$URV_PACKAGE-revanced" ] &&
    [ "$URV_PATCHED_PATH" = "$MODDIR/$URV_PACKAGE.apk" ] &&
    [ -d "$MODDIR" ] && [ ! -L "$MODDIR" ] && [ -r "$MODDIR" ] && [ -x "$MODDIR" ] || return 1
  if [ "$URV_PRESERVE_STOCK" = 1 ]; then
    [ "$URV_STOCK_SHADOW_PATH" = "$MODDIR/$URV_PACKAGE-stock.apk" ] || return 1
  fi
  missing=$2
  case "$1:$URV_PRESERVE_STOCK:$missing" in
    shadow:1:"$URV_STOCK_SHADOW_PATH") witness=$URV_PATCHED_PATH; set -- -name '*.apk' ;;
    patched:1:"$URV_PATCHED_PATH") witness=$URV_STOCK_SHADOW_PATH; set -- -name '*.apk' ;;
    patched:0:"$URV_PATCHED_PATH"|both:1:"$URV_PATCHED_PATH")
      witness=$MODDIR/state.env; set -- -name '*.apk' -o -name state.env ;;
    *) return 1 ;;
  esac
  [ -f "$witness" ] && [ ! -L "$witness" ] || return 1
  listing="$(find "$MODDIR" -maxdepth 1 \( "$@" \) -print 2>&1 && printf complete)" || return 1
  [ "$listing" = "$witness
complete" ] && [ ! -e "$missing" ] && [ ! -L "$missing" ]
}

valid_bind_inode() {
  case "$1" in
    *[!0-9:]*|:*|*:|*:*:*) return 1 ;;
    *:*) return 0 ;;
    *) return 1 ;;
  esac
}

read_bind_payload_inode() {
  # Preserve even a blank output line on failure. Command substitution would
  # otherwise strip it and turn a partial read into an empty stat result.
  payload_inode="$(
    stat -c '%d:%i' "$1" 2>/dev/null || { code=$?; printf failed; exit "$code"; }
  )" || {
    [ "$?" = 1 ] && [ "$payload_inode" = failed ] && [ -n "$2" ] &&
      deleted_bind_payload "$2" "$1" || return 2
    return 1
  }
  valid_bind_inode "$payload_inode" || return 2
}

target_matches_patched_inode() {
  target_inode="$(stat -c '%d:%i' "$URV_STOCK_PATH" 2>/dev/null)" && valid_bind_inode "$target_inode" || return 2
  read_bind_payload_inode "$URV_PATCHED_PATH" "${1:-}" || return $?
  [ "$payload_inode" = "$target_inode" ] || return 1
  # The patched inode says nothing about a deleted layer below it.
  if [ "${1:-}" = shadow ]; then
    read_bind_payload_inode "$URV_STOCK_SHADOW_PATH" shadow || return $?
  fi
}

target_payload_layer_counts() {
  patched_root="$(mountinfo_root_alias "$URV_PATCHED_PATH")" || return 1
  shadow_root="$(mountinfo_root_alias "$URV_STOCK_SHADOW_PATH")" || return 1
  awk -v target="$URV_STOCK_PATH" \
    -v patched="$URV_PATCHED_PATH" -v patched_root="$patched_root" \
    -v shadow="$URV_STOCK_SHADOW_PATH" -v shadow_root="$shadow_root" "$mountinfo_rows"'
      {
        has_patched=has_shadow=0
        for (field=1; field<=2; field++) {
          path=(field == 1 ? root : source)
          deleted=sub(/ \(deleted\)$/, "", path)
          if (path == patched || path == patched_root) {
            has_patched=1
            if (deleted) patched_deleted=1
          }
          if (shadow != "" && (path == shadow || path == shadow_root)) {
            has_shadow=1
            if (deleted) shadow_deleted=1
          }
        }
        patched_count+=has_patched
        shadow_count+=has_shadow
      }
      END {
        if (invalid || !has_root) exit 1
        if (patched_deleted) suffix=(shadow_deleted ? ":both" : ":patched")
        else if (shadow_deleted) suffix=":shadow"
        print (patched_count+0) ":" (shadow_count+0) suffix
      }
    ' /proc/self/mountinfo
}

# Both redirect and bind checks need a complete, plausible total:owned pair.
read_redirect_layout() {
  redirect_layout="$(target_mount_counts)" || return 1
  case "$redirect_layout" in
    *[!0-9:]*|:*|*:|*:*:*|0[0-9]*|*:0[0-9]*) return 1 ;;
    *:*) [ "${redirect_layout%%:*}" -ge "${redirect_layout#*:}" ] 2>/dev/null || return 1 ;;
    *) return 1 ;;
  esac
  # Shared Zygotes skip their own table. Before a stop or rule deletion,
  # require a root stack we can actually detach. An inode proves one layer only.
  if [ "${1:-}" = cleanup ]; then
    [ "${redirect_layout%%:*}" -le 16 ] || return 1
    [ "${redirect_layout%%:*}" = "${redirect_layout#*:}" ] ||
      { [ "$redirect_layout" = 1:0 ] && target_matches_urv_inode; }
  fi
}

root_mount_layout_valid() {
  if [ "${using_nomount:-0}" = 1 ]; then
    layout_rule="$(nomount_state)" || return 2
    case "$layout_rule" in
      clear) ;;
      conflict) return 1 ;;
      owned) read_redirect_layout || return 2
             [ "$redirect_layout" = 0:0 ] && return 0 ;;
      *) return 2 ;;
    esac
    # Recheck a missing or covered redirect under the next pass's lock.
    using_nomount=0
    return 1
  fi
  # A redirect can appear while the package lock is released at boot. Recheck
  # it through the locked rule preflight, not the bind repair path.
  if find_nomount; then
    layout_rule="$(nomount_state)" || return 2
    [ "$layout_rule" = clear ] || return 2
  elif [ "$?" != 1 ]; then
    return 2
  fi
  read_redirect_layout || return 2
  total_mounts="${redirect_layout%%:*}"
  urv_mounts="${redirect_layout##*:}"
  required_mounts=1
  [ "$URV_PRESERVE_STOCK" = 1 ] && required_mounts=2
  [ "$total_mounts" -ge "$required_mounts" ] || return 1
  [ "$total_mounts" -le 8 ] || return 1
  [ "$total_mounts" = "$urv_mounts" ] || return 1
  payload_counts="$(target_payload_layer_counts)" || return 2
  # Only the locked existing-bind path can detach and verify stock before
  # canonical repair. Leave a failed stat during a fresh mount pending.
  deleted_payload=''
  case "$payload_counts" in
    *:patched|*:shadow|*:both)
      [ "${1:-}" != existing ] || deleted_payload=${payload_counts##*:}
      payload_counts=${payload_counts%:*} ;;
  esac
  case "$payload_counts" in [0-8]:[0-8]) ;; *) return 2 ;; esac
  patched_layers="${payload_counts%%:*}"
  shadow_layers="${payload_counts##*:}"
  [ "$patched_layers" -ge 1 ] || return 1
  if [ "$URV_PRESERVE_STOCK" = 1 ]; then
    [ "$shadow_layers" -ge 1 ] || return 1
  fi
  target_matches_patched_inode "$deleted_payload"
}

# A read failure (2) must not be treated as either a successful cleanup or
# a confirmed mount conflict. Recheck after each stop and before detaching.
prepare_mount_cleanup() {
  # A failed fresh bind can still peel its own top layer from a mixed stack.
  read_redirect_layout "$1" || return 2
  shift
  remove_zygote_payload_mounts preflight "$@" || return 2
  remove_nomount_rule || return $?
  remove_zygote_payload_mounts || return 2
}

remove_target_mounts() {
  prepare_mount_cleanup cleanup "$@" || return $?
  attempts=0
  while :; do
    read_redirect_layout || return 2
    [ "$redirect_layout" != 0:0 ] || return 0
    total_mounts="${redirect_layout%%:*}"
    urv_mounts="${redirect_layout##*:}"
    [ "$total_mounts" = 1 ] && target_matches_urv_inode && urv_mounts=1
    [ "$total_mounts" = "$urv_mounts" ] || return 1
    [ "$attempts" -lt 16 ] || return 1
    if ! umount "$URV_STOCK_PATH"; then
      # Re-check the visible stack before lazy detach. Another root tool can race
      # UPM even while UPM's own package lock is held.
      read_redirect_layout || return 2
      [ "$redirect_layout" != 0:0 ] || return 0
      total_mounts="${redirect_layout%%:*}"
      urv_mounts="${redirect_layout##*:}"
      [ "$total_mounts" = 1 ] && target_matches_urv_inode && urv_mounts=1
      [ "$total_mounts" = "$urv_mounts" ] || return 1
      umount -l "$URV_STOCK_PATH" || return 1
    fi
    attempts=$((attempts + 1))
  done
}

remove_failed_urv_mounts() {
  prepare_mount_cleanup failed || return $?
  read_redirect_layout || return 2
  [ "$redirect_layout" != 0:0 ] || return 0
  if [ "${redirect_layout%%:*}" = "${redirect_layout##*:}" ]; then
    remove_target_mounts || return $?
  elif target_matches_urv_inode; then
    # The UPM layer is currently on top, so peeling exactly one layer cannot remove a foreign mount.
    if ! umount "$URV_STOCK_PATH"; then
      read_redirect_layout || return 2
      [ "$redirect_layout" != 0:0 ] || return 0
      target_matches_urv_inode || return 1
      umount -l "$URV_STOCK_PATH" || return 1
    fi
  fi
  read_redirect_layout || return 2
  [ "$redirect_layout" = 0:0 ]
}

stop_and_wait() {
  installed_users="$(installed_user_ids)" || return 1
  # Cleanup may follow an uninstall. Mounting requires the committed user's UID.
  # Status 1 means observation failed, 2 a confirmed owner or target change,
  # and 3 a process still present after the stop deadline.
  if [ "$#" != 0 ]; then
    # Cleanup passes the full owner snapshot, which can be empty or multiline.
    if [ "${2:-}" != cleanup ]; then
      case "$1" in ''|*[!0-9]*) return 2 ;; esac
    fi
    [ "$installed_users" = "$1" ] || return 2
  fi
  # Android gives each owner the same app ID in a separate 100000-UID range.
  # Only a confirmed uninstall permits checking process names alone.
  stop_app_id=-1
  for stop_user in $installed_users; do
    stop_uid_dump="$(timeout 10 pm list packages --user "$stop_user" -U "$URV_PACKAGE" 2>/dev/null)" || return 1
    stop_user_app_id="$(printf '%s\n' "$stop_uid_dump" | awk -v pkg="$URV_PACKAGE" -v user="$stop_user" '
      NF != 2 || $1 !~ /^package:[a-zA-Z][a-zA-Z0-9_]*([.][a-zA-Z][a-zA-Z0-9_]*)+$/ || !index($1, pkg) || $2 !~ /^uid:[0-9]+$/ { exit 1 }
      $1 == "package:" pkg {
        uid=substr($2, 5) + 0
        if (found++ || uid > 2147483647 || int(uid / 100000) != user || uid % 100000 == 0) exit 1
        print uid % 100000
      }
      END { if (!found) exit 1 }
    ')" || return 1
    [ "$stop_app_id" = -1 ] || [ "$stop_app_id" = "$stop_user_app_id" ] || return 1
    stop_app_id=$stop_user_app_id
  done
  stop_started="$(awk '{print int($1)}' /proc/uptime)" || return 1
  stop_attempted=0
  while :; do
    process_list="$(timeout 2 /system/bin/ps -A -o UID,ARGS 2>/dev/null)" || return 1
    # Custom manifest process names need UID matching; retain name matching for isolated children.
    package_processes="$(printf '%s\n' "$process_list" | awk -v pkg="$URV_PACKAGE" -v app_id="$stop_app_id" '
      NR == 1 && $1 == "UID" { next }
      !NF { next }
      NF < 2 || $1 !~ /^[0-9]+$/ { exit 1 }
      { seen=1 }
      $1 % 100000 == app_id || $2 == pkg || index($2, pkg ":") == 1 { print }
      END { if (!seen) exit 1 }
    ')" || return 1
    # UID and process discovery can outlive the first ownership check.
    if [ "$#" != 0 ] && { [ "$stop_attempted" = 1 ] || [ "${2:-}" = redirect ]; }; then
      installed_users="$(installed_user_ids)" || return 1
      [ "$installed_users" = "$1" ] || return 2
    fi
    if [ "${2:-}" = redirect ]; then
      # Require the new redirect before every stop and before accepting exit.
      # A failed read cannot cancel independent proof of drift.
      redirect_path_ready=0
      if split_set_matches refresh; then
        redirect_path_ready=1
      elif [ "$?" != 2 ]; then
        return 2
      fi
      stop_rule="$(nomount_state)" || stop_rule=unknown
      case "$stop_rule" in
        clear) pending_redirect=''; return 2 ;;
        conflict) return 2 ;;
      esac
      read_redirect_layout || return 1
      [ "$redirect_layout" = 0:0 ] || return 2
      [ "$redirect_path_ready" = 1 ] && [ "$stop_rule" = owned ] || return 1
    fi
    if [ -z "$package_processes" ] && [ "$stop_attempted" = 1 ]; then
      # No survivor means no next force-stop. Recheck the target before the
      # caller removes the old mount, mutates stock or accepts a bind stop.
      case "${2:-}" in
        fresh|stale|bind) check_bind_target "$2" || return $? ;;
      esac
      # A pre-repair stop expects namespace drift. A final stop must prove
      # every Zygote still sees the repaired bind before it can be retired.
      [ "${3:-}" != final ] || zygote_mounts_verified || return 1
      return 0
    fi
    if [ -z "$installed_users" ]; then
      [ -z "$package_processes" ]
      return $?
    fi
    stop_now="$(awk '{print int($1)}' /proc/uptime)" || return 1
    stop_remaining=$((15 - stop_now + stop_started))
    if [ "$stop_remaining" -le 0 ]; then
      [ "$stop_attempted" = 1 ] && [ -n "$package_processes" ] && return 3
      return 1
    fi
    # Attempt force-stop even when idle to suppress component restarts during mounting.
    for installed_user in $installed_users; do
      # Other managers can change the target before the first stop, between
      # users or while we wait for a survivor. Recheck each time.
      if [ "$#" != 0 ] && [ "${2:-}" != redirect ] &&
         { [ "$stop_attempted" = 1 ] || [ -n "${2:-}" ]; }; then
        if [ "${2:-}" = cleanup ]; then
          stop_owners="$(installed_user_ids)" || return 1
          [ "$stop_owners" = "$1" ] || return 2
          check_user_cleanup_rules && remove_zygote_payload_mounts preflight || return 1
          read_redirect_layout cleanup || return 1
        else
          if [ "${2:-}" = bind ] && [ "$stop_attempted" = 1 ]; then
            remove_zygote_payload_mounts preflight rebind || return 1
          fi
          check_bind_target "${2:-stale}" || return $?
        fi
        stop_now="$(awk '{print int($1)}' /proc/uptime)" || return 1
        stop_remaining=$((15 - stop_now + stop_started))
        [ "$stop_remaining" -gt 0 ] || return 1
      fi
      stop_attempted=1
      # HyperOS can reject ActivityManager Binder calls while boot is settling.
      # Check the actual processes and retry within one deadline, even if am fails.
      timeout "$stop_remaining" am force-stop --user "$installed_user" "$URV_PACKAGE" ||
        log_status "ActivityManager stop failed; checking package processes before retry"
      stop_now="$(awk '{print int($1)}' /proc/uptime)" || return 1
      stop_remaining=$((15 - stop_now + stop_started))
      [ "$stop_remaining" -gt 0 ] || break
    done
    sleep 0.2
  done
}

# Only confirmed drift requires repair. Keep a survivor or a failed
# process inspection pending without reporting a failure during retries.
record_pending_stop() {
  case "$1" in
    2) using_nomount=0; write_boot_status REPAIR_REQUIRED ;;
    *) write_boot_status DEFERRED ;;
  esac
}

validate_zygote() {
  pid="$1"
  cmdline="$(cat "/proc/$pid/cmdline" 2>/dev/null)" || return 1
  case "$cmdline" in
    zygote|zygote64|zygote\ *|zygote64\ *|*--zygote*|*--nice-name=zygote*) return 0 ;;
  esac
  return 1
}

live_zygote_pids() {
  # Verification and cleanup both need a complete snapshot of both ABIs.
  live_pids=''
  for zygote_name in zygote64 zygote; do
    candidates="$(pidof "$zygote_name" 2>&1)" || {
      # Only a silent no-match identifies an absent ABI.
      [ "$?" = 1 ] && [ -z "$candidates" ] && continue
      return 2
    }
    case "$candidates" in *[!0-9[:space:]]*) return 2 ;; esac
    set -- $candidates
    [ "$#" -gt 0 ] || return 2
    for candidate do
      [ "$candidate" -gt 1 ] && validate_zygote "$candidate" || return 2
      live_pids="$live_pids $candidate"
    done
  done
  [ -n "$live_pids" ] || return 2
  printf '%s\n' $live_pids | sort -nu
}

namespace_mount_ownership() {
  pid="$1"
  # Rollback, backup and legacy layers are removable, not current payloads.
  case "${2:-}" in
    payload|shadow)
      patched_root="$(mountinfo_root_alias "$URV_PATCHED_PATH")" || return 1
      shadow_root="$(mountinfo_root_alias "$URV_STOCK_SHADOW_PATH")" || return 1
      allowed_sources='' ;;
    *) allowed_sources="$(known_mount_sources)" || return 1 ;;
  esac
  # Deleted sources identify stale layers for cleanup, never a healthy bind.
  URV_NS_PATCHED="$URV_PATCHED_PATH" URV_NS_PATCHED_ROOT="${patched_root:-}" \
  URV_NS_SHADOW="$URV_STOCK_SHADOW_PATH" URV_NS_SHADOW_ROOT="${shadow_root:-}" \
  URV_ALLOWED_SOURCES="$allowed_sources" URV_NS_MODE="${2:-verify}" \
    nsenter --mount="/proc/$pid/ns/mnt" -- awk -v target="$URV_STOCK_PATH" "$mountinfo_rows"'
      BEGIN {
        count=split(ENVIRON["URV_ALLOWED_SOURCES"], candidates, "\n")
        mode=ENVIRON["URV_NS_MODE"]
        cleanup=(mode == "cleanup")
        patched=ENVIRON["URV_NS_PATCHED"]
        patched_root=ENVIRON["URV_NS_PATCHED_ROOT"]
        shadow=ENVIRON["URV_NS_SHADOW"]
        shadow_root=ENVIRON["URV_NS_SHADOW_ROOT"]
      }
      {
        total++
        deleted=sub(/ \(deleted\)$/, "", root)
        deleted+=sub(/ \(deleted\)$/, "", source)
        if (deleted && !cleanup) next
        if (mode == "payload" || mode == "shadow") {
          if (root == patched || root == patched_root || source == patched || source == patched_root) patches++
          else if (shadow != "" && (root == shadow || root == shadow_root ||
              source == shadow || source == shadow_root)) shadows++
          next
        }
        for (candidate=1; candidate<=count; candidate++) {
          if (root == candidates[candidate] || source == candidates[candidate]) {
            owned++
            break
          }
        }
      }
      END {
        if (invalid || !has_root) exit 1
        if (mode == "payload" && patches == 1 && shadows <= 1) owned=patches+shadows
        if (mode == "shadow") owned=shadows
        if (!cleanup) print total+0 ":" owned+0
        else if (!total) print "clear"
        else if (!owned && total == 1) print "foreign"
        else if (total == owned && total <= 16) print "owned"
        else exit 1
      }
    ' /proc/self/mountinfo
}

namespace_matches_payload() {
  pid="$1"
  namespace_splits_match "$pid" || return $?
  ownership="$(namespace_mount_ownership "$pid" payload)" && [ -n "$ownership" ] || return 2
  expected_ownership="1:1"
  [ "$URV_PRESERVE_STOCK" = 1 ] && expected_ownership="2:2"
  [ "$ownership" = "$expected_ownership" ] || return 1
  source_inode="$(stat -c '%d:%i' "$URV_PATCHED_PATH" 2>/dev/null)" || return 2
  target_inode="$(nsenter --mount="/proc/$pid/ns/mnt" -- stat -c '%d:%i' "$URV_STOCK_PATH" 2>/dev/null)" || return 2
  valid_bind_inode "$source_inode" && valid_bind_inode "$target_inode" || return 2
  [ "$source_inode" = "$target_inode" ] || return 1
  mounted_hash="$(apk_hash nsenter --mount="/proc/$pid/ns/mnt" -- sha256sum "$URV_STOCK_PATH")" || return 2
  [ "$mounted_hash" = "$URV_PATCHED_SHA256" ]
}

namespace_matches_shadow() {
  pid="$1"
  [ "$URV_PRESERVE_STOCK" = 1 ] || return 1
  ownership="$(namespace_mount_ownership "$pid" shadow)" && [ -n "$ownership" ] || return 2
  [ "$ownership" = "1:1" ] || return 1
  source_inode="$(stat -c '%d:%i' "$URV_STOCK_SHADOW_PATH" 2>/dev/null)" || return 2
  target_inode="$(nsenter --mount="/proc/$pid/ns/mnt" -- stat -c '%d:%i' "$URV_STOCK_PATH" 2>/dev/null)" || return 2
  valid_bind_inode "$source_inode" && valid_bind_inode "$target_inode" || return 2
  [ "$source_inode" = "$target_inode" ]
}

namespace_target_clear() {
  ownership="$(namespace_mount_ownership "$1")" && [ -n "$ownership" ] || return 2
  [ "$ownership" = 0:0 ]
}

mount_and_verify_zygotes() {
  preflight_stable=0
  preflight_attempt=0
  while [ "$preflight_attempt" -lt 20 ]; do
    before="$(live_zygote_pids)" || return 2
    if [ -z "$before" ]; then
      preflight_attempt=$((preflight_attempt + 1))
      sleep 0.1
      continue
    fi
    zygote_changed=0
    # Check every namespace before changing any of them. This prevents UPM from
    # temporarily covering a mount owned by another root tool.
    for pid in $before; do
      validate_zygote "$pid" || { zygote_changed=1; continue; }
      namespace_splits_match "$pid" || return $?
      namespace_matches_payload "$pid" && continue
      [ "$?" = 1 ] || return 2
      namespace_matches_shadow "$pid" && continue
      [ "$?" = 1 ] || return 2
      namespace_target_clear "$pid" && continue
      [ "$?" = 1 ] || return 2
      validate_zygote "$pid" || { zygote_changed=1; continue; }
      return 1
    done
    after="$(live_zygote_pids)" || return 2
    if [ "$zygote_changed" = 0 ] && [ "$before" = "$after" ]; then
      preflight_stable=1
      break
    fi
    preflight_attempt=$((preflight_attempt + 1))
    sleep 0.1
  done
  [ "$preflight_stable" = 1 ] || return 2

  mount_stable=0
  mount_attempt=0
  while [ "$mount_attempt" -lt 20 ]; do
    pids="$(live_zygote_pids)" || return 2
    if [ -z "$pids" ]; then
      mount_attempt=$((mount_attempt + 1))
      sleep 0.1
      continue
    fi
    zygote_changed=0
    for pid in $pids; do
      validate_zygote "$pid" || { zygote_changed=1; continue; }
      namespace_matches_payload "$pid" || {
        [ "$?" = 1 ] || return 2
        shadow_ready=0
        if namespace_matches_shadow "$pid"; then
          shadow_ready=1
        elif [ "$?" = 2 ]; then
          return 2
        elif namespace_target_clear "$pid"; then
          if [ "$URV_PRESERVE_STOCK" = 1 ]; then
            if ! nsenter --mount="/proc/$pid/ns/mnt" -- mount -o bind "$URV_STOCK_SHADOW_PATH" "$URV_STOCK_PATH"; then
              validate_zygote "$pid" || { zygote_changed=1; continue; }
              return 1
            fi
            shadow_ready=1
          fi
        else
          [ "$?" = 1 ] || return 2
          validate_zygote "$pid" || { zygote_changed=1; continue; }
          return 1
        fi
        if [ "$shadow_ready" = 1 ] &&
           ! nsenter --mount="/proc/$pid/ns/mnt" -- mount --make-private "$URV_STOCK_PATH" 2>/dev/null &&
           ! nsenter --mount="/proc/$pid/ns/mnt" -- mount -o private none "$URV_STOCK_PATH"; then
          validate_zygote "$pid" || { zygote_changed=1; continue; }
          return 1
        fi
        if ! nsenter --mount="/proc/$pid/ns/mnt" -- mount -o bind "$URV_PATCHED_PATH" "$URV_STOCK_PATH"; then
          validate_zygote "$pid" || { zygote_changed=1; continue; }
          return 1
        fi
      }
      namespace_matches_payload "$pid" || {
        [ "$?" = 1 ] || return 2
        validate_zygote "$pid" || { zygote_changed=1; continue; }
        return 1
      }
    done
    after="$(live_zygote_pids)" || return 2
    if [ "$zygote_changed" = 0 ] && [ "$pids" = "$after" ]; then
      mount_stable=1
      break
    fi
    mount_attempt=$((mount_attempt + 1))
    sleep 0.1
  done
  [ "$mount_stable" = 1 ] || return 2
}

mount_namespace_id() {
  link="$(readlink "/proc/$1/ns/mnt")" || return 1
  ns_id="${link#mnt:\[}"
  ns_id="${ns_id%\]}"
  case "$ns_id" in ''|*[!0-9]*) return 1 ;; esac
  [ "$link" = "mnt:[$ns_id]" ] || return 1
  printf '%s\n' "$ns_id"
}

cleanup_namespaces() {
  pids="$(live_zygote_pids)" && [ -n "$pids" ] || return 1
  for pid in $pids; do
    ns_id="$(mount_namespace_id "$pid")" || return 1
    printf '%s:%s\n' "$pid" "$ns_id"
  done
}

same_zygote_namespace() {
  validate_zygote "$1" && current_namespace="$(mount_namespace_id "$1")" && [ "$current_namespace" = "$2" ]
}

# A single unrecognized source can still be an alias of a UPM payload.
# Never use the visible inode to authorize a stack with unknown lower layers.
resolve_zygote_stack() {
  if [ "$stack" = foreign ]; then
    if target_matches_urv_inode nsenter --mount="/proc/$1/ns/mnt" --; then
      stack=owned
    else
      [ "$?" = 1 ] || return 1
    fi
  fi
  same_zygote_namespace "$1" "$2"
}

remove_zygote_payload_mounts() {
  cleanup_before="$(cleanup_namespaces)" || return 1
  root_namespace="$(mount_namespace_id self)" || return 1
  for entry in $cleanup_before; do
    pid=${entry%%:*}
    namespace=${entry#*:}
    validate_zygote "$pid" || return 1
    [ "$root_namespace" != "$namespace" ] || continue
    attempts=0
    while :; do
      same_zygote_namespace "$pid" "$namespace" || return 1
      stack="$(namespace_mount_ownership "$pid" cleanup)" || return 1
      # Recheck the namespace after the table and any inode reads.
      resolve_zygote_stack "$pid" "$namespace" || return 1
      case "$stack" in
        clear) break ;;
        foreign)
          # Nothing of ours to detach here. Only a planned rebind needs a
          # clear target. A failed bind elsewhere still needs to be unwound.
          [ "${2:-}" != rebind ] || return 1
          break ;;
        owned) [ "${1:-}" != preflight ] || break ;;
        *) return 1 ;;
      esac
      [ "$attempts" -lt 16 ] || return 1
      if ! nsenter --mount="/proc/$pid/ns/mnt" -- umount "$URV_STOCK_PATH"; then
        # A failed detach can race another root tool. Check the same namespace
        # and every layer again before requesting a lazy detach.
        same_zygote_namespace "$pid" "$namespace" || return 1
        stack="$(namespace_mount_ownership "$pid" cleanup)" || return 1
        resolve_zygote_stack "$pid" "$namespace" || return 1
        [ "$stack" != clear ] || break
        [ "$stack" = owned ] || return 1
        nsenter --mount="/proc/$pid/ns/mnt" -- umount -l "$URV_STOCK_PATH" || return 1
      fi
      attempts=$((attempts + 1))
    done
  done
  cleanup_after="$(cleanup_namespaces)" && [ "$cleanup_before" = "$cleanup_after" ] || return 1
  return 0
}

load_state() {
  [ -f "$state_file" ] || { log_status "Missing committed state; leaving stock active"; return 1; }
  [ "$(stat -c %a "$state_file" 2>/dev/null)" = 600 ] || {
    log_status "Unsafe state permissions; leaving stock active"
    return 1
  }
  [ "$(stat -c %u:%g "$state_file" 2>/dev/null)" = 0:0 ] || {
    log_status "Unsafe state ownership; leaving stock active"
    return 1
  }
  # state.env is generated by UPM with single-quoted values and mode 0600.
  URV_PREFER_NOMOUNT=1
  URV_STOCK_SPLITS=''
  . "$state_file"
  case "$URV_PREFER_NOMOUNT" in
    0|1) ;;
    *) log_status "Invalid NoMount preference; refusing boot mount"; return 1 ;;
  esac
  [ "$URV_STATE_VERSION" = 1 ] || { log_status "Unsupported state version"; return 1; }
}

load_state || exit 0
# Keep the first transaction even if lock setup fails before the readiness wait.
original_transaction="${original_transaction:-$URV_TRANSACTION_ID}"
locked_package="$URV_PACKAGE"

lock_dir="/data/adb/urv/locks"
lock_path="$lock_dir/$URV_PACKAGE.lock.d"
lock_owner="$lock_path/owner"
transaction_dir="/data/adb/urv/transactions/$URV_PACKAGE"
boot_id="$(cat /proc/sys/kernel/random/boot_id 2>/dev/null)" || boot_id=''
boot_started_epoch="$(date +%s 2>/dev/null || echo 0)"
boot_started_uptime="$(awk '{print int($1)}' /proc/uptime)"
mkdir -p "$transaction_dir" || exit 0

write_boot_status() {
  # A bind retry must leave Manager's exact checkpoint intact while waiting
  # for the lock, inspecting the mount or deferring an inconclusive read.
  if [ -n "${pending_bind_stop:-}" ]; then
    case "$1:${boot_status:-}" in
      WAITING_*|DEFERRED:WAITING_*|DEFERRED:VERIFYING) boot_status=$1; return 0 ;;
      VERIFYING:*)
        if [ "$pending_bind_stop" = "$URV_TRANSACTION_ID" ]; then boot_status=$1; return 0; fi
        pending_bind_stop='' ;;
    esac
  fi
  # Manager may have restored this transaction and acknowledged the current
  # checkpoint while we waited. Progress alone must not reopen that stop.
  # This never grants a handoff or verifies a mount. MOUNTING retires the ack.
  case "$1:${boot_status:-}" in
    WAITING_*|VERIFYING:*|DEFERRED:WAITING_*|DEFERRED:VERIFYING)
      status_ack="$transaction_dir/nomount-stop-ack"
      status_file="$transaction_dir/boot-status"
      if [ -f "$status_ack" ] && [ ! -L "$status_ack" ] && [ -f "$status_file" ] && [ ! -L "$status_file" ] &&
         [ -n "$boot_id" ] && [ -n "$URV_TRANSACTION_ID" ] &&
         grep -Fxq "boot_id=$boot_id" "$status_file" && grep -Fxq "transaction_id=$URV_TRANSACTION_ID" "$status_file"; then
        # On a comparison error leave the evidence for Manager to read again.
        if cmp "$status_file" "$status_ack" >/dev/null 2>&1 || [ "$?" != 1 ]; then
          boot_status=$1
          return 0
        fi
      fi ;;
  esac
  status_epoch="$(date +%s 2>/dev/null || echo 0)"
  status_elapsed_ms="$(awk '{printf "%.0f", $1 * 1000}' /proc/uptime)" || return 1
  status_uptime=$((status_elapsed_ms / 1000))
  status_temp="$transaction_dir/boot-status.$$.tmp"
  (
    umask 077
    {
      printf '%s\n' "$1"
      printf 'boot_id=%s\nsource=service\ntransaction_id=%s\n' "$boot_id" "$URV_TRANSACTION_ID"
      printf 'started_epoch_seconds=%s\nupdated_epoch_seconds=%s\nelapsed_seconds=%s\n' \
        "$boot_started_epoch" "$status_epoch" "$((status_uptime - boot_started_uptime))"
    } >"$status_temp" && [ ! -d "$transaction_dir/boot-status" ] &&
      mv -f "$status_temp" "$transaction_dir/boot-status" &&
      # Two mutations can produce identical timestamps. Retire the old proof
      # under the package lock before allowing a new mount to start.
      { [ "$1" != MOUNTING ] || rm -f "$transaction_dir/nomount-stop-ack"; }
  ) || {
    rm -f "$status_temp"
    log_status "Unable to record boot recovery status: $1"
    return 1
  }
  boot_status="$1"
  log_status "Boot recovery status: $boot_status; elapsed $((status_uptime - boot_started_uptime)) seconds"
}

wait_for_feedback_user() {
  feedback_started="$(awk '{print int($1)}' /proc/uptime 2>/dev/null)"
  case "$feedback_started" in ''|*[!0-9]*) return 0 ;; esac
  while :; do
    feedback_user_state="$(timeout 5 am get-started-user-state "$URV_USER_ID" 2>/dev/null)" || return 0
    case "$feedback_user_state" in
      RUNNING_LOCKED|RUNNING_UNLOCKING) ;;
      *) return 0 ;;
    esac
    feedback_now="$(awk '{print int($1)}' /proc/uptime 2>/dev/null)"
    case "$feedback_now" in ''|*[!0-9]*) return 0 ;; esac
    [ "$((feedback_now - feedback_started))" -lt 300 ] || return 1
    sleep 2
  done
}

notify_boot_result() {
  case "$boot_status" in
    VERIFIED|REPAIR_REQUIRED|REPATCH_REQUIRED|VERIFY_FAILED) ;;
    *) return 0 ;;
  esac
  # The receiver uses a system text toast, so Manager's UI need not be open.
  # Delivery is best-effort and happens after releasing the package lock.
  # The receiver and Manager's ordinary storage are unavailable before user unlock.
  if ! wait_for_feedback_user; then
    log_status "Unable to deliver automatic remount feedback: Android user is still locked"
    return 0
  fi
  timeout 15 am broadcast --user "$URV_USER_ID" --receiver-include-background \
    -n "__MANAGER_PACKAGE__/app.universal.patch.manager.receiver.RootMountResultReceiver" \
    -a app.universal.patch.manager.action.ROOT_MOUNT_RESULT \
    --es package "$URV_PACKAGE" --es result "$boot_status" \
    --el completed_at "${status_elapsed_ms:-0}" >/dev/null 2>&1 ||
    log_status "Unable to deliver automatic remount feedback"
}

finish_boot_service() {
  case "${boot_status:-}" in
    ''|WAITING_*|VERIFYING|MOUNTING) write_boot_status DEFERRED || boot_status=DEFERRED ;;
  esac
  [ "${1:-}" != checkpoint ] || return 0
  # A fresh pass would stop the app and tear down the live redirect. Leave
  # its checkpoint and user feedback intact for Manager's non-destructive check.
  pass_result="$boot_status"
  case "${using_nomount:-0}:$boot_status" in
    1:DEFERRED|1:REPAIR_REQUIRED) pass_result=NOMOUNT_HANDOFF ;;
    0:DEFERRED|0:REPAIR_REQUIRED)
      # A fresh shell cannot infer a completed stop from a healthy namespace.
      [ -z "${pending_bind_stop:-}" ] || pass_result="BIND_STOP_PENDING:$pending_bind_stop" ;;
  esac
  (
    umask 077
    {
      printf '%s\n' "$pass_result" || exit 1
      if [ -n "${original_transaction:-}" ]; then
        # The first line remains the pass result. Only the launcher reads the IDs.
        printf '%s\n' "$original_transaction" "${pending_redirect:-}"
      fi
    } >"$MODDIR/boot-result"
  ) ||
    log_status "Unable to record the boot recovery pass result"
  notify_boot_result
}

write_boot_status WAITING_FOR_PACKAGE_MANAGER
trap finish_boot_service EXIT
# service.sh runs during late_start. Positive package identity and ownership checks
# can succeed before sys.boot_completed; do not add the rest of boot to mount time.
log_status "Checking PackageManager readiness and committed package ownership"
canonical_dir="$transaction_dir/backup/payload"
canonical_patched="$canonical_dir/patched"
canonical_stock="$canonical_dir/stock"
boot_pid=$$
boot_start="$(awk '{print $22}' /proc/$boot_pid/stat 2>/dev/null)"
[ -n "$boot_start" ] || {
  log_status "Unable to read boot lock owner identity"
  exit 0
}
mkdir -p "/data/adb/urv" "$lock_dir" || {
  log_status "Unable to initialize root lock storage"
  exit 0
}
chmod 700 "/data/adb/urv" "$lock_dir" || {
  log_status "Unable to secure root lock storage"
  exit 0
}

lock_is_old() {
  lock_mtime="$(stat -c %Y "$lock_path" 2>/dev/null || echo 0)"
  now="$(date +%s 2>/dev/null || echo 0)"
  [ "$lock_mtime" -gt 0 ] 2>/dev/null || return 1
  [ "$now" -ge "$lock_mtime" ] 2>/dev/null || return 1
  [ "$((now - lock_mtime))" -ge 5 ]
}

write_lock_owner() {
  printf '%s\n%s\n%s\n' "$boot_pid" "$boot_start" boot >"$lock_owner" || return 1
  chmod 600 "$lock_owner"
}

try_acquire_package_lock() {
  mkdir "$lock_path" 2>/dev/null || return 1
  chmod 700 "$lock_path" || {
    rmdir "$lock_path" 2>/dev/null || true
    return 1
  }
  write_lock_owner || {
    rm -f "$lock_owner"
    rmdir "$lock_path" 2>/dev/null || true
    return 1
  }
}

remove_stale_package_lock() {
  saved_pid=''
  saved_start=''
  if [ -f "$lock_owner" ]; then
    saved_pid="$(sed -n '1p' "$lock_owner" 2>/dev/null)"
    saved_start="$(sed -n '2p' "$lock_owner" 2>/dev/null)"
    case "$saved_pid" in
      ''|*[!0-9]*) saved_pid='' ;;
    esac
    current_start=''
    [ -z "$saved_pid" ] || current_start="$(awk '{print $22}' /proc/$saved_pid/stat 2>/dev/null || true)"
    if [ -n "$saved_pid" ] && [ -n "$saved_start" ]; then
      if [ -z "$current_start" ] || [ "$current_start" != "$saved_start" ]; then
        rm -rf "$lock_path"
        return 0
      fi
      return 1
    fi
  fi
  lock_is_old || return 1
  rm -rf "$lock_path"
}

acquire_package_lock() {
  lock_waited=0
  while [ "$lock_waited" -lt 5 ]; do
    try_acquire_package_lock && return 0
    [ -d "$lock_path" ] || return 1
    remove_stale_package_lock && continue
    sleep 1
    lock_waited=$((lock_waited + 1))
  done
  return 1
}

release_package_lock() {
  [ -d "$lock_path" ] || return 0
  [ -f "$lock_owner" ] || return 1
  saved_pid="$(sed -n '1p' "$lock_owner")"
  saved_start="$(sed -n '2p' "$lock_owner")"
  saved_transaction="$(sed -n '3p' "$lock_owner")"
  [ "$saved_pid" = "$boot_pid" ] &&
    [ "$saved_start" = "$boot_start" ] &&
    [ "$saved_transaction" = boot ] || return 1
  rm -f "$lock_owner"
  rmdir "$lock_path"
}

if [ -f "$transaction_dir/active.json" ]; then
  log_status "Incomplete transaction present; deferring entirely to Manager recovery"
  write_boot_status INCOMPLETE_TRANSACTION
  exit 0
fi

# These checks return 1 for a mismatch and 2 for an inconclusive inspection.
# Check the producer before parsing, including for reads inside a namespace.
apk_hash() {
  hash_line="$("$@" 2>/dev/null)" || return 2
  hash_value="${hash_line%% *}"
  case "$hash_value" in ''|*[!0-9a-f]*) return 2 ;; esac
  [ "${#hash_value}" = 64 ] || return 2
  # The last argument is the input path, even for timeout and nsenter.
  for hash_file in "$@"; do :; done
  case "$hash_line" in
    "$hash_value"|"$hash_value  $hash_file"|"$hash_value $hash_file"|"$hash_value *$hash_file") ;;
    *) return 2 ;;
  esac
  printf '%s\n' "$hash_value"
}

mounted_hashes_match() {
  for payload in patched shadow; do
    if [ "$payload" = patched ]; then
      hash_path="$URV_STOCK_PATH"
      hash_expected="$URV_PATCHED_SHA256"
    else
      [ "$URV_PRESERVE_STOCK" = 1 ] || break
      hash_path="$URV_STOCK_SHADOW_PATH"
      hash_expected="$URV_STOCK_SHADOW_SHA256"
    fi
    hash_value="$(apk_hash sha256sum "$hash_path")" || return 2
    [ "$hash_value" = "$hash_expected" ] || return 1
  done
  return 0
}

read_apk_paths() {
  # Cleanup may try another owner after a failed command (1), but must not
  # use a malformed successful response (2) to rule out a competing mount.
  path_dump="$(timeout 10 pm path --user "${1:-$URV_USER_ID}" "$URV_PACKAGE" 2>/dev/null)" || return 1
  # A valid base followed by a partial row is not proof of a new split.
  # Validate every row before publishing either the base or the count.
  path_summary="$(printf '%s\n' "$path_dump" | awk -F/ '
    $0 !~ /^package:\/[^[:cntrl:]:]+\.apk$/ || /\/\// || /\/\.\.?\// ||
      $NF == ".apk" || seen[$0]++ { exit 1 }
    {
      directory=substr($0, 1, length($0)-length($NF))
      if (NR == 1) { first=$0; parent=directory }
      else if (directory != parent) exit 1
    }
    $NF == "base.apk" { base=$0 }
    $NF !~ /^[A-Za-z0-9_][A-Za-z0-9_.-]*\.apk$/ { invalid_split=1 }
    END {
      # A single package-directory row can be a split. Only a monolithic
      # APK outside these install roots can have a name other than base.apk.
      if (!NR || (NR > 1 && (!base || invalid_split))) exit 1
      if (!base && first ~ /^package:\/(data\/app|mnt\/expand\/[^\/]+\/app)\//) exit 1
      print NR ":" (base ? base : first)
    }
  ')" || return 2
  path_count=${path_summary%%:*}
  apk_base=${path_summary#*:package:}
  [ -n "$apk_base" ] && [ "$apk_base" != "$path_summary" ] || return 2
}

split_set_matches() {
  if [ "${1:-}" = refresh ]; then
    read_apk_paths || return 2
    # A moved base (3) invalidates the rule preflight. Unlike a split
    # mismatch (1) or unreadable path (2), it needs a new target check.
    [ "$apk_base" = "$current_path" ] || return 3
  fi
  split_count=0
  seen_splits=' '
  for entry in ${URV_STOCK_SPLITS:-}; do
    split_name="${entry%%:*}"
    split_hash="${entry#*:}"
    printf '%s\n' "$split_name" | grep -Eq '^[A-Za-z0-9_][A-Za-z0-9_.-]*\.apk$' || return 1
    [ "$split_name" != base.apk ] || return 1
    printf '%s\n' "$split_hash" | grep -Eq '^[0-9a-f]{64}$' || return 1
    case "$seen_splits" in *" $split_name "*) return 1 ;; esac
    seen_splits="$seen_splits$split_name "
    split_path="${current_path%/*}/$split_name"
    printf '%s\n' "$path_dump" | grep -Fx "package:$split_path" >/dev/null || return 1
    actual_split_hash="$(apk_hash timeout 60 sha256sum "$split_path")" || return 2
    [ "$actual_split_hash" = "$split_hash" ] || return 1
    split_count=$((split_count + 1))
  done
  [ "$path_count" = "$((split_count + 1))" ] || return 1
  case "$URV_TOPOLOGY:$split_count" in
    SINGLE:0) return 0 ;;
    SPLIT:0) return 1 ;;
    SPLIT:*) return 0 ;;
    *) return 1 ;;
  esac
}

namespace_splits_match() {
  for entry in ${URV_STOCK_SPLITS:-}; do
    split_path="${URV_STOCK_PATH%/*}/${entry%%:*}"
    split_source_inode="$(stat -c '%d:%i' "$split_path" 2>/dev/null)" || return 2
    split_target_inode="$(nsenter --mount="/proc/$1/ns/mnt" -- stat -c '%d:%i' "$split_path" 2>/dev/null)" || return 2
    valid_bind_inode "$split_source_inode" && valid_bind_inode "$split_target_inode" || return 2
    [ "$split_source_inode" = "$split_target_inode" ] || return 1
  done
  return 0
}

package_snapshot_matches() {
  [ "$current_path" = "$URV_STOCK_PATH" ] &&
    [ "$current_version_name" = "$URV_VERSION_NAME" ] &&
    [ "$current_version_code" = "$URV_VERSION_CODE" ] &&
    [ "$current_enabled" = "$URV_ENABLED" ] && [ "$split_compatible" = 1 ]
}

read_package_state() {
  # A later unavailable field cannot erase a mismatch we already observed.
  package_drift=0
  installed_users="$(installed_user_ids)" || return 1
  # An extra owner is enough to require cleanup. Do not let an unrelated
  # path lookup hide it. Only trust an absent owner after boot completes.
  if [ "$installed_users" != "$URV_USER_ID" ]; then
    [ "$(getprop sys.boot_completed 2>/dev/null)" = 1 ] ||
      echo "$installed_users" | grep -Fx "$URV_USER_ID" >/dev/null || return 1
    return 0
  fi
  read_apk_paths || return 1
  current_path=$apk_base
  [ "$current_path" = "$URV_STOCK_PATH" ] || package_drift=1
  split_compatible=1
  split_set_matches || {
    [ "$?" = 1 ] || return 1
    split_compatible=0
    package_drift=1
  }
  version_dump="$(timeout 10 dumpsys package "$URV_PACKAGE" 2>/dev/null)" || return 1
  current_version_name="$(echo "$version_dump" | sed -n 's/^[[:space:]]*versionName=//p' | head -n 1)"
  # Require a complete numeric token, followed only by an optional field separator.
  current_version_code="$(printf '%s\n' "$version_dump" | awk '
    /^[[:space:]]*versionCode=/ {
      value=$0
      sub(/^[[:space:]]*versionCode=/, "", value)
      if (value !~ /^[0-9]+([ \t].*)?$/) exit 1
      sub(/[ \t].*$/, "", value)
      print value
      exit
    }
  ')" || return 1
  [ -n "$current_version_name" ] && [ -n "$current_version_code" ] || return 1
  [ "$current_version_name" = "$URV_VERSION_NAME" ] &&
    [ "$current_version_code" = "$URV_VERSION_CODE" ] || package_drift=1
  disabled_packages="$(timeout 10 pm list packages -d --user "$URV_USER_ID" "$URV_PACKAGE" 2>/dev/null)" || return 1
  enabled_snapshot="$(printf '%s\n' "$disabled_packages" | awk -v pkg="$URV_PACKAGE" '
    $0 != "" && ($0 !~ /^package:[a-zA-Z][a-zA-Z0-9_]*([.][a-zA-Z][a-zA-Z0-9_]*)+$/ || !index($0, pkg)) { exit 1 }
    $0 == "package:" pkg { if (disabled++) exit 1 }
    END { print (disabled ? 0 : 1) }
  ')" || return 1
  current_enabled=$enabled_snapshot
  if [ "$(getprop sys.boot_completed 2>/dev/null)" != 1 ]; then
    # Mount early only from a matching snapshot; defer negative conclusions until boot completes.
    package_snapshot_matches || return 1
  fi
}

wait_for_package_manager() {
  ready_started="${1:-$(awk '{print int($1)}' /proc/uptime)}" || return 1
  while :; do
    ready_now="$(awk '{print int($1)}' /proc/uptime)" || return 1
    [ "$((ready_now - ready_started))" -lt 300 ] || return 1
    [ "${boot_recovery_deadline:-0}" = 0 ] ||
      [ "$ready_now" -lt "$boot_recovery_deadline" ] || return 1
    [ ! -f "$MODDIR/disable" ] && [ ! -f "$MODDIR/remove" ] || return 1
    if [ -f "$transaction_dir/active.json" ]; then
      write_boot_status INCOMPLETE_TRANSACTION
      return 1
    fi
    if read_package_state && [ -n "$(live_zygote_pids)" ]; then
      return 0
    fi
    sleep 1
  done
}

acquire_ready_package_lock() {
  recovery_started="$(awk '{print int($1)}' /proc/uptime)" || return 1
  while wait_for_package_manager "$recovery_started"; do
    write_boot_status WAITING_FOR_LOCK
    acquire_package_lock || return 1
    boot_lock_held=1
    # Every acquisition needs fresh state: Manager may have acted between retries.
    [ ! -f "$MODDIR/disable" ] && [ ! -f "$MODDIR/remove" ] || return 1
    if [ -f "$transaction_dir/active.json" ]; then
      log_status "Transaction appeared before the boot lock was acquired; deferring to Manager"
      write_boot_status INCOMPLETE_TRANSACTION
      return 1
    fi
    load_state || return 1
    [ "$URV_PACKAGE" = "$locked_package" ] || return 1

    # Use only a fresh locked snapshot for mount decisions.
    read_package_state && return 0
    log_status "PackageManager became unavailable; releasing lock before retry"
    release_package_lock || return 1
    boot_lock_held=0
    write_boot_status WAITING_FOR_PACKAGE_MANAGER
    sleep 1
  done
  return 1
}

# Check both targets against the locked snapshot. Only stale cleanup may
# start with an owned redirect or a previously confirmed package move.
check_bind_target() {
  read_apk_paths "$URV_USER_ID" || return 1
  [ "$apk_base" = "$current_path" ] || return 1
  [ "${1:-}" = stale ] || [ "$apk_base" = "$URV_STOCK_PATH" ] || return 1
  if find_nomount; then
    bind_rule="$(nomount_state "$apk_base")" || return 1
    case "$bind_rule:${1:-}" in
      clear:*|owned:stale) ;;
      conflict:fresh|conflict:stale) return 2 ;;
      *) return 1 ;;
    esac
  elif [ "$?" != 1 ]; then
    return 1
  fi
  case "${1:-}" in
    fresh|shadow)
      split_set_matches && remove_zygote_payload_mounts preflight rebind && read_redirect_layout || return 1
      case "$1:$redirect_layout" in fresh:0:0|shadow:1:1) ;; *) return 1 ;; esac ;;
    stale) read_redirect_layout cleanup || return 1 ;;
    bind) read_redirect_layout cleanup && [ "$redirect_layout" != 0:0 ] || return 1 ;;
  esac
  stop_owners="$(installed_user_ids)" || return 1
  [ "$stop_owners" = "$URV_USER_ID" ] || return 2
}

zygote_mounts_verified() {
  checked_zygote_pids="$(live_zygote_pids)" || return 2
  [ -n "$checked_zygote_pids" ] || return 2
  namespace_status=0
  for checked_zygote_pid in $checked_zygote_pids; do
    validate_zygote "$checked_zygote_pid" || return 2
    namespace_matches_payload "$checked_zygote_pid" &&
      namespace_splits_match "$checked_zygote_pid" || {
        [ "$?" = 1 ] || return 2
        # A later unreadable namespace makes the whole check inconclusive.
        namespace_status=1
      }
  done
  # A mismatch alone is not permission to stop. Require every private
  # namespace to be clear or safely removable before attempting a repair.
  if [ "$namespace_status" = 1 ]; then
    remove_zygote_payload_mounts preflight rebind || return 2
  fi
  # A mismatch in a disappearing namespace cannot authorize a process stop.
  final_zygote_pids="$(live_zygote_pids)" || return 2
  [ "$checked_zygote_pids" = "$final_zygote_pids" ] || return 2
  return "$namespace_status"
}

finish_verified_mount() {
  write_boot_status VERIFIED || return 1
  # This is the last point guaranteed to hold the original transaction lock.
  # Do not update a replacement module after waiting for boot completion.
  if [ "$boot_lock_held" = 1 ] && [ ! -f "$transaction_dir/active.json" ] &&
     [ ! -f "$MODDIR/disable" ] && [ ! -f "$MODDIR/remove" ]; then
    update_module_info "$MODDIR" "$URV_PACKAGE" "${using_nomount:-0}" ||
      log_status "Could not update module description"
  fi
  [ "$(getprop sys.boot_completed 2>/dev/null)" != 1 ] || return 0
  verified_transaction="$URV_TRANSACTION_ID"
  # A failed observation must not overwrite the stop just verified under lock.
  verified_state_hash="$(apk_hash sha256sum "$state_file")" || { boot_status=DEFERRED; return 0; }
  release_package_lock || return 1
  boot_lock_held=0
  # Keep the early mount usable without holding up Manager operations. A Zygote
  # restarted during boot may need its own mount when boot completion is reported.
  final_started="$(awk '{print int($1)}' /proc/uptime)" || return 1
  while [ "$(getprop sys.boot_completed 2>/dev/null)" != 1 ]; do
    [ ! -f "$MODDIR/disable" ] && [ ! -f "$MODDIR/remove" ] &&
      [ ! -f "$transaction_dir/active.json" ] || { boot_status=DEFERRED; return 0; }
    [ "$(apk_hash sha256sum "$state_file")" = "$verified_state_hash" ] ||
      { boot_status=DEFERRED; return 0; }
    final_now="$(awk '{print int($1)}' /proc/uptime)" || return 1
    [ "${boot_recovery_deadline:-0}" = 0 ] ||
      [ "$final_now" -lt "$boot_recovery_deadline" ] || return 1
    [ "$((final_now - final_started))" -lt 300 ] || {
      log_status "Boot completion not reported; retrying verification of the early mount"
      return 1
    }
    sleep 1
  done
  acquire_package_lock || return 1
  boot_lock_held=1
  [ ! -f "$MODDIR/disable" ] && [ ! -f "$MODDIR/remove" ] &&
    [ ! -f "$transaction_dir/active.json" ] || { boot_status=DEFERRED; return 0; }
  [ "$(apk_hash sha256sum "$state_file")" = "$verified_state_hash" ] ||
    { boot_status=DEFERRED; return 0; }
  load_state || { boot_status=DEFERRED; return 0; }
  [ "$URV_PACKAGE" = "$locked_package" ] &&
    [ "$URV_TRANSACTION_ID" = "$verified_transaction" ] || { boot_status=DEFERRED; return 0; }
  package_ready=1
  if ! read_package_state; then
    [ "${package_drift:-0}" = 0 ] || { using_nomount=0; return 1; }
    # Still check for a vanished rule before deferring the late package read.
    [ "${using_nomount:-0}" = 1 ] || { boot_status=DEFERRED; return 0; }
    package_ready=0
  elif [ "$installed_users" != "$URV_USER_ID" ] || ! package_snapshot_matches; then
    # A later failed inspection cannot undo confirmed drift. The next locked
    # pass must recheck rule ownership before it can perform any cleanup.
    using_nomount=0
    return 1
  fi
  root_mount_layout_valid || {
    [ "$?" = 2 ] || return 1
    package_ready=0
  }
  [ "$package_ready" = 1 ] || { boot_status=DEFERRED; return 0; }
  # An unreadable refresh does not invalidate the stop already persisted.
  split_set_matches refresh && mounted_hashes_match || {
    if [ "$?" != 2 ]; then
      using_nomount=0
      return 1
    fi
    boot_status=DEFERRED
    return 0
  }
  # An unchanged Zygote already launches the patched app. Stop processes only
  # when namespace drift requires repair, so a healthy early launch stays open.
  if [ "${using_nomount:-0}" != 1 ]; then
    zygote_mounts_verified || {
      [ "$?" != 2 ] || { boot_status=DEFERRED; return 0; }
      write_boot_status MOUNTING && stop_and_wait "$URV_USER_ID" bind || return 1
      pending_bind_stop=$URV_TRANSACTION_ID
      mount_and_verify_zygotes || { [ "$?" = 2 ] || return 1; return 0; }
      stop_and_wait "$URV_USER_ID" bind final || { record_pending_stop "$?"; return 0; }
      pending_bind_stop=''
      root_mount_layout_valid && split_set_matches refresh && mounted_hashes_match || {
        [ "$?" = 2 ] || return 1
        # Leave MOUNTING for the exit trap to defer without failure feedback.
        return 0
      }
    }
  fi
  log_status "Boot completion root and Zygote mounts verified"
  write_boot_status VERIFIED
}

# __MODULE_INFO__

complete_verified_mount() {
  if ! finish_verified_mount; then
    log_status "Boot completion verification deferred; another service pass is required"
    # Manager may own the lock now; do not overwrite its recovery checkpoint.
    if [ "$boot_lock_held" = 0 ]; then
      boot_status=DEFERRED
    else
      # A failed write must not report the earlier VERIFIED result.
      write_boot_status REPAIR_REQUIRED || boot_status=DEFERRED
    fi
  fi
}

release_package_lock_after_checkpoint() {
  # Manager can acknowledge these exact bytes as soon as the lock is free.
  # Defer an unfinished attempt now, but deliver feedback only after release.
  finish_boot_service checkpoint
  release_package_lock
}

boot_lock_held=0
trap '[ "$boot_lock_held" = 0 ] || release_package_lock_after_checkpoint || log_status "Unable to release transaction lock cleanly"; finish_boot_service' EXIT
trap 'exit 0' HUP INT TERM
if ! acquire_ready_package_lock; then
  log_status "PackageManager not ready, transaction lock busy, or module changed; deferring verification"
  exit 0
fi
write_boot_status VERIFYING

check_user_cleanup_rules() {
  if find_nomount; then
    # Android shares one installed APK across users. Query a remaining owner,
    # even if the committed user has gone. Never reuse an unlocked path.
    cleanup_path="$URV_STOCK_PATH"
    if [ -n "$installed_users" ]; then
      cleanup_path=''
      for owner in $installed_users; do
        read_apk_paths "$owner" || {
          [ "$?" = 1 ] && continue
          log_status "Invalid APK path listing; deferring user cleanup"
          return 1
        }
        cleanup_path=$apk_base
        break
      done
    fi
    # Do not downgrade a known target to an unknown one during cleanup.
    [ -z "$current_path" ] || [ -n "$cleanup_path" ] || return 1
    current_path=$cleanup_path
    cleanup_rule="$(nomount_state "$current_path")" || {
      log_status "Cannot establish NoMount ownership; deferring user cleanup"
      return 1
    }
    case "$cleanup_rule" in
      clear|owned) ;;
      *) log_status "Foreign NoMount rule; refusing user cleanup"
         write_boot_status REPAIR_REQUIRED; return 1 ;;
    esac
  elif [ "$?" != 1 ]; then
    log_status "NoMount probe failed; deferring user cleanup"
    return 1
  fi
}

if [ "$installed_users" != "$URV_USER_ID" ]; then
  # Discard the unlocked path even if the CLI only appears after the stop.
  current_path=''
  check_user_cleanup_rules || exit 0
  read_redirect_layout cleanup && remove_zygote_payload_mounts preflight || exit 0
  if echo "$installed_users" | grep -Fx "$URV_USER_ID" >/dev/null; then
    log_status "Package is installed for another Android user; removing UPM mounts"
  else
    log_status "Committed Android user no longer owns the package; removing UPM mounts"
  fi
  # A failed UID or process read is not a cleanup failure. Retry with fresh
  # ownership checks and keep the module enabled until the redirect is gone.
  stop_and_wait "$installed_users" cleanup || exit 0
  check_user_cleanup_rules || exit 0
  if remove_target_mounts; then
    write_boot_status REPATCH_REQUIRED
    disable_module || log_status "Unable to persist module disable marker"
  elif [ "$?" != 2 ]; then
    log_status "Unable to remove the stale user mount safely"
    write_boot_status REPAIR_REQUIRED
  fi
  exit 0
fi

expected_path_count=1
for entry in ${URV_STOCK_SPLITS:-}; do expected_path_count=$((expected_path_count + 1)); done

# Discard binds left by the two recognized ReVanced layouts, including private
# namespaces of processes started before the UPM boot mount. Leave mixed or
# unidentified stacks for the normal conflict checks.
clear_competing_mounts() (
  legacy="/adb/revanced/$URV_PACKAGE/$URV_PACKAGE.apk"
  other="/adb/modules/$URV_PACKAGE-ReVanced/$URV_PACKAGE.apk"
  ownership_check="$mountinfo_rows"'
    {
      total++
      sub(/ \(deleted\)$/, "", root)
      if (root == legacy || root == other || root == "/data" legacy || root == "/data" other) found++
    }
    END { exit (invalid || !has_root || !found || found != total) }
  '
  for info in /proc/[0-9]*/mountinfo; do
    [ -r "$info" ] || continue
    awk -v target="$URV_STOCK_PATH" -v legacy="$legacy" -v other="$other" \
      "$ownership_check" "$info" 2>/dev/null || continue
    pid="${info#/proc/}"
    pid="${pid%/mountinfo}"
    # The first check only finds candidates. Confirm ownership in the namespace
    # where the unmount actually runs.
    detached="$(nsenter --mount="/proc/$pid/ns/mnt" -- sh -c '
      target="$1"
      legacy="$2"
      other="$3"
      ownership_check="$4"
      competing_only() {
        awk -v target="$target" -v legacy="$legacy" -v other="$other" \
          "$ownership_check" /proc/self/mountinfo
      }
      count=0
      while [ "$count" -lt 8 ] && competing_only; do
        umount "$target" || { competing_only && umount -l "$target"; } || break
        count=$((count + 1))
      done
      printf "%s" "$count"
    ' sh "$URV_STOCK_PATH" "$legacy" "$other" "$ownership_check" 2>/dev/null)" || continue
    [ "$detached" -eq 0 ] || log_status "Removed $detached competing ReVanced APK bind(s) from pid $pid"
  done
)
# An owned rule alone can still hide an incompatible stock APK. Only a
# replacement transaction, a checked service add, or Manager's verified
# activation for this boot and transaction can justify a quiet handoff.
redirect_handoff_allowed() {
  activation_file="$transaction_dir/nomount-activation"
  if [ -e "$activation_file" ] || [ -L "$activation_file" ]; then
    [ -n "$boot_id" ] && [ -n "$URV_TRANSACTION_ID" ] &&
      [ -f "$activation_file" ] && [ ! -L "$activation_file" ] && [ -r "$activation_file" ] || return 2
    # Compare bytes, including the final newline. A read error is not a mismatch.
    printf 'boot_id=%s\ntransaction_id=%s\n' "$boot_id" "$URV_TRANSACTION_ID" |
      cmp - "$activation_file" >/dev/null 2>&1 && return 0
    [ "$?" = 1 ] || return 2
  fi
  [ -n "$URV_TRANSACTION_ID" ] || return 1
  [ "${pending_redirect:-}" = "$URV_TRANSACTION_ID" ] ||
    { [ -n "${original_transaction:-}" ] && [ "$original_transaction" != "$URV_TRANSACTION_ID" ]; }
}

# Always verify the installed stock file, never a saved hash or a redirected view.
if find_nomount; then
  initial_rule="$(nomount_state "$current_path")" || {
    log_status "NoMount rule list unavailable; deferring verification"
    exit 0
  }
  case "$initial_rule" in
    clear) pending_redirect='' ;;
    owned)
      if [ "$URV_PREFER_NOMOUNT" = 1 ] && package_snapshot_matches && redirect_handoff_allowed; then
        read_redirect_layout || { using_nomount=1; exit 0; }
        if [ "$redirect_layout" = 0:0 ]; then
          hash_status=0
          mounted_hashes_match || hash_status=$?
          if [ "$hash_status" != 1 ]; then
            using_nomount=1
            log_status "Owned redirect activated during boot; leaving final verification to Manager"
            exit 0
          fi
        fi
      elif [ "$?" = 2 ]; then
        log_status "NoMount activation record unavailable; retrying under lock"
        exit 0
      fi
      read_redirect_layout cleanup || exit 0
      stop_and_wait "$URV_USER_ID" stale || { record_pending_stop "$?"; exit 0; }
      read_redirect_layout cleanup || exit 0
      remove_nomount_rule || { [ "$?" = 2 ] || write_boot_status REPAIR_REQUIRED; exit 0; }
      pending_redirect='' ;;
    *) log_status "NoMount rules unreadable or foreign; leaving target unchanged"
       write_boot_status REPAIR_REQUIRED; exit 0 ;;
  esac
elif [ "$?" != 1 ]; then
  log_status "NoMount probe failed; leaving target unchanged"
  exit 0
fi

if [ "$current_path" = "$URV_STOCK_PATH" ]; then
  read_redirect_layout || exit 0
  clear_competing_mounts
fi

# Take total and ownership from the same snapshot, after competing cleanup.
read_redirect_layout || exit 0
mount_count=${redirect_layout%%:*}
if [ "$mount_count" -gt 0 ]; then
  urv_mount_count=${redirect_layout##*:}
  if [ "$redirect_layout" = 1:0 ]; then
    if target_matches_urv_inode; then
      urv_mount_count=1
    elif [ "$?" != 1 ]; then
      log_status "Cannot inspect single mount ownership; deferring verification"
      exit 0
    fi
  fi
  if [ "$mount_count" != "$urv_mount_count" ]; then
    log_status "Non-UPM mount conflict at stock target; leaving it unchanged"
    write_boot_status REPAIR_REQUIRED
    disable_module || log_status "Unable to persist module disable marker"
    exit 0
  fi
  if root_mount_layout_valid existing && mounted_hashes_match; then
    if package_snapshot_matches && [ "$path_count" = "$expected_path_count" ]; then
      # Even a proven namespace mismatch cannot authorize a stop on a new
      # package path. Recheck the bind and package before acting on it.
      zygote_status=0
      zygote_mounts_verified || zygote_status=$?
      if [ "$zygote_status" -gt 1 ] || ! root_mount_layout_valid ||
         ! split_set_matches refresh || ! mounted_hashes_match; then
        log_status "Existing mount changed or inspection incomplete; retrying under the package lock"
        exit 0
      fi
      if [ "$zygote_status" = 0 ]; then
        # Only this transaction's unfinished mutation requires a stop on retry.
        if [ -n "${pending_bind_stop:-}" ] && [ "$pending_bind_stop" = "$URV_TRANSACTION_ID" ]; then
          # Manager can observe natural exit and acknowledge this stop while
          # the service sleeps. Do not stop a later launch on the same bind.
          checkpoint="$transaction_dir/boot-status"
          ack="$transaction_dir/nomount-stop-ack"
          if [ -e "$ack" ] || [ -L "$ack" ]; then
            [ -f "$ack" ] && [ ! -L "$ack" ] && [ -f "$checkpoint" ] && [ ! -L "$checkpoint" ] || exit 0
            if cmp "$checkpoint" "$ack" >/dev/null 2>&1; then
              [ -n "$boot_id" ] && grep -Fxq "boot_id=$boot_id" "$checkpoint" &&
                grep -Fxq "transaction_id=$URV_TRANSACTION_ID" "$checkpoint" || exit 0
              pending_bind_stop=''
            elif [ "$?" != 1 ]; then
              exit 0
            fi
          fi
          if [ -n "$pending_bind_stop" ]; then
            stop_and_wait "$URV_USER_ID" bind final || exit 0
            pending_bind_stop=''
            root_mount_layout_valid && split_set_matches refresh && mounted_hashes_match || exit 0
          fi
        fi
        log_status "Early root and Zygote mounts verified"
        complete_verified_mount
        exit 0
      fi
      log_status "Zygote namespace verification failed; retrying after package quiescence"
      stop_and_wait "$URV_USER_ID" bind || {
        log_status "Unable to quiesce package; existing root mount left for Manager recovery"
        exit 0
      }
      write_boot_status MOUNTING || exit 0
      pending_bind_stop=$URV_TRANSACTION_ID
      if mount_and_verify_zygotes; then
        # Keep the pending stop if the package moved during the repair.
        stop_and_wait "$URV_USER_ID" bind final || {
          record_pending_stop "$?"
          log_status "Cannot confirm package stop after repair; leaving mounts for recovery"
          exit 0
        }
        pending_bind_stop=''
        if root_mount_layout_valid && split_set_matches refresh && mounted_hashes_match; then
          log_status "Early Zygote namespace repair succeeded"
          complete_verified_mount
          exit 0
        elif [ "$?" != 1 ]; then
          log_status "Package moved or repaired mount inspection incomplete; retrying under the package lock"
          exit 0
        fi
      elif [ "$?" = 2 ]; then
        log_status "Zygote inspection incomplete; leaving mounts for another pass"
        exit 0
      fi
      # A failed repair can also have changed a namespace. Recheck before
      # detaching the old target and falling through to another mount.
      check_bind_target || exit 0
      log_status "Zygote namespace repair failed; falling back to verified stock"
      remove_target_mounts || { log_status "Failed to remove every stale mount"; exit 0; }
      mount_count=0
    fi
  elif [ "$?" = 2 ]; then
    log_status "Existing root mount inspection incomplete; deferring verification"
    exit 0
  fi
  if [ "$mount_count" -gt 0 ]; then
    # Preflight before stopping a running app. Cleanup repeats the inspection
    # after the stop and before each detach, including lazy retries.
    read_redirect_layout cleanup && remove_zygote_payload_mounts preflight rebind || {
      log_status "Cannot safely clean up root or Zygote mounts; deferring without stopping the package"
      exit 0
    }
    log_status "Early mount metadata mismatch; removing stale mount"
    stop_and_wait "$URV_USER_ID" stale || { log_status "Unable to quiesce package; stale mount left for Manager recovery"; exit 0; }
    remove_target_mounts rebind || { log_status "Failed to remove every stale mount"; exit 0; }
    mount_count=0
  fi
fi

stock_hash="$(apk_hash sha256sum "$URV_STOCK_PATH")" || {
  # A moved package can leave no file at the committed location. Preserve
  # confirmed incompatibility, but never treat a failed read alone as drift.
  if package_snapshot_matches; then
    log_status "Installed stock APK hash unavailable; retrying verification"
    exit 0
  fi
}

# A redirect or mount added after the initial listing changes what root reads.
# Confirm the target is still clear before treating a different digest as drift.
if [ -n "$stock_hash" ] && [ "$stock_hash" != "$URV_STOCK_SHA256" ]; then
  nm_status=0
  find_nomount || nm_status=$?
  if [ "$nm_status" = 0 ]; then
    stock_rule="$(nomount_state "$current_path")" || {
      log_status "NoMount rule list unavailable after stock hash changed; retrying verification"
      exit 0
    }
    [ "$stock_rule" = clear ] || {
      log_status "NoMount rule changed while reading stock; retrying verification"
      exit 0
    }
  elif [ "$nm_status" != 1 ]; then
    log_status "NoMount probe failed after stock hash changed; retrying verification"
    exit 0
  fi
  read_redirect_layout || exit 0
  [ "$redirect_layout" = 0:0 ] || {
    log_status "APK target gained a mount while reading stock; retrying verification"
    exit 0
  }
fi

# An empty digest means confirmed absence, not a failed read. Require a
# successful parent scan that reports the directory itself but not the file.
module_payload_hash() {
  [ ! -L "$1" ] && { [ ! -e "$1" ] || [ -f "$1" ]; } || return 2
  apk_hash sha256sum "$1" && return 0
  missing=$1
  while [ ! -e "$missing" ] && [ ! -L "$missing" ]; do
    parent=${missing%/*}
    if [ -d "$parent" ] && [ ! -L "$parent" ]; then
      listing="$(find "$parent" -maxdepth 1 \( -path "$parent" -o -name "${missing##*/}" \) -print 2>/dev/null)" || return 2
      [ "$listing" = "$parent" ] && [ ! -e "$missing" ] && [ ! -L "$missing" ] || return 2
      return 0
    fi
    # Older modules can lack the entire canonical backup directory.
    case "$parent" in
      "$canonical_dir"|"$transaction_dir/backup") missing=$parent ;;
      *) return 2 ;;
    esac
  done
  return 2
}

module_hashes_match() {
  payload_hash="$(module_payload_hash "$URV_PATCHED_PATH")" || return 2
  if [ "$URV_PRESERVE_STOCK" = 1 ]; then
    shadow_hash="$(module_payload_hash "$URV_STOCK_SHADOW_PATH")" || return 2
    [ "$shadow_hash" = "$URV_STOCK_SHADOW_SHA256" ] || return 1
  fi
  [ "$payload_hash" = "$URV_PATCHED_SHA256" ]
}

repair_payload_file() (
  source="$1"
  target="$2"
  expected_hash="$3"
  source_hash="$(module_payload_hash "$source")" || return 2
  [ "$source_hash" = "$expected_hash" ] || return 1
  next="$target.urv-repair"
  rm -f "$next" || return 2
  trap 'rm -f "$next"' EXIT
  cp "$source" "$next" || return 2
  chmod 644 "$next" || return 2
  chown 0:0 "$next" || return 2
  chcon u:object_r:apk_data_file:s0 "$next" || return 2
  next_hash="$(apk_hash sha256sum "$next")" || return 2
  [ "$next_hash" = "$expected_hash" ] || return 2
  sync -f "$next" 2>/dev/null || sync || return 2
  mv -f "$next" "$target" || return 2
  trap - EXIT
)

repair_module_payloads() {
  module_hashes_match && return 0
  [ "$?" = 1 ] || return 2
  [ "$payload_hash" = "$URV_PATCHED_SHA256" ] ||
    repair_payload_file "$canonical_patched" "$URV_PATCHED_PATH" "$URV_PATCHED_SHA256" || return $?
  if [ "$URV_PRESERVE_STOCK" = 1 ] && [ "$shadow_hash" != "$URV_STOCK_SHADOW_SHA256" ]; then
    repair_payload_file "$canonical_stock" "$URV_STOCK_SHADOW_PATH" "$URV_STOCK_SHADOW_SHA256" || return $?
  fi
  module_hashes_match || return $?
  log_status "Restored altered module payloads from verified canonical copies"
  return 0
}

# Do not repair a payload for an already incompatible installation.
if ! package_snapshot_matches || [ "$path_count" != "$expected_path_count" ] ||
   [ "$stock_hash" != "$URV_STOCK_SHA256" ]; then
  repatch=1
  [ "$current_path" = "$URV_STOCK_PATH" ] || log_status "Compatibility mismatch: installed base path changed"
  [ "$current_version_name" = "$URV_VERSION_NAME" ] || log_status "Compatibility mismatch: version name changed"
  [ "$current_version_code" = "$URV_VERSION_CODE" ] || log_status "Compatibility mismatch: version code changed"
  [ "$path_count" = "$expected_path_count" ] || log_status "Compatibility mismatch: APK topology changed"
  [ "$split_compatible" = 1 ] || log_status "Compatibility mismatch: split APK set changed"
  [ "$current_enabled" = "$URV_ENABLED" ] || log_status "Compatibility mismatch: enabled state changed"
  [ -z "$stock_hash" ] || [ "$stock_hash" = "$URV_STOCK_SHA256" ] ||
    log_status "Compatibility mismatch: installed stock APK changed (expected $URV_STOCK_SHA256, found $stock_hash)"
elif repair_module_payloads; then
  repatch=0
elif [ "$?" != 1 ]; then
  log_status "Module payload inspection or copy incomplete; retrying verification"
  exit 0
else
  repatch=1
  [ "$URV_PRESERVE_STOCK" = 0 ] || [ "$shadow_hash" = "$URV_STOCK_SHADOW_SHA256" ] ||
    log_status "Compatibility mismatch: stock-shadow payload changed"
  [ "$payload_hash" = "$URV_PATCHED_SHA256" ] || log_status "Compatibility mismatch: patched payload changed"
fi
if [ "$repatch" = 1 ]; then
  log_status "Compatibility changed; stock left active and repatching is required"
  write_boot_status REPATCH_REQUIRED
  disable_module || log_status "Unable to persist module disable marker"
  exit 0
fi

# Manager must be able to detect an interrupted post-redirect stop.
write_boot_status MOUNTING || {
  log_status "Cannot record pending mount verification; leaving stock active"
  exit 0
}
stop_and_wait "$URV_USER_ID" fresh || {
  record_pending_stop "$?"
  log_status "Package ownership or process stop could not be confirmed; leaving stock active"
  exit 0
}
if [ "$URV_PRESERVE_STOCK" = 1 ]; then
  chcon u:object_r:apk_data_file:s0 "$URV_PATCHED_PATH" "$URV_STOCK_SHADOW_PATH" || {
    log_status "Failed to set payload or stock shadow context; leaving real stock active"
    exit 0
  }
else
  chcon u:object_r:apk_data_file:s0 "$URV_PATCHED_PATH" || {
    log_status "Failed to set payload context; leaving stock active"
    exit 0
  }
fi

# Context changes and an unsuccessful redirect attempt can each outlive the
# checks made at process exit. Do not cover a newly claimed target.
check_bind_target fresh || exit 0
if redirect_patched; then
  using_nomount=1
  pending_redirect=$URV_TRANSACTION_ID
  # Keep independent observations separate. An unreadable check cannot erase
  # positive drift or authorize cleanup of a target whose owner is unknown.
  split_status=0
  hash_status=0
  split_set_matches refresh || split_status=$?
  if [ "$split_status" = 3 ]; then
    log_status "Installed base moved after redirect installation; rechecking both targets under lock"
    using_nomount=0
    exit 0
  fi
  mounted_hashes_match || hash_status=$?
  post_add_rule="$(nomount_state)" || post_add_rule=unknown
  case "$post_add_rule" in
    clear)
      pending_redirect=''
      log_status "NoMount redirect disappeared before verification; retrying recovery"
      using_nomount=0
      write_boot_status REPAIR_REQUIRED
      exit 0 ;;
    conflict)
      log_status "Foreign NoMount rule after installation; leaving target unchanged"
      write_boot_status REPAIR_REQUIRED
      exit 0 ;;
  esac
  read_redirect_layout || redirect_layout=''
  if [ "$post_add_rule" != owned ] || [ -z "$redirect_layout" ] ||
     [ "$split_status" = 2 ] || [ "$hash_status" = 2 ]; then
    if [ "$split_status" = 1 ] || [ "$hash_status" = 1 ] ||
       { [ -n "$redirect_layout" ] && [ "$redirect_layout" != 0:0 ]; } ||
       { installed_users="$(installed_user_ids)" && [ "$installed_users" != "$URV_USER_ID" ]; }; then
      log_status "NoMount state changed during verification; retrying under the package lock"
      using_nomount=0
      write_boot_status REPAIR_REQUIRED
    else
      log_status "Cannot verify NoMount installation; leaving verification pending"
      write_boot_status DEFERRED
    fi
    exit 0
  fi
  if [ "$redirect_layout" != 0:0 ] || [ "$split_status" != 0 ] || [ "$hash_status" != 0 ]; then
    log_status "Late NoMount redirect verification failed; restoring stock"
    # A failed cleanup cannot erase proven drift. Keep the checked add as
    # evidence for a healthy retry, but do not hand off an unverified rule.
    using_nomount=0
    if remove_failed_urv_mounts; then
      write_boot_status VERIFY_FAILED
      disable_module || log_status "Unable to persist module disable marker"
    elif [ "$?" != 2 ]; then
      log_status "Unable to remove the failed NoMount redirect; repair is required"
      write_boot_status REPAIR_REQUIRED
    fi
    exit 0
  fi
  stop_and_wait "$URV_USER_ID" redirect || {
    record_pending_stop "$?"
    log_status "Cannot confirm exclusive ownership and process exit after NoMount installation"
    exit 0
  }
  # The redirect may still be ours while its payload changed during the stop.
  mounted_hashes_match || {
    if [ "$?" = 1 ]; then
      using_nomount=0
      write_boot_status REPAIR_REQUIRED
    else
      write_boot_status DEFERRED
    fi
    exit 0
  }
  log_status "Late NoMount redirect verified; app remains stopped"
  complete_verified_mount
  exit 0
else
  redirect_status=$?
  if [ "$redirect_status" = 3 ]; then
    log_status "NoMount inspection unavailable; retrying without bind fallback"
    write_boot_status DEFERRED
    exit 0
  fi
  if [ "$redirect_status" != 1 ]; then
    log_status "NoMount target not clear; refusing bind fallback"
    write_boot_status REPAIR_REQUIRED
    exit 0
  fi
fi

check_bind_target fresh || exit 0
pending_bind_stop=$URV_TRANSACTION_ID
if [ "$URV_PRESERVE_STOCK" = 1 ]; then
  mount -o bind "$URV_STOCK_SHADOW_PATH" "$URV_STOCK_PATH" || {
    log_status "Stock shadow bind mount failed; leaving real stock active"
    exit 0
  }
  # BusyBox accepts --make-private; Android Toybox needs the -o form.
  mount --make-private "$URV_STOCK_PATH" 2>/dev/null ||
    mount -o private none "$URV_STOCK_PATH" || {
    check_bind_target || exit 0
    log_status "Failed to isolate the stock shadow bind; restoring stock"
    remove_failed_urv_mounts || {
      [ "$?" != 2 ] || exit 0
      log_status "Unable to remove the partial stock-shadow mount"
    }
    write_boot_status VERIFY_FAILED
    disable_module || log_status "Unable to persist module disable marker"
    exit 0
  }
  check_bind_target shadow || exit 0
fi
mount -o bind "$URV_PATCHED_PATH" "$URV_STOCK_PATH" || {
  check_bind_target || exit 0
  log_status "Late patched bind mount failed; removing any stock-shadow layer"
  if remove_failed_urv_mounts; then
    write_boot_status VERIFY_FAILED
  elif [ "$?" = 2 ]; then
    exit 0
  else
    log_status "Unable to remove the partial root mount; repair is required"
    write_boot_status REPAIR_REQUIRED
  fi
  disable_module || log_status "Unable to persist module disable marker"
  exit 0
}

# Preserve the outstanding stop across a failed observation. Only a confirmed
# mismatch or failed mount operation warrants ownership-checked cleanup.
split_set_matches refresh && mounted_hashes_match &&
    mount_and_verify_zygotes && root_mount_layout_valid || {
  if [ "$?" != 1 ]; then
    log_status "Package moved or fresh bind inspection incomplete; retrying under the package lock"
    exit 0
  fi
  check_bind_target || exit 0
  log_status "Late root or Zygote mount verification failed; restoring stock"
  if remove_failed_urv_mounts; then
    write_boot_status VERIFY_FAILED
  elif [ "$?" = 2 ]; then
    exit 0
  else
    log_status "Unable to prove an unmounted stock target; repair is required"
    write_boot_status REPAIR_REQUIRED
  fi
  disable_module || log_status "Unable to persist module disable marker"
  exit 0
}

stop_and_wait "$URV_USER_ID" bind final || {
  record_pending_stop "$?"
  log_status "Cannot confirm package stop after bind mount; leaving mounts for recovery"
  exit 0
}
pending_bind_stop=''
root_mount_layout_valid && split_set_matches refresh && mounted_hashes_match || exit 0
log_status "Late root and Zygote mounts verified; app remains stopped"
complete_verified_mount
