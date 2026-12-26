package io.legado.app.ui.book.read.config

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 朗读引擎分享/选中：按引擎 ID 从当前列表取对象，不依赖列表下标；
 * 每次分享生成独立文件，避免固定文件名互相覆盖。
 */
class SpeakEngineShareContractTest {

    @Test
    fun `selected engine resolves by id and share file is unique per call`() {
        val dialog = projectFile(
            "src/main/java/io/legado/app/ui/book/read/config/SpeakEngineDialog.kt"
        ).readText()

        // 按选中态保存的引擎 ID 在当前列表中查找
        assertTrue(dialog.contains("currentSelectedTts()"))
        assertTrue(dialog.contains("it.id.toString() == ttsEngine"))
        // 不再使用会随列表刷新失效的列表下标
        assertFalse(dialog.contains("currentSelect"))
        assertFalse(dialog.contains("adapter.getItem(currentSelect)"))
        // 每次分享独立文件，不按引擎名写固定路径
        assertTrue(dialog.contains("UUID.randomUUID()"))
        assertFalse(dialog.contains("httpTts_\${it.name}.json"))
    }

    private fun projectFile(pathInApp: String): File =
        sequenceOf(File(pathInApp), File("app/$pathInApp")).first(File::isFile)
}
