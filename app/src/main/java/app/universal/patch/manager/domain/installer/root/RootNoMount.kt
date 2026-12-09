package app.universal.patch.manager.domain.installer.root

// Code adapted from Morphe, see third-party/NOTICE for more information.
// https://github.com/MorpheApp/morphe-manager/pull/1271

/**
 * NoMount redirects an APK path in the kernel VFS for a UID range, leaving the
 * mount table untouched. Only protocol 22 and newer supports the UID scope that
 * keeps system_server on the stock APK while every other UID sees the patch.
 */
class RootNoMount(
    private val shell: RootShellGateway
) {
    data class NoMountBinary(val path: String, val protocol: Int)

    @Volatile private var cachedBinary: NoMountBinary? = null
    @Volatile private var lastCheck = 0L

    suspend fun isAvailable(): Boolean = available() != null

    /**
     * The NoMount CLI whose driver is loaded and speaks the scoped-rule protocol.
     * Both positive and negative results are cached briefly, as the module can be
     * installed or removed while UPM runs.
     */
    suspend fun available(): NoMountBinary? {
        val now = System.nanoTime() / 1_000_000L
        if (lastCheck != 0L && now - lastCheck < CHECK_INTERVAL_MS) return cachedBinary

        val output = shell.runIsolatedBounded(
            PROBE_COMMAND,
            PROBE_TIMEOUT_SECONDS,
            "NoMount probe"
        ).requireSuccess("Probe NoMount").stdout.firstOrNull()?.trim().orEmpty()
        val path = output.substringBefore(' ', "")
        val protocol = output.substringAfter(' ', "").substringBefore(' ').toIntOrNull() ?: 0

        cachedBinary = path.takeIf { protocol >= MIN_PROTOCOL && it in BINARIES }
            ?.let { NoMountBinary(it, protocol) }
        lastCheck = now
        return cachedBinary
    }

    private suspend fun rules(binary: String, target: String): List<String> =
        shell.runIsolatedBounded(
            "${shellQuote(binary)} rule list", PROBE_TIMEOUT_SECONDS, "NoMount rule check"
        ).requireSuccess("Read NoMount rules").stdout.filter { it.startsWith("$target ") }

    private fun ownedRule(target: String, payload: String) =
        "$target -> $payload [UID: 0-4294967295 excl 1000]"

    enum class RuleState { CLEAR, OWNED, CONFLICT }

    suspend fun ruleState(stockPath: String, patchedPath: String): RuleState {
        val binary = available() ?: return RuleState.CLEAR
        return classify(rules(binary.path, stockPath), stockPath, patchedPath)
    }

    private fun classify(entries: List<String>, target: String, payload: String) = when {
        entries.isEmpty() -> RuleState.CLEAR
        entries == listOf(ownedRule(target, payload)) -> RuleState.OWNED
        else -> RuleState.CONFLICT
    }

    suspend fun verifiedRedirect(stockPath: String, patchedPath: String): Boolean =
        when (ruleState(stockPath, patchedPath)) {
            RuleState.CLEAR -> false
            RuleState.OWNED -> true
            RuleState.CONFLICT -> error("Conflicting NoMount rules at $stockPath")
        }

    suspend fun anyRule(stockPaths: Set<String>): Boolean {
        val binary = available() ?: return false
        return stockPaths.any { rules(binary.path, it).isNotEmpty() }
    }

    suspend fun redirect(stockPath: String, patchedPath: String): Boolean {
        val binary = available() ?: return false
        val existing = rules(binary.path, stockPath)
        if (existing == listOf(ownedRule(stockPath, patchedPath))) return true
        check(existing.isEmpty()) { "Foreign NoMount rule at $stockPath" }
        val added = mutationResult(
            "chcon u:object_r:apk_data_file:s0 ${shellQuote(patchedPath)} && " +
                ruleAddCommand(binary.path, stockPath, patchedPath),
            "NoMount redirect"
        )
        // The rule table, not the CLI exit code, determines whether a bind is safe.
        return when (classify(rules(binary.path, stockPath), stockPath, patchedPath)) {
            RuleState.OWNED -> true
            RuleState.CLEAR -> {
                check(added != null) { "NoMount redirect timed out without a confirmed rule at $stockPath" }
                check(!added) { "NoMount did not install the requested redirect at $stockPath" }
                false
            }
            RuleState.CONFLICT -> error("Conflicting NoMount rules at $stockPath")
        }
    }

    suspend fun removeRules(stockPaths: Set<String>, patchedPath: String) {
        val binary = available() ?: return
        for (target in stockPaths) {
            val existing = rules(binary.path, target)
            if (existing.isEmpty()) continue
            check(existing == listOf(ownedRule(target, patchedPath))) { "Foreign NoMount rule at $target" }
            mutationResult(
                "${shellQuote(binary.path)} rule del $SCOPE ${shellQuote(target)}",
                "NoMount rule cleanup"
            )
            check(rules(binary.path, target).isEmpty()) { "NoMount redirect remained at $target" }
        }
    }

    // Acknowledgement can be lost after the driver commits. Only recover the
    // gateway's bounded-command timeout; cancellation and unrelated failures propagate.
    private suspend fun mutationResult(command: String, operation: String): Boolean? =
        try {
            shell.runIsolatedBounded(command, OPERATION_TIMEOUT_SECONDS, operation).isSuccess
        } catch (failure: IllegalStateException) {
            if (failure.cause !is java.util.concurrent.TimeoutException) throw failure
            null
        }

    private fun ruleAddCommand(binary: String, stockPath: String, patchedPath: String): String =
        "${shellQuote(binary)} rule add $SCOPE ${shellQuote(stockPath)} ${shellQuote(patchedPath)}"

    private companion object {
        val BINARIES = listOf(
            "/data/adb/modules/nomount/bin/nm",
            "/data/adb/ksu/bin/nm",
            "/data/adb/ap/bin/nm"
        )

        const val MIN_PROTOCOL = 22
        const val SCOPE = "--uid-range all --uid-excluded 1000-1000"
        const val CHECK_INTERVAL_MS = 5_000L
        const val PROBE_TIMEOUT_SECONDS = 15L
        const val OPERATION_TIMEOUT_SECONDS = 30L

        val PROBE_COMMAND = """
            for nm in /data/adb/modules/nomount/bin/nm /data/adb/ksu/bin/nm /data/adb/ap/bin/nm; do
              [ -x "${'$'}nm" ] || continue
              version="${'$'}("${'$'}nm" version 2>/dev/null)" || continue
              protocol="${'$'}{version%% *}"
              case "${'$'}protocol" in ''|*[!0-9]*) continue ;; esac
              if [ "${'$'}protocol" -ge $MIN_PROTOCOL ]; then echo "${'$'}nm ${'$'}version"; break; fi
            done
        """.trimIndent()
    }
}
