package app.universal.patch.manager.ui.screen

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import app.universal.patch.manager.R
import app.universal.patch.manager.ui.component.ConfirmDialog
import app.universal.patch.manager.ui.component.ExportSavedApkFileNameDialog
import app.universal.patch.manager.util.toast
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

@Composable
internal fun KeystoreExportFileNameDialog(
    directory: Path,
    initialName: String,
    onDismiss: () -> Unit,
    onSave: (Path, Boolean) -> Unit
) {
    val context = LocalContext.current
    var fileName by remember(directory, initialName) { mutableStateOf(initialName) }
    var pendingReplacement by remember(directory, initialName) { mutableStateOf<Path?>(null) }
    val replacement = pendingReplacement
    if (replacement == null) {
        ExportSavedApkFileNameDialog(
            initialName = fileName,
            onDismiss = onDismiss,
            onConfirm = { name ->
                val namePath = runCatching { directory.fileSystem.getPath(name) }.getOrNull()
                if (namePath?.fileName?.toString() != name || name == "." || name == "..") {
                    context.toast(context.getString(R.string.tools_keystore_invalid_file_name))
                    return@ExportSavedApkFileNameDialog
                }
                fileName = name
                val target = directory.resolve(name)
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                    pendingReplacement = target
                } else {
                    onSave(target, false)
                }
            }
        )
    } else {
        ConfirmDialog(
            title = stringResource(R.string.export_overwrite_title),
            description = stringResource(R.string.export_overwrite_description, fileName),
            icon = Icons.Outlined.WarningAmber,
            onDismiss = { pendingReplacement = null },
            onConfirm = { onSave(replacement, true) }
        )
    }
}

internal fun writeKeystoreExportFile(target: Path, bytes: ByteArray, replaceExisting: Boolean) {
    if (!replaceExisting) {
        Files.write(target, bytes, StandardOpenOption.CREATE_NEW)
        return
    }

    val staging = Files.createTempFile(target.toAbsolutePath().parent, ".keystore-", ".tmp")
    try {
        Files.write(staging, bytes)
        Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(staging)
    }
}