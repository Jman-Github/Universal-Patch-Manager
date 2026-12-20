package app.universal.patch.manager.di

import app.universal.patch.manager.data.platform.NetworkInfo
import app.universal.patch.manager.domain.manager.GitLabBundleCredentials
import app.universal.patch.manager.domain.manager.GitLabTokenProvider
import app.universal.patch.manager.network.service.BundleHttp
import app.universal.patch.manager.network.service.HttpService
import org.koin.core.qualifier.named
import app.universal.patch.manager.util.DownloadProgressNotifier
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module
import org.koin.dsl.bind

val serviceModule = module {
    single {
        val network = get<app.universal.patch.manager.data.platform.NetworkInfo>()
        HttpService(get(), get(), isOnline = network::isConnected,
            guardedClient = get(named("gitlab-bundle-client")))
    }
    singleOf(::GitLabBundleCredentials) bind GitLabTokenProvider::class
    single {
        val guarded = get<io.ktor.client.HttpClient>(named("gitlab-bundle-client"))
        val privateHttp = HttpService(get(), guarded, guardedClient = guarded,
            isOnline = get<NetworkInfo>()::isConnected, downloadWarning = { _, _ -> })
        BundleHttp(get(), privateHttp, get())
    }
    singleOf(::DownloadProgressNotifier)
}