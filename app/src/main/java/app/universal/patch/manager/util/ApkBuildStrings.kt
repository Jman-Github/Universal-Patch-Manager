package app.universal.patch.manager.util

import android.content.Context
import app.universal.patch.manager.R

internal fun Context.apkBuildLabel(formFactor: String?): String? {
    val label = when (formFactor) {
        "MOBILE" -> R.string.patch_form_factor_phone
        "TV" -> R.string.patch_form_factor_tv
        "WEARABLE" -> R.string.patch_form_factor_wearable
        "AUTOMOTIVE" -> R.string.patch_form_factor_automotive
        else -> return null
    }
    return getString(label)
}

internal fun Context.noPatchesForBuild(formFactor: String?): String? =
    apkBuildLabel(formFactor)?.let { getString(R.string.patch_selection_no_patches_for_build, it) }
