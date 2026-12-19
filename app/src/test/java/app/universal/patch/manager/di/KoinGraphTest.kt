/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-manager
 */

package app.universal.patch.manager.di

import app.universal.patch.manager.domain.bundles.BundleDiscoveryState
import app.universal.patch.manager.domain.bundles.BundleDiscoveryStateStore
import android.app.Application
import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.work.WorkerParameters
import app.universal.patch.manager.ui.model.navigation.SelectedApplicationInfo
import app.universal.patch.manager.ui.model.navigation.Patcher
import app.universal.patch.manager.ui.viewmodel.PatchesSelectorViewModel
import app.universal.patch.manager.ui.viewmodel.SelectedAppInfoViewModel
import app.universal.patch.manager.ui.viewmodel.InstalledAppInfoViewModel
import app.universal.patch.manager.ui.viewmodel.UpdateViewModel
import app.universal.patch.manager.ui.viewmodel.PatcherViewModel
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.HttpClientEngine
import kotlinx.serialization.json.JsonConfiguration
import kotlinx.serialization.modules.SerializersModule
import okhttp3.OkHttpClient
import org.koin.core.annotation.KoinExperimentalAPI
import org.koin.dsl.module
import org.koin.test.verify.definition
import org.koin.test.verify.injectedParameters
import org.koin.test.verify.verify
import kotlin.test.Test

/**
 * Every definition the app starts can be built: each constructor parameter has a definition, or
 * is handed in where the object is created. A gap here compiles fine and fails only at runtime,
 * on the screen that first asks for the object.
 */
@OptIn(KoinExperimentalAPI::class)
class KoinGraphTest {
    @Test
    fun `every definition can be built`() {
        module {
            includes(
                httpModule,
                preferencesModule,
                repositoryModule,
                serviceModule,
                managerModule,
                workerModule,
                viewModelModule,
                rootModule, ackpineModule, databaseModule
            )
        }.verify(
            extraTypes = listOf(
                // Provided by androidContext() when the app starts
                Application::class,
                Context::class,
                // Handed to each worker by WorkManager, and to each view model by koinViewModel
                WorkerParameters::class,
                SavedStateHandle::class,
                // Parameters of library constructors the definitions call with values of their own
                HttpClientEngine::class,
                HttpClientConfig::class,
                OkHttpClient.Builder::class,
                JsonConfiguration::class,
                SerializersModule::class,
                android.content.pm.PackageInstaller::class
            ),
            // What the places creating these hand in with parametersOf
            injections = injectedParameters(
                // RepositoryModule decodes the initial state and constructs the persistence callback.
                definition<BundleDiscoveryStateStore>(BundleDiscoveryState::class, Function2::class),
                definition<PatchesSelectorViewModel>(SelectedApplicationInfo.PatchesSelector.ViewModelParams::class),
                definition<SelectedAppInfoViewModel>(SelectedApplicationInfo.ViewModelParams::class),
                definition<UpdateViewModel>(Boolean::class),
                definition<PatcherViewModel>(Patcher.ViewModelParams::class),
                definition<InstalledAppInfoViewModel>(InstalledAppInfoViewModel.Request::class)
            )
        )
    }
}
