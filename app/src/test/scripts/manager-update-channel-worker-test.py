"""Exercise posted alerts and delayed Manager lookups across settings changes, offline."""
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[4]
fixture = Path(__file__).with_name("bundle-ui-issues-test.py")
ns = {"__file__": str(fixture)}
exec(fixture.read_text().split('(ROOT / "build").mkdir')[0], ns)
sources = ROOT / "app/src/main/java/app/universal/patch/manager"
worker = (sources / "patcher/worker/ManagerUpdateNotificationWorker.kt").read_text(encoding="utf-8")
prefs = (sources / "domain/manager/PreferencesManager.kt").read_text(encoding="utf-8")
base = (sources / "domain/manager/base/BasePreferencesManager.kt").read_text(encoding="utf-8")

def section(source, start, end):
    begin = source.index(start)
    return source[begin:source.index(end, begin)]

def declaration(name):
    return next(line for line in prefs.splitlines() if line.strip().startswith(name))

def preference_method(start):
    return section(prefs, start, "\n    }\n") + "\n    }"

harness = """
import kotlinx.coroutines.*
object BuildConfig { const val VERSION_NAME = "test" }
class MutablePreferences {
    val values = mutableMapOf<String, Any?>()
    operator fun <T> set(key: Key<T>, value: T) { values[key.name] = value }
    @Suppress("UNCHECKED_CAST") operator fun <T> get(key: Key<T>): T? = values[key.name] as T?
}
typealias Preferences = MutablePreferences
data class Key<T>(val name: String)
fun booleanPreferencesKey(name: String) = Key<Boolean>(name)
class DataStore<T> { val write = MutablePreferences() }
abstract class Preference<T>(val store: DataStore<Preferences>, val default: T) {
    abstract fun Preferences.read(): T
    abstract fun MutablePreferences.write(value: T)
    suspend fun get() = with(store.write) { read() }
    suspend fun update(value: T) { with(EditorContext(store.write)) { this@Preference.value = value } }
}
// EDITOR
// BASE_PREF
class FakeNotificationManager {
    val posted = mutableMapOf(42 to "unrelated")
    var cancels = 0
    fun cancel(id: Int) { cancels++; posted.remove(id) }
    fun notify(id: Int, text: String) { posted[id] = text }
}
// ID
class Prefs {
    val dataStore = DataStore<Preferences>()
    val managerNotificationService = FakeNotificationManager()
    fun intPreference(name: String, default: Int): Preference<Int> = object : BasePreference<Int>(dataStore, default) {
        override val key = Key<Int>(name)
    }
    // SETTINGS
    // INVALIDATION
    suspend fun useManagerPrereleasesForVersion(version: String) = useManagerPrereleases.get()
    suspend fun edit(action: EditorContext.() -> Unit) { EditorContext(dataStore.write).action() }
}
data class Update(val version: String)
object R { object string { const val manager_updates_notification_title = 1; const val manager_updates_notification_available = 2 } }
object applicationContext {
    fun hasNotificationPermission() = true
    fun getString(id: Int, vararg values: String) = values.firstOrNull().orEmpty()
}
class Worker(val prefs: Prefs, val release: String?) {
    val reVancedAPI get() = this
    val notificationManager get() = prefs.managerNotificationService
    val started = CompletableDeferred<Boolean>()
    val finish = CompletableDeferred<Unit>()
    suspend fun getAppUpdate(channel: Boolean): Update? {
        started.complete(channel)
        finish.await()
        return release?.let(::Update)
    }
    fun buildManagerUpdatePendingIntent() = Unit
    fun buildNotification(title: String, description: String, pendingIntent: Unit) = description
    suspend fun run() {
        // LOOKUP_AND_POST
    }
}
suspend fun post(prefs: Prefs, version: String?) = Worker(prefs, version).run {
    finish.complete(Unit)
    run()
}
fun main() = runBlocking {
    for (channel in listOf(false, true)) for (case in listOf("same", "switch", "disable")) for (release in listOf(null, "v3")) {
        val prefs = Prefs()
        prefs.managerAutoUpdates.update(true)
        prefs.useManagerPrereleases.update(channel)
        val notifications = prefs.managerNotificationService
        fun visible() = notifications.posted[MANAGER_NOTIFICATION_ID]
        post(prefs, "v2")
        check(visible() == "v2" && prefs.pendingManagerUpdateVersionCode.get() == "v2".hashCode())
        val delayed = Worker(prefs, release)
        val job = launch { delayed.run() }
        check(delayed.started.await() == channel)
        when (case) {
            "same" -> {
                prefs.managerAutoUpdates.update(true)
                prefs.useManagerPrereleases.update(channel)
                check(visible() == "v2")
            }
            "switch" -> {
                // Bulk/import writes use the same serialized editor as the worker.
                prefs.edit { prefs.useManagerPrereleases.value = !channel }
                check(visible() == null && prefs.pendingManagerUpdateVersionCode.get() == -1)
                // A current worker may post even the same version before the old lookup finishes.
                post(prefs, "v2")
                check(visible() == "v2")
            }
            "disable" -> {
                prefs.managerAutoUpdates.update(false)
                check(visible() == null && prefs.pendingManagerUpdateVersionCode.get() == -1)
            }
        }
        val cancels = notifications.cancels
        delayed.finish.complete(Unit)
        job.join()
        val expected = when (case) { "same" -> release; "switch" -> "v2"; else -> null }
        check(visible() == expected && prefs.pendingManagerUpdateVersionCode.get() == (expected?.hashCode() ?: -1))
        check(notifications.cancels == cancels + if (case == "same" && release == null) 1 else 0)
        if (case == "disable") {
            prefs.managerAutoUpdates.update(true)
            post(prefs, "v2")
            check(visible() == "v2")
        }
        check(notifications.posted[42] == "unrelated")
    }
    println("PASS: posted Manager alerts and markers follow channel/enablement changes; stale workers cannot post or clear them (12 cases)")
}
""".replace("// EDITOR", section(base, "class EditorContext(", "abstract class Preference<T>")) \
   .replace("// BASE_PREF", section(base, "abstract class BasePreference<T>", "class StringPreference(").replace("Preferences.Key<T>", "Key<T>")) \
   .replace("// ID", declaration("internal const val MANAGER_NOTIFICATION_ID")) \
   .replace("// SETTINGS", "\n".join(declaration("val " + key + " =") for key in ("managerAutoUpdates", "useManagerPrereleases", "pendingManagerUpdateVersionCode"))) \
   .replace("// INVALIDATION", preference_method("    private fun managerNotificationPreference(") + "\n" +
            preference_method("    internal fun clearPendingManagerUpdate(")) \
   .replace("// LOOKUP_AND_POST", section(worker, "            val channel =", "            Result.success()"))
with tempfile.TemporaryDirectory(prefix="manager-channel-") as work:
    main = Path(work) / "Main.kt"
    main.write_text(harness, encoding="utf-8")
    classes = Path(work) / "classes"
    java, cp = ns["JAVA"], ns["cp"]
    subprocess.run([java, "-cp", cp(ns["compiler"]), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
        "-no-stdlib", "-no-reflect", "-jvm-target", "17", "-classpath", cp(ns["deps"]), "-d", classes, main], check=True, timeout=90)
    subprocess.run([java, "-cp", cp([classes] + ns["deps"]), "MainKt"], check=True, timeout=20)
