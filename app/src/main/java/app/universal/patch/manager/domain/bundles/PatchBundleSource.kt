package app.universal.patch.manager.domain.bundles

import androidx.compose.runtime.Stable
import app.universal.patch.manager.data.redux.ActionContext
import app.universal.patch.manager.patcher.patch.PatchBundle
import app.universal.patch.manager.patcher.patch.ReseamBundleFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.jar.JarFile

/**
 * A [PatchBundle] source.
 */
@Stable
sealed class PatchBundleSource(
    val name: String,
    val uid: Int,
    val displayName: String?,
    val createdAt: Long?,
    val updatedAt: Long?,
    error: Throwable?,
    protected val directory: File,
    val enabled: Boolean
) {
    internal val bundleDirectory: File get() = directory
    protected val patchesFile = directory.resolve(ARCHIVE_FILE_NAME)
    internal val patchesJarFile: File get() = patchesFile

    val state = runCatching {
        when {
            error != null -> State.Failed(error)
            !hasInstalled() -> State.Missing
            else -> State.Available(PatchBundle(patchesFile.absolutePath))
        }
    }.getOrElse { throwable ->
        State.Failed(throwable)
    }

    val patchBundle get() = (state as? State.Available)?.bundle
    val version get() = patchBundle?.manifestAttributes?.version
        ?: if (ReseamBundleFormat.isBundle(patchesFile)) (this as? RemotePatchBundle)?.installedVersionSignature else null
    val isNameOutOfDate get() = patchBundle?.manifestAttributes?.name?.let { it != name } == true
    val error get() = (state as? State.Failed)?.throwable
    val displayTitle get() = displayName?.takeUnless { it.isBlank() } ?: name

    suspend fun ActionContext.deleteLocalFile() = withContext(Dispatchers.IO) {
        synchronized(publishLock) {
            patchesFile.delete().also { if (it) installedGitLabReleaseFile.delete() }
        }
    }

    abstract fun copy(
        error: Throwable? = this.error,
        name: String = this.name,
        displayName: String? = this.displayName,
        createdAt: Long? = this.createdAt,
        updatedAt: Long? = this.updatedAt,
        enabled: Boolean = this.enabled
    ): PatchBundleSource

    protected fun hasInstalled() = patchesFile.exists()

    protected fun stagingFile(): File {
        directory.mkdirs()
        // A download cut short by the process dying leaves its staging file behind
        val staleBefore = System.currentTimeMillis() - STALE_STAGING_MS
        directory.listFiles { file ->
            file.name.startsWith(STAGING_PREFIX) && file.name.endsWith(".tmp") && file.lastModified() < staleBefore
        }?.forEach { runCatching { it.delete() } }
        return File.createTempFile(STAGING_PREFIX, ".tmp", directory)
    }

    protected fun <T> withPublicationLock(block: () -> T): T = synchronized(publishLock, block)

    protected val signingPin get() = directory.resolve(SIGNING_PIN_FILE)
    protected val installedRepositoryKey get() = directory.resolve("installed-repository.sha256")
    internal val installedGitLabReleaseFile get() = directory.resolve("installed-gitlab-release")

    /**
     * Lets the next bundle published here choose the signer it is pinned to, for a source the
     * user pointed at another link. The bundle installed from the old link proves nothing about it.
     */
    internal fun resetTrustedSigner() = synchronized(publishLock) {
        directory.mkdirs()
        signingPin.writeText("")
    }

    protected fun requireBundleDex(file: File, description: String) {
        JarFile(file).use { jar ->
            val entries = jar.entries()
            var hasDexEntry = false
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (entry.isDirectory || !entry.name.endsWith(".dex", ignoreCase = true)) continue
                hasDexEntry = true
                if (entry.size <= 0L) {
                    throw IOException("$description contains empty dex entries")
                }
            }
            if (!hasDexEntry) {
                throw IOException("$description is missing dex entries")
            }
        }
    }

    protected fun publishBundle(candidate: File, gitLabRelease: String? = null) {
        java.util.zip.ZipFile(candidate).use { archive ->
            if (!archive.entries().hasMoreElements()) throw IOException("Empty patch bundle archive")
        }
        val signer = PatchBundleSignature.verify(candidate)
        synchronized(publishLock) {
            val pin = signingPin
            // A blank pin was reset by resetTrustedSigner, which trusts whatever comes next
            val pinned = pin.takeIf { it.exists() }?.readText()?.trim()
            val expected = when {
                pinned != null -> pinned.ifEmpty { null }
                // Installed before signers were pinned. One that fails its own check vouches for nothing
                patchesFile.isFile -> try {
                    PatchBundleSignature.verify(patchesFile)
                } catch (_: Exception) {
                    null
                }
                else -> null
            }
            if (expected != null && signer != expected) {
                val expectedKey = PatchBundleSignature.fingerprint(expected)
                throw SecurityException("Patch bundle signer changed for $displayTitle (expected $expectedKey)")
            }
            if (!candidate.setReadOnly()) throw IOException("Could not protect the patch bundle")
            // A new archive must never inherit a format exception from a previous endpoint edit.
            java.nio.file.Files.deleteIfExists(installedRepositoryKey.toPath())
            // Even a same-tag replacement may no longer have a verified release page.
            java.nio.file.Files.deleteIfExists(installedGitLabReleaseFile.toPath())
            java.nio.file.Files.move(candidate.toPath(), patchesFile.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            if (signer != null && signer != pinned) writeSidecar(pin, signer)
            if (gitLabRelease != null) {
                try {
                    writeSidecar(installedGitLabReleaseFile, gitLabRelease)
                } catch (_: IOException) {
                    // An optional browser link must not turn a published bundle into a failed update.
                }
            }
        }
    }

    private fun writeSidecar(file: File, value: String) {
        val temporary = File.createTempFile(STAGING_PREFIX, ".tmp", directory)
        try {
            temporary.writeText(value)
            java.nio.file.Files.move(temporary.toPath(), file.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temporary.delete()
        }
    }

    sealed interface State {
        data object Missing : State
        data class Failed(val throwable: Throwable) : State
        data class Available(val bundle: PatchBundle) : State
    }

    companion object Extensions {
        internal const val ARCHIVE_FILE_NAME = "patches.jar"
        private val publishLock = Any()
        private const val SIGNING_PIN_FILE = "morphe-signing.key"
        private const val STAGING_PREFIX = "bundle-"
        private const val STALE_STAGING_MS = 24L * 60 * 60 * 1000
        val PatchBundleSource.asRemoteOrNull inline get() = this as? RemotePatchBundle
        val PatchBundleSource.actualName inline get() = name
    }
}
