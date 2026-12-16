"""Exercise setup replacement and split install inputs with the production archive readers."""
from pathlib import Path
import subprocess
import tempfile
import tomllib


def section(text, start, end):
    left = text.index(start)
    return text[left:text.index(end, left)]


def split_sources(manager, work):
    """Keep both pickers on the same archive code without compiling the Android merger or UI."""
    split = manager / "patcher/split"
    prep = (split / "SplitApkPreparer.kt").read_text(encoding="utf-8")
    prep = (prep[:prep.index("    suspend fun prepareIfNeeded(")]
            + section(prep, "    private fun resolveSplitApkEntryNames(", "    private object defaultLogger")
            + "}\n" + prep[prep.index("internal fun IOException.isZipDeviceUnavailable("):])
    prep = "\n".join(line for line in prep.splitlines() if not line.startswith("import app.universal.patch.manager.patcher."))
    preparer = work / "SplitApkPreparer.kt"
    preparer.write_text(prep + """
private object RuntimeDevice {
    val supportedAbis = emptyList<String>(); val locales = emptyList<Locale>(); val densityDpi = 320
}
""", encoding="utf-8")
    resolver = (split / "SplitArchiveDisplayResolver.kt").read_text(encoding="utf-8")
    constants = (manager / "util/Constants.kt").read_text(encoding="utf-8")
    copy = (manager / "domain/installer/InstallApkFiles.kt").read_text(encoding="utf-8")
    support = work / "PickerSupport.kt"
    support.write_text("""
import app.universal.patch.manager.patcher.split.*
import com.reandroid.arsc.chunk.xml.AndroidManifestBlock
import java.io.*
import java.util.zip.*
import kotlinx.coroutines.*
""" + section(constants, "val APK_FILE_EXTENSIONS =", "val SPLIT_ARCHIVE_FILE_EXTENSIONS =") + section(
        resolver, "object SplitArchiveDisplayResolver {", "    suspend fun resolve("
    ) + "}\n" + section(copy, "internal suspend fun InputStream.copyInstallPayloadTo(", "\n}") + """
}

data class PackageInfo(val packageName: String, val versionName: String? = null, val code: Long = 1)
class PM {
    var outer: PackageInfo? = null
    var cancelInspection = false
    var rejectBase = false
    fun getPatchInputInfo(file: File): PackageInfo? {
        if (!file.name.startsWith("inspect-")) return outer
        if (cancelInspection) throw CancellationException("inspection cancelled")
        if (rejectBase) return null
        return ZipFile(file).use { zip ->
            val manifest = zip.getInputStream(zip.getEntry("AndroidManifest.xml")).use { AndroidManifestBlock.load(it) }
            check(!manifest.isSplit)
            PackageInfo(requireNotNull(manifest.packageName), manifest.versionName, requireNotNull(manifest.versionCode).toLong())
        }
    }
    fun getVersionCode(info: PackageInfo) = info.code
}
fun manifest(pkg: String, split: String? = null) = AndroidManifestBlock().apply {
    getOrCreateElement("manifest"); packageName = pkg; versionCode = 1
    if (split != null) setSplit(split, true)
    refreshFull()
}.bytes
fun apk(split: String? = null) = ByteArrayOutputStream().also { bytes ->
    ZipOutputStream(bytes).use { zip ->
        zip.putNextEntry(ZipEntry("AndroidManifest.xml")); zip.write(manifest("test.splits", split))
    }
}.toByteArray()
fun bundle(file: File, root: ByteArray? = byteArrayOf(1, 2, 3), config: ByteArray = apk("config.en")) {
    ZipOutputStream(file.outputStream()).use { zip ->
        if (root != null) { zip.putNextEntry(ZipEntry("AndroidManifest.xml")); zip.write(root) }
        zip.putNextEntry(ZipEntry("split_config.en.apk")); zip.write(config)
        zip.putNextEntry(ZipEntry("base.apk")); zip.write(apk())
    }
}
""", encoding="utf-8")
    return [preparer, split / "SplitApkInspector.kt", support]


