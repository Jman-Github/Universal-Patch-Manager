package app.universal.patch.manager.util

import android.content.Context
import android.os.Build
import android.view.LayoutInflater
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import app.universal.patch.manager.ManagerApplication
import app.universal.patch.manager.R

internal fun Context.managerToastIcon(): ManagerAppIcon? {
    // Android rejects app-rendered toast views from a background app on API 30+.
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !AppForeground.isResumed) return null
    return (applicationContext as? ManagerApplication)?.appIcons?.selected?.value
        ?.takeUnless { it == ManagerAppIcon.DEFAULT }
}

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
        setMargin(0.04f, 0f)
    }
}
