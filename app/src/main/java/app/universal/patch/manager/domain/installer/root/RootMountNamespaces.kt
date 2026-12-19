package app.universal.patch.manager.domain.installer.root

// Shared with the root shell wrapper. This status is only valid before any bind starts.
internal const val NAMESPACE_PREFLIGHT_FAILED = 44

/** Mirrors and verifies UPM-owned binds, and removes them from Zygote and Manager namespaces. */
class RootMountNamespaces(
    private val shell: RootShellGateway,
    private val managerPid: Int? = null
) {
    init {
        require(managerPid == null || managerPid > 0) { "Invalid Manager process ID" }
    }

    suspend fun mount(expected: RootCommittedState) {
        val result = shell.runIsolatedBounded(
            namespaceHelpers(expected) + """
                set -eu
                preflight_stable=0
                preflight_attempt=0
                while [ "${'$'}preflight_attempt" -lt $ZYGOTE_STABILITY_ATTEMPTS ]; do
                  before="${'$'}(live_zygote_pids)" || exit $NAMESPACE_PREFLIGHT_FAILED
                  if [ -z "${'$'}before" ]; then
                    preflight_attempt=${'$'}((preflight_attempt + 1))
                    sleep 0.1
                    continue
                  fi
                  zygote_changed=0
                  preflight_conflict=''
                  for pid in ${'$'}before; do
                    validate_zygote "${'$'}pid" || { zygote_changed=1; continue; }
                    inspect_namespace "${'$'}pid" || exit $NAMESPACE_PREFLIGHT_FAILED
                    if [ "${'$'}target_state" = conflict ]; then
                      preflight_conflict="${'$'}pid"
                    fi
                  done
                  after="${'$'}(live_zygote_pids)" || exit $NAMESPACE_PREFLIGHT_FAILED
                  if [ "${'$'}zygote_changed" = 0 ] && [ "${'$'}before" = "${'$'}after" ]; then
                    preflight_stable=1
                    break
                  fi
                  preflight_attempt=${'$'}((preflight_attempt + 1))
                  sleep 0.1
                done
                [ "${'$'}preflight_stable" = 1 ] || {
                  echo "Zygote namespaces did not stabilize during mount preflight" >&2
                  exit $NAMESPACE_PREFLIGHT_FAILED
                }
                validate_shadow_hash || {
                  [ "${'$'}?" = $NAMESPACE_DRIFT ] || exit $NAMESPACE_PREFLIGHT_FAILED
                  echo "Stock shadow hash mismatch" >&2
                  exit 1
                }
                self_pid="${'$'}${'$'}"
                inspect_namespace "${'$'}self_pid" || exit $NAMESPACE_PREFLIGHT_FAILED
                if [ -n "${'$'}preflight_conflict" ]; then
                  echo "Conflicting mount or split APK in Zygote namespace ${'$'}preflight_conflict" >&2
                  exit 1
                fi
                if [ "${'$'}target_state" != patched ] && [ "${'$'}target_state" != clear ]; then
                  echo "Root APK target or split APKs do not match" >&2
                  exit 1
                fi
                if [ ${if (expected.preserveStockAcrossBoot) "1" else "0"} = 1 ]; then
                  chcon u:object_r:apk_data_file:s0 ${shellQuote(expected.patchedPath)} ${shellQuote(expected.stockShadowPath.orEmpty())} || exit 1
                else
                  chcon u:object_r:apk_data_file:s0 ${shellQuote(expected.patchedPath)} || exit 1
                fi
                if [ "${'$'}target_state" = clear ]; then
                  if [ ${if (expected.preserveStockAcrossBoot) "1" else "0"} = 1 ]; then
                    mount -o bind ${shellQuote(expected.stockShadowPath.orEmpty())} ${shellQuote(expected.stockPath)} || exit 1
                    # BusyBox accepts --make-private; Android Toybox needs the -o form.
                    mount --make-private ${shellQuote(expected.stockPath)} 2>/dev/null ||
                      mount -o private none ${shellQuote(expected.stockPath)} || {
                      echo "Failed to isolate the stock shadow bind mount" >&2
                      exit 1
                    }
                  fi
                  mount -o bind ${shellQuote(expected.patchedPath)} ${shellQuote(expected.stockPath)} || exit 1
                fi
                mount_stable=0
                mount_attempt=0
                while [ "${'$'}mount_attempt" -lt $ZYGOTE_STABILITY_ATTEMPTS ]; do
                  pids="${'$'}(live_zygote_pids)" || exit $ZYGOTE_DISCOVERY_FAILED
                  if [ -z "${'$'}pids" ]; then
                    mount_attempt=${'$'}((mount_attempt + 1))
                    sleep 0.1
                    continue
                  fi
                  zygote_changed=0
                  for pid in ${'$'}pids; do
                    validate_zygote "${'$'}pid" || { zygote_changed=1; continue; }
                    inspect_namespace "${'$'}pid" || exit $ZYGOTE_DISCOVERY_FAILED
                    if [ "${'$'}target_state" != patched ]; then
                      if [ "${'$'}target_state" = conflict ]; then
                        validate_zygote "${'$'}pid" || { zygote_changed=1; continue; }
                        echo "Conflicting mount or split APK in Zygote namespace ${'$'}pid" >&2
                        exit 1
                      fi
                      if [ "${'$'}target_state" = clear ] && [ ${if (expected.preserveStockAcrossBoot) "1" else "0"} = 1 ]; then
                        if ! nsenter --mount="/proc/${'$'}pid/ns/mnt" -- mount -o bind ${shellQuote(expected.stockShadowPath.orEmpty())} ${shellQuote(expected.stockPath)}; then
                          validate_zygote "${'$'}pid" || { zygote_changed=1; continue; }
                          echo "Failed to mount the stock shadow in Zygote namespace ${'$'}pid" >&2
                          exit 1
                        fi
                      fi
                      if [ ${if (expected.preserveStockAcrossBoot) "1" else "0"} = 1 ] &&
                          ! nsenter --mount="/proc/${'$'}pid/ns/mnt" -- mount --make-private ${shellQuote(expected.stockPath)} 2>/dev/null &&
                          ! nsenter --mount="/proc/${'$'}pid/ns/mnt" -- mount -o private none ${shellQuote(expected.stockPath)}; then
                        validate_zygote "${'$'}pid" || { zygote_changed=1; continue; }
                        echo "Failed to isolate the stock shadow in Zygote namespace ${'$'}pid" >&2
                        exit 1
                      fi
                      if ! nsenter --mount="/proc/${'$'}pid/ns/mnt" -- mount -o bind ${shellQuote(expected.patchedPath)} ${shellQuote(expected.stockPath)}; then
                        validate_zygote "${'$'}pid" || { zygote_changed=1; continue; }
                        echo "Failed to mount the patched APK in Zygote namespace ${'$'}pid" >&2
                        exit 1
                      fi
                    fi
                    namespace_matches "${'$'}pid" || {
                      [ "${'$'}?" = $NAMESPACE_DRIFT ] || exit $ZYGOTE_DISCOVERY_FAILED
                      validate_zygote "${'$'}pid" || { zygote_changed=1; continue; }
                      echo "Failed to verify the patched APK in Zygote namespace ${'$'}pid" >&2
                      exit 1
                    }
                  done
                  after="${'$'}(live_zygote_pids)" || exit $ZYGOTE_DISCOVERY_FAILED
                  if [ "${'$'}zygote_changed" = 0 ] && [ "${'$'}pids" = "${'$'}after" ]; then
                    mount_stable=1
                    break
                  fi
                  mount_attempt=${'$'}((mount_attempt + 1))
                  sleep 0.1
                done
                [ "${'$'}mount_stable" = 1 ] || {
                  echo "Zygote namespaces did not stabilize while applying mounts" >&2
                  exit $ZYGOTE_DISCOVERY_FAILED
                }
            """.trimIndent(),
            MOUNT_TIMEOUT_SECONDS,
            "root and Zygote namespace mount"
        )
        // Only preflight failures prove the bind never started. A failed closing
        // snapshot leaves the coordinator responsible for the post-mount stop.
        val action = "Mount patched APK in root and Zygote namespaces"
        if (result.status < 0 || result.status == NAMESPACE_PREFLIGHT_FAILED) {
            throw RootInspectionException(RootCommandException(action, result))
        }
        if (result.status == ZYGOTE_DISCOVERY_FAILED) result.requireSuccess(action)
        check(result.isSuccess) { "$action failed (${result.status}): ${result.output}" }
    }

    suspend fun verify(expected: RootCommittedState) {
        runVerification(
            namespaceHelpers(expected) + """
                set -eu
                # RootMountVerifier validates the stock-shadow hash after this namespace check,
                # so only verify that the source file still exists while inspecting namespaces.
                validate_shadow_file
                verify_stable=0
                verify_attempt=0
                while [ "${'$'}verify_attempt" -lt $ZYGOTE_STABILITY_ATTEMPTS ]; do
                  pids="${'$'}(live_zygote_pids)" || exit 1
                  if [ -z "${'$'}pids" ]; then
                    verify_attempt=${'$'}((verify_attempt + 1))
                    sleep 0.1
                    continue
                  fi
                  zygote_changed=0
                  drift_pid=''
                  for pid in ${'$'}pids; do
                    validate_zygote "${'$'}pid" || { zygote_changed=1; continue; }
                    namespace_matches "${'$'}pid" || {
                      status=${'$'}?
                      validate_zygote "${'$'}pid" || { zygote_changed=1; continue; }
                      if [ "${'$'}status" != $NAMESPACE_DRIFT ]; then
                        echo "Could not verify patched APK in Zygote namespace ${'$'}pid" >&2
                        exit 1
                      fi
                      drift_pid="${'$'}pid"
                    }
                  done
                  # A mismatch in a disappearing namespace cannot authorize a process stop.
                  after="${'$'}(live_zygote_pids)" || exit 1
                  if [ "${'$'}zygote_changed" = 0 ] && [ "${'$'}pids" = "${'$'}after" ]; then
                    if [ -n "${'$'}drift_pid" ]; then
                      echo "Patched APK mismatch in Zygote namespace ${'$'}drift_pid" >&2
                      exit $NAMESPACE_DRIFT
                    fi
                    verify_stable=1
                    break
                  fi
                  verify_attempt=${'$'}((verify_attempt + 1))
                  sleep 0.1
                done
                [ "${'$'}verify_stable" = 1 ] || {
                  echo "Zygote namespaces did not stabilize during verification" >&2
                  exit 1
                }
            """.trimIndent(),
            "Zygote namespace verification"
        ).requireNamespaceMatch("Verify patched APK in every Zygote namespace")
    }

    suspend fun verifyProcesses(expected: RootCommittedState, pids: List<Int>) {
        if (pids.isEmpty()) return
        val pidWords = processIds(pids)
        runVerification(
            namespaceHelpers(expected) +
                processIdentityHelpers(expected.packageName, expected.userId) + """
                set -eu
                drift_pid=''
                for pid in $pidWords; do
                  if [ ! -r "/proc/${'$'}pid/ns/mnt" ]; then
                    [ -d "/proc/${'$'}pid" ] || continue
                    echo "Could not inspect target process mount namespace ${'$'}pid" >&2
                    exit 1
                  fi
                  namespace_id="${'$'}(readlink "/proc/${'$'}pid/ns/mnt" 2>/dev/null)" &&
                      parse_namespace_id "${'$'}namespace_id" || {
                    [ -d "/proc/${'$'}pid" ] || continue
                    echo "Could not identify target process mount namespace ${'$'}pid" >&2
                    exit 1
                  }
                  if ! process_matches_package "${'$'}pid"; then
                    [ -d "/proc/${'$'}pid" ] || continue
                    echo "Target process identity changed before namespace verification for ${'$'}pid" >&2
                    exit 1
                  fi
                  status=0
                  namespace_matches "${'$'}pid" || status=${'$'}?
                  verified_namespace_id="${'$'}(readlink "/proc/${'$'}pid/ns/mnt" 2>/dev/null)" &&
                      parse_namespace_id "${'$'}verified_namespace_id" || {
                    [ -d "/proc/${'$'}pid" ] || continue
                    echo "Could not re-inspect target process mount namespace ${'$'}pid" >&2
                    exit 1
                  }
                  if [ "${'$'}namespace_id" != "${'$'}verified_namespace_id" ]; then
                    echo "Target process mount namespace changed during verification for ${'$'}pid" >&2
                    exit 1
                  fi
                  if ! process_matches_package "${'$'}pid"; then
                    [ -d "/proc/${'$'}pid" ] || continue
                    echo "Target process identity changed during namespace verification for ${'$'}pid" >&2
                    exit 1
                  fi
                  if [ "${'$'}status" = $NAMESPACE_DRIFT ]; then
                    # Finish checking the other processes before authorizing repair.
                    drift_pid="${'$'}pid"
                  elif [ "${'$'}status" != 0 ]; then
                    echo "Could not verify patched APK in target process namespace ${'$'}pid" >&2
                    exit "${'$'}status"
                  fi
                done
                if [ -n "${'$'}drift_pid" ]; then
                  echo "Patched APK mismatch in target process namespace ${'$'}drift_pid" >&2
                  exit $NAMESPACE_DRIFT
                fi
            """.trimIndent(),
            "target process namespace verification"
        ).requireNamespaceMatch("Verify patched APK in running target processes")
    }

    private fun processIds(pids: List<Int>): String = inspectRootState {
        require(pids.all { it > 1 }) { "Invalid target process ID" }
        pids.distinct().joinToString(" ")
    }

    // Keep the completed drift status outside the inspection failure handler.
    private suspend fun runVerification(command: String, operation: String) = inspectRootState {
        shell.runIsolatedBounded(command, VERIFY_TIMEOUT_SECONDS, operation)
    }

    private fun RootCommandResult.requireNamespaceMatch(action: String) {
        check(status != NAMESPACE_DRIFT) { "$action: mount mismatch. $output" }
        requireSuccess(action)
    }

    suspend fun verifyStockProcesses(
        packageName: String,
        userId: Int,
        stockPath: String,
        pids: List<Int>,
        splitPaths: List<String> = emptyList()
    ) {
        if (pids.isEmpty()) return
        val pidWords = processIds(pids)
        runVerification(
            processIdentityHelpers(packageName, userId) + namespaceIdentityHelpers() + """
                set -eu
                stock_path=${shellQuote(stockPath)}
                stock_inode="${'$'}(stat -c '%d:%i' "${'$'}stock_path")" || exit 1
                valid_inode "${'$'}stock_inode" || exit 1
                for pid in $pidWords; do
                  if [ ! -r "/proc/${'$'}pid/ns/mnt" ]; then
                    [ -d "/proc/${'$'}pid" ] || continue
                    echo "Could not inspect target process mount namespace ${'$'}pid" >&2
                    exit 1
                  fi
                  namespace_id="${'$'}(readlink "/proc/${'$'}pid/ns/mnt" 2>/dev/null)" &&
                      parse_namespace_id "${'$'}namespace_id" || {
                    [ -d "/proc/${'$'}pid" ] || continue
                    echo "Could not identify target process mount namespace ${'$'}pid" >&2
                    exit 1
                  }
                  if ! process_matches_package "${'$'}pid"; then
                    [ -d "/proc/${'$'}pid" ] || continue
                    echo "Target process identity changed before stock namespace verification for ${'$'}pid" >&2
                    exit 1
                  fi
                  target_inode="${'$'}(nsenter --mount="/proc/${'$'}pid/ns/mnt" -- stat -c '%d:%i' "${'$'}stock_path" 2>/dev/null)" || {
                    [ -d "/proc/${'$'}pid" ] || continue
                    echo "Stock APK is not visible in target process namespace ${'$'}pid" >&2
                    exit 1
                  }
                  valid_inode "${'$'}target_inode" || exit 1
                  if [ "${'$'}stock_inode" != "${'$'}target_inode" ]; then
                    [ -d "/proc/${'$'}pid" ] || continue
                    echo "Target process namespace ${'$'}pid still sees a non-stock APK" >&2
                    exit 1
                  fi
                  for split_path in ${splitPaths.joinToString(" ", transform = ::shellQuote)}; do
                    split_inode="${'$'}(stat -c '%d:%i' "${'$'}split_path")" || exit 1
                    split_target_inode="${'$'}(nsenter --mount="/proc/${'$'}pid/ns/mnt" -- stat -c '%d:%i' "${'$'}split_path" 2>/dev/null)" || exit 1
                    valid_inode "${'$'}split_inode" && valid_inode "${'$'}split_target_inode" || exit 1
                    [ "${'$'}split_inode" = "${'$'}split_target_inode" ] || {
                      echo "Stock split APK differs in target process namespace ${'$'}pid" >&2
                      exit 1
                    }
                  done
                  verified_namespace_id="${'$'}(readlink "/proc/${'$'}pid/ns/mnt" 2>/dev/null)" || {
                    [ -d "/proc/${'$'}pid" ] || continue
                    echo "Could not re-inspect target process mount namespace ${'$'}pid" >&2
                    exit 1
                  }
                  if [ "${'$'}namespace_id" != "${'$'}verified_namespace_id" ]; then
                    echo "Target process mount namespace changed during stock verification for ${'$'}pid" >&2
                    exit 1
                  fi
                  if ! process_matches_package "${'$'}pid"; then
                    [ -d "/proc/${'$'}pid" ] || continue
                    echo "Target process identity changed during stock namespace verification for ${'$'}pid" >&2
                    exit 1
                  fi
                done
            """.trimIndent(),
            "target process stock namespace verification"
        ).requireSuccess("Verify stock APK in running target processes")
    }

    suspend fun removeOwned(
        packageName: String,
        targets: Set<String>,
        allowLazyRecovery: Boolean = false,
        competingTargets: Set<String> = emptySet()
    ): List<String> {
        if (targets.isEmpty()) return emptyList()
        require(competingTargets.all { it in targets }) { "Competing APK targets must be scoped to this cleanup" }
        val competingPayloads = if (competingTargets.isEmpty()) emptyList() else RootPaths.competingPayloads(packageName)
        val allowedPaths = mountInfoAliases(
            listOf(
                RootPaths.moduleApk(packageName),
                RootPaths.moduleStockApk(packageName),
                "${RootPaths.rollbackModule(packageName)}/$packageName.apk",
                "${RootPaths.rollbackModule(packageName)}/$packageName-stock.apk",
                "${RootPaths.backup(packageName)}/module/$packageName.apk",
                "${RootPaths.backup(packageName)}/module/$packageName-stock.apk",
                "${RootPaths.legacyPackage(packageName)}/$packageName.apk"
            )
        )
        val competingPaths = mountInfoAliases(competingPayloads)
        val competingSourceList = shellQuote(competingPaths.joinToString("\n"))
        val allowed = allowedPaths.joinToString(" ", transform = ::shellQuote)
        val allowedWithCompeting = (allowedPaths + competingPaths).distinct()
        val allAllowed = allowedWithCompeting.joinToString(" ", transform = ::shellQuote)
        // Pass multiline sources through ENVIRON because Toybox awk rejects them in -v values.
        val allowedSourceList = shellQuote(allowedPaths.joinToString("\n"))
        val allAllowedSourceList = shellQuote(allowedWithCompeting.joinToString("\n"))
        val targetWords = targets.joinToString(" ", transform = ::shellQuote)
        val competingTargetWords = competingTargets.joinToString(" ", transform = ::shellQuote)
        val targetFields = targets.joinToString("\n") { "${shellQuote(it)}) mount_target=${mountInfoAwkValue(it)} ;;" }
        val cleanup = shell.runIsolatedBounded(
            discoveryHelpers() + """
                set -eu
                allowed_sources=$allowedSourceList
                read_namespace() {
                  link="${'$'}(readlink "/proc/${'$'}1/ns/mnt")" || return 1
                  parse_namespace_id "${'$'}link"
                }
                zygote_namespaces() (
                  pids="${'$'}(live_zygote_pids)" && [ -n "${'$'}pids" ] || exit 1
                  for pid in ${'$'}pids; do
                    read_namespace "${'$'}pid" || exit 1
                    printf '%s:%s\n' "${'$'}pid" "${'$'}ns_id"
                  done
                )
                check_namespace() {
                  [ "${'$'}namespace_label" != Zygote ] || validate_zygote "${'$'}pid" || return 1
                  read_namespace "${'$'}pid" && [ "${'$'}ns_id" = "${'$'}target_namespace" ]
                }
                mount_target_field() {
                  case "${'$'}1" in
                    $targetFields
                    *) return 1 ;;
                  esac
                }
                namespace_layer_counts() (
                  pid="${'$'}1"
                  mount_target_field "${'$'}2" || exit 1
                  layers="${'$'}(URV_ALLOWED_SOURCES="${'$'}allowed_sources" nsenter --mount="/proc/${'$'}pid/ns/mnt" -- awk -v target="${'$'}mount_target" '
                    BEGIN { count=split(ENVIRON["URV_ALLOWED_SOURCES"], candidates, "\n") }
                    $MOUNT_INFO_ROWS
                    ${'$'}5 == target {
                      total++
                      root=${'$'}4
                      source=${'$'}(NF-1)
                      sub(/\\040\(deleted\)${'$'}/, "", root)
                      sub(/\\040\(deleted\)${'$'}/, "", source)
                      for (candidate=1; candidate<=count; candidate++) {
                        if (root == candidates[candidate] || source == candidates[candidate]) {
                          owned++
                          break
                        }
                      }
                    }
                    END {
                      if (invalid || !has_root) exit 1
                      print total+0 ":" owned+0
                    }
                  ' /proc/self/mountinfo 2>&1)" || {
                    # Only a non-Zygote process may disappear during best-effort cleanup.
                    [ "${'$'}namespace_label" != Zygote ] && [ ! -r "/proc/${'$'}pid/ns/mnt" ] || exit 1
                    layers=0:0
                  }
                  case "${'$'}layers" in
                    0:0) ;;
                    0*|*:0?*) exit 1 ;;
                    *) valid_inode "${'$'}layers" && [ "${'$'}{layers%%:*}" -ge "${'$'}{layers##*:}" ] || exit 1 ;;
                  esac
                  printf '%s\n' "${'$'}layers"
                )
                visible_layer_is_owned() (
                  pid="${'$'}1"
                  target="${'$'}2"
                  counts="${'$'}3"
                  # Exact mountinfo paths still identify all layers after their
                  # source APKs have been deleted and can no longer be stat'ed.
                  [ "${'$'}{counts%%:*}" = "${'$'}{counts##*:}" ] && return 0
                  inode="${'$'}(nsenter --mount="/proc/${'$'}pid/ns/mnt" -- stat -c '%d:%i' "${'$'}target" 2>/dev/null)" &&
                    valid_inode "${'$'}inode" || return 2
                  shift 3
                  for candidate do
                    [ -f "${'$'}candidate" ] || continue
                    candidate_inode="${'$'}(stat -c '%d:%i' "${'$'}candidate" 2>/dev/null)" &&
                      valid_inode "${'$'}candidate_inode" || return 2
                    [ "${'$'}candidate_inode" = "${'$'}inode" ] && return 0
                  done
                  return 1
                )
                cleanup_namespace() (
                  pid="${'$'}1"
                  namespace_label="${'$'}2"
                  shift 2
                  if [ "${'$'}namespace_label" != Zygote ]; then
                    phase=cleanup
                    read_namespace "${'$'}pid" || return 0
                    target_namespace="${'$'}ns_id"
                  fi
                  # RootMountVerifier peels shared layers in the root namespace itself.
                  [ "${'$'}self_namespace" != "${'$'}target_namespace" ] || return 0
                  for target do
                    cleanup_target_in_namespace "${'$'}target" || exit 1
                  done
                )
                cleanup_target_in_namespace() (
                  target="${'$'}1"
                  set -- $allowed
                  for competing_target in $competingTargetWords; do
                    if [ "${'$'}target" = "${'$'}competing_target" ]; then
                      allowed_sources=$allAllowedSourceList
                      set -- $allAllowed
                      break
                    fi
                  done
                  attempts=0
                  max_attempts=${if (allowLazyRecovery) "16" else "8"}
                  while :; do
                    [ "${'$'}namespace_label" != Zygote ] || check_namespace || exit 1
                    counts="${'$'}(namespace_layer_counts "${'$'}pid" "${'$'}target")" || exit 1
                    [ "${'$'}{counts%%:*}" != 0 ] || break
                    visible_layer_is_owned "${'$'}pid" "${'$'}target" "${'$'}counts" "${'$'}@" || {
                      [ "${'$'}?" = 1 ] || [ "${'$'}namespace_label" != Zygote ] || exit 1
                      if [ "${'$'}{counts##*:}" != 0 ]; then
                        echo "Foreign ${'$'}namespace_label mount covers a UPM layer at ${'$'}target" >&2
                        exit 1
                      fi
                      break
                    }
                    case "${'$'}phase" in
                      preflight) break ;;
                      verify) echo "UPM layer remained at ${'$'}target in Zygote namespace ${'$'}pid" >&2; exit 1 ;;
                    esac
                    [ "${'$'}attempts" -lt "${'$'}max_attempts" ] || {
                      echo "Too many UPM mount layers remained at ${'$'}target in ${'$'}namespace_label namespace ${'$'}pid" >&2
                      exit 1
                    }
                    check_namespace || exit 1
                    if ! nsenter --mount="/proc/${'$'}pid/ns/mnt" -- umount "${'$'}target"; then
                      if [ ${if (allowLazyRecovery) "1" else "0"} = 1 ]; then
                        [ "${'$'}namespace_label" != Zygote ] || check_namespace || exit 1
                        counts="${'$'}(namespace_layer_counts "${'$'}pid" "${'$'}target")" || exit 1
                        if [ "${'$'}{counts%%:*}" != 0 ]; then
                          visible_layer_is_owned "${'$'}pid" "${'$'}target" "${'$'}counts" "${'$'}@" || {
                            echo "${'$'}namespace_label mount ownership changed before lazy unmount at ${'$'}target" >&2
                            exit 1
                          }
                          check_namespace || exit 1
                          nsenter --mount="/proc/${'$'}pid/ns/mnt" -- umount -l "${'$'}target" || {
                            echo "Failed to lazily unmount ${'$'}target in ${'$'}namespace_label namespace ${'$'}pid" >&2
                            exit 1
                          }
                          printf 'URV_LAZY_UNMOUNT:%s\n' "${'$'}target"
                        fi
                      else
                        echo "Failed to unmount ${'$'}target in ${'$'}namespace_label namespace ${'$'}pid" >&2
                        exit 1
                      fi
                    fi
                    attempts=${'$'}((attempts + 1))
                  done
                )
                visit_zygotes() (
                  phase="${'$'}1"
                  for entry in ${'$'}zygotes; do
                    pid="${'$'}{entry%%:*}"
                    target_namespace="${'$'}{entry#*:}"
                    cleanup_namespace "${'$'}pid" Zygote $targetWords || exit 1
                  done
                  after="${'$'}(zygote_namespaces)" && [ "${'$'}after" = "${'$'}zygotes" ] || exit 1
                )
                # Validate every private table before the first detach, then require the
                # same PID and mount namespace pairs through the last read-only pass.
                read_namespace self || exit 1
                self_namespace="${'$'}ns_id"
                zygotes="${'$'}(zygote_namespaces)" || exit 1
                visit_zygotes preflight || exit 1
                ${managerPid?.let { pid ->
                    "if [ -r /proc/$pid/ns/mnt ]; then cleanup_namespace $pid Manager $targetWords; fi"
                }.orEmpty()}
                visit_zygotes cleanup || exit 1
                # Earlier installs can leave a stale APK in long-lived processes, even
                # after root and Zygote have a clear view of the same stock target.
                if [ ${if (competingTargets.isNotEmpty()) "1" else "0"} = 1 ]; then
                  for target in $competingTargetWords; do
                    mount_target_field "${'$'}target" || exit 1
                    competing_pids="${'$'}(
                      URV_COMPETING_SOURCES=$competingSourceList awk -v target="${'$'}mount_target" '
                        BEGIN { count=split(ENVIRON["URV_COMPETING_SOURCES"], candidates, "\n") }
                        ${'$'}5 == target {
                          root=${'$'}4
                          sub(/\\040\(deleted\)${'$'}/, "", root)
                          for (i=1; i<=count; i++) if (root == candidates[i]) {
                            split(FILENAME, path, "/")
                            if (path[3] ~ /^[0-9]+$/) print path[3]
                            break
                          }
                        }
                      ' /proc/[0-9]*/mountinfo 2>/dev/null | sort -u
                    )"
                    for pid in ${'$'}competing_pids; do
                      cleanup_namespace "${'$'}pid" "Legacy ReVanced process" "${'$'}target"
                    done
                  done
                fi
                visit_zygotes verify || exit 1
            """.trimIndent(),
            REMOVE_TIMEOUT_SECONDS,
            "Zygote namespace cleanup"
        ).requireSuccess("Remove UPM mounts from Zygote namespaces")
        return cleanup.stdout.mapNotNull { line ->
            line.substringAfter(LAZY_UNMOUNT_MARKER, "")
                .takeIf(String::isNotEmpty)
        }.distinct()
    }

    private fun processIdentityHelpers(packageName: String, userId: Int): String {
        require(userId >= 0) { "Invalid Android user ID" }
        val userUidStart = userId * PER_USER_RANGE
        val userUidEnd = (userId + 1) * PER_USER_RANGE
        return """
            package_name=${shellQuote(packageName)}
            package_uid="${'$'}(
              pm list packages -U --user $userId "${'$'}package_name" 2>/dev/null |
                awk -v wanted="package:${'$'}package_name" '
                  ${'$'}1 == wanted {
                    for (i=2; i<=NF; i++) {
                      if (${'$'}i ~ /^uid:[0-9]+${'$'}/) {
                        sub(/^uid:/, "", ${'$'}i)
                        print ${'$'}i
                        exit
                      }
                    }
                  }
                '
            )"
            process_matches_package() {
              pid="${'$'}1"
              process_name="${'$'}(tr '\000' '\n' < "/proc/${'$'}pid/cmdline" 2>/dev/null | head -n 1)" || return 1
              process_uid="${'$'}(awk '/^Uid:/ { print ${'$'}2; exit }' "/proc/${'$'}pid/status" 2>/dev/null)" || return 1
              case "${'$'}process_uid" in ''|*[!0-9]*) return 1 ;; esac
              [ "${'$'}process_uid" -ge $userUidStart ] && [ "${'$'}process_uid" -lt $userUidEnd ] || return 1
              case "${'$'}process_name" in
                "${'$'}package_name"|"${'$'}package_name":*) return 0 ;;
              esac
              [ -n "${'$'}package_uid" ] || return 1
              [ "${'$'}process_uid" = "${'$'}package_uid" ]
            }
        """.trimIndent() + "\n"
    }

    private fun namespaceHelpers(expected: RootCommittedState): String {
        val patchedRoot = mountInfoRootAlias(expected.patchedPath)
        val shadowRoot = mountInfoRootAlias(expected.stockShadowPath.orEmpty())
        require(validSplitIdentity(expected.topology, expected.stockSplits)) { "Invalid committed split APK set" }
        val splitPaths = expected.stockSplits.keys.sorted().joinToString(" ") {
            shellQuote(expected.stockPath.substringBeforeLast('/') + "/" + it)
        }
        return discoveryHelpers() + """
            validate_shadow_file() {
              [ ${if (expected.preserveStockAcrossBoot) "1" else "0"} = 0 ] && return 0
              [ -f ${shellQuote(expected.stockShadowPath.orEmpty())} ]
            }
            validate_shadow_hash() {
              [ ${if (expected.preserveStockAcrossBoot) "1" else "0"} = 0 ] && return 0
              shadow_line="${'$'}(sha256sum ${shellQuote(expected.stockShadowPath.orEmpty())} 2>/dev/null)" || return 1
              shadow_hash="${'$'}{shadow_line%% *}"
              [ "${'$'}{#shadow_hash}" = 64 ] || return 1
              case "${'$'}shadow_hash" in *[!0-9a-fA-F]*) return 1 ;; esac
              [ "${'$'}shadow_hash" = ${shellQuote(expected.stockShadowSha256.orEmpty())} ] || return $NAMESPACE_DRIFT
            }
            # One complete table determines whether we can reuse a bind, finish a
            # shadow, or mount on a clear target. A read failure has no fallback.
            inspect_namespace() {
              pid="${'$'}1"
              validate_shadow_file || return 1
              split_conflict=0
              for split_path in $splitPaths; do
                split_source_inode="${'$'}(stat -c '%d:%i' "${'$'}split_path" 2>/dev/null)" || return 1
                split_target_inode="${'$'}(nsenter --mount="/proc/${'$'}pid/ns/mnt" -- stat -c '%d:%i' "${'$'}split_path" 2>/dev/null)" || return 1
                valid_inode "${'$'}split_source_inode" && valid_inode "${'$'}split_target_inode" || return 1
                [ "${'$'}split_source_inode" = "${'$'}split_target_inode" ] || split_conflict=1
              done
              ownership="${'$'}(nsenter --mount="/proc/${'$'}pid/ns/mnt" -- awk \
                -v target=${mountInfoAwkValue(expected.stockPath)} \
                -v patched=${mountInfoAwkValue(expected.patchedPath)} \
                -v patched_root=${mountInfoAwkValue(patchedRoot)} \
                -v shadow=${mountInfoAwkValue(expected.stockShadowPath.orEmpty())} \
                -v shadow_root=${mountInfoAwkValue(shadowRoot)} '
                  $MOUNT_INFO_ROWS
                  ${'$'}5 == target {
                    total++
                    root=${'$'}4
                    source=${'$'}(NF-1)
                    if (root == patched || root == patched_root || source == patched || source == patched_root) patches++
                    else if (shadow != "" && (root == shadow || root == shadow_root ||
                        source == shadow || source == shadow_root)) shadows++
                  }
                  END {
                    if (invalid || !has_root) exit 1
                    if (total == 1 && shadows == 1) print "shadow"
                    else if (total != patches+shadows || patches > 1 || shadows > 1) print "conflict"
                    else print total+0 ":" (patches+shadows)
                  }
                ' /proc/self/mountinfo)" || return 1
              case "${'$'}ownership" in
                0:0) target_state=clear ;;
                ${if (expected.preserveStockAcrossBoot) "2:2" else "1:1"}) target_state=patched; source_path=${shellQuote(expected.patchedPath)} ;;
                shadow)
                  target_state=shadow
                  source_path=${shellQuote(expected.stockShadowPath.orEmpty())}
                  [ ${if (expected.preserveStockAcrossBoot) "1" else "0"} = 1 ] || target_state=conflict ;;
                conflict|1:1|2:2) target_state=conflict ;;
                *) return 1 ;;
              esac
              if [ "${'$'}target_state" = patched ] || [ "${'$'}target_state" = shadow ]; then
                source_inode="${'$'}(stat -c '%d:%i' "${'$'}source_path" 2>/dev/null)" || return 1
                target_inode="${'$'}(nsenter --mount="/proc/${'$'}pid/ns/mnt" -- stat -c '%d:%i' ${shellQuote(expected.stockPath)} 2>/dev/null)" || return 1
                valid_inode "${'$'}source_inode" && valid_inode "${'$'}target_inode" || return 1
                [ "${'$'}source_inode" = "${'$'}target_inode" ] || target_state=conflict
              fi
              [ "${'$'}split_conflict" = 0 ] || target_state=conflict
            }
            namespace_matches() {
              inspect_namespace "${'$'}1" || return 1
              [ "${'$'}target_state" = patched ] || return $NAMESPACE_DRIFT
            }
        """.trimIndent() + "\n"
    }

    private fun namespaceIdentityHelpers(): String = """
        valid_inode() {
          case "${'$'}1" in
            :*|*:|*:*:*|*[!0-9:]*) return 1 ;;
            *:*) return 0 ;;
            *) return 1 ;;
          esac
        }
        parse_namespace_id() {
          ns_id="${'$'}{1#mnt:\[}"
          ns_id="${'$'}{ns_id%\]}"
          case "${'$'}ns_id" in ''|*[!0-9]*) return 1 ;; esac
          [ "${'$'}1" = "mnt:[${'$'}ns_id]" ]
        }
    """.trimIndent() + "\n"

    private fun discoveryHelpers(): String = namespaceIdentityHelpers() + """
        validate_zygote() {
          pid="${'$'}1"
          cmdline="${'$'}(cat "/proc/${'$'}pid/cmdline" 2>/dev/null)" || return 1
          case "${'$'}cmdline" in
            zygote|zygote64|zygote\ *|zygote64\ *|*--zygote*|*--nice-name=zygote*) return 0 ;;
          esac
          return 1
        }
        live_zygote_pids() {
          live_pids=''
          for zygote_name in zygote64 zygote; do
            candidates="${'$'}(pidof "${'$'}zygote_name" 2>&1)" || {
              # Only a no-match result without output is a missing ABI.
              [ "${'$'}?" = 1 ] && [ -z "${'$'}candidates" ] && continue
              return 1
            }
            case "${'$'}candidates" in *[!0-9[:space:]]*) return 1 ;; esac
            set -- ${'$'}candidates
            [ "${'$'}#" -gt 0 ] || return 1
            for candidate do
              [ "${'$'}candidate" -gt 1 ] && validate_zygote "${'$'}candidate" || return 1
              live_pids="${'$'}live_pids ${'$'}candidate"
            done
          done
          printf '%s\n' ${'$'}live_pids | sort -nu
        }
    """.trimIndent() + "\n"

    private fun mountInfoAliases(paths: List<String>): List<String> =
        paths.flatMap { path -> listOf(path, mountInfoRootAlias(path)) }.distinct()

    private fun mountInfoRootAlias(path: String): String =
        if (path.startsWith("/data/")) path.removePrefix("/data") else path

    private companion object {
        // Both namespace readers must reject incomplete tables before trusting a layer count.
        const val MOUNT_INFO_ROWS = """
                  NF < 10 || ${'$'}1 !~ /^[0-9]+${'$'}/ || ${'$'}2 !~ /^[0-9]+${'$'}/ || ${'$'}3 !~ /^[0-9]+:[0-9]+${'$'}/ ||
                    substr(${'$'}4,1,1) != "/" || substr(${'$'}5,1,1) != "/" || ${'$'}(NF-3) != "-" ||
                    ${'$'}6 !~ /^r[ow](,|${'$'})/ || ${'$'}NF !~ /^r[ow](,|${'$'})/ || seen[${'$'}1]++ { invalid=1; next }
                  ${'$'}5 == "/" { has_root=1 }
        """
        const val PER_USER_RANGE = 100_000
        const val LAZY_UNMOUNT_MARKER = "URV_LAZY_UNMOUNT:"
        const val ZYGOTE_STABILITY_ATTEMPTS = 20
        const val MOUNT_TIMEOUT_SECONDS = 60L
        // Only a completed comparison may report drift. Shell failures are inconclusive.
        const val NAMESPACE_DRIFT = 42
        const val ZYGOTE_DISCOVERY_FAILED = 43
        const val VERIFY_TIMEOUT_SECONDS = 60L
        const val REMOVE_TIMEOUT_SECONDS = 60L
    }
}
