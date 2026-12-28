package io.legado.app.ui.book.read

import androidx.test.platform.app.InstrumentationRegistry
import io.legado.app.constant.PreferKey
import io.legado.app.data.entities.Book
import io.legado.app.help.EnhancedProgressSync
import io.legado.app.utils.defaultSharedPreferences
import java.util.UUID

/** Only exercise the local pending marker. No server is configured or authenticated. */
internal fun withReaderProgressMarker(book: Book, action: () -> Unit) {
    val prefs = InstrumentationRegistry.getInstrumentation().targetContext.defaultSharedPreferences
    val saved = listOf(PreferKey.webDavUrl, PreferKey.webDavAccount, PreferKey.webDavPassword,
        PreferKey.syncBookProgress, PreferKey.syncBookProgressPlus).associateWith { prefs.all[it] }
    try {
        check(prefs.edit().putString(PreferKey.webDavUrl, "http://127.0.0.1:1/")
            .putString(PreferKey.webDavAccount, UUID.randomUUID().toString())
            .putString(PreferKey.webDavPassword, "local-fixture")
            .putBoolean(PreferKey.syncBookProgress, true)
            .putBoolean(PreferKey.syncBookProgressPlus, true).commit())
        action()
    } finally {
        EnhancedProgressSync.shared.accepted(book)
        val editor = prefs.edit()
        saved.forEach { (key, value) ->
            when (value) {
                null -> editor.remove(key)
                is String -> editor.putString(key, value)
                is Boolean -> editor.putBoolean(key, value)
            }
        }
        check(editor.commit())
    }
}
