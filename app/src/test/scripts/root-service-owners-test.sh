#!/bin/sh
# Query the real owner and UID parsers before a rejected ActivityManager stop.
set -eu
service=app/src/main/assets/root/service.sh
for function in installed_user_ids stop_and_wait read_package_state read_apk_paths split_set_matches package_snapshot_matches; do
  body=$(sed -n "/^$function() {/,/^}/p" "$service")
  [ -n "$body" ]
  eval "$body"
done
URV_PACKAGE=com.example.app
URV_USER_ID=10
URV_STOCK_PATH=/data/app/example/base.apk
URV_VERSION_NAME=1
URV_VERSION_CODE=42
URV_ENABLED=1
URV_TOPOLOGY=SINGLE
URV_STOCK_SPLITS=''
log_status() { :; }
getprop() { echo 1; }
dumpsys() { printf 'versionName=1\nversionCode=42\n'; }
awk() {
  if [ "${2:-}" = /proc/uptime ]; then echo "$ticks"; else command awk "$@"; fi
}
sleep() { ticks=$((ticks + 15)); }
timeout() {
  shift
  if [ "$1" = /system/bin/ps ]; then
    printf 'UID ARGS\n0 init\n'
    case "$scenario" in
      lookalike) echo '1010124 com.example.app2' ;;
      wrong_user|survivor) echo '1010123 custom' ;;
      cross_user) echo '1110123 custom' ;;
      isolated) echo '99000 com.example.app:isolated' ;;
      short_process) echo 123 ;;
    esac
  else
    "$@"
  fi
}
am() { calls="$calls $3"; return 1; }
pm() {
  case "$*" in
    'list users')
      printf 'Users:\n  UserInfo{0:Owner:13} running\n'
      case "$scenario" in
        bad_user) echo 'UserInfo{?:Work:2}' ;;
        extra_error) echo 'Error: partial' ;;
        truncated_user) echo 'UserInfo{11:' ;;
      esac
      echo '  UserInfo{10:Work:2}' ;;
    "list packages --user 0 $URV_PACKAGE")
      echo "package:${URV_PACKAGE}2"
      case "$scenario" in
        other_error) echo 'Error: unknown' ;;
        multi|inconsistent) echo "package:$URV_PACKAGE" ;;
      esac ;;
    "list packages --user 11 $URV_PACKAGE") return 0 ;;
    "list packages --user 10 $URV_PACKAGE")
      case "$scenario" in
        absent_truncated) echo 'package:com.example.ap'; return ;;
        absent_unrelated) echo 'package:org.example.other'; return ;;
        absent) return 0 ;;
        absent_similar) echo "package:${URV_PACKAGE}2"; return ;;
        pkg_error) echo Error; return ;;
      esac
      echo "package:$URV_PACKAGE"
      case "$scenario" in
        empty_name) echo 'package:' ;;
        empty_segment) echo "package:$URV_PACKAGE..other" ;;
        trailing_dot) echo "package:$URV_PACKAGE." ;;
        digit_segment) echo "package:$URV_PACKAGE.2other" ;;
        valid_suffix) echo "package:$URV_PACKAGE.Helper_2" ;;
        mixed_unrelated) echo 'package:org.comXexampleYapp' ;;
        mixed_package) echo 'package:?' ;;
        failed_package) return 1 ;;
      esac ;;
    "list packages --user 0 -U $URV_PACKAGE") echo "package:$URV_PACKAGE uid:10123" ;;
    "list packages --user 10 -U $URV_PACKAGE")
      echo "package:${URV_PACKAGE}2 uid:1010124"
      case "$scenario" in
        wrong_user) uid=10123 ;;
        zero_app) uid=1000000 ;;
        overflow) uid=9999999999 ;;
        inconsistent) uid=1010124 ;;
        invalid) uid=bad ;;
        no_target) return 0 ;;
        extra_uid) uid='1010123 uid:1010124' ;;
        extra_token) uid='1010123 unknown' ;;
        *) uid=1010123 ;;
      esac
      echo "package:$URV_PACKAGE uid:$uid"
      case "$scenario" in
        failed_uid) return 1 ;;
        mixed_uid) echo 'Error: incomplete' ;;
        duplicate_uid) echo "package:$URV_PACKAGE uid:$uid" ;;
        unrelated_uid) echo 'package:org.example.other uid:1010125' ;;
        empty_uid_name) echo 'package: uid:1010124' ;;
        invalid_uid_name) echo "package:$URV_PACKAGE..other uid:1010124" ;;
        malformed_similar) echo "package:${URV_PACKAGE}3 uid:bad" ;;
      esac ;;
    "path --user 10 $URV_PACKAGE") echo "package:$URV_STOCK_PATH" ;;
    "list packages -d --user 10 $URV_PACKAGE")
      echo "package:${URV_PACKAGE}2"
      case "$scenario" in
        disabled_unrelated) echo 'package:org.example.other' ;;
        disabled_error) echo Error ;;
        disabled_empty) echo 'package:' ;;
        disabled_bad) echo "package:$URV_PACKAGE." ;;
        disabled_duplicate) printf 'package:%s\npackage:%s\n' "$URV_PACKAGE" "$URV_PACKAGE" ;;
        disabled) echo "package:$URV_PACKAGE" ;;
      esac ;;
    *) return 1 ;;
  esac
}
failures=0
check() {
  scenario=$1
  calls=''
  ticks=0
  status=0
  case "$scenario" in
    absent*|multi|inconsistent|bad_user|extra_error|truncated_user|other_error|pkg_error|mixed_package|failed_package)
      stop_and_wait || status=$? ;;
    disabled*)
      current_enabled=''
      read_package_state || status=$?
      calls=$current_enabled ;;
    *) stop_and_wait "$URV_USER_ID" || status=$? ;;
  esac
  actual="$status:$calls"
  if [ "$actual" = "$2" ]; then
    echo "PASS owners/$scenario"
  else
    echo "FAIL owners/$scenario: '$actual', expected '$2'"
    failures=1
  fi
}
for scenario in bad_user extra_error truncated_user other_error pkg_error mixed_package failed_package \
    absent_truncated absent_unrelated mixed_unrelated unrelated_uid disabled_unrelated \
    wrong_user zero_app overflow inconsistent invalid no_target extra_uid extra_token failed_uid \
    empty_name empty_segment trailing_dot digit_segment empty_uid_name invalid_uid_name \
    disabled_empty disabled_bad disabled_duplicate mixed_uid duplicate_uid malformed_similar short_process disabled_error; do
  check "$scenario" '1:'
done
check disabled '0:0'
check disabled_similar '0:1'
check absent '0:'
check absent_similar '0:'
check multi '0: 0 10'
check valid_suffix '0: 10'
check idle '0: 10'
check lookalike '0: 10'
check survivor '3: 10'
check isolated '3: 10'
check cross_user '3: 10'
[ "$failures" = 0 ]
