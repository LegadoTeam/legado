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
        // 不再保留旧的下标语义字段，也不按列表下标读取
        assertFalse(dialog.contains("var currentSelect"))
        assertFalse(dialog.contains("adapter.getItem(currentSelect)"))
        // 空列表不分享，避免写出导入侧无法识别类型的空数组
        assertTrue(dialog.contains("no_tts_to_share"))
        assertTrue(dialog.contains("isEmpty()"))
        // 每次分享独立文件，不按引擎名写固定路径
        assertTrue(dialog.contains("UUID.randomUUID()"))
        assertFalse(dialog.contains("httpTts_\${it.name}.json"))
    }

    private fun projectFile(pathInApp: String): File =
        sequenceOf(File(pathInApp), File("app/$pathInApp")).first(File::isFile)
}
