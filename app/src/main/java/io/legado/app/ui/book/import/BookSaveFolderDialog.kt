package io.legado.app.ui.book.import

import android.content.Context
import android.net.Uri
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import io.legado.app.R
import io.legado.app.help.config.AppConfig
import io.legado.app.ui.file.HandleFileContract
import java.io.File

internal fun Context.showBookSaveFolderDialog(
    @StringRes titleRes: Int,
    onDefaultOrCancel: (Uri?) -> Unit = {},
    launchPicker: (HandleFileContract.HandleFileParam.() -> Unit) -> Unit,
) {
    val current = AppConfig.defaultBookTreeUri
    val hint = getString(R.string.shared_local_books_storage)
    AlertDialog.Builder(this)
        .setTitle(titleRes)
        .setMessage(if (current.isNullOrBlank()) hint else "$hint\n\n$current")
        .setPositiveButton(R.string.select_folder) { _, _ ->
            launchPicker {
                title = getString(titleRes)
                mode = HandleFileContract.DIR_SYS
            }
        }
        .setNegativeButton(R.string.shared_local_books_private) { _, _ ->
            val directory = Uri.fromFile(File(filesDir, "books"))
            AppConfig.defaultBookTreeUri = directory.toString()
            onDefaultOrCancel(directory)
        }
        .setOnCancelListener { onDefaultOrCancel(null) }
        .show()
}
