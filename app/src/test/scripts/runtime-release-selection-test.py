"""Exercise production catalog resolution with deterministic GitHub/device/HTTP fixtures."""
import os
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[4]
CACHE = Path(os.environ.get("GRADLE_USER_HOME", ROOT / ".gradle-user-home")) / "caches/modules-2/files-2.1"
JAVA = Path(os.environ.get("JAVA_HOME", r"C:\Program Files\Java\jdk-17")) / "bin/java.exe"

def artifact(group, name, version="*"):
    return max((CACHE / group / name).glob(version + "/*/*.jar"), key=lambda p: p.stat().st_mtime)

def cp(files):
    return os.pathsep.join(map(str, files))

compiler = [artifact("org.jetbrains.kotlin", name, "2.4.10") for name in
    ("kotlin-compiler-embeddable", "kotlin-stdlib", "kotlin-reflect", "kotlin-script-runtime")]
compiler += [artifact("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.10.2"),
             artifact("org.jetbrains", "annotations", "13.0")]
dependencies = [artifact("org.jetbrains.kotlin", "kotlin-stdlib", "2.4.10"),
                artifact("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.10.2"),
                artifact("org.jetbrains.kotlinx", "kotlinx-serialization-core-jvm"),
                artifact("org.jetbrains.kotlinx", "kotlinx-serialization-json-jvm")]
