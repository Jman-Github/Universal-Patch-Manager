package app.universal.patch.manager.domain.installer.root

import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import app.universal.patch.manager.util.PM
import com.android.apksig.ApkVerifier
import com.reandroid.arsc.chunk.xml.AndroidManifestBlock
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile

private const val PER_USER_RANGE = 100_000

// pm filters by literal substring. Validate every row before treating a missing exact match as absence.
private const val PACKAGE_ROW = "package:[A-Za-z][A-Za-z0-9_]*([.][A-Za-z][A-Za-z0-9_]*)+"
private val packageRow = Regex(PACKAGE_ROW)

private fun List<String>.listsPackage(packageName: String): Boolean {
    check(all { packageRow.matches(it) && packageName in it }) { "Invalid package listing" }
    val matches = count { it == "package:$packageName" }
    check(matches <= 1) { "Invalid package listing" }
    return matches == 1
}

internal fun rootPackageUsersQuery(packageName: String): String = """
    set -eu
    user_dump="$(pm list users 2>/dev/null)"
    users="$(printf '%s\n' "${'$'}user_dump" | awk -F '[{:]' '
      /^[[:space:]]*Users:[[:space:]]*$/ || !NF { next }
      /^[[:space:]]*UserInfo[{][0-9]+:/ { print $2; next }
      { exit 1 }
    ')"
    [ -n "${'$'}users" ]
    for user in ${'$'}users; do
      packages="$(pm list packages --user "${'$'}user" ${shellQuote(packageName)} 2>/dev/null)"
      [ -n "${'$'}packages" ] || continue
      printf '%s\n' "${'$'}packages" | awk -v pkg=${shellQuote(packageName)} -v user="${'$'}user" '
        $0 !~ /^${PACKAGE_ROW}$/ || !index($0, pkg) { exit 1 }
        $0 == "package:" pkg { if (found++) exit 1; print user }
      '
    done
""".trimIndent()

internal suspend fun remainingPackageUid(
    packageName: String,
    owners: Set<Int>,
    runQuery: suspend (String) -> RootCommandResult
): Int {
    // Only a confirmed uninstall for all users permits a name-only match.
    if (owners.isEmpty()) return -1
    val row = Regex("""($PACKAGE_ROW)\s+uid:([0-9]+)""")
    val uids = owners.map { userId ->
        val packages = runQuery("pm list packages --user $userId -U ${shellQuote(packageName)} 2>/dev/null")
            .requireSuccess("Inspect target UID for Android user $userId").stdout
        val uid = packages.map { line ->
            val match = checkNotNull(row.matchEntire(line)) { "Invalid package UID listing" }
            check(packageName in match.groupValues[1]) { "Invalid package UID listing" }
            match.groupValues
        }.singleOrNull { it[1] == "package:$packageName" }?.last()?.toIntOrNull()
        check(uid != null && uid / PER_USER_RANGE == userId && uid % PER_USER_RANGE != 0) {
            "Cannot verify the installed package UID for Android user $userId"
        }
        uid
    }
    // Android assigns the same app ID in each user's UID range.
    val firstUid = uids.first()
    check(uids.all { it % PER_USER_RANGE == firstUid % PER_USER_RANGE }) {
        "Inconsistent target package UIDs across Android users"
    }
    return firstUid
}

internal fun rootPackageProcessQuery(packageName: String, packageUid: Int): String {
    val appId = if (packageUid >= 0) packageUid % PER_USER_RANGE else -1
    // A custom process name can only be matched by UID. Never accept a name-only snapshot.
    return """
        rows="$(ps -A -o PID,UID,NAME 2>/dev/null)" ||
          rows="$(ps -A -o PID,UID,ARGS 2>/dev/null)" || exit 1
        printf '%s\n' "${'$'}rows" | awk -v pkg=${shellQuote(packageName)} -v app_id=$appId \
            -v per_user=$PER_USER_RANGE '
          NR == 1 && NF == 3 && $1 == "PID" && $2 == "UID" { next }
          {
            if (NF < 3 || $1 !~ /^[0-9]+$/ || $1 < 1 || $1 > ${Int.MAX_VALUE} ||
                $2 !~ /^[0-9]+$/ || $2 > ${Int.MAX_VALUE}) exit 1
            seen=1
            if ((app_id >= 0 && $2 % per_user == app_id) ||
                $3 == pkg || index($3, pkg ":") == 1) print $1
          }
          END { if (!seen) exit 1 }
        '
    """.trimIndent()
}

