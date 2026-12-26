package io.legado.app.model.localBook

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 背景图恢复：资源存在性判断必须落在每个候选（样式表 × 类选择器）内部，
 * 首图指向不存在资源时继续尝试下一张有效图，不能把整组候选一并跳过。
 */
class EpubBackgroundImageContractTest {

    @Test
    fun `existence check runs per class candidate so missing image falls through to next`() {
        val file = repositoryRoot().resolve(
            "app/src/main/java/io/legado/app/model/localBook/EpubFile.kt"
        )
        val recover = file.readText()
            .substringAfter("private fun recoverBackgroundImage")
            .substringBefore("private fun linkedStylesheets")

        assertTrue(recover.contains("linkedStylesheets(res).firstNotNullOfOrNull"))
        assertTrue(recover.contains("classes.firstNotNullOfOrNull"))
        // 存在性判断紧跟单个候选 URL 的解析结果
        assertTrue(
            recover.contains(".getOrNull()?.takeIf { epubBook?.resources?.getByHref(it) != null }")
        )
        // 不能放在类选择器循环外层（旧写法会让首个缺图类跳过后续同类候选）
        assertFalse(recover.contains("}?.takeIf { epubBook?.resources?.getByHref(it) != null }"))
    }

    private fun repositoryRoot(): File {
        val userDirectory = File(requireNotNull(System.getProperty("user.dir"))).absoluteFile
        return generateSequence(userDirectory) { it.parentFile }
            .first { File(it, "app/src/main").isDirectory }
    }
}