fixtures = {
    "Application.kt": """
package android.app
class Application {
    val filesDir = java.io.File(System.getProperty("java.io.tmpdir"))
    val assets = Assets()
    val applicationInfo = ApplicationInfo()
    fun getString(id: Int, vararg args: Any): String = "No compatible runtime release: " + args.joinToString()
}
class ApplicationInfo { var nativeLibraryDir = "/data/app/manager/lib/x86" }
class Assets { fun open(name: String): java.io.InputStream = error("Unexpected asset access: $name") }
""",
    "R.kt": """
package app.universal.patch.manager
object R { object string {
    const val runtime_catalog_no_compatible_release = 1
    const val runtime_catalog_refresh_failed = 2
    const val runtime_catalog_saved_release_failed = 3
    const val runtime_catalog_releases_failed = 4
    const val runtime_catalog_metadata_failed = 5
    const val runtime_shared_support_name = 6
} }
""",
    "AndroidAnnotation.kt": """
package androidx.annotation
annotation class StringRes
""",
    "Warning.kt": """
package app.universal.patch.manager.util
import android.app.Application
fun Application.networkWarningMessage(error: Throwable): String? = null
""",
    "Response.kt": """
package app.universal.patch.manager.network.utils
class APIFailure(error: Throwable, body: String?) : Exception(error)
sealed interface APIResponse<T> {
    data class Success<T>(val data: T) : APIResponse<T>
    data class Error<T>(val error: Exception) : APIResponse<T>
    data class Failure<T>(val error: APIFailure) : APIResponse<T>
}
fun <T> APIResponse<T>.getOrThrow(): T = when (this) {
    is APIResponse.Success -> data
    is APIResponse.Error -> throw error
    is APIResponse.Failure -> throw error
}
""",
    "Device.kt": """
package android.os
object Build {
    val SUPPORTED_64_BIT_ABIS = arrayOf("arm64-v8a")
    val SUPPORTED_32_BIT_ABIS = arrayOf("x86", "armeabi-v7a")
    object VERSION { const val SDK_INT = 26 }
}
object Process { var is64 = true; fun is64Bit() = is64 }
""",
    "Request.kt": """
package io.ktor.client.request
class HttpRequestBuilder { var location = "" }
fun HttpRequestBuilder.url(value: String) { location = value }
""",
    "Loaded.kt": """
package app.universal.patch.manager.network.runtime
class LoadedPatcherRuntimePlugin(val packageName: String, val kind: PatcherRuntimeKind)
""",
    "API.kt": """
package app.universal.patch.manager.network.api
import app.universal.patch.manager.network.dto.GitHubRelease
import app.universal.patch.manager.network.utils.APIResponse
class UpmAPI(var releases: List<GitHubRelease>) {
    suspend fun getRepositoryReleaseByTag(repoUrl: String, tag: String): APIResponse<GitHubRelease> =
        APIResponse.Success(releases.first { it.tagName == tag })
    suspend fun <T : Any> findInRepositoryReleases(repoUrl: String, prerelease: Boolean?, pageSize: Int,
        tagPrefix: String?, select: suspend (List<GitHubRelease>) -> T?): APIResponse<T?> =
        scanRepositoryReleasePages(pageSize, prerelease, tagPrefix, fetch = { page ->
            APIResponse.Success(releases.drop((page - 1) * pageSize).take(pageSize))
        }, select = select)
}
""",
    "Http.kt": """
package app.universal.patch.manager.network.service
import app.universal.patch.manager.network.utils.APIResponse
import app.universal.patch.manager.network.runtime.RuntimeReleaseManifest
import io.ktor.client.request.HttpRequestBuilder
class HttpService(val metadata: MutableMap<String, RuntimeReleaseManifest>) {
    suspend inline fun <reified T> request(builder: HttpRequestBuilder.() -> Unit): APIResponse<T> {
        val url = HttpRequestBuilder().apply(builder).location
        @Suppress("UNCHECKED_CAST")
        return APIResponse.Success(metadata.getValue(url) as T)
    }
}
""",
    "Main.kt": """
import android.app.Application
import app.universal.patch.manager.domain.repository.RuntimeCatalogRepository
import app.universal.patch.manager.network.api.UpmAPI
import app.universal.patch.manager.network.dto.*
import app.universal.patch.manager.network.runtime.*
import app.universal.patch.manager.network.service.HttpService
import kotlinx.coroutines.runBlocking

fun main() = runBlocking {
    val item = RuntimeCatalogItem("morphe", "morphe", "Morphe", "", "app.universal.patch.manager.morphe.runtime",
        "https://github.com/example/runtimes", "morphe.apk")
    fun release(tag: String, pre: Boolean) = GitHubRelease(tag, prerelease = pre, assets = listOf(
        GitHubAsset(item.assetName, "https://apk/$tag"), GitHubAsset("runtime-release.json", "https://metadata/$tag")))
    val stable = release("morphe-v3.0", false)
    val pre = release("morphe-v2.1-beta", true)
    val api = UpmAPI(listOf(stable, pre))
    val metadata = api.releases.associate { release ->
        "https://metadata/" + release.tagName to RuntimeReleaseManifest(
            1, item.id, item.kind, item.packageName, item.assetName, release.tagName, 1, "upstream",
            "a".repeat(64), 100, 1, 1)
    }.toMutableMap()
    val app = Application()
    val repository = RuntimeCatalogRepository(app, api, HttpService(metadata))
    val base = PatcherRuntimePluginSourceEntry("source", item.repoUrl, "morphe", catalogId = item.id)
    suspend fun selected(entry: PatcherRuntimePluginSourceEntry) =
        repository.resolve(item, entry.releasePrereleaseFilter).release.tagName
    check(repository.resolve(item).release.tagName == stable.tagName)
    check(selected(base) == stable.tagName)
    check(selected(base.copy(prerelease = true)) == pre.tagName) {
        "Prerelease-only mode unexpectedly selected a stable release"
    }
    check(selected(base.copy(latest = true)) == stable.tagName)
    check(selected(base.copy(prerelease = true, latest = true)) == stable.tagName)
    api.releases = listOf(pre, stable)
    check(repository.resolve(item).release.tagName == pre.tagName) {
        "New catalog imports must default to the latest channel, including prereleases"
    }
    check(selected(base) == stable.tagName) {
        "Saved stable-only settings must remain stable-only"
    }
    check(selected(base.copy(latest = true)) == pre.tagName)
    metadata["https://metadata/" + pre.tagName] =
        metadata.getValue("https://metadata/" + pre.tagName).copy(minHostProtocol = 2, maxHostProtocol = 2)
    check(runCatching { selected(base.copy(prerelease = true)) }.isFailure) {
        "Incompatible prereleases must not fall back to another channel"
    }
    // Thirty newer revisions for the same engine cannot hide the last compatible release.
    val newer = (1..30).map { release("morphe-v4.$it", false) }
    newer.forEach { row -> metadata["https://metadata/" + row.tagName] =
        metadata.getValue("https://metadata/" + stable.tagName).copy(minSdk = 99) }
    api.releases = newer + stable
    check(selected(base) == stable.tagName) { "Lost the compatible runtime on the next page" }
    // The official v21 loader rejects version codes below 8, even with compatible protocols.
    val v21 = item.copy(id = "revanced-v21", kind = "revanced-v21", packageName =
        "app.universal.patch.manager.revanced.v21.runtime")
    val rejected = release("revanced-v21-v1.8.0", false)
    val accepted = release("revanced-v21-v1.8.1", false)
    fun manifestFor(engine: RuntimeCatalogItem, code: Long) = metadata.getValue("https://metadata/" + stable.tagName)
        .copy(id = engine.id, kind = engine.kind, packageName = engine.packageName, versionCode = code)
    metadata["https://metadata/" + rejected.tagName] = manifestFor(v21, 7)
    metadata["https://metadata/" + accepted.tagName] = manifestFor(v21, 8)
    api.releases = listOf(rejected, accepted)
    check(repository.resolve(v21).release == accepted) { "Catalog selected a v21 version the loader refuses" }
    check(runCatching { repository.resolve(v21, tag = rejected.tagName) }.isFailure) { "Pinned v21 bypassed loader minimum" }
    check(repository.resolve(v21, tag = accepted.tagName).release == accepted)
    val thirdParty = v21.copy(packageName = "app.universal.patch.manager.community.v21")
    metadata["https://metadata/" + rejected.tagName] = manifestFor(thirdParty, 1)
    check(repository.resolve(thirdParty).release == rejected) { "A third-party version sequence inherited the official minimum" }
    // Android can advertise ARM translation on x86. Only the installed manager's launcher counts.
    android.os.Process.is64 = false
    val support = item.copy(id = "shared-support", kind = "shared-support", assetName = "support.apk")
    val tag = "shared-support-v1.0"
    api.releases = listOf(GitHubRelease(tag, assets = listOf(GitHubAsset(support.assetName, "https://apk/$tag"),
        GitHubAsset("runtime-release.json", "https://metadata/$tag"))))
    metadata["https://metadata/$tag"] = RuntimeReleaseManifest(1, support.id, support.kind, support.packageName,
        support.assetName, tag, 1, "upstream", "a".repeat(64), 100, 1, 1)
    check(repository.resolve(support).release.tagName == tag) { "x86 ART-only install lost support" }
    app.applicationInfo.nativeLibraryDir = "/data/app/manager/lib/arm"
    check(runCatching { repository.resolve(support) }.isFailure) { "ARM manager accepted the previous JVM image" }
    println("PASS: release channels, pagination, v21 loader minimum, protocol isolation and launcher ABI")
}
"""
}
production = [
    "domain/repository/RuntimeCatalogRepository.kt",
    "domain/repository/RuntimePluginCompatibility.kt",
    "network/api/RepositoryReleasePages.kt",
    "network/dto/GitHubRelease.kt",
    "network/runtime/RuntimeCatalog.kt",
    "network/runtime/RuntimeCatalogCache.kt",
    "network/runtime/PatcherRuntimePluginState.kt",
    "network/runtime/PatcherRuntimeKind.kt",
    "patcher/patch/PatchBundleType.kt"]
(ROOT / "build").mkdir(exist_ok=True)
with tempfile.TemporaryDirectory(prefix="runtime-release-selection-", dir=ROOT / "build") as temporary:
    work = Path(temporary)
    sources = []
    for name, content in fixtures.items():
        source = work / name
        source.write_text(content)
        sources.append(source)
    sources += [ROOT / "app/src/main/java/app/universal/patch/manager" / path for path in production]
    classes = work / "classes"
    subprocess.run([str(JAVA), "-cp", cp(compiler), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
        "-no-stdlib", "-no-reflect", "-jvm-target", "17", "-classpath", cp(dependencies),
        "-d", str(classes), *map(str, sources)], check=True, timeout=90)
    subprocess.run([str(JAVA), "-cp", cp([classes] + dependencies), "MainKt"], check=True, timeout=30)
