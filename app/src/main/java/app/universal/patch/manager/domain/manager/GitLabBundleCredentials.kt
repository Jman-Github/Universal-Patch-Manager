package app.universal.patch.manager.domain.manager

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import app.universal.patch.manager.network.service.gitLabOrigin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen
import java.io.File
import java.io.IOException
import java.util.UUID

private const val GITLAB_BUNDLE_STORE = "gitlab-bundles.preferences_pb"

// DataStore can create a sidecar after cleanup has already computed its exclusions.
internal fun gitLabBundleCredentialFiles(directory: File): List<File> =
    listOf("", ".tmp", ".lock", ".version").map { directory.resolve(GITLAB_BUNDLE_STORE + it) }

// A failed lookup must not select the public cache or expose the storage error in the UI.
internal class GitLabCredentialReadException : IOException("Could not read GitLab bundle settings.")

internal fun interface GitLabTokenProvider {
    suspend fun current(): GitLabBundleToken?
}

// A one-shot read gets null immediately. Long-lived collectors must see the first value
// after recovery, even when it is also null, so deduplicate within each subscription.
internal fun Flow<String?>.observeGitLabSetting(): Flow<String?> =
    distinctUntilChanged().retryWhen { error, attempt ->
        if (error !is IOException) return@retryWhen false
        emit(null)
        delay(1_000L shl attempt.coerceAtMost(5).toInt())
        true
    }

/** Device-local credentials: excluded from Android backups, settings exports and debug snapshots. */
internal class GitLabBundleCredentials(context: Context) : GitLabTokenProvider {
    private val store = PreferenceDataStoreFactory.create {
        context.noBackupFilesDir.resolve(GITLAB_BUNDLE_STORE)
    }
    private val hostKey = stringPreferencesKey("origin")
    private val tokenKey = stringPreferencesKey("token")
    private val generationKey = stringPreferencesKey("generation")
    val configuredOrigin = store.data.map { it[hostKey] }.observeGitLabSetting()
    val generation = store.data.map { values ->
        if (values[hostKey] == null || values[tokenKey] == null) null else values[generationKey] ?: "legacy"
    }.observeGitLabSetting()

    override suspend fun current(): GitLabBundleToken? {
        val values = try {
            store.data.first()
        } catch (_: IOException) {
            throw GitLabCredentialReadException()
        }
        return GitLabBundleToken(
            values[hostKey] ?: return null,
            values[tokenKey] ?: return null,
            values[generationKey] ?: "legacy"
        )
    }

    suspend fun set(origin: String, token: String) {
        val normalized = requireNotNull(gitLabOrigin(origin)) { "Invalid GitLab origin" }
        require(validGitLabToken(token)) { "Invalid GitLab token" }
        store.edit {
            it[hostKey] = normalized
            it[tokenKey] = token.trim()
            // Change the cache scope in the same transaction, even for a same-origin replacement.
            it[generationKey] = UUID.randomUUID().toString()
        }
    }

    suspend fun clear() { store.edit { it.clear() } }
}

/** Deliberately not a data class: a token must not be included in a generated toString. */
internal class GitLabBundleToken(
    val origin: String,
    val value: String,
    val generation: String = UUID.randomUUID().toString()
)

internal fun validGitLabToken(input: String) = input.trim().let { token ->
    token.isNotEmpty() && token.all { it.code in 33..126 }
}
