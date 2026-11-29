package app.universal.patch.manager.di

import app.universal.patch.manager.network.service.HttpService
import app.universal.patch.manager.util.DownloadProgressNotifier
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module

val serviceModule = module {
    single {
        val network = get<app.universal.patch.manager.data.platform.NetworkInfo>()
        HttpService(get(), get(), isOnline = network::isConnected)
    }
    singleOf(::DownloadProgressNotifier)
}