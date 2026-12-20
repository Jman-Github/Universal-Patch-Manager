#!/bin/sh
# Exercise the locked existing-bind decision, cleanup and canonical repair.
# Hard links model a still-visible bind after its source has been unlinked.
set -eu
service=app/src/main/assets/root/service.sh
fixture=$(mktemp -d)
root=$PWD
trap 'cd "$root" && rm -rf "$fixture"' EXIT
# Use absolute paths and encode spaces just as the kernel does.
sed -n '/^mountinfo_root_alias() {/,/^stop_and_wait() {/p' "$service" |
  sed '$d; s|/proc/self/mountinfo|mountinfo|g; s|/data|$fixture/data|g' >"$fixture/layout.sh"
sed -n '/^read_redirect_layout || exit 0$/,$p' "$service" | sed 's|/proc/self/mountinfo|mountinfo|g' >"$fixture/bind.sh"
[ -s "$fixture/layout.sh" ] && [ -s "$fixture/bind.sh" ] || exit 1
sed -n '/^record_pending_stop() {/,/^load_state() {/p' "$service" | sed '$d' >"$fixture/zygotes.sh"
. "$fixture/zygotes.sh"
for function in remove_nomount_rule apk_hash mounted_hashes_match \
    package_snapshot_matches redirect_patched check_bind_target finish_boot_service; do
  body=$(sed -n "/^$function() {/,/^}/p" "$service")
  [ -n "$body" ]
  eval "$body"
