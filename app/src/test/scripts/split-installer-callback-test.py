"""Exercise the standalone split installer's real result callback without an Android install."""
from pathlib import Path
import subprocess
import tempfile

fixture = Path(__file__).with_name("bundle-ui-issues-test.py")
ns = {"__file__": str(fixture)}
exec(fixture.read_text().split('(ROOT / "build").mkdir')[0], ns)
manager = ns["ROOT"] / "app/src/main/java/app/universal/patch/manager"
split = (manager / "ui/viewmodel/SplitApkInstallerViewModel.kt").read_text(encoding="utf-8")
session = (manager / "domain/installer/SessionInstaller.kt").read_text(encoding="utf-8")
callback = split.split("confirmation.start { success ->", 1)[1].split("// IntentSenderCompat", 1)[0].rstrip().removesuffix("}")
outcome = split[split.index("internal data class InstallOutcome("):split.index("internal fun Intent.readConfirmationIntent()")]
completion = session[session.index("internal fun <T> CompletableDeferred<T>.completeFromSessionFinished"):session.index("internal fun CompletableDeferred<InstallResult>.completeFromInstallStatus")]
prompts = (manager / "domain/installer/PendingInstallConfirmations.kt").read_text(encoding="utf-8")
registry = prompts[prompts.index("internal class PendingInstallConfirmations"):prompts.index("internal fun watchInstallConfirmation")]
monitor = prompts[prompts.index("internal class InstallConfirmationMonitor"):]
dialog = (manager / "ui/component/PendingInstallDialog.kt").read_text(encoding="utf-8")
# Run the dismissal action without a Compose or PackageInstaller dependency.
hide = dialog[dialog.index("    val hide ="):dialog.index("    AlertDialog(")]
assert "onDismissRequest = hide" in dialog and "TextButton(onClick = hide)" in dialog
main = """
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
object PackageInstaller {
    const val STATUS_SUCCESS = 0; const val STATUS_FAILURE = 1; const val STATUS_FAILURE_ABORTED = 3
    abstract class SessionCallback {
        abstract fun onFinished(id: Int, success: Boolean)
        abstract fun onProgressChanged(id: Int, progress: Float)
        abstract fun onActiveChanged(id: Int, active: Boolean)
        abstract fun onCreated(id: Int)
        abstract fun onBadgingChanged(id: Int)
    }
    lateinit var callback: SessionCallback
    var unregisters = 0
    fun registerSessionCallback(value: SessionCallback, handler: Handler) { callback = value }
    fun unregisterSessionCallback(value: SessionCallback) { check(value === callback); unregisters++ }
}
class Application { val packageManager get() = this; val packageInstaller = PackageInstaller }
object Looper { fun getMainLooper() = this }
class Handler(looper: Looper) { fun postDelayed(action: () -> Unit, millis: Long) = action() }
object R { object string { const val split_installer_failed = 1 } }
object app { fun getString(id: Int) = "Generic install failure" }
fun appendLog(message: String) {}
""" + completion + outcome + registry + prompts[prompts.index("internal fun watchInstallConfirmation"):prompts.index("internal fun Intent.launchInstallConfirmation")] + monitor + """
fun main() = runBlocking {
    val sessionId = 42
    val failures = mutableListOf<String>()
    for (signal in listOf("active", "progress")) {
        val pending = PendingInstallConfirmations()
        var opened = 0
        var cancelled = false
        var completed = false
        val watcher = watchInstallConfirmation(Application(), pending, sessionId, "app") {}
        watcher.start { completed = it }
        val callback = PackageInstaller.callback
        callback.onActiveChanged(sessionId, true)
        callback.onProgressChanged(sessionId, .8f)
        watcher.show({ opened++ }, { cancelled = true }, { throw it })
        callback.onActiveChanged(sessionId, false)
        callback.onProgressChanged(sessionId, .8f)
        callback.onActiveChanged(99, true)
        callback.onProgressChanged(99, .95f)
        val lost = pending.pending.value.getValue(sessionId)
        pending.reopen(lost)
        check(opened == 2 && !cancelled)
        if (signal == "active") callback.onActiveChanged(sessionId, true)
        else callback.onProgressChanged(sessionId, .9f)
        if (pending.pending.value.isNotEmpty()) failures += signal
        else {
            pending.cancel(lost); pending.reopen(lost)
            check(!cancelled && opened == 2 && !completed)
        }
        callback.onFinished(sessionId, true)
        check(completed)
    }
    check(failures.isEmpty()) { "Recovery remained available during installation: $failures" }
    val registry = PendingInstallConfirmations()
    lateinit var finish: (Boolean) -> Unit
    lateinit var grace: () -> Unit
    var unregisters = 0
    val monitor = InstallConfirmationMonitor(registry, sessionId, "app", watch = {
        finish = it; AutoCloseable { unregisters++ }
    }, afterStatusGrace = { grace = it })
    val accepted = CompletableDeferred<Boolean>()
    monitor.start { accepted.complete(it) }
    monitor.show({}, { error("Dismiss cancelled an accepted installation") }, { throw it })
    val prompt = registry.pending.value.getValue(sessionId)
    var visible = true
""" + hide + """
    hide()
    check(!visible && registry.pending.value[sessionId] === prompt && unregisters == 0)
    finish(true); grace()
    check(accepted.isCompleted && accepted.await() && unregisters == 1 && registry.pending.value.isEmpty())
    for (success in listOf(false, true)) {
        val resultDeferred = CompletableDeferred<InstallOutcome>()
        // The monitor calls this after its grace period, before a detailed status arrives.
""" + callback + """
        if (success) check(resultDeferred.await().status == PackageInstaller.STATUS_SUCCESS) else {
            val rejected = InstallOutcome(PackageInstaller.STATUS_FAILURE_ABORTED, "User rejected permissions")
            check(resultDeferred.complete(rejected)) { "Reason-free callback discarded the user's cancellation" }
            check(runCatching { resultDeferred.await().requireInstalled(false) { "unknown" } }.exceptionOrNull() is CancellationException)
        }
    }
    val success = false
    val resultDeferred = CompletableDeferred<InstallOutcome>()
""" + callback + """
    val failure = withTimeoutOrNull(12_000) { resultDeferred.await() }
    check(failure?.status == PackageInstaller.STATUS_FAILURE) { "A finished failed session without a broadcast must release retry" }
}
"""
with tempfile.TemporaryDirectory(prefix="upm-split-callback-") as work:
    source, classes = Path(work) / "Main.kt", Path(work) / "classes"
    source.write_text(main, encoding="utf-8")
    java, cp = ns["JAVA"], ns["cp"]
    subprocess.run([java, "-cp", cp(ns["compiler"]), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                    "-no-stdlib", "-no-reflect", "-jvm-target", "17", "-classpath", cp(ns["deps"]),
                    "-d", classes, source], check=True, timeout=90)
    subprocess.run([java, "-cp", cp([classes] + ns["deps"]), "MainKt"], check=True, timeout=20)
