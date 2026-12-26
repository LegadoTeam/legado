package io.legado.app.ui.book.source.edit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class JsSourceEditRedirectTest {

    private val activity =
        File("src/main/java/io/legado/app/ui/book/source/edit/BookSourceEditActivity.kt")
            .readText()
    private val dao =
        File("src/main/java/io/legado/app/data/dao/BookSourceDao.kt").readText()

    @Test
    fun `js source detection happens before form initialization`() {
        val redirect = activity.indexOf("redirectJsSourceUrl?.let")
        val formInitialization = activity.indexOf("softKeyboardTool.attachToWindow")

        assertTrue(activity.contains("override fun onCreate(savedInstanceState: Bundle?)"))
        assertTrue(activity.contains("appDb.bookSourceDao.hasJsSource(it)"))
        assertTrue(redirect >= 0)
        assertTrue(formInitialization >= 0)
        assertTrue(redirect < formInitialization)
        assertTrue(activity.contains("if (savedInstanceState == null)"))
        assertTrue(activity.contains("if (redirectJsSourceUrl != null) return"))
    }

    @Test
    fun `early redirect preserves activity result forwarding`() {
        assertTrue(activity.contains("jsSourceEdit.launch"))
        assertTrue(activity.contains("setResult(result.resultCode, result.data)"))
        assertTrue(activity.contains("super.finish()"))
        assertFalse(activity.contains("startActivity<JsSourceEditActivity>"))
    }

    @Test
    fun `every successful source save notifies the result caller`() {
        // 保存只从 doSaveSource 一个出口落库，入口处只决定要不要先弹确认框
        assertEquals(1, "viewModel\\.save\\(".toRegex().findAll(activity).count())
        val savePath = activity.substringAfter("private fun saveSource")
            .substringBefore("private fun initView")

        assertTrue(savePath.contains("setResult(RESULT_OK"))
        assertTrue(savePath.contains("Intent().putExtra(\"origin\", saved.bookSourceUrl)"))
        assertTrue(savePath.contains("viewModel.save(source)"))
    }

    @Test
    fun `url conflict dialog only saves after confirmation`() {
        val savePath = activity.substringAfter("private fun saveSource")
            .substringBefore("private fun initView")

        assertTrue(savePath.contains("queryUrlHolder(source.bookSourceUrl)"))
        // 确认后才保存
        val confirmBranch = savePath
            .substringAfter("positiveButton(R.string.overwrite_book_source_confirm)")
            .substringBefore("negativeButton(R.string.cancel)")
        assertTrue(confirmBranch.contains("doSaveSource(source, onSuccess)"))
        // 取消分支只关弹窗，不能触发保存
        val cancelBranch = savePath
            .substringAfter("negativeButton(R.string.cancel)")
            .substringBefore("private fun doSaveSource")
        assertFalse(cancelBranch.contains("doSaveSource"))
    }

    @Test
    fun `url check failure aborts the save instead of overwriting`() {
        val savePath = activity.substringAfter("private fun saveSource")
            .substringBefore("private fun initView")

        val failureBranch = savePath
            .substringAfter("if (holder.isFailure) {")
            .substringBefore("val occupied")
        assertTrue(failureBranch.contains("showUrlCheckFailed()"))
        assertFalse(failureBranch.contains("doSaveSource"))
    }

    @Test
    fun `confirming rechecks the occupant before writing`() {
        val savePath = activity.substringAfter("private fun saveSource")
            .substringBefore("private fun initView")

        val confirmBranch = savePath
            .substringAfter("positiveButton(R.string.overwrite_book_source_confirm)")
            .substringBefore("negativeButton(R.string.cancel)")
        assertTrue(confirmBranch.contains("queryUrlHolder(source.bookSourceUrl)"))
        assertTrue(confirmBranch.contains("isSameOccupied(current, occupied)"))
        assertTrue(confirmBranch.contains("confirmOverwrite(source, current, onSuccess)"))
        // 用带校验状态的视图查，按 revision 认人
        assertTrue(activity.contains("appDb.bookSourceDao.getBookSourcePart("))
        assertTrue(activity.contains("current.sourceRevision == confirmed.sourceRevision"))
    }

    @Test
    fun `dao uses the same blank script semantics as book source`() {
        assertTrue(dao.contains("fun getMainJs(key: String): String?"))
        assertTrue(dao.contains("fun hasJsSource(key: String): Boolean"))
        assertTrue(dao.contains("!getMainJs(key).isNullOrBlank()"))
    }
}
