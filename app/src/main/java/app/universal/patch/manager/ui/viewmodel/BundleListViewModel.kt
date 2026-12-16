package app.universal.patch.manager.ui.viewmodel

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.universal.patch.manager.R
import app.universal.patch.manager.domain.bundles.PatchBundleSource
import app.universal.patch.manager.domain.bundles.RemotePatchBundle
import app.universal.patch.manager.domain.repository.ManualBundleDownload
import app.universal.patch.manager.domain.repository.PatchBundleRepository
import app.universal.patch.manager.util.mutableStateSetOf
import app.universal.patch.manager.util.toast
import app.universal.patch.manager.util.uiSafe
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.get

class BundleListViewModel : ViewModel(), KoinComponent {
    private val app: Application = get()
    private val patchBundleRepository: PatchBundleRepository = get()
    val patchCounts = patchBundleRepository.patchCountsFlow
    var isRefreshing by mutableStateOf(false)
        private set

    val sources = patchBundleRepository.sources.onEach { currentSources ->
        selectedSources.retainAll(currentSources.map(PatchBundleSource::uid).toSet())
    }
    val manualUpdateInfo = patchBundleRepository.manualUpdateInfo

    val selectedSources = mutableStateSetOf<Int>()

    fun refresh() {
        if (isRefreshing) return
        isRefreshing = true
        viewModelScope.launch {
            try {
                patchBundleRepository.updateCheck(showToast = true, userInitiated = true)
            } finally {
                isRefreshing = false
            }
        }
    }

    private suspend fun getSelectedSources() = patchBundleRepository.sources
        .first()
        .filter { it.uid in selectedSources }
        .also {
            selectedSources.clear()
        }

    fun handleEvent(event: Event) {
        when (event) {
            Event.CANCEL -> selectedSources.clear()
            Event.DELETE_SELECTED -> viewModelScope.launch {
                patchBundleRepository.remove(*getSelectedSources().toTypedArray())
            }

            Event.UPDATE_SELECTED -> viewModelScope.launch {
                requestDownload(getSelectedSources().filterIsInstance<RemotePatchBundle>())
            }
            Event.DISABLE_SELECTED -> viewModelScope.launch {
                val targets = getSelectedSources()
                if (targets.isEmpty()) return@launch

                val disabledTargets = targets.filter { it.enabled }
                val enabledTargets = targets.filterNot { it.enabled }
                patchBundleRepository.disable(*targets.toTypedArray())
                if (disabledTargets.isNotEmpty()) showDisabledToast(disabledTargets)
                if (enabledTargets.isNotEmpty()) showEnabledToast(enabledTargets)
            }
        }
    }

    fun delete(src: PatchBundleSource) =
        viewModelScope.launch {
            selectedSources.remove(src.uid)
            patchBundleRepository.remove(src)
        }

    var pendingMeteredDownload: (() -> Unit)? by mutableStateOf(null)
        private set
    private var versionCheck: Job? = null

    fun dismissMeteredDownload() { pendingMeteredDownload = null }

    fun update(src: PatchBundleSource) {
        if (src is RemotePatchBundle) requestDownload(listOf(src))
    }

    fun forceUpdate(src: PatchBundleSource) {
        if (src is RemotePatchBundle) requestDownload(listOf(src), force = true)
    }

    private fun requestDownload(sources: List<RemotePatchBundle>, force: Boolean = false) {
        if (sources.isEmpty()) return
        versionCheck?.cancel()
        dismissMeteredDownload()
        versionCheck = viewModelScope.launch {
            uiSafe(app, R.string.failed_to_check_updates, "Could not check bundle versions") {
                val plan = patchBundleRepository.planSelectedDownloads(sources, force)
                ensureActive()
                when (plan) {
                    ManualBundleDownload.Offline -> app.toast(app.getString(R.string.bundle_update_offline))
                    ManualBundleDownload.UpToDate -> app.toast(app.getString(R.string.patches_update_unavailable))
                    is ManualBundleDownload.Confirm -> {
                        if (plan.unchecked.isNotEmpty()) app.toast(app.getString(
                            R.string.failed_to_check_updates, plan.unchecked.joinToString { it.displayTitle }
                        ))
                        pendingMeteredDownload = { download(plan.targets, force, confirmed = true) }
                    }
                    is ManualBundleDownload.Download -> download(plan.targets, force, confirmed = false)
                }
            }
        }
    }

    private fun download(sources: List<RemotePatchBundle>, force: Boolean, confirmed: Boolean) {
        viewModelScope.launch { patchBundleRepository.updateSelectedBundles(sources, force, confirmed) }
    }

    fun disable(src: PatchBundleSource) =
        viewModelScope.launch {
            patchBundleRepository.disable(src)
            if (src.enabled) {
                showDisabledToast(listOf(src))
            } else {
                showEnabledToast(listOf(src))
            }
        }

    fun reorder(order: List<Int>) = viewModelScope.launch {
        patchBundleRepository.reorderBundles(order)
    }

    private fun showDisabledToast(targets: List<PatchBundleSource>) {
        app.toast(
            app.resources.getQuantityString(
                R.plurals.patch_bundle_disabled_toast_quantity,
                targets.size,
                targets.size
            )
        )
    }

    private fun showEnabledToast(targets: List<PatchBundleSource>) {
        app.toast(
            app.resources.getQuantityString(
                R.plurals.patch_bundle_enabled_toast_quantity,
                targets.size,
                targets.size
            )
        )
    }

    enum class Event {
        DELETE_SELECTED,
        UPDATE_SELECTED,
        DISABLE_SELECTED,
        CANCEL,
    }
}
