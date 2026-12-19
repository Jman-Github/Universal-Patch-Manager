#!/bin/sh
# Run only the pre-mount comparison and canonical repair against disposable files.
set -eu
service=app/src/main/assets/root/service.sh
fixture=$(mktemp -d)
trap 'rm -rf "$fixture"' EXIT
MODDIR=$fixture/module
transaction_dir=$fixture/transaction
canonical_dir=$transaction_dir/backup/payload
canonical_patched=$canonical_dir/patched
canonical_stock=$canonical_dir/stock
mkdir -p "$MODDIR" "$canonical_dir"
state_file=$MODDIR/state.env
: >"$state_file"
URV_STOCK_PATH=$fixture/base.apk
URV_PATCHED_PATH=$MODDIR/app.apk
URV_STOCK_SHADOW_PATH=$MODDIR/app-stock.apk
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
echo stock >"$URV_STOCK_PATH"
echo patched >"$fixture/patched"
URV_PATCHED_SHA256=$(sha256sum "$fixture/patched")
URV_PATCHED_SHA256=${URV_PATCHED_SHA256%% *}
URV_STOCK_SHA256=$(sha256sum "$URV_STOCK_PATH")
URV_STOCK_SHA256=${URV_STOCK_SHA256%% *}
URV_STOCK_SHADOW_SHA256=$URV_STOCK_SHA256
for function in package_snapshot_matches apk_hash finish_boot_service; do
  body=$(sed -n "/^$function() {/,/^}/p" "$service")
  [ -n "$body" ]
  eval "$body"
done
stock=$(sed -n '/^stock_hash=/,/^# Manager must be able to detect/p' "$service")
[ -n "$stock" ]
record() { printf '%s ' "$1" >>"$fixture/actions"; }
log_status() { :; }
write_boot_status() { boot_status=$1; }
notify_boot_result() { record "$boot_status"; }
disable_module() { record disable; }
chown() { :; }
chcon() { :; }
sync() { :; }
cp() { record copy; command cp "$@"; }
find() {
  case "$fault" in
    scan_failed) command find "$@"; return 1 ;;
    scan_empty) return 0 ;;
    *) command find "$@" ;;
  esac
}
sha256sum() {
  case "$1" in
    "$tested") if [ -e "$fixture/seen" ]; then point=reread; else point=initial; : >"$fixture/seen"; fi ;;
    "$backup") point=canonical ;;
    "$tested.urv-repair") point=temporary ;;
    *) command sha256sum "$@"; return ;;
  esac
  if [ "$stage" = "$point" ]; then
    : >"$fixture/observed"
    case "$fault" in
      denied) return 1 ;;
      partial) command sha256sum "$@"; return 1 ;;
      blank) return 0 ;;
      invalid) echo 1234 ;;
      multiple) command sha256sum "$@"; echo 'Error: incomplete' ;;
      wrong_path) command sha256sum "$reference" ;;
    esac
  else
    command sha256sum "$@"
  fi
}
failures=0
check() {
  stage=$1
  fault=$2
  expected=$3
  expected_bytes=$4
  rm -f "$fixture/observed" "$fixture/seen" "$tested.urv-repair"
  : >"$fixture/actions"
  URV_PRESERVE_STOCK=1
  command cp "$fixture/patched" "$URV_PATCHED_PATH"
  command cp "$URV_STOCK_PATH" "$URV_STOCK_SHADOW_PATH"
  command cp "$reference" "$backup"
  case "$stage:$fault" in
    control:missing|control:scan_*|control:missing_pair) rm "$tested" ;;
    control:healthy|initial:*) : ;;
    control:unused) URV_PRESERVE_STOCK=0; rm "$tested" ;;
    *) echo altered >"$tested" ;;
  esac
  case "$fault" in
    missing_pair|missing_source) rm "$backup" ;;
    bad_source) echo incompatible >"$backup" ;;
  esac
  (
    trap finish_boot_service EXIT
    boot_status=VERIFYING
    eval "$stock"
    record proceed
  )
  if [ ! -e "$tested" ]; then bytes=absent
  elif cmp -s "$tested" "$reference"; then bytes=original
  else bytes=altered; fi
  [ ! -e "$tested.urv-repair" ] || record leaked_temp
  [ "$stage" = control ] || [ -f "$fixture/observed" ] || record fault_not_injected
  actual="$(cat "$fixture/actions")$bytes"
  if [ "$actual" = "$expected$expected_bytes" ]; then
    echo "PASS $kind/$stage/$fault"
  else
    echo "FAIL $kind/$stage/$fault: '$actual', expected '$expected$expected_bytes'"
    failures=1
  fi
}
for kind in patched shadow; do
  if [ "$kind" = patched ]; then
    tested=$URV_PATCHED_PATH
    backup=$canonical_patched
    reference=$fixture/patched
  else
    tested=$URV_STOCK_SHADOW_PATH
    backup=$canonical_stock
    reference=$URV_STOCK_PATH
  fi
  for fault in denied partial blank invalid multiple wrong_path; do
    check initial "$fault" 'DEFERRED ' original
    check canonical "$fault" 'DEFERRED ' altered
    check temporary "$fault" 'copy DEFERRED ' altered
    check reread "$fault" 'copy DEFERRED ' original
  done
  check control healthy 'proceed DEFERRED ' original
  check control changed 'copy proceed DEFERRED ' original
  check control missing 'copy proceed DEFERRED ' original
  check control missing_pair 'disable REPATCH_REQUIRED ' absent
  check control missing_source 'disable REPATCH_REQUIRED ' altered
  check control bad_source 'disable REPATCH_REQUIRED ' altered
  check control scan_failed 'DEFERRED ' absent
  check control scan_empty 'DEFERRED ' absent
done
check control unused 'proceed DEFERRED ' absent
[ "$failures" = 0 ]
