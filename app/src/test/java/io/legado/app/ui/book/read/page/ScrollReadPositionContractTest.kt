package io.legado.app.ui.book.read.page

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ScrollReadPositionContractTest {

    @Test
    fun `applying preset updates the reader before reflecting radio selection`() {
        val dialog = source("app/src/main/java/io/legado/app/ui/book/read/config/ReadStyleDialog.kt")
        val change = dialog.substringAfter("private fun changeBgTextConfig(")
            .substringBefore("private fun showBgTextConfig")
        val apply = change.indexOf("callBack?.upPageAnim()")
        assertTrue(apply >= 0)
        assertTrue(change.indexOf("upView()") > apply)
        assertTrue(change.contains("if (ReadBook.pageAnim() != oldPageAnim) callBack?.upPageAnim()"))
        assertTrue(dialog.contains("if (updatingPageAnim) return@setOnCheckedChangeListener"))
        val update = dialog.substringAfter("private fun updatePageAnimView()")
            .substringBefore("private fun upView()")
        assertTrue(dialog.substringAfter("private fun upView()").contains("updatePageAnimView()"))
        assertTrue(update.indexOf("updatingPageAnim = true") >= 0)
        assertTrue(update.indexOf("rgPageAnim.check") > update.indexOf("updatingPageAnim = true"))
        assertTrue(update.indexOf("updatingPageAnim = false") > update.indexOf("rgPageAnim.check"))
    }

    @Test
    fun `initial content waits for layout without waiting for an idle queue`() {
        val activity = source("app/src/main/java/io/legado/app/ui/book/read/ReadBookActivity.kt")
        val onPostCreate = activity.substringAfter("override fun onPostCreate")
            .substringBefore("override fun onNewIntent")
        val layout = onPostCreate.indexOf("binding.readView.doOnLayout")
        val init = onPostCreate.indexOf("viewModel.initData(intent)")

        assertTrue(layout >= 0)
        assertTrue(layout < init)
        assertFalse(onPostCreate.contains("addIdleHandler"))
        val newIntent = activity.substringAfter("override fun onNewIntent")
            .substringBefore("override fun onWindowFocusChanged")
        val replaceTarget = newIntent.indexOf("setIntent(intent)")
        val ready = newIntent.indexOf("if (readerLaidOut)")
        assertTrue(replaceTarget >= 0 && replaceTarget < ready)
        assertTrue(ready < newIntent.indexOf("viewModel.initData(intent)"))
    }

    @Test
    fun `scroll reading saves and restores the first visible line`() {
        val activity = source("app/src/main/java/io/legado/app/ui/book/read/ReadBookActivity.kt")
        val onPause = activity.substringAfter("override fun onPause()")
            .substringBefore("override fun onCompatCreateOptionsMenu")
        assertTrue(onPause.contains("updateScrollReadPosition()"))
        assertTrue(onPause.contains("ReadBook.saveRead()"))
        assertTrue(
            onPause.indexOf("updateScrollReadPosition()") <
                onPause.indexOf("ReadBook.saveRead()")
        )
        val readView = source("app/src/main/java/io/legado/app/ui/book/read/page/ReadView.kt")
        val savePosition = readView.substringAfter("fun updateScrollReadPosition(")
            .substringBefore("fun getReadAloudPos()")
        assertTrue(savePosition.contains("getReadPosition()"))
        assertTrue(savePosition.contains("ReadBook.msg != null || !ReadBook.isLayoutAvailable"))
        assertTrue(savePosition.contains("if (isScroll || (preserveText && ReadBook.isScroll))"))
        assertTrue(savePosition.contains("ReadBook.durChapterPos = line.chapterPosition"))
        assertTrue(savePosition.contains("curPage.textPage.textChapter !== ReadBook.curTextChapter"))
        assertTrue(savePosition.contains("!preserveText || ReadBook.durChapterPos !in line.chapterIndices"))
        assertTrue(activity.contains("resetPageOffset = ReadBook.isScroll"))
        val configUpdate = activity.substringAfter(
            "observeEvent<ArrayList<Int>>(EventBus.UP_CONFIG)"
        ).substringBefore("observeEvent<Int>(EventBus.ALOUD_STATE)")
        assertTrue(configUpdate.contains("if (5 in values && isInitFinish)"))
        val capturePosition = configUpdate.indexOf("updateScrollReadPosition(")
        val applyConfig = configUpdate.indexOf("values.forEach")
        assertTrue(capturePosition >= 0)
        assertTrue(applyConfig > capturePosition)
        assertTrue(
            configUpdate.contains(
                "readPositionVersion = readView.getReadPositionVersion()"
            )
        )

        val pageView = source("app/src/main/java/io/legado/app/ui/book/read/page/PageView.kt")
        assertTrue(pageView.contains("chapterPosition: Int = ReadBook.durChapterPos"))
        assertTrue(pageView.contains("restorePageOffset(chapterPosition)"))

        val contentView = source(
            "app/src/main/java/io/legado/app/ui/book/read/page/ContentTextView.kt"
        )
        assertTrue(contentView.contains("firstOrNull { it.chapterPosition == chapterPos }"))
        assertTrue(
            contentView.contains(
                "chapterPos in it.chapterPosition..<it.chapterPosition + it.charSize"
            )
        )
        assertTrue(contentView.contains("line === textPage.lines.firstOrNull()"))
        assertTrue(contentView.contains("scroll((ChapterProvider.paddingTop - line.lineTop).toInt())"))
        val readPosition = contentView.substringAfter("fun getReadPosition()")
            .substringBefore("fun getReadAloudPos()")
        assertTrue(readPosition.contains("if (textPage.isMsgPage) return null"))
        assertTrue(readPosition.contains("firstOrNull { it.isVisible(offset) }"))
        assertTrue(readPosition.contains("?: textPage.lines.lastOrNull()"))
    }

    private fun source(relativePath: String): String {
        val userDir = requireNotNull(System.getProperty("user.dir"))
        val root = generateSequence(File(userDir)) { it.parentFile }
            .first { File(it, "app/src/main").isDirectory }
        return File(root, relativePath).readText()
    }
}
