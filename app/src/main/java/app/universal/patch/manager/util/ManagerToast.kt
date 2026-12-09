package app.universal.patch.manager.util

import android.content.Context
import android.os.Build
import android.view.Gravity
import android.view.LayoutInflater
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import app.universal.patch.manager.ManagerApplication
import app.universal.patch.manager.R

internal fun Context.managerToastIcon(): ManagerAppIcon? {
    // Android rejects app-rendered toast views from a background app on API 30+.
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !AppForeground.isResumed) return null
    return selectedCustomToastIcon()
}

private fun Context.selectedCustomToastIcon(): ManagerAppIcon? =
    (applicationContext as? ManagerApplication)?.appIcons?.selected?.value
        ?.takeUnless { it == ManagerAppIcon.DEFAULT }

// A null appearance suppresses this tick; an appearance with no icon requests a native toast.
internal data class ToastAppearance(val icon: ManagerAppIcon?)

internal fun installProgressToastAppearance(
    icon: ManagerAppIcon?, sdk: Int, resumed: Boolean, focused: Boolean
): ToastAppearance? = if (icon != null && sdk >= Build.VERSION_CODES.R && !(resumed && focused)) {
    null
} else ToastAppearance(icon)

internal fun Context.currentInstallProgressToastAppearance() = installProgressToastAppearance(
    selectedCustomToastIcon(), Build.VERSION.SDK_INT, AppForeground.isResumed, AppForeground.isFocused
)

internal fun Context.showInstallProgressToast(message: CharSequence): Toast? =
    currentInstallProgressToastAppearance()?.let { createManagerToast(message, Toast.LENGTH_SHORT, it.icon).apply { show() } }

@Suppress("DEPRECATION")
internal fun Context.createManagerToast(
    message: CharSequence,
    duration: Int,
    icon: ManagerAppIcon? = managerToastIcon()
): Toast {
    if (icon == null) return Toast.makeText(this, message, duration)

    val content = LayoutInflater.from(this).inflate(R.layout.manager_toast, null)
    content.findViewById<ImageView>(R.id.manager_toast_icon).setImageResource(icon.icon)
    content.findViewById<TextView>(android.R.id.message).text = message
    return Toast(this).apply {
        view = content
        this.duration = duration
        setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, 0,
            maxOf(yOffset, resources.getDimensionPixelOffset(R.dimen.manager_toast_bottom_offset)))
    }
}
