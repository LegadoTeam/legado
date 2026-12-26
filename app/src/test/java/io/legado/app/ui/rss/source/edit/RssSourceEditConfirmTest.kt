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
        // 保存只从 doSaveSource 一个出口落库，入口处只决定要不要先弹确认框
        assertEquals(1, "viewModel\\.save\\(".toRegex().findAll(activity).count())
        assertTrue(activity.contains("queryUrlHolder(source.sourceUrl)"))
        assertTrue(activity.contains("confirmOverwrite(source, occupied, onSuccess)"))
    }

    @Test
    fun `url conflict dialog only saves after confirmation`() {
        val confirmBranch = activity
            .substringAfter("positiveButton(R.string.overwrite_book_source_confirm)")
            .substringBefore("negativeButton(R.string.cancel)")
        assertTrue(confirmBranch.contains("doSaveSource(source, onSuccess)"))

        // 取消分支只关弹窗，不能触发保存
        val cancelBranch = activity
            .substringAfter("negativeButton(R.string.cancel)")
            .substringBefore("private fun isSameOccupied")
        assertFalse(cancelBranch.contains("doSaveSource"))
    }

    @Test
    fun `url check failure aborts the save instead of overwriting`() {
        val failureBranch = activity
            .substringAfter("if (holder.isFailure) {")
            .substringBefore("val occupied")
        assertTrue(failureBranch.contains("showUrlCheckFailed()"))
        assertFalse(failureBranch.contains("doSaveSource"))
    }

    @Test
    fun `confirming rechecks the occupant before writing`() {
        val confirmBranch = activity
            .substringAfter("positiveButton(R.string.overwrite_book_source_confirm)")
            .substringBefore("negativeButton(R.string.cancel)")
        assertTrue(confirmBranch.contains("queryUrlHolder(source.sourceUrl)"))
        assertTrue(confirmBranch.contains("isSameOccupied(current, occupied)"))
        assertTrue(confirmBranch.contains("confirmOverwrite(source, current, onSuccess)"))
        // 订阅源没有校验状态表，按整条记录认人
        assertTrue(activity.contains("fingerprint(current) == fingerprint(confirmed)"))
    }
}
