"""Exercise bundle history and GitLab settings callbacks without a device or real credentials."""
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[4]
seed = Path(__file__).with_name("bundle-ui-issues-test.py")
namespace = {"__file__": str(seed)}
exec(seed.read_text(encoding="utf-8").split('(ROOT / "build").mkdir')[0], namespace)
compiler, deps, java, cp = (namespace[k] for k in ("compiler", "deps", "JAVA", "cp"))
base = ROOT / "app/src/main/java/app/universal/patch/manager"
info = (base / "ui/component/bundle/BundleInformationDialog.kt").read_text(encoding="utf-8")
item = (base / "ui/component/bundle/BundleItem.kt").read_text(encoding="utf-8")
settings = (base / "ui/screen/settings/GitLabBundleTokenItem.kt").read_text(encoding="utf-8")
store = (base / "domain/manager/GitLabBundleCredentials.kt").read_text(encoding="utf-8")


def section(source, start, end):
    begin = source.index(start)
    return source[begin:source.index(end, begin)]


# Keep both actual effects, the credential read and both button actions. Replace only their hosts.
effects = {
    "// ERROR": section(store, "internal class GitLabCredentialReadException", "internal fun interface"),
    "// READ": section(store, "        val values = try", "        return GitLabBundleToken("),
    "// DETAILS": section(info, "    LaunchedEffect(\n        viewBundleChangelogHistory,", "    if (viewCurrentBundlePatches)"),
    "// ROW": section(item, "    LaunchedEffect(\n        showBundleChangelogHistory,", "    val disabledAlpha"),
    "// WRITE": section(settings, "    fun updateToken(", "    ExpressiveSettingsConfigurableItem("),
    "// RESET": section(settings, "onSecondaryAction = {", ",\n        secondaryActionEnabled").split("=", 1)[1],
    "// SAVE": section(settings, "onClick = {\n                val host =", ") { Text(stringResource(R.string.save))").split("=", 1)[1],
}
code = '''
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

// ERROR
class Source(val uid: Int = 1, val updatedAt: Long = 2)
class Store {
    var failure: Exception? = IOException("private diagnostic")
    var syncFailure: Exception? = null
    var writes = mutableListOf<String>()
    var reads = 0
    var syncs = 0
    val data = flow { failure?.let { throw it }; emit("cached") }
    suspend fun getChangelogHistory(src: Source): List<String> {
        reads++
        val store = this
        // READ
        return listOf("latest", values)
    }
    suspend fun synchronizeChangelogHistory(src: Source): List<String> {
        syncs++
        syncFailure?.let { throw it }
        return listOf("latest", "synced")
    }
    suspend fun set(host: String, token: String) = write("save")
    suspend fun clear() = write("clear")
    private suspend fun write(action: String) {
        writes += action
        yield()
        failure?.let { throw it }
    }
}

object R { object string { const val gitlab_bundle_token_update_failed = "retry" } }
class Context {
    val messages = mutableListOf<String>()
    fun getString(text: String) = text
    fun toast(text: String) { messages += text }
}
suspend fun LaunchedEffect(vararg keys: Any?, block: suspend () -> Unit) = block()

fun main() = runBlocking {
    for (mode in listOf("preload", "refresh", "row")) {
        val src = Source()
        val bundleRepo = Store()
        val historicalChangelogSource: Source? = src
        val viewBundleChangelogHistory = mode == "refresh"
        val showBundleChangelogHistory = true
        val changelogHistoryRefreshKey = 0
        var changelogHistory = listOf("other account")
        var changelogHistoryLoading = false
        var changelogHistoryFetchedOnce = true
        var changelogHistoryError: Throwable? = null
        suspend fun load() {
            if (mode == "row") {
                // ROW
            } else {
                // DETAILS
            }
        }
        load()
        check(changelogHistory.isEmpty() && !changelogHistoryLoading && changelogHistoryError is GitLabCredentialReadException)
        check(changelogHistoryError?.cause == null && "private diagnostic" !in changelogHistoryError.toString())
        check(bundleRepo.syncs == 0 && bundleRepo.reads == 1)
        bundleRepo.failure = null
        load()
        check(changelogHistory.last() == if (mode == "preload") "cached" else "synced")
        check(!changelogHistoryLoading && changelogHistoryError == null)
        if (mode != "preload") {
            bundleRepo.syncFailure = IOException("offline")
            load()
            check(changelogHistory.last() == "cached" && changelogHistoryError != null)
            bundleRepo.syncFailure = GitLabCredentialReadException()
            load()
            check(changelogHistory.isEmpty() && changelogHistoryError != null)
        }
        val stop = CancellationException("cancel")
        bundleRepo.failure = stop
        check(runCatching { load() }.exceptionOrNull() === stop && !changelogHistoryLoading)
    }
    for (saving in listOf(true, false)) {
        val origin = "https://example.invalid"
        val token = "synthetic"
        var editing = saving
        var updating = false
        val context = Context()
        val credentials = Store()
        val action = if (saving) "save" else "clear"
        suspend fun submit() = coroutineScope {
            val scope = this
            // WRITE
            val reset: () -> Unit = // RESET
            val save: () -> Unit = // SAVE
            repeat(2) { if (saving) save() else reset() }
            check(editing == saving && updating)
        }
        submit()
        check(!updating && editing == saving && credentials.writes == listOf(action))
        check(context.messages == listOf("retry"))
        credentials.failure = CancellationException("stop")
        submit()
        check(!updating && editing == saving && context.messages == listOf("retry"))
        credentials.failure = null
        submit()
        check(!updating && !editing && credentials.writes == List(3) { action })
        check(context.messages == listOf("retry"))
    }
    println("PASS: history and credential edits survive I/O failure, cancellation and retry")
}
'''
for marker, body in effects.items():
    assert code.count(marker) == 1
    code = code.replace(marker, body)

(ROOT / "build").mkdir(exist_ok=True)
with tempfile.TemporaryDirectory(prefix="gitlab-storage-", dir=ROOT / "build") as temp:
    src = Path(temp) / "Main.kt"
    src.write_text(code, encoding="utf-8")
    classes = Path(temp) / "classes"
    subprocess.run([java, "-cp", cp(compiler), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib",
                    "-no-reflect", "-jvm-target", "17", "-classpath", cp(deps), "-d", classes, src], check=True, timeout=120)
    subprocess.run([java, "-cp", cp([classes] + deps), "MainKt"], check=True, timeout=30)