class AndroidPackageStateReader(
    private val pm: PM,
    private val shell: RootShellGateway
) : PackageStateReader {
    override suspend fun installedUserIds(packageName: String): Set<Int> {
        val result = runQuery(rootPackageUsersQuery(packageName))
        result.requireSuccess("Inspect Android users for target package")
        return result.stdout.map { it.trim().toInt() }.toSet()
    }

    @Suppress("DEPRECATION")
    override suspend fun read(packageName: String, userId: Int): RootPackageState {
        val currentUserId = android.os.Process.myUid() / PER_USER_RANGE
        require(userId == currentUserId) {
            "Cross-user root mount package inspection is unsupported"
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }
        // Only a successful package listing can establish absence. A failed path
        // lookup can also mean that PackageManager is temporarily unavailable.
        val target = "--user $userId ${shellQuote(packageName)}"
        val packages = runQuery("pm list packages $target 2>/dev/null")
            .requireSuccess("Inspect installed packages").stdout
        if (!packages.listsPackage(packageName)) {
            return RootPackageState(packageName, userId, installed = false)
        }
        val primary = runQuery("pm path $target 2>/dev/null")
        val paths = (if (primary.isSuccess) primary else runQuery("cmd package path $target 2>/dev/null"))
            .requireSuccess("Inspect installed package paths").stdout
        val (basePath, splitPaths) = parseInstalledApkPaths(paths)
        // Do not parse the mounted base path as an archive fallback. It may be the patched payload,
        // while recovery needs the package identity registered by PackageManager.
        val info = pm.getPackageInfo(packageName, flags)
        val apkPaths = listOf(basePath) + splitPaths
        val hashes = runQuery(
            "sha256sum ${apkPaths.joinToString(" ", transform = ::shellQuote)} 2>/dev/null",
            HASH_TIMEOUT_SECONDS
        ).requireSuccess("Hash installed APK set").stdout.map { it.substringBefore(' ').trim() }
        check(hashes.size == apkPaths.size && hashes.all { it.matches(Regex("[0-9a-f]{64}")) }) {
            "Installed APK set could not be fully verified"
        }
        val baseHash = hashes.first()
        val disabledForUser = runQuery("pm list packages -d $target 2>/dev/null")
            .requireSuccess("Inspect disabled packages").stdout.listsPackage(packageName)
        val launcherForUser = runQuery(
            "cmd package resolve-activity --brief --user $userId " +
                "-a android.intent.action.MAIN -c android.intent.category.LAUNCHER " +
                shellQuote(packageName)
        )
        val launcher = launcherForUser.isSuccess && launcherForUser.stdout.any { line ->
            line.contains('/') && !line.contains("No activity", ignoreCase = true)
        }
        return RootPackageState(
            packageName = packageName,
            userId = userId,
            installed = true,
            versionName = info?.versionName,
            versionCode = info?.let { PackageInfoCompat.getLongVersionCode(it) },
            signerSha256 = info?.let { pm.getSignature(it) }?.toByteArray()?.sha256(),
            basePath = basePath,
            splitPaths = splitPaths,
            splitSha256 = splitPaths.zip(hashes.drop(1)).toMap(),
            baseSha256 = baseHash,
            enabled = !disabledForUser,
            launcherResolvable = launcher,
            systemApp = info?.let { pm.isSystemApp(it) } ?: isSystemPackage(packageName),
            sharedUserId = info?.sharedUserId
        )
    }

    private suspend fun isSystemPackage(packageName: String): Boolean {
        val result = runQuery(
            "dumpsys package ${shellQuote(packageName)} 2>/dev/null | " +
                "grep -m 1 -E '^[[:space:]]*(pkgFlags|flags)='"
        )
        return result.isSuccess && result.stdout.any { line ->
            SYSTEM_PACKAGE_FLAG.containsMatchIn(line)
        }
    }

    // Cache only the identity of immutable bytes, never a path or a mount decision.
    private val patchIdentities = android.util.LruCache<String, RootArtifactState>(16)

    override suspend fun inspectCommittedPatch(state: RootCommittedState): RootArtifactState {
        patchIdentities.get(state.patchedSha256)?.let { return it }
        val source = shellQuote(RootPaths.moduleApk(state.packageName))
        val copy = File.createTempFile("mount-identity-", ".apk", pm.application.cacheDir)
        try {
            // Manager owns the destination. Only the module read needs root privileges.
            runQuery(
                "[ -f $source ] && [ ! -L $source ] && cat $source > ${shellQuote(copy.absolutePath)}",
                HASH_TIMEOUT_SECONDS
            ).requireSuccess("Read committed patch for signer verification")
            val artifact = inspect(copy).copy(path = state.patchedPath)
            if (artifact.sha256 == state.patchedSha256) patchIdentities.put(artifact.sha256, artifact)
            return artifact
        } finally {
            copy.delete()
        }
    }

    override fun inspect(file: File): RootArtifactState {
        require(file.isFile) { "APK is missing: ${file.name}" }
        val manifest = ZipFile(file).use { zip ->
            val entry = requireNotNull(zip.getEntry("AndroidManifest.xml")) { "APK manifest is missing" }
            zip.getInputStream(entry).use(AndroidManifestBlock::load)
        }
        val splitName = manifest.split?.takeIf(String::isNotBlank)
        val manifestVersionCode = requireNotNull(manifest.versionCode) { "APK version code is missing" }
        val versionCodeMajor = manifest.manifestElement
            ?.searchAttribute("http://schemas.android.com/apk/res/android", "versionCodeMajor")?.data ?: 0
        val info = pm.getPackageInfo(file, includeSigning = true)
        require(info != null || splitName != null) { "Invalid base APK: ${file.name}" }
        val signer = info?.let { pm.getSignature(it) }?.toByteArray()?.sha256() ?: run {
            val verification = ApkVerifier.Builder(file).build().verify()
            require(verification.isVerified) { "Stock split signature could not be verified" }
            requireNotNull(verification.signerCertificates.singleOrNull()) {
                "Stock split must have one verified signer"
            }.encoded.sha256()
        }
        val splitRequiredValue = info?.applicationInfo?.metaData?.get("com.android.vending.splits.required")
        val splitRequired = splitRequiredValue == true ||
            splitRequiredValue?.toString()?.equals("true", ignoreCase = true) == true
        return RootArtifactState(
            path = file.absolutePath,
            packageName = info?.packageName ?: requireNotNull(manifest.packageName),
            versionName = (info?.versionName ?: manifest.versionName)?.takeIf(String::isNotBlank),
            versionCode = info?.let(PackageInfoCompat::getLongVersionCode)
                ?: ((versionCodeMajor.toLong() shl 32) or (manifestVersionCode.toLong() and 0xffffffffL)),
            signerSha256 = signer,
            sha256 = file.inputStream().use { input -> input.sha256() },
            topology = if (splitName == null && !splitRequired && info?.splitNames.isNullOrEmpty() &&
                info?.applicationInfo?.splitSourceDirs.isNullOrEmpty()
            ) {
                "SINGLE"
            } else {
                "SPLIT"
            },
            splitName = splitName
        )
    }

    override suspend fun waitForStable(
        expected: RootPackageState,
        consecutiveReads: Int
    ): RootPackageState = awaitStableRootPackageState(expected, consecutiveReads) {
        read(expected.packageName, expected.userId)
    }

    override suspend fun runningPids(packageName: String): List<Int> {
        val packageUid = pm.getApplicationInfo(packageName)?.uid?.takeIf { it >= 0 }
            ?: remainingPackageUid(packageName, installedUserIds(packageName)) { runQuery(it) }
        val result = runQuery(rootPackageProcessQuery(packageName, packageUid))
        result.requireSuccess("Inspect target package processes")
        return result.stdout.map { line ->
            checkNotNull(line.trim().toIntOrNull()?.takeIf { it > 0 }) { "Invalid process ID in target listing" }
        }.distinct()
    }

    override suspend fun waitUntilStopped(packageName: String, timeoutMs: Long): Boolean {
        return withTimeoutOrNull(timeoutMs) {
            while (runningPids(packageName).isNotEmpty()) delay(200)
            true
        } ?: false
    }

    private suspend fun runQuery(
        command: String,
        timeoutSeconds: Long = QUERY_TIMEOUT_SECONDS
    ): RootCommandResult = shell.runIsolatedBounded(
        command,
        timeoutSeconds,
        "Android package state query"
    )

    private fun ByteArray.sha256(): String =
        MessageDigest.getInstance("SHA-256").digest(this).toHex()

    private fun java.io.InputStream.sha256(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val count = read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
        return digest.digest().toHex()
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private companion object {
        const val QUERY_TIMEOUT_SECONDS = 30L
        const val HASH_TIMEOUT_SECONDS = 60L
        val SYSTEM_PACKAGE_FLAG = Regex("\\b(SYSTEM|UPDATED_SYSTEM_APP)\\b")
    }
}
