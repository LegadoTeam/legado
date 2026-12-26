package io.legado.app.ui.rss.source.edit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RssSourceEditConfirmTest {

    private val activity =
        File("src/main/java/io/legado/app/ui/rss/source/edit/RssSourceEditActivity.kt")
            .readText()

    @Test
    fun `all save entries go through one prompt`() {
        // 确认框回调使用查重前捕获的编辑对象，只保留一个保存入口。
        assertEquals(1, "viewModel\\.save\\(".toRegex().findAll(activity).count())
        assertTrue(activity.contains("queryUrlHolder(source.sourceUrl)"))
        assertTrue(activity.contains("confirmOverwrite(source, occupied, save)"))
    }

    @Test
    fun `url conflict dialog only saves after confirmation`() {
        val confirmBranch = activity
            .substringAfter("positiveButton(R.string.overwrite_book_source_confirm)")
            .substringBefore("negativeButton(R.string.cancel)")
        assertTrue(confirmBranch.contains("current == null -> save(null)"))
        assertTrue(confirmBranch.contains("isSameOccupied(current, occupied) -> save(occupied)"))

        // 取消分支只关弹窗，不能触发保存
        val cancelBranch = activity
            .substringAfter("negativeButton(R.string.cancel)")
            .substringBefore("private fun ")
        assertFalse(cancelBranch.contains("save("))
    }

    @Test
    fun `url check failure aborts the save instead of overwriting`() {
        val failureBranch = activity
            .substringAfter("if (holder.isFailure) {")
            .substringBefore("val occupied")
        assertTrue(failureBranch.contains("showUrlCheckFailed()"))
        assertFalse(failureBranch.contains("save("))
    }

    @Test
    fun `confirming rechecks the occupant before writing`() {
        val confirmBranch = activity
            .substringAfter("positiveButton(R.string.overwrite_book_source_confirm)")
            .substringBefore("negativeButton(R.string.cancel)")
        assertTrue(confirmBranch.contains("queryUrlHolder(source.sourceUrl)"))
        assertTrue(confirmBranch.contains("isSameOccupied(current, occupied)"))
        assertTrue(confirmBranch.contains("confirmOverwrite(source, current, save)"))
        assertTrue(activity.contains("viewModel.save(original, source, confirmedTarget)"))
    }
}
