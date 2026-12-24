package app.universal.patch.manager.di

import app.universal.patch.manager.data.platform.Filesystem
import app.universal.patch.manager.data.platform.NetworkInfo
import app.universal.patch.manager.domain.lsposed.LsposedRepository
import app.universal.patch.manager.domain.batch.BatchApkDownloader
import app.universal.patch.manager.domain.batch.BatchExecutionGate
import app.universal.patch.manager.domain.batch.BatchPatchCoordinator
import app.universal.patch.manager.domain.batch.BatchPlanResolver
import app.universal.patch.manager.domain.batch.ManualBatchPatchQueue
import app.universal.patch.manager.domain.repository.*
import app.universal.patch.manager.domain.storage.RepatchSourceCleanup
import app.universal.patch.manager.domain.worker.BundleUpdateWebSocketCoordinator
import app.universal.patch.manager.domain.worker.WorkerRepository
import app.universal.patch.manager.domain.manager.PreferencesManager
import app.universal.patch.manager.domain.bundles.BundleDiscoveryState
import app.universal.patch.manager.domain.bundles.BundleDiscoveryStateStore
import app.universal.patch.manager.domain.bundles.BundleIconRepository
import app.universal.patch.manager.domain.bundles.BundleReleasePageRepository
import app.universal.patch.manager.domain.bundles.GitLabBundleIcons
import app.universal.patch.manager.network.api.AndroidCatalogEnvironment
import app.universal.patch.manager.network.api.CatalogEnvironment
import app.universal.patch.manager.network.api.ExternalBundlesApi
import app.universal.patch.manager.network.api.UpmAPI
import org.koin.core.module.dsl.createdAtStart
import org.koin.core.module.dsl.factoryOf
import org.koin.core.module.dsl.singleOf
import org.koin.core.qualifier.named
import org.koin.dsl.bind
import org.koin.dsl.module

val repositoryModule = module {
    single { AppNameRepository(get(), get(), get()) }
    singleOf(::AndroidCatalogEnvironment) bind CatalogEnvironment::class
    singleOf(::ExternalBundlesApi)
    single {
        val preference = get<PreferencesManager>().patchBundleDiscoveryState
        BundleDiscoveryStateStore(
            initial = BundleDiscoveryState.decode(preference.getBlocking()),
            persist = { preference.update(it.encode()) },
            onWriteError = { android.util.Log.w("BundleDiscovery", "Could not save browsing preferences", it) }
        )
    }
    single { GitLabBundleIcons(get(), get(named("gitlab-bundle-client")), get()) }
    singleOf(::BundleIconRepository)
    singleOf(::BundleReleasePageRepository)
    singleOf(::UpmAPI)
    singleOf(::Filesystem) {
        createdAtStart()
    }
    singleOf(::NetworkInfo)
    singleOf(::PatchSelectionRepository)
    singleOf(::PatchOptionInputManager) {
        createdAtStart()
    }
    singleOf(::PatchOptionsRepository)
    singleOf(::PatchProfileRepository)
    singleOf(::PatchBundleRepository) {
        // It is best to load patch bundles ASAP
        createdAtStart()
    }
    singleOf(::BundleUpdateWebSocketCoordinator) {
        createdAtStart()
    }
    singleOf(::AnnouncementRepository)
    singleOf(::DownloaderPluginRepository)
    singleOf(::RuntimeCatalogRepository)
    singleOf(::PatcherRuntimePluginRepository)
    singleOf(::WorkerRepository)
    singleOf(::DownloadedAppRepository)
    singleOf(::InstalledAppRepository)
    singleOf(::AppEntryArchive)
    singleOf(::RepatchSourceCleanup)
    single { ManualBatchPatchQueue(get(), get()) }
    singleOf(::BatchPlanResolver)
    singleOf(::BatchExecutionGate)
    factoryOf(::BatchApkDownloader)
    factoryOf(::BatchPatchCoordinator)
    singleOf(::LsposedRepository)
}
