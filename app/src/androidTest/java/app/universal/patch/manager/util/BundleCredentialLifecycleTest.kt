package app.universal.patch.manager.util

import android.app.Notification
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import app.universal.patch.manager.domain.manager.GitLabBundleToken
import app.universal.patch.manager.receiver.BundleUpdateNotificationDismissReceiver.Companion.EXTRA_DISMISSAL_MARKERS
import app.universal.patch.manager.network.service.BundleHttp
import app.universal.patch.manager.network.service.GitLabBundleRedirects
import app.universal.patch.manager.network.service.HttpService
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class BundleCredentialLifecycleTest {
    @Test fun accountChangesKeepOnlyThePublicRowsAfterPartialInstallation() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val posted = Notification.Builder(context, "fixture")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setStyle(Notification.InboxStyle().addLine("Updates").addLine("Installed").addLine("Private").addLine("Public"))
            .addExtras(Bundle().apply {
                putManualBundleRows(linkedMapOf(7 to null, 3 to "first", 9 to null))
                putStringArray(EXTRA_DISMISSAL_MARKERS, arrayOf("7:2", "3:2", "9:2"))
            }).build()
        val remaining = requireNotNull(posted.withoutUpdatedBundles(context, setOf(7)))
        assertSame(remaining, remaining.withoutStaleBundles(context, "first"))
        for (active in listOf(null, "second")) {
            val notice = requireNotNull(remaining.withoutStaleBundles(context, active))
            assertEquals(listOf(9), notice.extras.getIntArray(EXTRA_MANUAL_BUNDLE_UIDS)?.toList())
            assertEquals(listOf("9:2"), notice.extras.getStringArray(EXTRA_DISMISSAL_MARKERS)?.toList())
            assertEquals(listOf("Public"), notice.extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.drop(1))
            assertSame(notice, notice.withoutStaleBundles(context, null))
            val privateOnly = requireNotNull(remaining.withoutUpdatedBundles(context, setOf(9)))
            assertNull(privateOnly.withoutStaleBundles(context, active))
        }
    }

    @Test fun credentialChangeStopsRateLimitedRequestsBeforeRetry() = runBlocking {
        val origin = "https://git.example"
        val original = GitLabBundleToken(origin, "fixture")
        for (next in listOf(original, null, GitLabBundleToken(origin, "fixture"))) {
            val active = AtomicReference<GitLabBundleToken?>(original)
            val attempts = AtomicInteger()
            HttpClient(OkHttp) {
                followRedirects = false
                install(GitLabBundleRedirects)
                engine { addInterceptor { chain ->
                    val request = chain.request()
                    val first = attempts.incrementAndGet() == 1
                    check(request.header("Authorization") != null)
                    if (first) active.set(next)
                    Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                        .code(if (first) 429 else 200).message("fixture").header("Retry-After", "0")
                        .body("{}".toResponseBody()).build()
                } }
            }.use { client ->
                val service = HttpService(Json, client)
                val http = BundleHttp(service, service) { active.get() }
                val result = runCatching { http.requestManifest("$origin/team/project/-/raw/main/index.json") }
                assertEquals(if (next === original) 2 else 1, attempts.get())
                assertEquals(next === original, result.isSuccess)
            }
        }
    }
}
