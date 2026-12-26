package io.legado.app.service

import io.legado.app.model.similarity.SourceSimilarityFilterManager
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SourceSimilarityFilterServiceContractTest {

    @Test
    fun `foreground service denial checks START_NOT_STICKY cleans IntentData and ends session`() {
        val serviceSource = projectFile(
            "src/main/java/io/legado/app/service/SourceSimilarityFilterService.kt"
        ).readText()
        val onStartCommandBody = serviceSource
            .substringAfter("override fun onStartCommand(")
            .substringBefore("private fun handleForegroundStartDenied(")

        assertTrue(onStartCommandBody.contains("val superResult = super.onStartCommand(intent, flags, startId)"))
        assertTrue(onStartCommandBody.contains("if (superResult == START_NOT_STICKY)"))
        assertTrue(onStartCommandBody.contains("handleForegroundStartDenied(intent)"))
        assertTrue(onStartCommandBody.contains("return START_NOT_STICKY"))

        val deniedHandlerBody = serviceSource
            .substringAfter("private fun handleForegroundStartDenied(")
            .substringBefore("override fun onDestroy()")
        assertTrue(deniedHandlerBody.contains("SourceSimilarityFilterManager.EXTRA_TARGETS_KEY"))
        assertTrue(deniedHandlerBody.contains("SourceSimilarityFilterManager.EXTRA_BENCHMARK_KEY"))
        assertTrue(deniedHandlerBody.contains("SourceSimilarityFilterManager.onSessionStartDenied(sessionId)"))
        assertTrue(deniedHandlerBody.contains("SourceSimilarityFilterManager.onSessionFinished(sessionId, cancelled = true)"))
    }

    @Test
    fun `onSessionStartDenied leaves manager idle and not finished`() {
        // 对不存在的 sessionId 幂等无副作用；初始状态未运行且未完成
        SourceSimilarityFilterManager.onSessionStartDenied(999_999L)
        assertFalse(SourceSimilarityFilterManager.state.value.running)
        assertFalse(SourceSimilarityFilterManager.state.value.finished)
    }

    private fun projectFile(pathInApp: String): File =
        sequenceOf(File(pathInApp), File("app/$pathInApp"))
            .first(File::isFile)
}
