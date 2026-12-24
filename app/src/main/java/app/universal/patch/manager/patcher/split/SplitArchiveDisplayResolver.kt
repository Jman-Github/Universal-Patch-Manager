package app.universal.patch.manager.patcher.split

import android.app.Application
import android.content.pm.PackageInfo
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.content.res.AssetManager
import android.os.Build
import app.universal.patch.manager.util.PM
import java.io.File
import java.util.UUID
import java.util.zip.ZipFile
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object SplitArchiveDisplayResolver {
    suspend fun resolvePackageInfo(
        source: File,
        workspace: File,
        pm: PM,
        checkCancelled: () -> Unit
    ): PackageInfo? = withContext(Dispatchers.IO) {
        checkCancelled()
        if (!SplitApkPreparer.isSplitArchive(source, checkCancelled = checkCancelled)) {
            return@withContext pm.getPatchInputInfo(source)
        }
        workspace.mkdirs()
        val extracted = SplitApkInspector.extractRepresentativeApk(
            source = source,
            workspace = workspace,
            maxExtractedBytes = SplitApkPreparer.MAX_EXTRACTED_ENTRY_BYTES,
            checkTotalSize = true,
            maxArchiveEntries = SplitApkPreparer.MAX_ARCHIVE_ENTRIES,
            validateEntryName = SplitApkPreparer::requireSafeArchiveEntryName,
            requireBase = true,
            checkCancelled = checkCancelled,
            validateEntry = { entry ->
                if (!entry.isDirectory && entry.name.endsWith(".apk", ignoreCase = true)) {
                    SplitApkPreparer.requireSupportedSplitEntry(entry)
                }
            }
        ) ?: return@withContext null
        try {
            pm.getPatchInputInfo(extracted.file)
        } finally {
            extracted.cleanup()
        }
    }

    suspend fun resolve(
        source: File,
        workspace: File,
        app: Application,
        pm: PM,
        includeIcon: Boolean = true
    ): ResolvedSplitArchiveDisplay? = withContext(Dispatchers.IO) {
        if (!SplitApkPreparer.isSplitArchive(source)) return@withContext null
        workspace.mkdirs()

        val extractionDir = File(workspace, "display-${UUID.randomUUID()}")
        extractionDir.mkdirs()

        var packageInfo: PackageInfo? = null
        var iconDrawable: Drawable? = null
        var label: String? = null

        try {
            val checkCancelled = coroutineContext::ensureActive
            val extractedApks = runInterruptible { extractRelevantApks(source, extractionDir, checkCancelled) }
            val baseApk = extractedApks.firstOrNull() ?: return@withContext null

            packageInfo = pm.getPatchInputInfo(baseApk)
            if (packageInfo == null) return@withContext null

            val resourcesSession = createResourcesForApks(app, extractedApks) ?: return@withContext null
            val iconBitmapDrawable = try {
                label = resolveLabel(packageInfo, resourcesSession.resources, app)
                if (includeIcon) {
                    iconDrawable = resolveIcon(packageInfo, resourcesSession.resources, app)
                    iconDrawable?.let { toBitmapDrawable(it, app.resources) }
                } else {
                    null
                }
            } finally {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    runCatching { resourcesSession.assetManager.close() }
                }
            }

            ResolvedSplitArchiveDisplay(
                packageInfo = packageInfo,
                label = label,
                icon = iconBitmapDrawable
            )
        } finally {
            extractionDir.deleteRecursively()
        }
    }

    /** PackageManager and AssetManager must both see the manifest-declared base first. */
    internal fun extractRelevantApks(
        source: File, extractionDir: File, checkCancelled: () -> Unit = {},
        matchingConfigs: (Collection<String>) -> Set<String> = SplitApkPreparer::selectDeviceMatchingConfigEntryNames,
    ): List<File> {
        val names = SplitApkPreparer.splitApkEntryNames(source, checkCancelled = checkCancelled)
        if (names.isEmpty()) return emptyList()
        val baseName = ZipFile(source).use { zip ->
            SplitApkPreparer.checkedArchiveOrder(zip, names, checkCancelled).first()
        }
        val base = names.single { it.substringAfterLast('/') == baseName }
        val selected = linkedSetOf(base).apply { addAll(matchingConfigs(names)) }
        val files = SplitApkFiles.extract(source, extractionDir, selected).associateBy(File::getName)
        return selected.map { files.getValue(it.substringAfterLast('/')) }
    }

    private data class ResourcesSession(
        val resources: Resources,
        val assetManager: AssetManager
    )

    private fun createResourcesForApks(app: Application, apks: List<File>): ResourcesSession? {
        if (apks.isEmpty()) return null
        val assetManager = AssetManager::class.java
            .getDeclaredConstructor()
            .newInstance()
        val addAssetPath = AssetManager::class.java
            .getMethod("addAssetPath", String::class.java)
        apks.forEach { apk ->
            val cookie = addAssetPath.invoke(assetManager, apk.absolutePath) as? Int ?: 0
            if (cookie == 0) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    runCatching { assetManager.close() }
                }
                return null
            }
        }
        return ResourcesSession(
            resources = Resources(assetManager, app.resources.displayMetrics, app.resources.configuration),
            assetManager = assetManager
        )
    }

    private fun resolveLabel(
        packageInfo: PackageInfo,
        resources: Resources,
        app: Application
    ): String {
        val appInfo = packageInfo.applicationInfo ?: return packageInfo.packageName
        appInfo.nonLocalizedLabel?.toString()
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }
        if (appInfo.labelRes != 0) {
            runCatching { resources.getString(appInfo.labelRes) }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?.let { return it }
        }
        return runCatching { appInfo.loadLabel(app.packageManager)?.toString() }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: packageInfo.packageName
    }

    private fun resolveIcon(
        packageInfo: PackageInfo,
        resources: Resources,
        app: Application
    ): Drawable? {
        val appInfo = packageInfo.applicationInfo ?: return null
        val iconRes = appInfo.icon
        if (iconRes != 0) {
            val fromResources = runCatching {
                @Suppress("DEPRECATION")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    resources.getDrawable(iconRes, null)
                } else {
                    resources.getDrawable(iconRes)
                }
            }.getOrNull()
            if (fromResources != null) return fromResources
        }
        return runCatching { appInfo.loadIcon(app.packageManager) }.getOrNull()
    }

    private fun toBitmapDrawable(drawable: Drawable, resources: Resources): BitmapDrawable {
        if (drawable is BitmapDrawable && drawable.bitmap != null) {
            return drawable
        }
        val width = drawable.intrinsicWidth.takeIf { it > 0 } ?: 1
        val height = drawable.intrinsicHeight.takeIf { it > 0 } ?: 1
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, width, height)
        drawable.draw(canvas)
        return BitmapDrawable(resources, bitmap)
    }

}

data class ResolvedSplitArchiveDisplay(
    val packageInfo: PackageInfo,
    val label: String,
    val icon: Drawable?
)