def main():
    base = Path(__file__).with_name("bundle-ui-issues-test.py")
    ns = {"__file__": str(base)}
    exec(base.read_text().split('(ROOT / "build").mkdir')[0], ns)
    root = ns["ROOT"]
    manager = root / "app/src/main/java/app/universal/patch/manager"
    shared = root / "shared/merger/src/main/java/app/universal/patch/manager/patcher/split"
    vm = manager / "ui/viewmodel"
    setup = (vm / "SelectedAppInfoViewModel.kt").read_text(encoding="utf-8")
    installer = (vm / "SplitApkInstallerViewModel.kt").read_text(encoding="utf-8")
    fixture = """
import app.universal.patch.manager.patcher.split.SplitApkPreparer
import java.io.*
import java.util.Locale
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
class Uri(val file: File)
object SelectedApp {
    data class Local(val packageName: String, val version: String, val file: File, val temporary: Boolean, val versionCode: Long)
}
object R { object string {
    const val merge_split_apk_input_missing = "missing"; const val merge_split_apk_input_invalid = "invalid"
    const val split_installer_extracting = "extracting"
} }
data class Status(val statusMessage: String = "")
class Picker(val storageInputDir: File) {
    val splitWorkspace = storageInputDir; val pm = PM(); val app = this; val contentResolver = this
    val stateFlow = MutableStateFlow(Status()); val kept = mutableSetOf<File>()
    fun getString(text: String) = text
    fun appendLog(text: String) {}
    fun openInputStream(uri: Uri) = uri.file.inputStream()
    fun resolveExtension(uri: Uri) = uri.file.extension.takeIf { it in APK_FILE_EXTENSIONS }.orEmpty()
    fun trackTemporaryLocalCleanup(app: SelectedApp.Local) { check(app.temporary); kept += app.file }
""" + section(setup, "    private suspend fun loadLocalApk(uri:", "    private fun resolveExtension(") + section(
        setup, "    private sealed interface LocalApkLoadResult", "\n    }"
    ) + """
    }
    suspend fun pick(source: File, uri: Boolean): SelectedApp.Local? = when (
        val result = if (uri) loadLocalApk(Uri(source)) else loadLocalApk(source)
    ) {
        LocalApkLoadResult.Failed -> null
        LocalApkLoadResult.InvalidType -> error("unexpected unsupported input")
        is LocalApkLoadResult.Success -> result.app
    }
""" + section(installer, "    private suspend fun prepareSplitApkFiles(", '    @Suppress("DEPRECATION")') + """
    suspend fun extract(source: File, uri: Boolean, work: File): List<File> {
        val file = if (uri) stageSplitInstallInput(work, source.name, {}) { source.inputStream() } else source
        return prepareSplitApkFiles(file, work, uri)
    }
}
""" + section(installer, "internal fun stageSplitInstallInput(", "private val PACKAGE_NAME_PATTERN") + """
fun main() = runBlocking {
    for (uri in listOf(false, true)) {
        val root = kotlin.io.path.createTempDirectory().toFile()
        try {
            val stage = root.resolve("stage").apply { mkdir() }
            val legacy = stage.resolve("profile_input.apk").apply { writeText("previous selection") }
            val picker = Picker(stage)
            val source = root.resolve("app.apk"); bundle(source)
            val original = source.readBytes()
            val previous = requireNotNull(picker.pick(source, uri))
            check(previous.packageName == "test.splits" && previous.versionCode == 1L)
            check(previous.file.extension == "apks" && previous.file.readBytes().contentEquals(original))
            check(picker.kept.single() == previous.file && source.readBytes().contentEquals(original))
            val work = root.resolve("installer").apply { mkdir() }
            val entries = picker.extract(source, uri, work)
            check(entries.map { it.name } == listOf("base.apk", "split_config.en.apk"))
            check(work.listFiles()!!.filter(File::isFile).single().extension == "apks")
            check(source.readBytes().contentEquals(original))
            for (extension in listOf("apks", "apk")) {
                val bad = root.resolve("bad.$extension")
                for (config in listOf(apk(), apk("config.en").copyOf(8))) {
                    bundle(bad, config = config)
                    check(picker.pick(bad, uri) == null && bad.isFile)
                }
            }
            check(picker.pick(root.resolve("missing.apk"), uri) == null)
            picker.pm.rejectBase = true
            check(picker.pick(source, uri) == null)
            picker.pm.rejectBase = false; picker.pm.cancelInspection = true
            check(runCatching { picker.pick(source, uri) }.exceptionOrNull() is CancellationException)
            picker.pm.cancelInspection = false
            check(stage.listFiles()!!.toSet() == setOf(previous.file, legacy))
            check(previous.file.readBytes().contentEquals(original) && legacy.readText() == "previous selection")
            for (platform in listOf(false, true)) {
                val carrier = root.resolve("carrier.apk")
                bundle(carrier, root = if (platform) byteArrayOf(1, 2, 3) else manifest("outer.app"))
                val bytes = carrier.readBytes()
                picker.pm.outer = if (platform) PackageInfo("outer.app") else null
                val selected = picker.pick(carrier, uri)
                if (platform) check(selected?.packageName == "outer.app" && selected.file.extension == "apk")
                else check(selected == null)
                val rejected = root.resolve("reject-$platform").apply { mkdir() }
                check(runCatching { picker.extract(carrier, uri, rejected) }.exceptionOrNull() is IOException)
                check(!rejected.resolve("apks").exists() && carrier.readBytes().contentEquals(bytes))
            }
        } finally { root.deleteRecursively() }
    }
}
"""
    versions = tomllib.loads((root / "gradle/libs.versions.toml").read_text())["versions"]
    deps = ns["deps"] + [ns["artifact"]("com.github.MorpheApp", "ARSCLib", versions["arsclib"]["strictly"])]
    with tempfile.TemporaryDirectory(prefix="local-apk-") as directory:
        work = Path(directory)
        src, classes = work / "Main.kt", work / "classes"
        src.write_text(fixture, encoding="utf-8")
        java, cp = ns["JAVA"], ns["cp"]
        subprocess.run([java, "-cp", cp(ns["compiler"]), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                        "-no-stdlib", "-no-reflect", "-classpath", cp(deps), "-d", classes, src,
                        *split_sources(manager, work), shared / "SplitApkFiles.kt", shared / "SplitManifestInspector.kt"],
                       check=True, timeout=90)
        subprocess.run([java, "-cp", cp([classes] + deps), "MainKt"], check=True, timeout=30)


if __name__ == "__main__":
    main()
