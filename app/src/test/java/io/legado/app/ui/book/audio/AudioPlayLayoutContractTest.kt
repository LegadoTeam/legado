package io.legado.app.ui.book.audio

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioPlayLayoutContractTest {

    @Test
    fun subtitleRemainsAnchoredWhenLyricViewIsGone() {
        val layout = File("src/main/res/layout/activity_audio_play.xml").readText()
        val subtitle = layout.substringAfter("android:id=\"@+id/tv_sub_title\"")
            .substringBefore("<TextView")

        // 歌词区与封面同处固定高度的播放器分页，字幕锚定分页而非 LyricViewX，
        // 即使 LyricViewX 为 GONE，字幕位置也不会跳动。
        assertTrue(
            "The subtitle must stay below the player pager when LyricViewX is GONE",
            subtitle.contains("app:layout_constraintTop_toBottomOf=\"@+id/player_pager\""),
        )
        assertTrue(
            "The subtitle must remain above the chapter index",
            subtitle.contains("app:layout_constraintBottom_toTopOf=\"@+id/tv_chapter_index\""),
        )
        val coverPage = File("src/main/res/layout/view_audio_cover_page.xml").readText()
        assertTrue(
            "The lyric area must stay below the cover inside the pager",
            coverPage.contains("app:layout_constraintTop_toBottomOf=\"@+id/iv_cover\""),
        )
    }
}
