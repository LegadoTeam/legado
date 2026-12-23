package io.legado.app.ui.association

import io.legado.app.constant.PreferKey
import io.legado.app.help.config.AppConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ImportGroupMemoryAndRestoreDialogTest {

    @Test
    fun `book source and rss source each have independent remembered group keys`() {
        val types = AppConfig.ImportGroupType.entries
        assertEquals(2, types.size)
        assertEquals(2, types.map { it.groupKey }.toSet().size)
        assertEquals(2, types.map { it.addKey }.toSet().size)
        assertEquals(PreferKey.importLastGroupBookSource, AppConfig.ImportGroupType.BOOK_SOURCE.groupKey)
        assertEquals(PreferKey.importLastGroupRssSource, AppConfig.ImportGroupType.RSS_SOURCE.groupKey)
        assertNotEquals(
            AppConfig.ImportGroupType.BOOK_SOURCE.groupKey,
            AppConfig.ImportGroupType.RSS_SOURCE.groupKey,
        )
    }

    @Test
    fun `import dialogs read and write their own group type`() {
        val bookVm = projectFile("src/main/java/io/legado/app/ui/association/ImportBookSourceViewModel.kt")
        val rssVm = projectFile("src/main/java/io/legado/app/ui/association/ImportRssSourceViewModel.kt")
        val bookDialog = projectFile("src/main/java/io/legado/app/ui/association/ImportBookSourceDialog.kt")
        val rssDialog = projectFile("src/main/java/io/legado/app/ui/association/ImportRssSourceDialog.kt")

        assertTrue(bookVm.contains("ImportGroupType.BOOK_SOURCE"))
        assertTrue(rssVm.contains("ImportGroupType.RSS_SOURCE"))
        assertTrue(bookDialog.contains("ImportGroupType.BOOK_SOURCE"))
        assertTrue(rssDialog.contains("ImportGroupType.RSS_SOURCE"))
        assertTrue(!bookDialog.contains("ImportGroupType.RSS_SOURCE"))
        assertTrue(!rssDialog.contains("ImportGroupType.BOOK_SOURCE"))
    }

    @Test
    fun `legacy group memory is migrated once before reading per-type keys`() {
        val appConfig = projectFile("src/main/java/io/legado/app/help/config/AppConfig.kt")
        val bookVm = projectFile("src/main/java/io/legado/app/ui/association/ImportBookSourceViewModel.kt")
        val rssVm = projectFile("src/main/java/io/legado/app/ui/association/ImportRssSourceViewModel.kt")
        assertTrue(appConfig.contains("fun migrateImportLastGroups()"))
        assertTrue(appConfig.contains("removePref(PreferKey.importLastGroup)"))
        assertTrue(appConfig.contains("removePref(PreferKey.importLastGroupAdd)"))
        assertTrue(appConfig.contains("!prefs.contains(type.groupKey)"))
        assertTrue(appConfig.contains("!prefs.contains(type.addKey)"))
        assertTrue(bookVm.contains("AppConfig.migrateImportLastGroups()"))
        assertTrue(rssVm.contains("AppConfig.migrateImportLastGroups()"))
    }

    @Test
    fun `group input clears via end icon instead of resetting filter on open`() {
        val widget = projectFile("src/main/java/io/legado/app/ui/widget/text/AutoCompleteTextView.kt")
        assertTrue(!widget.contains("filter?.filter(null)"))
        val layout = projectFile("src/main/res/layout/dialog_custom_group.xml")
        assertTrue(layout.contains("app:endIconMode=\"clear_text\""))
    }

    @Test
    fun `restore shows webdav above local without long press`() {
        val fragment = projectFile("src/main/java/io/legado/app/ui/config/BackupConfigFragment.kt")
        val restore = fragment.substringAfter("fun restore() {")
            .substringBefore("private fun restoreFromWebDav()")
        assertTrue(restore.contains("R.string.restore_from_webdav"))
        assertTrue(restore.contains("R.string.restore_from_local"))
        assertTrue(
            restore.indexOf("R.string.restore_from_webdav") <
                restore.indexOf("R.string.restore_from_local")
        )
        assertTrue(!fragment.contains("onLongClick"))
    }

    @Test
    fun `restored webdav authorization refreshes only when config changed`() {
        val restore = projectFile("src/main/java/io/legado/app/help/storage/Restore.kt")
        assertTrue(restore.contains("AppWebDav.upConfig()"))
        assertTrue(restore.contains("webDavConfigChanged"))
        assertTrue(restore.contains("oldWebDavAccount"))
        assertTrue(restore.contains("oldWebDavPassword"))
        assertTrue(restore.contains("oldWebDavUrl"))
        assertTrue(restore.contains("oldWebDavDir"))
        val webDav = projectFile("src/main/java/io/legado/app/help/AppWebDav.kt")
        assertTrue(webDav.contains("suspend fun upConfig()"))
    }

    private fun projectFile(pathInApp: String): String {
        return sequenceOf(File(pathInApp), File("app/$pathInApp"))
            .first { it.isFile }
            .readText()
    }
}
