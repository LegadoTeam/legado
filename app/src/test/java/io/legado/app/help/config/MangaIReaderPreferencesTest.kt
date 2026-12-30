package io.legado.app.help.config

import android.content.SharedPreferences
import io.legado.app.constant.PageAnim
import io.legado.app.constant.PreferKey
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.Answers
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify

class MangaIReaderPreferencesTest {
    private val prefs = mock(SharedPreferences::class.java)
    private val manga = MangaIReaderPreferences(prefs)
    private val prefix = PreferKey.mangaIReaderPrefix

    @Test
    fun `升级时识别旧设置而新选项优先`() {
        val key = PreferKey.mangaPageAnim
        assertEquals(PageAnim.scrollPageAnim, readMangaPageAnim(prefs))
        `when`(prefs.getBoolean(PreferKey.disableMangaPageAnim, false)).thenReturn(true)
        assertEquals(PageAnim.noAnim, readMangaPageAnim(prefs))
        `when`(prefs.contains(key)).thenReturn(true)
        for (mode in listOf(PageAnim.scrollPageAnim, PageAnim.noAnim, PageAnim.ireaderPageAnim)) {
            `when`(prefs.getInt(key, PageAnim.scrollPageAnim)).thenReturn(mode)
            assertEquals(mode, readMangaPageAnim(prefs))
        }
    }

    @Test
    fun `普通模式不受硬件能力影响且不兼容设备不能启用掌阅`() {
        for (available in listOf(true, false)) {
            assertEquals(PageAnim.scrollPageAnim, effectiveMangaPageAnim(PageAnim.scrollPageAnim, available))
            assertEquals(PageAnim.noAnim, effectiveMangaPageAnim(PageAnim.noAnim, available))
            assertEquals(PageAnim.scrollPageAnim, effectiveMangaPageAnim(99, available))
        }
        assertEquals(PageAnim.ireaderPageAnim, effectiveMangaPageAnim(PageAnim.ireaderPageAnim, true))
        assertEquals(PageAnim.scrollPageAnim, effectiveMangaPageAnim(PageAnim.ireaderPageAnim, false))
    }

    @Test
    fun `备份中的字符串模式可读且无效值不启用掌阅`() {
        val key = PreferKey.mangaPageAnim
        `when`(prefs.contains(key)).thenReturn(true)
        `when`(prefs.getInt(key, PageAnim.scrollPageAnim)).thenThrow(ClassCastException())
        `when`(prefs.all).thenReturn(mapOf(key to PageAnim.noAnim.toString()), mapOf(key to "bad"))
        assertEquals(PageAnim.noAnim, readMangaPageAnim(prefs))
        assertEquals(PageAnim.scrollPageAnim, readMangaPageAnim(prefs))
    }

    @Test
    fun `漫画和文字的初始选项一致但互不影响`() {
        `when`(prefs.getString(PreferKey.iReaderPageTurnEffect, null)).thenReturn("2")
        `when`(prefs.getString(PreferKey.iReaderPageTurnSpeed, null)).thenReturn("0")
        `when`(prefs.getBoolean(PreferKey.iReaderPageTurnReverse, false)).thenReturn(true)
        assertEquals(IReaderPageTurnOptions(1, 1, false, false, -2), manga.options())
    }

    @Test
    fun `面板保存的动效和方向可由漫画翻页读回`() {
        val editor = mock(SharedPreferences.Editor::class.java, Answers.RETURNS_SELF)
        `when`(prefs.edit()).thenReturn(editor)
        val choices = mapOf(
            PreferKey.iReaderPageTurnEffect to "2",
            PreferKey.iReaderPageTurnSpeed to "0",
            PreferKey.iReaderPageTurnRefreshInterval to "10",
        )
        for ((key, value) in choices) {
            manga.putString(key, value)
            verify(editor).putString(prefix + key, value)
            `when`(prefs.getString(prefix + key, null)).thenReturn(value)
            assertEquals(value, manga.getString(key, null))
        }
        for (key in listOf(PreferKey.iReaderPageTurnReverse, PreferKey.iReaderPageTurnReverseLandscape)) {
            manga.putBoolean(key, true)
            verify(editor).putBoolean(prefix + key, true)
            `when`(prefs.getBoolean(prefix + key, false)).thenReturn(true)
        }
        assertEquals(IReaderPageTurnOptions(2, 0, true, true, 10), MangaIReaderPreferences(prefs).options())
    }

    @Test
    fun `备份中错误的类型和越界值回退为默认值`() {
        val editor = mock(SharedPreferences.Editor::class.java, Answers.RETURNS_SELF)
        `when`(prefs.edit()).thenReturn(editor)
        `when`(prefs.getString(prefix + PreferKey.iReaderPageTurnEffect, null)).thenReturn("0")
        `when`(prefs.getString(prefix + PreferKey.iReaderPageTurnSpeed, null)).thenReturn("5")
        `when`(prefs.getBoolean(prefix + PreferKey.iReaderPageTurnReverse, false))
            .thenThrow(ClassCastException())
        `when`(prefs.getString(prefix + PreferKey.iReaderPageTurnRefreshInterval, null)).thenReturn("4")
        assertEquals(IReaderPageTurnOptions(1, 1, false, false, -2), manga.options())
    }
}
