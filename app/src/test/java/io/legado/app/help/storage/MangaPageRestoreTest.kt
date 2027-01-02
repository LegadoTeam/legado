package io.legado.app.help.storage

import android.content.SharedPreferences
import io.legado.app.constant.PreferKey
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoMoreInteractions

class MangaPageRestoreTest {
    private val editor = mock(SharedPreferences.Editor::class.java)
    private val mode = PreferKey.mangaPageAnim
    private val legacy = PreferKey.disableMangaPageAnim
    private val prefix = PreferKey.mangaIReaderPrefix

    @Test fun `来源排除阅读设置时保留本机新旧模式和所有动效参数`() {
        editor.restoreMangaPageDefaults(emptySet(), restoreReadDefaults = false)
        verifyNoMoreInteractions(editor)
    }

    @Test fun `来源排除但显式旧开关仍应覆盖本机模式`() {
        editor.restoreMangaPageDefaults(setOf(legacy), restoreReadDefaults = false)
        verify(editor).remove(mode)
        verifyNoMoreInteractions(editor)
    }

    @Test fun `旧包无动画键时还原滚动和所有默认参数`() {
        editor.restoreMangaPageDefaults(emptySet(), restoreReadDefaults = true)
        verify(editor).remove(mode)
        verify(editor).remove(legacy)
        verify(editor).remove(prefix + PreferKey.iReaderPageTurnEffect)
        verify(editor).remove(prefix + PreferKey.iReaderPageTurnSpeed)
        verify(editor).remove(prefix + PreferKey.iReaderPageTurnReverse)
        verify(editor).remove(prefix + PreferKey.iReaderPageTurnReverseLandscape)
        verify(editor).remove(prefix + PreferKey.iReaderPageTurnRefreshInterval)
        verifyNoMoreInteractions(editor)
    }

    @Test fun `正常备份只清除未显式设置的参数且不修改文字阅读`() {
        val keys = setOf(
            mode, prefix + PreferKey.iReaderPageTurnEffect, prefix + PreferKey.iReaderPageTurnSpeed,
            prefix + PreferKey.iReaderPageTurnReverseLandscape, prefix + PreferKey.iReaderPageTurnRefreshInterval,
            PreferKey.iReaderPageTurnReverse,
        )
        editor.restoreMangaPageDefaults(keys, restoreReadDefaults = true)
        verify(editor).remove(legacy)
        verify(editor).remove(prefix + PreferKey.iReaderPageTurnReverse)
        verifyNoMoreInteractions(editor)
    }
}