done
cd "$fixture"
. ./layout.sh
URV_PACKAGE=com.example.app
MODDIR=$fixture/data/adb/modules/$URV_PACKAGE-revanced
state_file=$MODDIR/state.env
transaction_dir=./transaction
canonical_dir=$transaction_dir/backup/payload
canonical_patched=$canonical_dir/patched
canonical_stock=$canonical_dir/stock
URV_PATCHED_PATH=$MODDIR/$URV_PACKAGE.apk
URV_STOCK_SHADOW_PATH=$MODDIR/$URV_PACKAGE-stock.apk
URV_STOCK_PATH=$fixture/data/app/base.apk
escape_field() { printf '%s\n' "$1" | sed 's/ /\\040/g'; }
target_field=$(escape_field "$URV_STOCK_PATH")
root_row='1 0 0:1 / / ro - ext4 /dev/block/dm-1 ro'
URV_TRANSACTION_ID=original
URV_USER_ID=10
URV_VERSION_NAME=1
URV_VERSION_CODE=42
URV_ENABLED=1
current_path=$URV_STOCK_PATH
current_version_name=$URV_VERSION_NAME
current_version_code=$URV_VERSION_CODE
current_enabled=1
path_count=1
expected_path_count=1
split_compatible=1
mkdir -p ./data/app "$MODDIR" "$canonical_dir"
printf 'stock\n' >stock
printf 'patched\n' >patched
cp stock "$canonical_stock"
cp patched "$canonical_patched"
URV_STOCK_SHA256=$(apk_hash sha256sum stock)
URV_PATCHED_SHA256=$(apk_hash sha256sum patched)
URV_STOCK_SHADOW_SHA256=$URV_STOCK_SHA256
record() { printf '%s ' "$1" >>actions; }
log_status() { :; }
find_nomount() { return 1; }
read_apk_paths() { apk_base=$URV_STOCK_PATH; }
installed_user_ids() { echo "$URV_USER_ID"; }
pidof() {
  if [ "$1:$scenario" = zygote:private_pid_error ]; then
    echo 'pidof: read failed' >&2
    return 1
  fi
  [ "$1" = zygote64 ] || return 1
  echo 123
  case "$scenario" in
    private_second) echo 456 ;;
    private_discovery) return 2 ;;
  esac
}
validate_zygote() { [ "$1" = 123 ] || [ "$1" = 456 ]; }
readlink() {
  case "$1:$scenario" in
    /proc/self/*:private_root_invalid) echo 'mnt:[]' ;;
    /proc/self/*|*:private_shared) echo 'mnt:[1]' ;;
    *:private_link_invalid) echo 'mnt:[2' ;;
    *:private_link_changed)
      if [ -f switched ]; then rm switched; echo 'mnt:[3]'; else echo 'mnt:[2]'; fi ;;
    *:private_link) return 1 ;;
    *:private_*) echo 'mnt:[2]' ;;
    *) echo 'mnt:[1]' ;;
  esac
}
nsenter() {
  [ "$2" = -- ] || exit 1
  case "$1" in
    --mount=/proc/123/ns/mnt) ;;
    --mount=/proc/456/ns/mnt) return 1 ;;
    *) exit 1 ;;
  esac
  shift 2
  case "$1" in
    awk)
      [ "$#" = 5 ] && [ "$5" = /proc/self/mountinfo ] || exit 1
      [ "$scenario" != private_failed ] && [ ! -f read_failed ] || return 1
      [ "$scenario" != private_link_changed ] || : >switched
      command awk "$2" "$3" "$4" private || return 1
      [ "$scenario" != private_partial ] ;;
    stat) command stat -c '%d:%i' "$URV_STOCK_PATH" ;;
    umount)
      case "$*" in
        "umount $URV_STOCK_PATH")
          record private
          case "$scenario" in
            private_lazy_foreign) foreign_layer; return 1 ;;
            private_lazy_failed) : >read_failed; return 1 ;;
            private_lazy) return 1 ;;
          esac ;;
        "umount -l $URV_STOCK_PATH") record lazy ;;
        *) exit 1 ;;
      esac
      sed '$d' private >remaining && mv remaining private ;;
    *) record unexpected; return 1 ;;
  esac
}
foreign_layer() { printf '14 1 0:1 /other.apk %s ro - ext4 /dev/block/dm-1 ro\n' "$target_field" >>private; }
zygote_mounts_verified() { return 0; }
mount_and_verify_zygotes() { return 0; }
split_set_matches() { return 0; }
stop_and_wait() {
  [ "$1" = "$URV_USER_ID" ] || exit 1
  record stop
  [ "$scenario" != private_after_stop ] || foreign_layer
  if [ "$scenario" = cleanup_table ]; then echo incomplete >>mountinfo; fi
  [ "$scenario" != conflict ] || layer /foreign.apk
}
write_boot_status() { boot_status=$1; }
notify_boot_result() { record "$boot_status"; }
complete_verified_mount() { write_boot_status VERIFIED; }
disable_module() { record disable; }
chown() { :; }
chcon() { :; }
sync() { :; }
cp() { record copy; command cp "$@"; }
layer() {
  layer_id=$((layer_id + 1))
  printf '%s 1 0:1 %s %s ro - ext4 %s ro\n' "$layer_id" "$(escape_field "$1")" "$target_field" "${2:-/dev/block/dm-1}" >>mountinfo
}
has_bind() { [ "$(wc -l <mountinfo)" -gt 1 ]; }
umount() {
  [ "$1" = "$URV_STOCK_PATH" ] || exit 1
  record detach
  sed '$d' mountinfo >remaining && mv remaining mountinfo || return 1
  if has_bind; then
    ln -f "$canonical_stock" "$URV_STOCK_PATH"
  else
    ln -f stock "$URV_STOCK_PATH"
  fi
}
mount() {
  [ "$1" != --make-private ] || return 0
  [ "$1 $2" = '-o bind' ] && [ "$4" = "$URV_STOCK_PATH" ] || exit 1
  record bind
  layer "$3"
  ln -f "$3" "$4"
}
stat() {
  case "$scenario:$3" in
    shadow_only_partial_stat:"$URV_STOCK_SHADOW_PATH") echo 1:2; return 1 ;;
    shadow_only_blank_stat:"$URV_STOCK_SHADOW_PATH") return 0 ;;
    shadow_only_failed_stat:"$URV_STOCK_SHADOW_PATH") return 2 ;;
    newline_stat:"$URV_PATCHED_PATH") echo; return 1 ;;
    partial_stat:"$URV_PATCHED_PATH") echo 1:2; return 1 ;;
    failed_stat:"$URV_PATCHED_PATH") return 2 ;;
    blank_stat:"$URV_PATCHED_PATH") return 0 ;;
    still_present:"$URV_PATCHED_PATH") return 1 ;;
    target_failed:"$URV_STOCK_PATH") return 1 ;;
    target_malformed:"$URV_STOCK_PATH") echo 1:; return 0 ;;
    target_partial:"$URV_STOCK_PATH") command stat "$@"; return 1 ;;
  esac
  command stat "$@"
}
find() {
  case "$scenario" in
    denied|shadow_only_denied) return 1 ;;
    shadow_only_truncated) printf '%s' "$URV_PATCHED_PATH" ;;
    partial|partial_shadow|shadow_only_partial) command find "$@"; return 1 ;;
    blank) return 0 ;;
    truncated) printf '%s' "$state_file" ;;
    *) command find "$@" ;;
  esac
}
sha256sum() {
  case "$scenario:$1" in
    shadow_only_read_denied:"$URV_STOCK_SHADOW_PATH"|shadow_only_present:"$URV_STOCK_SHADOW_PATH") return 1 ;;
  esac
  if [ "$1" = "$URV_STOCK_PATH" ] && ! has_bind; then
    record stock
    case "$scenario" in
      stock_failed) return 1 ;;
      stock_partial) command sha256sum "$@"; return 1 ;;
    esac
  fi
  command sha256sum "$@"
}
run_pass() (
  boot_status=VERIFYING
  trap finish_boot_service EXIT
  . ./bind.sh
)
failures=0
check() {
  scenario=$1
  expected=$2
  rm -f "$MODDIR"/*.apk "$URV_STOCK_PATH"
  : >"$state_file"
  : >actions
  echo "$root_row" >mountinfo
  layer_id=10
  URV_PRESERVE_STOCK=0
  deleted='\040(deleted)'
  URV_PATCHED_PATH=$MODDIR/$URV_PACKAGE.apk
  [ "$scenario" != wrong_path ] || URV_PATCHED_PATH=$MODDIR/other.apk
  source_path=$URV_PATCHED_PATH
  case "$scenario" in alias_*|source_alias) source_path=${source_path#"$fixture"/data} ;; esac
  case "$scenario" in
    shadow_only_*|private_shadow_only_*)
      URV_PRESERVE_STOCK=1
      command cp stock "$URV_STOCK_SHADOW_PATH"
      case "$scenario" in
        *_alias) layer "${URV_STOCK_SHADOW_PATH#"$fixture"/data}$deleted" ;;
        *_source) layer / "${URV_STOCK_SHADOW_PATH#"$fixture"/data}$deleted" ;;
        *_unmarked|*_read_denied|*_healthy) layer "$URV_STOCK_SHADOW_PATH" ;;
        *) layer "$URV_STOCK_SHADOW_PATH$deleted" ;;
      esac
      case "$scenario" in
        *_present|*_read_denied|*_healthy) : ;;
        *) rm "$URV_STOCK_SHADOW_PATH" ;;
      esac ;;
    *_shadow|*_both|missing_sibling|wrong_deleted)
      URV_PRESERVE_STOCK=1
      case "$scenario" in
        *_both|wrong_deleted) layer "$URV_STOCK_SHADOW_PATH$deleted" ;;
        missing_sibling) layer "$URV_STOCK_SHADOW_PATH" ;;
        *) command cp stock "$URV_STOCK_SHADOW_PATH"; layer "$URV_STOCK_SHADOW_PATH" ;;
      esac ;;
  esac
  command cp patched "$URV_PATCHED_PATH"
  ln "$URV_PATCHED_PATH" "$URV_STOCK_PATH"
  case "$scenario" in
    ordinary|wrong_deleted|healthy|shadow_only_*|private_shadow_only_*) layer "$source_path" ;;
    unrelated) layer "$source_path" "/unrelated.apk$deleted" ;;
    source_alias) layer / "$source_path$deleted" ;;
    *) layer "$source_path$deleted" ;;
  esac
  case "$scenario" in healthy|still_present|shadow_only_*|private_shadow_only_*) : ;; *) rm "$URV_PATCHED_PATH" ;; esac
  case "$scenario" in
    missing_state) rm "$state_file" ;;
    extra|extra_shadow|shadow_only_extra) : >"$MODDIR/other.apk" ;;
  esac
  rm -f read_failed
  echo "$root_row" >private
  case "$scenario" in
    private_clear) : ;;
    private_foreign) foreign_layer ;;
    private_bad) printf '13 1 0:1 %s %s ro\n' "$source_path$deleted" "$target_field" >>private ;;
    private_alias) printf '13 1 0:1 %s %s ro - ext4 none ro\n' "${source_path#"$fixture"/data}$deleted" "$target_field" >>private ;;
    private_source) printf '13 1 0:1 / %s ro - ext4 %s ro\n' "$target_field" "${source_path#"$fixture"/data}$deleted" >>private ;;
    private_mixed) sed '1d' mountinfo >>private; foreign_layer ;;
    private_under) foreign_layer; sed '1d' mountinfo >>private ;;
    private_*) sed '1d' mountinfo >>private ;;
  esac
  case "$scenario" in
    private_full|private_alias|private_source)
      # Cleanup can recognize a deleted layer. Verification must not accept it.
      [ "$(namespace_mount_ownership 123)" = 1:0 ] || record verified_deleted ;;
  esac
  run_pass
  case "$scenario:$expected" in
    private_*:*DEFERRED*) run_pass ;;
    private_*:*bind*) [ "$scenario" = private_shared ] || [ "$(wc -l <private)" = 1 ] || record stale ;;
  esac
  if [ -f "$URV_PATCHED_PATH" ]; then
    cmp -s patched "$URV_PATCHED_PATH" && [ "$URV_PATCHED_PATH" -ef "$URV_STOCK_PATH" ] || record bad_payload
    if [ "$URV_PRESERVE_STOCK" = 1 ]; then
      case "$scenario:$expected" in
        shadow_only_read_denied:*|shadow_only_present:*) cmp -s stock "$URV_STOCK_SHADOW_PATH" || record bad_shadow ;;
        shadow_only_*:DEFERRED*) [ ! -e "$URV_STOCK_SHADOW_PATH" ] || record unexpected_shadow ;;
        *) cmp -s stock "$URV_STOCK_SHADOW_PATH" || record bad_shadow ;;
      esac
    fi
    case "$expected" in *bind*) run_pass ;; esac
  elif has_bind; then
    cmp -s patched "$URV_STOCK_PATH" || record changed_bind
  else
    cmp -s stock "$URV_STOCK_PATH" || record changed_stock
  fi
  cmp -s patched "$canonical_patched" && cmp -s stock "$canonical_stock" || record changed_backup
  actual=$(cat actions)
  if [ "$actual" = "$expected" ]; then
    echo "PASS deleted/$scenario"
  else
    echo "FAIL deleted/$scenario: '$actual', expected '$expected'"
    failures=1
  fi
}
for id in full_plain alias_plain source_alias; do
  check "$id" 'stop detach stock copy stop bind stop VERIFIED VERIFIED '
done
for id in full_shadow alias_shadow; do
  check "$id" 'stop detach detach stock copy stop bind bind stop VERIFIED VERIFIED '
done
for id in full_both alias_both; do
  check "$id" 'stop detach detach stock copy copy stop bind bind stop VERIFIED VERIFIED '
done
for id in ordinary unrelated wrong_deleted wrong_path partial_stat failed_stat blank_stat still_present \
    target_failed target_partial target_malformed missing_sibling missing_state denied partial partial_shadow \
    blank truncated extra extra_shadow; do
  check "$id" 'DEFERRED '
done
# The patched bind survives. A deleted shadow needs its own marker and the
# patched file as a directory witness before the first stop is justified.
for id in full alias source; do
  check "shadow_only_$id" 'stop detach detach stock copy stop bind bind stop VERIFIED VERIFIED '
  check "private_shadow_only_$id" 'stop private private detach detach stock copy stop bind bind stop VERIFIED VERIFIED '
done
for id in unmarked read_denied present denied partial truncated extra partial_stat blank_stat failed_stat; do
  check "shadow_only_$id" 'DEFERRED '
done
check shadow_only_healthy 'VERIFIED '
check healthy 'VERIFIED '
check newline_stat 'DEFERRED '
check cleanup_table 'stop DEFERRED '
check conflict 'stop DEFERRED '
check stock_failed 'stop detach stock DEFERRED '
check stock_partial 'stop detach stock DEFERRED '
for id in private_full private_alias private_source; do
  check "$id" 'stop private detach stock copy stop bind stop VERIFIED VERIFIED '
done
check private_shadow 'stop private private detach detach stock copy stop bind bind stop VERIFIED VERIFIED '
check private_both 'stop private private detach detach stock copy copy stop bind bind stop VERIFIED VERIFIED '
check private_lazy 'stop private lazy detach stock copy stop bind stop VERIFIED VERIFIED '
for id in private_clear private_shared; do
  check "$id" 'stop detach stock copy stop bind stop VERIFIED VERIFIED '
done
for id in private_foreign private_mixed private_under private_failed private_partial private_bad private_link \
    private_second private_discovery private_pid_error private_root_invalid private_link_invalid private_link_changed; do
  check "$id" 'DEFERRED DEFERRED '
done
check private_after_stop 'stop DEFERRED DEFERRED '
check private_lazy_foreign 'stop private DEFERRED DEFERRED '
check private_lazy_failed 'stop private DEFERRED DEFERRED '
[ "$failures" = 0 ]
