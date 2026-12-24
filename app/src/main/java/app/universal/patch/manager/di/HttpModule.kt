package app.universal.patch.manager.di

import app.universal.patch.manager.util.managerStorageContext

import android.content.Context
import app.universal.patch.manager.BuildConfig
import io.ktor.client.*
import io.ktor.client.engine.okhttp.*
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.UserAgent
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.serialization.kotlinx.json.*
import kotlinx.serialization.json.Json
import app.universal.patch.manager.network.service.GitLabBundleRedirects
import org.koin.core.qualifier.named
import okhttp3.Cache
import okhttp3.Dns
import okhttp3.Protocol
import org.koin.android.ext.koin.androidContext
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module
import java.net.Inet4Address
import java.net.InetAddress

val httpModule = module {
    fun provideHttpClient(context: Context, json: Json, privateBundles: Boolean = false) = HttpClient(OkHttp) {
        followRedirects = !privateBundles
        if (privateBundles) install(GitLabBundleRedirects)
        val fallbackUserAgent = "ReVanced-Manager/${BuildConfig.VERSION_CODE}"
        val systemUserAgent = System.getProperty("http.agent")
        if (systemUserAgent.isNullOrBlank()) {
            System.setProperty("http.agent", fallbackUserAgent)
        }
        engine {
            config {
                dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> {
                        val addresses = try {
                            Dns.SYSTEM.lookup(hostname)
                        } catch (denied: SecurityException) {
                            throw java.net.UnknownHostException(hostname).apply { initCause(denied) }
                        }
                        return if (hostname == "raw.githubusercontent.com") {
                            addresses.filterIsInstance<Inet4Address>()
                        } else {
                            addresses
                        }
                    }
                })
                // Force HTTP/1.1 to avoid intermittent HTTP/2 PROTOCOL_ERROR stream resets when
                // downloading patch bundles from GitHub-backed endpoints.
                protocols(listOf(Protocol.HTTP_1_1))
                if (!privateBundles) {
                    cache(Cache(context.managerStorageContext.cacheDir.resolve("cache").also { it.mkdirs() }, 1024 * 1024 * 100))
                }
                followRedirects(!privateBundles)
                followSslRedirects(!privateBundles)
            }
        }
        install(ContentNegotiation) {
            json(json)
        }
        install(HttpTimeout) {
            connectTimeoutMillis = 10_000
            socketTimeoutMillis = 60_000
            requestTimeoutMillis = 5 * 60_000
        }
        install(UserAgent) {
            agent = fallbackUserAgent
        }
    }

    fun provideJson() = Json {
        encodeDefaults = true
        isLenient = true
        ignoreUnknownKeys = true
    }

    single {
        provideHttpClient(androidContext(), get())
    }
    single(named("gitlab-bundle-client")) { provideHttpClient(androidContext(), get(), privateBundles = true) }
    singleOf(::provideJson)
}
