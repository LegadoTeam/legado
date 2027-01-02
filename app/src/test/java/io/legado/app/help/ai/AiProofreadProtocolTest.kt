package io.legado.app.help.ai

import io.legado.app.constant.PreferKey
import io.legado.app.data.entities.BookChapter
import io.legado.app.help.storage.aiProofreadDeviceLocalPrefKeys
import io.legado.app.help.storage.lanTransferIgnoredPrefKeys
import io.legado.app.ui.book.read.AiProofreadDialog
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.File
import java.io.StringReader

class AiProofreadProtocolTest {

    @Test
    fun normalizeChatCompletionsUrlHandlesBaseAndFullPaths() {
        assertEquals(
            "https://example.com/v1/chat/completions",
            AiProofreadProtocol.normalizeChatCompletionsUrl("https://example.com")
        )
        assertEquals(
            "https://example.com/v1/chat/completions",
            AiProofreadProtocol.normalizeChatCompletionsUrl("https://example.com/v1/")
        )
        assertEquals(
            "https://example.com/v1/chat/completions",
            AiProofreadProtocol.normalizeChatCompletionsUrl("https://example.com/v1/chat/completions")
        )
    }

    @Test
    fun buildUserPromptIncludesContextEntitiesMemoAndPreviousChapters() {
        val context = BookProofreadContext(
            bookUrl = "book://1",
            bookName = "青云志",
            characters = listOf("林清风：青云宗外门弟子"),
            relationships = listOf("林清风与苏晚晴：同门师姐弟"),
            locations = listOf("落霞谷：青云宗后山禁地"),
            items = listOf("玄铁重剑：林清风佩剑"),
            plotSummary = "林清风在落霞谷偶得残卷。",
        )
        val prompt = AiProofreadProtocol.buildUserPrompt(
            bookName = "青云志",
            author = "佚名",
            chapterTitle = "第十章 误入禁地",
            chapterContent = "林青风握紧玄铁重建，望向落霞古。",
            bookContext = context,
            bookMemo = "注意主角名为林清风，非林青风。",
            previousChapters = listOf(
                PreviousChapterExcerpt(8, "第九章 山谷风声", "林清风告别苏晚晴，独自踏入落霞谷。")
            ),
        )
        assertTrue(prompt.contains("林清风：青云宗外门弟子"))
        assertTrue(prompt.contains("林清风与苏晚晴：同门师姐弟"))
        assertTrue(prompt.contains("落霞谷：青云宗后山禁地"))
        assertTrue(prompt.contains("玄铁重剑：林清风佩剑"))
        assertTrue(prompt.contains("读者书籍备忘录"))
        assertTrue(prompt.contains("第九章 山谷风声"))
        assertTrue(prompt.contains("林青风握紧玄铁重建"))
    }

    @Test
    fun parseResponseExtractsProofreadContentSummaryThinkingAndContextDelta() {
        val raw = """
            <think>检查人名与地名一致性...</think>
            ${AiProofreadProtocol.CONTENT_START}
            林清风握紧玄铁重剑，望向落霞谷深处。
            他低声道：“师姐，前面有埋伏。”
            ${AiProofreadProtocol.CONTENT_END}
            ${AiProofreadProtocol.SUMMARY_START}
            - [错字] “林青风” -> “林清风”
            - [错字] “玄铁重建” -> “玄铁重剑”
            - [错字] “落霞古” -> “落霞谷”
            ${AiProofreadProtocol.SUMMARY_END}
            ${AiProofreadProtocol.CONTEXT_START}
            {
              "characters": ["林清风：青云宗弟子，持玄铁重剑"],
              "relationships": ["林清风与苏晚晴：师姐弟"],
              "locations": ["落霞谷：存在埋伏的山谷"],
              "items": ["玄铁重剑：林清风的佩剑"],
              "plotSummary": "林清风在落霞谷发现埋伏并提醒师姐。"
            }
            ${AiProofreadProtocol.CONTEXT_END}
        """.trimIndent()

        val parsed = AiProofreadProtocol.parseResponse(raw, "fallback", extraThinking = "先核对人名")
        assertEquals(
            "林清风握紧玄铁重剑，望向落霞谷深处。\n他低声道：“师姐，前面有埋伏。”",
            parsed.proofreadContent
        )
        assertTrue(parsed.changeSummary.contains("林青风"))
        assertTrue(parsed.thinkingContent.contains("先核对人名"))
        assertTrue(parsed.thinkingContent.contains("检查人名与地名一致性"))
        assertEquals(1, parsed.contextDelta.characters.size)
        assertEquals(1, parsed.contextDelta.items.size)
        assertTrue(parsed.contextDelta.plotSummary.contains("埋伏"))
    }

    @Test
    fun parseResponseFallsBackGracefullyWithoutMarkers() {
        val raw = "```\n这是一段没有标记的纯文本校对结果。\n```"
        val parsed = AiProofreadProtocol.parseResponse(raw, "原文")
        assertEquals("这是一段没有标记的纯文本校对结果。", parsed.proofreadContent)
        assertTrue(parsed.contextDelta.isEmpty())
    }

    @Test
    fun bookContextMergeDeduplicatesByEntityHeadAndKeepsRicherDescription() {
        val base = BookProofreadContext(
            bookUrl = "book://1",
            bookName = "测试",
            characters = listOf("林清风：弟子"),
            locations = listOf("落霞谷"),
        )
        val merged = base.merge(
            BookContextDelta(
                characters = listOf("林清风：青云宗外门弟子，佩玄铁重剑", "苏晚晴：内门师姐"),
                locations = listOf("落霞谷：青云宗后山禁地"),
                items = listOf("玄铁重剑：重剑"),
                plotSummary = "二人进入山谷。",
            ),
            chapterIndex = 10,
            now = 123456L,
        )
        assertEquals(2, merged.characters.size)
        assertEquals("林清风：青云宗外门弟子，佩玄铁重剑", merged.characters[0])
        assertEquals(1, merged.locations.size)
        assertEquals("落霞谷：青云宗后山禁地", merged.locations[0])
        assertEquals(10, merged.lastUpdatedChapterIndex)
    }

    @Test
    fun splitChapterIntoChunksPreservesParagraphBoundaries() {
        val p1 = "甲".repeat(50)
        val p2 = "乙".repeat(50)
        val p3 = "丙".repeat(50)
        val chunks = AiProofreadProtocol.splitChapterIntoChunks(
            "$p1\n$p2\n$p3",
            maxChunkChars = 110,
            allowSoftTolerance = false,
        )
        assertEquals(2, chunks.size)
        assertEquals("$p1\n$p2", chunks[0])
        assertEquals(p3, chunks[1])
    }

    @Test
    fun buildPayloadSupportsMultiTierDisableThinkingAndNoThinkSuffix() {
        val baseSettings = AiProofreadSettings(
            apiUrl = "https://example.com/v1/chat/completions",
            apiKey = "",
            model = "demo-model",
            previousChapterCount = 2,
            maxContextChars = 4000,
            timeoutSeconds = 60,
            temperature = 0.2f,
            autoExtractContext = true,
            disableThinking = true,
            customPrompt = "",
        )
        val fullPayload = AiProofreadClient.buildPayload(
            settings = baseSettings,
            systemPrompt = "sys",
            userPrompt = "usr",
            thinkingMode = ThinkingDisableMode.FULL,
        )
        assertEquals(false, fullPayload.get("enable_thinking").asBoolean)
        assertEquals(false, fullPayload.get("think").asBoolean)
        assertEquals("none", fullPayload.get("reasoning_effort").asString)
        assertEquals(false, fullPayload.getAsJsonObject("chat_template_kwargs").get("enable_thinking").asBoolean)
        assertEquals("disabled", fullPayload.getAsJsonObject("thinking").get("type").asString)
        assertTrue(fullPayload.getAsJsonArray("messages")[1].asJsonObject.get("content").asString.endsWith("/no_think"))

        val chatTemplateOnly = AiProofreadClient.buildPayload(
            settings = baseSettings,
            systemPrompt = "sys",
            userPrompt = "usr",
            thinkingMode = ThinkingDisableMode.CHAT_TEMPLATE_ONLY,
        )
        assertEquals(false, chatTemplateOnly.has("thinking"))
        assertEquals(false, chatTemplateOnly.getAsJsonObject("chat_template_kwargs").get("enable_thinking").asBoolean)

        val enabledPayload = AiProofreadClient.buildPayload(
            baseSettings.copy(disableThinking = false),
            "sys",
            "usr",
        )
        assertEquals(false, enabledPayload.has("enable_thinking"))
        assertEquals(false, enabledPayload.has("chat_template_kwargs"))
        assertEquals("usr", enabledPayload.getAsJsonArray("messages")[1].asJsonObject.get("content").asString)
    }

    @Test
    fun extractAssistantResultCapturesReasoningContent() {
        val json = """
            {
              "choices": [
                {
                  "message": {
                    "content": "校对正文",
                    "reasoning_content": "先检查人物称呼"
                  }
                }
              ]
            }
        """.trimIndent()
        val result = AiProofreadClient.extractAssistantResult(json)
        assertEquals("校对正文", result.content)
        assertEquals("先检查人物称呼", result.reasoningContent)
    }

    @Test
    fun isUnsupportedThinkingErrorDetectsUnknownField400Bodies() {
        assertTrue(AiProofreadClient.isUnsupportedThinkingError("""{"error":{"message":"Unknown parameter: 'enable_thinking'"}}"""))
        assertTrue(AiProofreadClient.isUnsupportedThinkingError("""{"error":{"message":"Extra inputs are not permitted: chat_template_kwargs"}}"""))
        assertEquals(false, AiProofreadClient.isUnsupportedThinkingError("""{"error":{"message":"Invalid API key"}}"""))
    }

    @Test
    fun bookContextTracksProofreadChaptersWithoutDuplicates() {
        val initial = BookProofreadContext(bookUrl = "book://2", bookName = "测试书")
        assertEquals(false, initial.isChapterProofread(5))

        val marked = initial.markChapterProofread(5, now = 100L)
            .markChapterProofread(3, now = 200L)
            .markChapterProofread(5, now = 300L)

        assertTrue(marked.isChapterProofread(3))
        assertTrue(marked.isChapterProofread(5))
        assertEquals(listOf(3, 5), marked.proofreadChapterIndices)

        val restored = BookProofreadContext.fromJsonString(marked.toJsonString())
        assertEquals(listOf(3, 5), restored.proofreadChapterIndices)
        assertTrue(restored.isChapterProofread(5))

        // 模拟 R8/旧版 JSON 中数字带小数点的场景，确保不会抛出 Double cannot be cast to Integer
        val legacyJson = """{"bookUrl":"book://2","proofreadChapterIndices":[418.0,419],"lastUpdatedChapterIndex":419}"""
        val legacyRestored = BookProofreadContext.fromJsonString(legacyJson)
        assertEquals(listOf(418, 419), legacyRestored.proofreadChapterIndices)
        assertEquals(listOf(418, 419, 420), legacyRestored.markChapterProofread(420).proofreadChapterIndices)
    }

    @Test
    fun providersJsonRoundTripAndModelsEndpointWork() {
        val list = listOf(
            AiProofreadProvider(
                id = "p1",
                name = "本地模型",
                apiUrl = "https://example.com/v1/chat/completions",
                apiKey = "",
                model = "qwen-demo",
                timeoutSeconds = 120,
                disableThinking = true,
            ),
            AiProofreadProvider(
                id = "p2",
                name = "云端备用",
                apiUrl = "https://example.org/v1/chat/completions",
                apiKey = "sk-test",
                model = "demo-chat",
                timeoutSeconds = 60,
                disableThinking = false,
            ),
        )
        val json = AiProofreadConfig.serializeProvidersJson(list)
        val parsed = AiProofreadConfig.parseProvidersJson(json)
        assertEquals(2, parsed.size)
        assertEquals("本地模型", parsed[0].name)
        assertEquals(120, parsed[0].timeoutSeconds)
        assertEquals("sk-test", parsed[1].apiKey)
        assertEquals(false, parsed[1].disableThinking)

        assertEquals(
            "https://example.com/v1/models",
            AiProofreadProtocol.normalizeModelsUrl("https://example.com/v1/chat/completions")
        )
        assertEquals(
            "https://example.com/v1/models",
            AiProofreadProtocol.normalizeModelsUrl("https://example.com")
        )
        assertEquals(
            listOf("alpha", "beta"),
            AiProofreadClient.extractModelIds("""{"data":[{"id":"beta"},{"id":"alpha"},{"id":"alpha"}]}""")
        )

        val (deltaContent, deltaThinking) = AiProofreadClient.parseSseDelta(
            """{"choices":[{"delta":{"content":"林清风","reasoning_content":"核对人名"}}]}"""
        )
        assertEquals("林清风", deltaContent)
        assertEquals("核对人名", deltaThinking)
    }

    @Test
    fun truncationDetectionAndLocalDiffDetailsWork() {
        val original = "林青风走入落霞古，心中暗道不好。".repeat(20)
        val truncatedRaw = "${AiProofreadProtocol.CONTENT_START}\n${"林清风走入落霞谷。".repeat(5)}"
        val parsed = AiProofreadProtocol.parseResponse(truncatedRaw, original)
        assertTrue(parsed.wasTruncated)
        assertTrue(AiProofreadProtocol.isLikelyTruncated(original, parsed))

        val diffText = AiProofreadProtocol.buildLocalDiffDetails(
            original = "林青风推开石门。\n他望向落霞古。",
            proofread = "林清风推开石门。\n他望向落霞谷。",
        )
        assertTrue(diffText.contains("林青风"))
        assertTrue(diffText.contains("林清风"))
        assertTrue(diffText.contains("落霞古"))
        assertTrue(diffText.contains("落霞谷"))
    }

    @Test
    fun bookContextUsesLruRetentionAndPrioritizesChapterMentionedEntities() {
        val merged = BookProofreadContext.mergeDistinctItems(
            existing = listOf("主角林长珩：核心人物", "路人甲：一次性配角", "路人乙：一次性配角"),
            incoming = listOf("主角林长珩：核心人物，已结丹", "新角色丙：新出场"),
            maxCount = 3,
        )
        assertEquals(3, merged.size)
        assertTrue(merged.any { it.startsWith("主角林长珩") })
        assertTrue(merged.any { it.startsWith("新角色丙") })
        assertEquals(false, merged.any { it.startsWith("路人甲") })

        val largeChars = (1..60).map { idx -> "角色$idx：第$idx 号人物" }
        val ctx = BookProofreadContext(
            bookUrl = "book://3",
            bookName = "长篇测试",
            characters = largeChars,
        )
        val promptText = ctx.toPromptTextForChapter("本章中，角色1 突然现身相助。")
        assertTrue(promptText.contains("角色1：第1 号人物"))
    }

    @Test
    fun shortChapterTruncationAndPrematureEofAreRejected() = runBlocking {
        val shortChapter = "白纸上写着甲。".repeat(15) // ~105 字，小于 200 字

        // 场景 1：SSE 返回 finish_reason=length 且仅有起始标记与单个“甲”
        val lengthSse = """
            data: {"choices":[{"delta":{"content":"${AiProofreadProtocol.CONTENT_START}\n甲"}}]}
            data: {"choices":[{"delta":{},"finish_reason":"length"}]}
            data: [DONE]
        """.trimIndent()
        val lengthResult = AiProofreadClient.readSseStream(BufferedReader(StringReader(lengthSse)), null)
        assertEquals("length", lengthResult.finishReason)
        assertFalse(lengthResult.streamEndedCleanly)
        val parsedLength = AiProofreadProtocol.parseResponse(
            rawResponse = lengthResult.content,
            fallbackOriginal = shortChapter,
            finishReason = lengthResult.finishReason,
            streamEndedCleanly = lengthResult.streamEndedCleanly,
        )
        assertTrue(AiProofreadProtocol.isLikelyTruncated(shortChapter, parsedLength))

        // 场景 2：SSE 中途 EOF（无 finish_reason 且无 [DONE]）
        val eofSse = """
            data: {"choices":[{"delta":{"content":"${AiProofreadProtocol.CONTENT_START}\n甲"}}]}
        """.trimIndent()
        val eofResult = AiProofreadClient.readSseStream(BufferedReader(StringReader(eofSse)), null)
        assertFalse(eofResult.streamEndedCleanly)
        val parsedEof = AiProofreadProtocol.parseResponse(
            rawResponse = eofResult.content,
            fallbackOriginal = shortChapter,
            finishReason = eofResult.finishReason,
            streamEndedCleanly = eofResult.streamEndedCleanly,
        )
        assertTrue(AiProofreadProtocol.isLikelyTruncated(shortChapter, parsedEof))
    }

    @Test
    fun cancelInvalidatesTaskTokenAndConflictCheckProtectsNewerContent() {
        val token = AiProofreadTaskManager.registerTestToken("book://test", 1)
        assertTrue(AiProofreadTaskManager.isTestTokenActive("book://test", 1, token))
        AiProofreadTaskManager.cancel("book://test", 1)
        assertFalse(AiProofreadTaskManager.isTestTokenActive("book://test", 1, token))

        assertEquals(
            ApplyResultStatus.CONFLICT_CHAPTER_CHANGED,
            AiProofreadEngine.detectWriteConflict(
                expectedChapterUrl = "ch://1",
                currentChapterUrl = "ch://1-new",
                expectedSourceRaw = "原文",
                currentRaw = "原文",
            )
        )
        assertEquals(
            ApplyResultStatus.CONFLICT_CONTENT_CHANGED,
            AiProofreadEngine.detectWriteConflict(
                expectedChapterUrl = "ch://1",
                currentChapterUrl = "ch://1",
                expectedSourceRaw = "旧正文",
                currentRaw = "读者手工编辑后的新正文",
            )
        )
        assertEquals(
            ApplyResultStatus.APPLIED,
            AiProofreadEngine.detectWriteConflict(
                expectedChapterUrl = "ch://1",
                currentChapterUrl = "ch://1",
                expectedSourceRaw = "原始正文",
                currentRaw = "原始正文",
            )
        )
    }

    @Test
    fun safeDefaultsAndBackupExclusionAreEnforced() {
        assertEquals(0, AiProofreadConfig.DEFAULT_PREVIOUS_CHAPTER_COUNT)
        assertFalse(AiProofreadConfig.DEFAULT_AUTO_BACKGROUND)
        assertFalse(AiProofreadConfig.DEFAULT_AUTO_APPLY)
        assertFalse(AiProofreadConfig.DEFAULT_AUTO_EXTRACT_CONTEXT)
        assertFalse(AiProofreadConfig.DEFAULT_INCLUDE_BOOK_MEMO)

        val promptWithoutMemo = AiProofreadProtocol.buildUserPrompt(
            bookName = "测试书",
            author = "作者",
            chapterTitle = "第一章",
            chapterContent = "白纸上写着甲。",
            bookContext = null,
            bookMemo = null,
            previousChapters = emptyList(),
        )
        assertFalse(promptWithoutMemo.contains("读者书籍备忘录"))
        assertFalse(promptWithoutMemo.contains("已记录的前文设定"))
        assertFalse(promptWithoutMemo.contains("紧邻前文内容参考"))

        assertTrue(PreferKey.aiProofreadProviders in lanTransferIgnoredPrefKeys)
        assertTrue(PreferKey.aiProofreadApiKey in lanTransferIgnoredPrefKeys)
    }

    @Test
    fun legacySettingsUpgradeResetsBackgroundContextAndMemo() {
        val legacySettings = AiProofreadSettings(
            apiUrl = "https://example.com/v1/chat/completions",
            apiKey = "sk-legacy",
            model = "demo-model",
            previousChapterCount = 2,
            maxContextChars = 4000,
            timeoutSeconds = 90,
            temperature = 0.2f,
            includeContext = true,
            autoExtractContext = true,
            autoBackground = true,
            autoApply = true,
            includeBookMemo = true,
            customPrompt = "",
        )
        val migrated = AiProofreadConfig.migrateLegacySettings(legacySettings, savedConsentVersion = 0)
        assertFalse(migrated.autoBackground)
        assertFalse(migrated.autoApply)
        assertFalse(migrated.includeContext)
        assertFalse(migrated.autoExtractContext)
        assertFalse(migrated.includeBookMemo)
        assertEquals(0, migrated.previousChapterCount)
        assertEquals("sk-legacy", migrated.apiKey)
        assertEquals("demo-model", migrated.model)

        val alreadyMigrated = AiProofreadConfig.migrateLegacySettings(
            legacySettings,
            savedConsentVersion = AiProofreadConfig.CURRENT_CONSENT_VERSION,
        )
        assertTrue(alreadyMigrated.autoBackground)
        assertTrue(alreadyMigrated.includeContext)
    }

    @Test
    fun fourBackgroundAndContextSwitchCombinationsControlRequestPayload() {
        val fictionalChapter = "虚构正文：林青风站在青云桥头。"
        val fictionalPrev = listOf(
            PreviousChapterExcerpt(index = 0, title = "虚构前章", content = "虚构前文：昨夜暴雨倾盆。")
        )
        val fictionalContext = BookProofreadContext(
            bookUrl = "book://fictional",
            bookName = "虚构测试书",
            characters = listOf("虚构档案角色：林清风"),
        )
        val fictionalMemo = "虚构备忘录：主角名应写作林清风"

        val base = AiProofreadSettings(
            apiUrl = "https://example.com/v1/chat/completions",
            apiKey = "sk-test",
            model = "demo-model",
            previousChapterCount = 2,
            maxContextChars = 4000,
            timeoutSeconds = 90,
            temperature = 0.2f,
            includeContext = false,
            autoExtractContext = true,
            autoBackground = false,
            autoApply = false,
            includeBookMemo = true,
            customPrompt = "",
        )

        // 1) 后台关闭 + 上下文关闭：即使子项为开启，最终请求也绝不包含前文、备忘录或校对档案
        val (sys1, usr1) = AiProofreadEngine.buildRequestPrompts(
            bookName = "虚构测试书",
            author = "作者",
            chapterTitle = "第二章",
            chapterContent = fictionalChapter,
            settings = base.copy(autoBackground = false, includeContext = false),
            existingContext = fictionalContext,
            bookMemo = fictionalMemo,
            previousChapters = fictionalPrev,
        )
        assertTrue(usr1.contains(fictionalChapter))
        assertFalse(usr1.contains("虚构前文"))
        assertFalse(usr1.contains("虚构备忘录"))
        assertFalse(usr1.contains("虚构档案角色"))
        assertFalse(sys1.contains(AiProofreadProtocol.CONTEXT_START))

        // 2) 后台开启 + 上下文关闭：开启后台绝不自动授权发送前文、备忘录或校对档案
        val (sys2, usr2) = AiProofreadEngine.buildRequestPrompts(
            bookName = "虚构测试书",
            author = "作者",
            chapterTitle = "第二章",
            chapterContent = fictionalChapter,
            settings = base.copy(autoBackground = true, includeContext = false),
            existingContext = fictionalContext,
            bookMemo = fictionalMemo,
            previousChapters = fictionalPrev,
        )
        assertTrue(usr2.contains(fictionalChapter))
        assertFalse(usr2.contains("虚构前文"))
        assertFalse(usr2.contains("虚构备忘录"))
        assertFalse(usr2.contains("虚构档案角色"))
        assertFalse(sys2.contains(AiProofreadProtocol.CONTEXT_START))

        // 3) 后台关闭 + 上下文开启（未勾备忘录）：仅按子开关附带前文与档案，不附带备忘录
        val (sys3, usr3) = AiProofreadEngine.buildRequestPrompts(
            bookName = "虚构测试书",
            author = "作者",
            chapterTitle = "第二章",
            chapterContent = fictionalChapter,
            settings = base.copy(autoBackground = false, includeContext = true, includeBookMemo = false),
            existingContext = fictionalContext,
            bookMemo = fictionalMemo,
            previousChapters = fictionalPrev,
        )
        assertTrue(usr3.contains("虚构前文"))
        assertTrue(usr3.contains("虚构档案角色"))
        assertFalse(usr3.contains("虚构备忘录"))
        assertTrue(sys3.contains(AiProofreadProtocol.CONTEXT_START))

        // 4) 后台开启 + 上下文开启（含备忘录）：完整按读者选择附带前文、档案与备忘录
        val (sys4, usr4) = AiProofreadEngine.buildRequestPrompts(
            bookName = "虚构测试书",
            author = "作者",
            chapterTitle = "第二章",
            chapterContent = fictionalChapter,
            settings = base.copy(autoBackground = true, includeContext = true, includeBookMemo = true),
            existingContext = fictionalContext,
            bookMemo = fictionalMemo,
            previousChapters = fictionalPrev,
        )
        assertTrue(usr4.contains("虚构前文"))
        assertTrue(usr4.contains("虚构档案角色"))
        assertTrue(usr4.contains("虚构备忘录"))
        assertTrue(sys4.contains(AiProofreadProtocol.CONTEXT_START))
    }

    @Test
    fun offlineOriginalBackupPreservesManualEditsAcrossRestartAndVerifiesChapterIdentity() {
        val tempDir = java.nio.file.Files.createTempDirectory("legado_ai_backup_test").toFile()
        try {
            val bookUrl = "book://offline-restore"
            val chapterIndex = 7
            val chapterUrl = "ch://7-original"
            val manualEditedOriginal = "原文加上读者手工修改的批注内容。"

            // 应用校对前写入本机备份（含读者手工修改与章节身份绑定）
            val saved = BookOriginalBackupStore.saveBackupToDir(
                baseDir = tempDir,
                bookUrl = bookUrl,
                chapterIndex = chapterIndex,
                chapterUrl = chapterUrl,
                rawContent = manualEditedOriginal,
            )
            assertTrue(saved)

            // 模拟应用重启与断网状态：使用相同 chapterUrl 直接从磁盘目录回读备份
            val restored = BookOriginalBackupStore.loadBackupFromDir(tempDir, bookUrl, chapterIndex, chapterUrl)
            assertEquals(manualEditedOriginal, restored)

            // 章节重排换源后同一索引对应不同 chapterUrl 时，拒绝还原旧章备份
            val mismatched = BookOriginalBackupStore.loadBackupFromDir(
                baseDir = tempDir,
                bookUrl = bookUrl,
                chapterIndex = chapterIndex,
                expectedChapterUrl = "ch://7-renumbered",
            )
            assertNull(mismatched)

            // 备份位置不可写时（目标目录位置被普通文件占用）返回 false，禁止继续写回
            val unwritablePath = File(tempDir, "blocked-as-file")
            unwritablePath.writeText("lock")
            val failedSave = BookOriginalBackupStore.saveBackupToDir(
                baseDir = unwritablePath,
                bookUrl = bookUrl,
                chapterIndex = 8,
                chapterUrl = "ch://8",
                rawContent = "不可写时的原文",
            )
            assertFalse(failedSave)

            // 还原完成后清理备份文件
            BookOriginalBackupStore.deleteBackupFromDir(tempDir, bookUrl, chapterIndex)
            assertNull(BookOriginalBackupStore.loadBackupFromDir(tempDir, bookUrl, chapterIndex, chapterUrl))
        } finally {
            tempDir.deleteRecursively().let { }
        }
    }

    @Test
    fun backupAndLanRestoreExcludeConsentAndActiveProviderSelection() {
        val requiredExcluded = listOf(
            PreferKey.aiProofreadActiveProviderId,
            PreferKey.aiProofreadConsentVersion,
            PreferKey.aiProofreadAutoBackground,
            PreferKey.aiProofreadAutoApply,
            PreferKey.aiProofreadIncludeContext,
            PreferKey.aiProofreadAutoExtractContext,
            PreferKey.aiProofreadIncludeBookMemo,
            PreferKey.aiProofreadPrevChapters,
            PreferKey.aiProofreadMaxContextChars,
            PreferKey.aiProofreadCustomPrompt,
            PreferKey.aiProofreadProviders,
            PreferKey.aiProofreadApiKey,
        )
        requiredExcluded.forEach { key ->
            assertTrue("BackupConfig must exclude $key", key in aiProofreadDeviceLocalPrefKeys)
            assertTrue("LAN transfer must exclude $key", key in lanTransferIgnoredPrefKeys)
        }
    }

    @Test
    fun restoredChapterFlagPersistsAcrossJsonAndBlocksRescheduleUntilManualProofread() {
        val initial = BookProofreadContext(bookUrl = "book://restore-hold", bookName = "还原保持测试")
        val afterRestore = initial.markChapterRestored(3)
        assertTrue(afterRestore.isChapterRestored(3))

        val roundTripped = BookProofreadContext.fromJsonString(afterRestore.toJsonString())
        assertTrue(roundTripped.isChapterRestored(3))

        val afterManualProofread = roundTripped.markChapterProofread(3)
        assertFalse(afterManualProofread.isChapterRestored(3))
    }

    @Test
    fun deletedCacheConflictAndEmptyMarkedContentBlockAreRejected() {
        // 响应等待期间章节缓存被删除：视作冲突，不得静默写回
        assertEquals(
            ApplyResultStatus.CONFLICT_CONTENT_CHANGED,
            AiProofreadEngine.detectWriteConflict(
                expectedChapterUrl = "ch://1",
                currentChapterUrl = "ch://1",
                expectedSourceRaw = "请求发出时的正文",
                currentRaw = null,
            )
        )

        // 返回完整结束信号、空正文块和「无修改」摘要：必须拒绝，不得将协议标记当作正文
        val original = "这是一段长度超过一百字的虚构测试章节正文，用于验证当模型返回带协议标记的空正文块时绝不会覆盖原文。".repeat(2)
        val emptyMarkedResponse = """
            ${AiProofreadProtocol.CONTENT_START}
            ${AiProofreadProtocol.CONTENT_END}
            ${AiProofreadProtocol.SUMMARY_START}
            无修改
            ${AiProofreadProtocol.SUMMARY_END}
        """.trimIndent()
        val parsed = AiProofreadProtocol.parseResponse(
            rawResponse = emptyMarkedResponse,
            fallbackOriginal = original,
            finishReason = "stop",
            streamEndedCleanly = true,
        )
        assertTrue(parsed.emptyMarkedContent)
        assertTrue(parsed.wasTruncated)
        assertEquals("", parsed.proofreadContent)
        assertTrue(AiProofreadProtocol.isLikelyTruncated(original, parsed))
    }

    @Test
    fun lateAutoApplyIsBlockedAndDialogRetryClearsStaleOutcomeOnFailure() {
        // 启动时关闭自动写回、请求发出后才打开：旧任务不得自动写回
        assertFalse(AiProofreadTaskManager.shouldAutoApply(authorizedAtStart = false, authorizedAtApply = true))
        assertFalse(AiProofreadTaskManager.shouldAutoApply(authorizedAtStart = true, authorizedAtApply = false))
        assertTrue(AiProofreadTaskManager.shouldAutoApply(authorizedAtStart = true, authorizedAtApply = true))

        // AiProofreadDialog 回归：第 1 轮成功 -> 点击重试 -> 流式预览中 -> 第 2 轮失败，保存按钮必须保持禁用且旧结果已清空
        val firstOutcome = AiProofreadOutcome(
            originalContent = "原文 A",
            proofreadContent = "校对稿 A",
            changeSummary = "修正 1 处",
            diffLine = "共修改 1 处",
            previousChapterCountUsed = 0,
            previousContextEntityCount = 0,
            extractedDelta = BookContextDelta(),
            mergedContext = BookProofreadContext("book://dialog-regression", "测试书"),
            thinkingContent = "",
            chapterUrl = "ch://1",
            sourceRawSnapshot = "原文 A",
        )
        val succeededState = AiProofreadTaskState(
            bookUrl = "book://dialog-regression",
            chapterIndex = 1,
            status = AiProofreadTaskState.Status.SUCCEEDED,
            outcome = firstOutcome,
        )
        val afterRound1 = AiProofreadDialog.reduceOutcomeOnTaskState(
            AiProofreadDialog.Companion.OutcomeUiState(),
            succeededState,
        )
        assertTrue(AiProofreadDialog.isApplyButtonEnabled(loading = false, outcome = afterRound1.lastOutcome))

        val afterRetryClick = AiProofreadDialog.resetOutcomeForRetry()
        assertNull(afterRetryClick.lastOutcome)
        assertFalse(AiProofreadDialog.isApplyButtonEnabled(loading = false, outcome = afterRetryClick.lastOutcome))

        val streamingState = AiProofreadTaskState(
            bookUrl = "book://dialog-regression",
            chapterIndex = 1,
            status = AiProofreadTaskState.Status.RUNNING,
            streamingContent = "半截流式预览内容",
        )
        val duringStreaming = AiProofreadDialog.reduceOutcomeOnTaskState(afterRetryClick, streamingState)
        assertNull(duringStreaming.lastOutcome)
        assertFalse(AiProofreadDialog.isApplyButtonEnabled(loading = true, outcome = duringStreaming.lastOutcome))

        val failedState = AiProofreadTaskState(
            bookUrl = "book://dialog-regression",
            chapterIndex = 1,
            status = AiProofreadTaskState.Status.FAILED,
            errorMessage = "connection reset",
        )
        val afterRound2Failure = AiProofreadDialog.reduceOutcomeOnTaskState(duringStreaming, failedState)
        assertNull(afterRound2Failure.lastOutcome)
        assertFalse(AiProofreadDialog.isApplyButtonEnabled(loading = false, outcome = afterRound2Failure.lastOutcome))
    }

    @Test
    fun splitChunkInHalfHandlesLongParagraphsAndRefusesShortChapters() {
        val shortText = "白纸上写着甲。".repeat(15)
        assertEquals(null, AiProofreadProtocol.splitChunkInHalf(shortText))

        val longMultiPara = (1..40).joinToString("\n") { idx ->
            "第${idx}段：林清风沿着青石小径前行，仔细核对沿途记号，不敢有丝毫大意。"
        }
        val halves = AiProofreadProtocol.splitChunkInHalf(longMultiPara)
        assertTrue(halves != null && halves.size == 2)
        assertTrue(halves!![0].length < longMultiPara.length)
        assertTrue(halves[1].length < longMultiPara.length)

        val giantSinglePara = "林清风沿着青石小径前行，仔细核对沿途记号。".repeat(150)
        val splitGiant = AiProofreadProtocol.splitChapterIntoChunks(giantSinglePara, maxChunkChars = 1000)
        assertTrue(splitGiant.size >= 3)
        assertTrue(splitGiant.all { it.length <= 1000 })
    }

    @Test
    fun streamDisconnectPreservesPartialOutputAndContinuationMergesCleanly() = runBlocking {
        // 模拟 SSE 传输中途触发 IOException（如 Software caused connection abort）
        val partialSse = """
            data: {"choices":[{"delta":{"content":"${AiProofreadProtocol.CONTENT_START}\n林清风推开石门，"}}]}
            data: {"choices":[{"delta":{"content":"只见殿内烛火摇曳，"}}]}
        """.trimIndent()
        val abortingReader = object : BufferedReader(StringReader(partialSse)) {
            override fun readLine(): String? {
                val line = super.readLine()
                if (line != null) return line
                throw java.io.IOException("Software caused connection abort")
            }
        }
        val interrupted = AiProofreadClient.readSseStream(abortingReader, null)
        assertFalse(interrupted.streamEndedCleanly)
        assertTrue(interrupted.interruptedError?.contains("connection abort") == true)
        assertEquals("${AiProofreadProtocol.CONTENT_START}\n林清风推开石门，只见殿内烛火摇曳，", interrupted.content)

        // 续写提示词应携带断点尾部锚点，并指导补全结束标记
        val continuePrompt = AiProofreadProtocol.buildContinueUserPrompt(
            partialResponse = interrupted.content,
            requireContextBlock = false,
        )
        assertTrue(continuePrompt.contains("只见殿内烛火摇曳，"))
        assertTrue(continuePrompt.contains(AiProofreadProtocol.CONTENT_END))

        // 1) 无重叠续写（含重复区块头）应无缝拼回且不标记歧义
        val exactContinuationReply = """
            ${AiProofreadProtocol.CONTENT_START}
            案上放着一枚青玉令牌。
            ${AiProofreadProtocol.CONTENT_END}
            ${AiProofreadProtocol.SUMMARY_START}
            - [错字] “林青风” -> “林清风”
            ${AiProofreadProtocol.SUMMARY_END}
        """.trimIndent()
        val exactMerged = AiProofreadProtocol.mergeStreamContinuationChecked(
            existing = interrupted.content,
            continuation = exactContinuationReply,
            originalChunk = "林青风推开石门，只见殿内烛火摇曳，案上放着一枚青玉令牌。",
        )
        assertFalse(exactMerged.hasAmbiguousOverlap)
        val parsed = AiProofreadProtocol.parseResponse(
            rawResponse = exactMerged.merged,
            fallbackOriginal = "林青风推开石门，只见殿内烛火摇曳，案上放着一枚青玉令牌。",
            finishReason = "stop",
            streamEndedCleanly = true,
        )
        assertFalse(parsed.wasTruncated)
        assertEquals("林清风推开石门，只见殿内烛火摇曳，案上放着一枚青玉令牌。", parsed.proofreadContent)

        // 2) resumeTwin：原文固有叠词（快走快走|快走快走）跨断点时不得误删，保持 100 字原样
        val twinOriginal = "甲".repeat(46) + "快走快走快走快走" + "乙".repeat(46)
        val twinPart1 = "${AiProofreadProtocol.CONTENT_START}\n" + "甲".repeat(46) + "快走快走"
        val twinPart2 = "快走快走" + "乙".repeat(46) + "\n${AiProofreadProtocol.CONTENT_END}"
        val twinMerged = AiProofreadProtocol.mergeStreamContinuationChecked(twinPart1, twinPart2, twinOriginal)
        assertFalse(twinMerged.hasAmbiguousOverlap)
        val twinParsed = AiProofreadProtocol.parseResponse(twinMerged.merged, twinOriginal, finishReason = "stop", streamEndedCleanly = true)
        assertEquals(twinOriginal, twinParsed.proofreadContent)
        assertEquals(100, twinParsed.proofreadContent.length)

        // 3) 无法判定的首尾重复（原文并非成对叠词）必须标记 hasAmbiguousOverlap=true，交由引擎拦截并保留原文
        val ambiguousReply = "只见殿内烛火摇曳，案上放着一枚青玉令牌。\n${AiProofreadProtocol.CONTENT_END}"
        val ambiguousMerged = AiProofreadProtocol.mergeStreamContinuationChecked(
            existing = interrupted.content,
            continuation = ambiguousReply,
            originalChunk = "林青风推开石门，只见殿内烛火摇曳，案上放着一枚青玉令牌。",
        )
        assertTrue(ambiguousMerged.hasAmbiguousOverlap)

        // 多轮续写请求体应按 system -> user -> assistant -> user 顺序组装，并将 /no_think 附在最后一条 user 消息
        val settings = AiProofreadSettings(
            apiUrl = "https://example.com/v1/chat/completions",
            apiKey = "sk-test",
            model = "demo-model",
            previousChapterCount = 0,
            maxContextChars = 4000,
            timeoutSeconds = 90,
            temperature = 0.2f,
            includeContext = false,
            autoExtractContext = false,
            autoBackground = false,
            autoApply = false,
            includeBookMemo = false,
            disableThinking = true,
            customPrompt = "",
        )
        val payload = AiProofreadClient.buildPayload(
            settings = settings,
            systemPrompt = "sys",
            userPrompt = "orig-user",
            extraMessages = listOf(
                AiChatMessage("assistant", interrupted.content),
                AiChatMessage("user", continuePrompt),
            ),
        )
        val messages = payload.getAsJsonArray("messages")
        assertEquals(4, messages.size())
        assertEquals("assistant", messages[2].asJsonObject.get("role").asString)
        assertEquals("user", messages[3].asJsonObject.get("role").asString)
        assertTrue(messages[3].asJsonObject.get("content").asString.endsWith("/no_think"))
    }

    @Test
    fun chunkSplitAndHalfRetryPreserveSurrogatePairsAndExactBoundariesRoundTrip() {
        fun assertEchoRoundTrip(original: String, simulateLengthSplitOnFirstChunk: Boolean = false) {
            val queue = ArrayDeque(
                AiProofreadProtocol.splitChapterIntoProofreadChunks(
                    content = original,
                    maxChunkChars = 2200,
                    allowSoftTolerance = false,
                )
            )
            val echoed = ArrayList<ProofreadChunk>()
            var didRetrySplit = false
            while (queue.isNotEmpty()) {
                val chunk = queue.removeFirst()
                if (simulateLengthSplitOnFirstChunk && !didRetrySplit) {
                    didRetrySplit = true
                    val halves = AiProofreadProtocol.splitChunkInHalf(chunk)
                    assertTrue("Expected chunk to split in half", halves != null && halves.size == 2)
                    queue.addFirst(halves!![1])
                    queue.addFirst(halves[0])
                    continue
                }
                // 模拟经由 UTF-8 JSON 发送并原样返回：若任何分片切裂 UTF-16 代理对，此处会立刻变为替代字符导致断言失败
                val wireText = String(chunk.content.toByteArray(Charsets.UTF_8), Charsets.UTF_8)
                assertEquals(chunk.content, wireText)
                echoed.add(ProofreadChunk(content = wireText, separatorBefore = chunk.separatorBefore))
            }
            val merged = AiProofreadProtocol.joinProofreadChunks(echoed)
            assertEquals(original, merged)
        }

        // longEcho：2600 字单段，合并后必须仍为 2600 字单段，不得多出换行
        val longEcho = "甲".repeat(2600)
        assertEchoRoundTrip(longEcho)

        // longRare：2199 个「甲」+「𠮷」(U+20BB7 代理对跨越 2200 切点) + 399 个「乙」
        val longRare = "甲".repeat(2199) + "𠮷" + "乙".repeat(399)
        assertEchoRoundTrip(longRare)

        // retryRare：599 个「甲」+「𠮷」(跨越 600 二分切点) + 599 个「乙」，模拟首次 finish_reason=length 后二分重试
        val retryRare = "甲".repeat(599) + "𠮷" + "乙".repeat(599)
        assertEchoRoundTrip(retryRare, simulateLengthSplitOnFirstChunk = true)

        // 普通单段触发二分重试也不得多出换行
        val retryPlain = "丙".repeat(1200)
        assertEchoRoundTrip(retryPlain, simulateLengthSplitOnFirstChunk = true)

        // 多段正文（含单换行与空行）经普通分段与二分重试往返后逐字一致
        val multiPara = (1..30).joinToString("\n") { idx ->
            "第${idx}段：林清风手持𠮷字令牌沿着青石小径前行，仔细核对沿途记号，不敢有丝毫大意。".repeat(3)
        }
        assertEchoRoundTrip(multiPara)
        assertEchoRoundTrip(multiPara, simulateLengthSplitOnFirstChunk = true)
    }

    @Test
    fun echoRoundTripPreservesFullWidthIndentTrailingNewlineAndWhitespaceConflict() {
        // lineSpace：2200 个「甲」+ 换行 + 两个全角空格 + 200 个「乙」（2403 字，严格切分测试跨边界分隔符保留）
        val lineSpace = "甲".repeat(2200) + "\n　　" + "乙".repeat(200)
        val lineChunks = AiProofreadProtocol.splitChapterIntoProofreadChunks(
            content = lineSpace,
            maxChunkChars = 2200,
            allowSoftTolerance = false,
        )
        assertEquals(2, lineChunks.size)
        val lineEchoed = lineChunks.map { chunk ->
            val prompt = AiProofreadProtocol.buildUserPrompt(
                bookName = "测试书",
                author = "作者",
                chapterTitle = "第一章",
                chapterContent = chunk.content,
                bookContext = null,
                bookMemo = null,
                previousChapters = emptyList(),
            )
            val sentText = prompt.substringAfter("=== 待校对的当前章节正文 ===\n")
            val rawResp = "${AiProofreadProtocol.CONTENT_START}\n$sentText\n${AiProofreadProtocol.CONTENT_END}"
            val parsed = AiProofreadProtocol.parseResponse(rawResp, chunk.content, finishReason = "stop", streamEndedCleanly = true)
            ProofreadChunk(parsed.proofreadContent, chunk.separatorBefore)
        }
        assertEquals(lineSpace, AiProofreadProtocol.joinProofreadChunks(lineEchoed))

        // outerSpace：两个全角空格 +「甲乙丙。」+ 末尾换行（7 字）
        val outerSpace = "　　甲乙丙。\n"
        val outerPrompt = AiProofreadProtocol.buildUserPrompt(
            bookName = "测试书",
            author = "作者",
            chapterTitle = "第一章",
            chapterContent = outerSpace,
            bookContext = null,
            bookMemo = null,
            previousChapters = emptyList(),
        )
        val outerSent = outerPrompt.substringAfter("=== 待校对的当前章节正文 ===\n")
        assertEquals(outerSpace, outerSent)
        val outerRawResp = "${AiProofreadProtocol.CONTENT_START}\n$outerSent\n${AiProofreadProtocol.CONTENT_END}"
        val outerParsed = AiProofreadProtocol.parseResponse(outerRawResp, outerSpace, finishReason = "stop", streamEndedCleanly = true)
        assertEquals(outerSpace, outerParsed.proofreadContent)
        assertEquals(7, outerParsed.proofreadContent.length)

        // 空白差异也必须触发冲突检测（不再通过 trim() 忽略全角空格与末尾换行）
        assertEquals(
            ApplyResultStatus.CONFLICT_CONTENT_CHANGED,
            AiProofreadEngine.detectWriteConflict(
                expectedChapterUrl = "ch://1",
                currentChapterUrl = "ch://1",
                expectedSourceRaw = outerSpace,
                currentRaw = "甲乙丙。",
            )
        )
        // 章节已不存在（currentChapterUrl == null）必须返回 CONFLICT_CHAPTER_CHANGED
        assertEquals(
            ApplyResultStatus.CONFLICT_CHAPTER_CHANGED,
            AiProofreadEngine.detectWriteConflict(
                expectedChapterUrl = "ch://1",
                currentChapterUrl = null,
                expectedSourceRaw = outerSpace,
                currentRaw = outerSpace,
            )
        )
    }

    @Test
    fun maxChunkCharsDefault4000WithSoftToleranceBalancedSplitAndZeroWholeChapter() {
        assertEquals(4000, AiProofreadConfig.DEFAULT_MAX_CHUNK_CHARS)

        // 1) 4200 字与 4600 字落在 4000 + 15%（600 字）短尾容差内，整章 1 次发送不拆短尾
        val chapter4200 = "甲".repeat(4200)
        val chunks4200 = AiProofreadProtocol.splitChapterIntoProofreadChunks(
            content = chapter4200,
            maxChunkChars = AiProofreadConfig.DEFAULT_MAX_CHUNK_CHARS,
        )
        assertEquals(1, chunks4200.size)
        assertEquals(chapter4200, chunks4200.first().content)

        val chapter4600 = "乙".repeat(4600)
        val chunks4600 = AiProofreadProtocol.splitChapterIntoProofreadChunks(
            content = chapter4600,
            maxChunkChars = AiProofreadConfig.DEFAULT_MAX_CHUNK_CHARS,
        )
        assertEquals(1, chunks4600.size)

        // 2) 超过 4600 字时触发均衡切分：6000 字均分为 2 段（每段约 3000 字，而非 4000 + 2000）
        val chapter6000 = "　　林清风沿着青石小径前行。\n".repeat(400) // 6000 字
        val split6000 = AiProofreadProtocol.splitChapterIntoProofreadChunks(
            content = chapter6000,
            maxChunkChars = AiProofreadConfig.DEFAULT_MAX_CHUNK_CHARS,
        )
        assertEquals(2, split6000.size)
        assertTrue(split6000.all { it.content.length in 2500..3500 })
        assertEquals(chapter6000, AiProofreadProtocol.joinProofreadChunks(split6000))

        // 3) 9700 字超长章均分为 3 段（每段约 3200 字，不留短尾），拼回逐字一致
        val chapter9700 = "　　山风吹过松林，远处钟声悠悠传来。\n".repeat(510) // 9690 字
        val split9700 = AiProofreadProtocol.splitChapterIntoProofreadChunks(
            content = chapter9700,
            maxChunkChars = AiProofreadConfig.DEFAULT_MAX_CHUNK_CHARS,
        )
        assertEquals(3, split9700.size)
        assertTrue(split9700.all { it.content.length in 2800..3600 })
        assertEquals(chapter9700, AiProofreadProtocol.joinProofreadChunks(split9700))

        // 4) 显式配置为 0 时整章作为 1 片发送，不预拆分
        val whole = AiProofreadProtocol.splitChapterIntoProofreadChunks(
            content = chapter9700,
            maxChunkChars = 0,
        )
        assertEquals(1, whole.size)
        assertEquals(chapter9700, whole.first().content)

        // 长度上限续写提示词应明确标注 finish_reason=length
        val lengthPrompt = AiProofreadProtocol.buildContinueUserPrompt(
            partialResponse = "${AiProofreadProtocol.CONTENT_START}\n第一段正文",
            requireContextBlock = false,
            isLengthLimit = true,
        )
        assertTrue(lengthPrompt.contains("finish_reason=length"))

        // 新增的两个配置键必须属于本机排除键集合
        assertTrue(aiProofreadDeviceLocalPrefKeys.contains(PreferKey.aiProofreadMaxChunkChars))
        assertTrue(aiProofreadDeviceLocalPrefKeys.contains(PreferKey.aiProofreadExperimentalPatchMode))
    }

    @Test
    fun experimentalPatchModeAppliesEditsAndReorderingAndRejectsInvalidPatches() {
        val original = "　　第二段先出场了，主角林青风推开木门。\n\n　　第一段其实应该在前面，院中落叶满地。\n"

        // 1) 零修改补丁往返应逐字保留全角缩进、空行与末尾换行
        val noOpResp = """
            ${AiProofreadProtocol.PATCH_START}
            {"order":null,"edits":[]}
            ${AiProofreadProtocol.PATCH_END}
            ${AiProofreadProtocol.SUMMARY_START}
            无明显错漏，未作修改。
            ${AiProofreadProtocol.SUMMARY_END}
        """.trimIndent()
        val noOpResult = AiProofreadProtocol.parseAndApplyPatchResponse(
            rawResponse = noOpResp,
            originalContent = original,
            finishReason = "stop",
            streamEndedCleanly = true,
        )
        assertTrue(noOpResult.success)
        assertEquals(original, noOpResult.content)
        assertEquals(0, noOpResult.appliedEditCount)
        assertFalse(noOpResult.reordered)

        // 2) 同时应用局部错字替换与段落纠序 [1, 0]，并保留段落间距与末尾换行
        val editAndReorderResp = """
            ${AiProofreadProtocol.PATCH_START}
            {"order":[1,0],"edits":[{"p":0,"find":"主角林青风","replace":"主角林清风"}]}
            ${AiProofreadProtocol.PATCH_END}
            ${AiProofreadProtocol.SUMMARY_START}
            - [错字] “林青风” -> “林清风”
            - [段落纠序] 交换第 0、1 段顺序
            ${AiProofreadProtocol.SUMMARY_END}
        """.trimIndent()
        val applied = AiProofreadProtocol.parseAndApplyPatchResponse(
            rawResponse = editAndReorderResp,
            originalContent = original,
            finishReason = "stop",
            streamEndedCleanly = true,
        )
        assertTrue(applied.success)
        assertEquals(1, applied.appliedEditCount)
        assertTrue(applied.reordered)
        assertEquals(
            "　　第一段其实应该在前面，院中落叶满地。\n\n　　第二段先出场了，主角林清风推开木门。\n",
            applied.content,
        )

        // 3) 非完整排列 order（重复或漏段）必须校验失败，交由引擎回退全文模式
        val badOrderResp = """
            ${AiProofreadProtocol.PATCH_START}
            {"order":[0,0],"edits":[]}
            ${AiProofreadProtocol.PATCH_END}
        """.trimIndent()
        assertFalse(
            AiProofreadProtocol.parseAndApplyPatchResponse(
                rawResponse = badOrderResp,
                originalContent = original,
                finishReason = "stop",
                streamEndedCleanly = true,
            ).success
        )

        // 4) 找不到匹配原文或同段多处歧义匹配必须校验失败
        val missingFindResp = """
            ${AiProofreadProtocol.PATCH_START}
            {"order":null,"edits":[{"p":0,"find":"不存在的片段","replace":"替换"}]}
            ${AiProofreadProtocol.PATCH_END}
        """.trimIndent()
        assertFalse(
            AiProofreadProtocol.parseAndApplyPatchResponse(
                rawResponse = missingFindResp,
                originalContent = original,
                finishReason = "stop",
                streamEndedCleanly = true,
            ).success
        )

        val dupOriginal = "　　快走快走，快走快走。\n"
        val ambiguousFindResp = """
            ${AiProofreadProtocol.PATCH_START}
            {"order":null,"edits":[{"p":0,"find":"快走","replace":"慢走"}]}
            ${AiProofreadProtocol.PATCH_END}
        """.trimIndent()
        assertFalse(
            AiProofreadProtocol.parseAndApplyPatchResponse(
                rawResponse = ambiguousFindResp,
                originalContent = dupOriginal,
                finishReason = "stop",
                streamEndedCleanly = true,
            ).success
        )

        // 5) finish_reason=length 必须拒绝应用补丁
        assertFalse(
            AiProofreadProtocol.parseAndApplyPatchResponse(
                rawResponse = editAndReorderResp,
                originalContent = original,
                finishReason = "length",
                streamEndedCleanly = true,
            ).success
        )
    }

    @Test
    fun resumeElsewhereBlockedAndTightOrUnmarkedOuterSpacePreserved() {
        // resumeElsewhere：章首有「快走」×4，断点处只有「快走」×2，续写多吐 4 字必须判为歧义并拦截（不得 100 -> 104）
        val elsewhereOriginal = "快走".repeat(4) + "甲".repeat(42) + "快走".repeat(2) + "乙".repeat(46)
        assertEquals(100, elsewhereOriginal.length)
        val elsewherePart1 = "${AiProofreadProtocol.CONTENT_START}\n" +
            "快走".repeat(4) + "甲".repeat(42) + "快走".repeat(2)
        val elsewherePart2 = "快走".repeat(2) + "乙".repeat(46) + "\n${AiProofreadProtocol.CONTENT_END}"
        val elsewhereMerged = AiProofreadProtocol.mergeStreamContinuationChecked(
            existing = elsewherePart1,
            continuation = elsewherePart2,
            originalChunk = elsewhereOriginal,
        )
        assertTrue("resumeElsewhere must be flagged as ambiguous overlap", elsewhereMerged.hasAmbiguousOverlap)

        // outerSpace：两个全角空格 +「甲乙丙。」+ 末尾换行（7 字）
        val outerSpace = "　　甲乙丙。\n"
        assertEquals(7, outerSpace.length)

        // 1) 标记紧贴正文（无包裹换行）时必须保留末尾换行，保持 7 字
        val tightMarked = "${AiProofreadProtocol.CONTENT_START}$outerSpace${AiProofreadProtocol.CONTENT_END}"
        val tightParsed = AiProofreadProtocol.parseResponse(
            rawResponse = tightMarked,
            fallbackOriginal = outerSpace,
            finishReason = "stop",
            streamEndedCleanly = true,
        )
        assertEquals(outerSpace, tightParsed.proofreadContent)
        assertEquals(7, tightParsed.proofreadContent.length)

        // 2) 无标记纯正文原样回显时必须保留段首全角空格与末尾换行，保持 7 字
        val unmarkedParsed = AiProofreadProtocol.parseResponse(
            rawResponse = outerSpace,
            fallbackOriginal = outerSpace,
            finishReason = "stop",
            streamEndedCleanly = true,
        )
        assertEquals(outerSpace, unmarkedParsed.proofreadContent)
        assertEquals(7, unmarkedParsed.proofreadContent.length)
    }

    @Test
    fun chapterIdentityTracksStableUrlAcrossReorderAndStoresAppliedHash() {
        // 目录前插 B 导致 A 从 0 移到 1：按稳定 chapterUrl 判定时 A 仍为已校对，新章 B 不会被误标为已校对
        val ctx = BookProofreadContext(bookUrl = "book://reorder", bookName = "目录移动测试")
            .markChapterProofread(chapterIndex = 0, chapterUrl = "ch://A")
        val reloaded = BookProofreadContext.fromJsonString(ctx.toJsonString())
        assertTrue(reloaded.isChapterProofread(chapterIndex = 1, chapterUrl = "ch://A"))
        assertFalse(reloaded.isChapterProofread(chapterIndex = 0, chapterUrl = "ch://B"))

        val tempDir = java.nio.file.Files.createTempDirectory("legado_ai_url_backup_test").toFile()
        try {
            val saved = BookOriginalBackupStore.saveBackupToDir(
                baseDir = tempDir,
                bookUrl = "book://reorder",
                chapterIndex = 0,
                chapterUrl = "ch://A",
                rawContent = "A原文",
                appliedContentHash = "hash-proofread-A",
            )
            assertTrue(saved)

            // A 移动到索引 1 后仍能按原 URL 找回备份与 appliedContentHash
            val movedRecord = BookOriginalBackupStore.loadBackupRecordFromDir(
                baseDir = tempDir,
                bookUrl = "book://reorder",
                chapterIndex = 1,
                expectedChapterUrl = "ch://A",
            )
            assertEquals("A原文", movedRecord?.originalContent)
            assertEquals("hash-proofread-A", movedRecord?.appliedContentHash)

            // B 占据索引 0 时找不到 A 的备份
            assertNull(
                BookOriginalBackupStore.loadBackupRecordFromDir(
                    baseDir = tempDir,
                    bookUrl = "book://reorder",
                    chapterIndex = 0,
                    expectedChapterUrl = "ch://B",
                )
            )

            BookOriginalBackupStore.deleteBackupFromDir(tempDir, "book://reorder", 1, "ch://A")
            assertNull(
                BookOriginalBackupStore.loadBackupRecordFromDir(
                    baseDir = tempDir,
                    bookUrl = "book://reorder",
                    chapterIndex = 1,
                    expectedChapterUrl = "ch://A",
                )
            )
        } finally {
            tempDir.deleteRecursively().let { }
        }
    }

    @Test
    fun consentVersionThreeResetsExpandedBackgroundScopeOnly() {
        val v2Settings = AiProofreadSettings(
            apiUrl = "https://api.example.com/v1/chat/completions",
            apiKey = "sk-v2",
            model = "demo-model",
            previousChapterCount = 2,
            maxContextChars = 4000,
            timeoutSeconds = 90,
            temperature = 0.2f,
            includeContext = true,
            autoExtractContext = true,
            autoBackground = true,
            autoApply = true,
            includeBookMemo = true,
            customPrompt = "",
        )
        val upgraded = AiProofreadConfig.migrateLegacySettings(v2Settings, savedConsentVersion = 2)
        assertFalse(upgraded.autoBackground)
        assertTrue(upgraded.autoApply)
        assertTrue(upgraded.includeContext)
        assertTrue(upgraded.autoExtractContext)
        assertTrue(upgraded.includeBookMemo)
        assertEquals(2, upgraded.previousChapterCount)

        val current = AiProofreadConfig.migrateLegacySettings(
            v2Settings,
            savedConsentVersion = AiProofreadConfig.CURRENT_CONSENT_VERSION,
        )
        assertTrue(current.autoBackground)
        assertTrue(current.includeContext)
    }

    @Test
    fun scopeBannerRendersWhenSettingsChangeEvenWithExistingOutcome() {
        val settingsA = AiProofreadSettings(
            apiUrl = "https://a.example.com/v1/chat/completions",
            apiKey = "sk-a",
            model = "model-a",
            previousChapterCount = 0,
            maxContextChars = 4000,
            timeoutSeconds = 90,
            temperature = 0.2f,
            includeContext = false,
            customPrompt = "",
        )
        val settingsB = settingsA.copy(model = "model-b")
        assertTrue(
            AiProofreadDialog.shouldRenderScopeBanner(
                hasOutcome = true,
                forceShowScope = false,
                displayedSettings = settingsA,
                latestSettings = settingsB,
            )
        )
        assertFalse(
            AiProofreadDialog.shouldRenderScopeBanner(
                hasOutcome = true,
                forceShowScope = false,
                displayedSettings = settingsA,
                latestSettings = settingsA,
            )
        )
        assertTrue(
            AiProofreadDialog.shouldRenderScopeBanner(
                hasOutcome = true,
                forceShowScope = true,
                displayedSettings = settingsA,
                latestSettings = settingsA,
            )
        )
    }

    @Test
    fun checkpointRequestSignatureTracksKeyNormalizedUrlAndContextInputs() {
        val base = AiProofreadSettings(
            apiUrl = "https://api.example.com/v1",
            apiKey = "sk-one",
            model = "demo-model",
            previousChapterCount = 1,
            maxContextChars = 4000,
            timeoutSeconds = 90,
            temperature = 0.2f,
            includeContext = true,
            autoExtractContext = true,
            includeBookMemo = true,
            customPrompt = "",
        )
        val ctxA = BookProofreadContext(bookUrl = "b://1", characters = listOf("林青风：主角"))
        val ctxB = BookProofreadContext(bookUrl = "b://1", characters = listOf("苏晚晴：师姐"))
        val sigBase = AiProofreadEngine.buildCheckpointRequestSignature(base, "备忘录A", ctxA)
        val sigSameNormalizedUrl = AiProofreadEngine.buildCheckpointRequestSignature(
            base.copy(apiUrl = "https://api.example.com/v1/chat/completions"),
            "备忘录A",
            ctxA,
        )
        assertEquals(sigBase, sigSameNormalizedUrl)
        assertTrue(sigBase != AiProofreadEngine.buildCheckpointRequestSignature(base.copy(apiKey = "sk-two"), "备忘录A", ctxA))
        assertTrue(sigBase != AiProofreadEngine.buildCheckpointRequestSignature(base, "备忘录B", ctxA))
        assertTrue(sigBase != AiProofreadEngine.buildCheckpointRequestSignature(base, "备忘录A", ctxB))
    }

    @Test
    fun continuationSplitAnchorTrapFlaggedAsAmbiguous() {
        // 左锚点(16字)+双份叠词 出现在前段，双份叠词+右锚点(16字) 出现在中段，而真正断点处只有单份「快走快走」
        val left = "甲".repeat(16)
        val right = "乙".repeat(16)
        val overlap = "快走快走"
        val original = left + overlap + overlap + "丙".repeat(20) +
            overlap + overlap + right + "丁".repeat(20) +
            left + overlap + right
        val part1 = "${AiProofreadProtocol.CONTENT_START}\n" +
            left + overlap + overlap + "丙".repeat(20) +
            overlap + overlap + right + "丁".repeat(20) +
            left + overlap
        val part2 = overlap + right + "\n${AiProofreadProtocol.CONTENT_END}"
        val merged = AiProofreadProtocol.mergeStreamContinuationChecked(
            existing = part1,
            continuation = part2,
            originalChunk = original,
        )
        assertTrue("Split-anchor doubled overlap must be flagged as ambiguous", merged.hasAmbiguousOverlap)
    }

    @Test
    fun usesUrlIdentityPreventsFallbackToDriftedIndexAfterUrlsCleared() {
        val afterProofreadA = BookProofreadContext(bookUrl = "book://url-id", bookName = "URL 身份测试")
            .markChapterProofread(chapterIndex = 0, chapterUrl = "ch://A")
        val afterRestoreA = afterProofreadA.markChapterRestored(chapterIndex = 1, chapterUrl = "ch://A")
        val afterClearA = afterRestoreA.clearChapterRestored(chapterIndex = 1, chapterUrl = "ch://A")
        val reloaded = BookProofreadContext.fromJsonString(afterClearA.toJsonString())
        assertTrue(reloaded.usesUrlIdentity)
        assertTrue(reloaded.proofreadChapterUrls.isEmpty())
        assertTrue(reloaded.restoredChapterUrls.isEmpty())
        // 即使 URL 列表均已清空且旧 proofreadChapterIndices 仍含 0，B 占了索引 0 也不得被误判为已校对
        assertFalse(reloaded.isChapterProofread(chapterIndex = 0, chapterUrl = "ch://B"))
    }

    @Test
    fun isLocalEndpointMatchesExactHostAndRfc1918AndRejectsSpoofedSubdomains() {
        assertTrue(AiProofreadConfig.isLocalEndpoint("http://localhost:11434"))
        assertTrue(AiProofreadConfig.isLocalEndpoint("http://127.0.0.1:8080/v1/chat/completions"))
        assertTrue(AiProofreadConfig.isLocalEndpoint("http://[::1]:11434/v1"))
        assertTrue(AiProofreadConfig.isLocalEndpoint("http://10.0.2.2:8080"))
        assertTrue(AiProofreadConfig.isLocalEndpoint("http://172.20.10.2:11434"))
        assertTrue(AiProofreadConfig.isLocalEndpoint("http://192.168.1.5:11434"))

        assertFalse(AiProofreadConfig.isLocalEndpoint(""))
        assertFalse(AiProofreadConfig.isLocalEndpoint("https://localhost.evil.com/v1"))
        assertFalse(AiProofreadConfig.isLocalEndpoint("https://127.0.0.1.nip.io/v1"))
        assertFalse(AiProofreadConfig.isLocalEndpoint("https://10.evil.com/v1"))
        assertFalse(AiProofreadConfig.isLocalEndpoint("http://172.32.0.1:11434"))
        assertFalse(AiProofreadConfig.isLocalEndpoint("https://api.openai.com/v1/chat/completions"))
    }

    @Test
    fun patchModeRejectsDestructiveTruncationEvenOnShortChapterUnder200Chars() {
        val shortOriginal = "　　" + "青石阶上落满秋叶。".repeat(10) + "\n" // 约 93 字（< 200）
        val destructivePatch = """
            ${AiProofreadProtocol.PATCH_START}
            {"order":null,"edits":[{"p":0,"find":"${"青石阶上落满秋叶。".repeat(10)}","replace":"甲"}]}
            ${AiProofreadProtocol.PATCH_END}
        """.trimIndent()
        val res = AiProofreadProtocol.parseAndApplyPatchResponse(
            rawResponse = destructivePatch,
            originalContent = shortOriginal,
            finishReason = "stop",
            streamEndedCleanly = true,
        )
        assertFalse("Short-chapter destructive patch must fail so engine falls back to full-text mode", res.success)
    }

    @Test
    fun changeSummaryPreservedAcrossFallbackPlaceholdersPatchEditsAndPersistence() {
        // 1) 占位语扩展识别
        assertTrue(AiProofreadProtocol.isNoChangePlaceholder("未发现明显错误。"))
        assertTrue(AiProofreadProtocol.isNoChangePlaceholder("无明显错漏，未作修改。"))
        assertTrue(AiProofreadProtocol.isNoChangePlaceholder("- 无需修改！"))
        assertTrue(AiProofreadProtocol.isNoChangePlaceholder("No changes."))
        assertFalse(AiProofreadProtocol.isNoChangePlaceholder("- [错字] “青” -> “清”"))

        // 2) 漏写 <<<CHANGE_SUMMARY>>> 标记时，从结束标记后至 CONTEXT_START 前提取说明
        val rawMissingSummaryTag = """
            ${AiProofreadProtocol.CONTENT_START}
            林清风推开木门。
            ${AiProofreadProtocol.CONTENT_END}
            修改说明：
            - [错字] “林青风” -> “林清风”
            ${AiProofreadProtocol.CONTEXT_START}
            {"characters":["林清风"],"relationships":[],"locations":[],"items":[],"plotSummary":""}
            ${AiProofreadProtocol.CONTEXT_END}
        """.trimIndent()
        val parsedFallback = AiProofreadProtocol.parseResponse(
            rawResponse = rawMissingSummaryTag,
            fallbackOriginal = "林青风推开木门。",
            finishReason = "stop",
            streamEndedCleanly = true,
        )
        assertEquals("- [错字] “林青风” -> “林清风”", parsedFallback.changeSummary)

        // 3) 补丁模式有改动或重排但模型返回占位语时自动生成补丁摘要
        val patchOrig = "　　第二段主角林青风推门。\n\n　　第一段落叶满院。\n"
        val patchWithPlaceholder = """
            ${AiProofreadProtocol.PATCH_START}
            {"order":[1,0],"edits":[{"p":0,"find":"林青风","replace":"林清风"}]}
            ${AiProofreadProtocol.PATCH_END}
            ${AiProofreadProtocol.SUMMARY_START}
            无明显错漏，未作修改。
            ${AiProofreadProtocol.SUMMARY_END}
        """.trimIndent()
        val patchRes = AiProofreadProtocol.parseAndApplyPatchResponse(
            rawResponse = patchWithPlaceholder,
            originalContent = patchOrig,
            finishReason = "stop",
            streamEndedCleanly = true,
        )
        assertTrue(patchRes.success)
        assertTrue(patchRes.changeSummary.contains("林青风"))
        assertTrue(patchRes.changeSummary.contains("林清风"))
        assertTrue(patchRes.changeSummary.contains("重排段落顺序"))

        // 4) 仅空白/换行变化时 buildLocalDiffDetails 仍给出非空摘要
        val wsDiff = AiProofreadProtocol.buildLocalDiffDetails("甲乙丙", "　　甲乙丙\n")
        assertTrue(wsDiff.contains("排版/空白"))

        // 5) chapterRecords JSON 往返、URL 身份匹配、还原清除与目录合并
        val ctx = BookProofreadContext(bookUrl = "book://cat", bookName = "目录测试")
            .markChapterProofread(chapterIndex = 0, chapterUrl = "ch://applied")
            .upsertChapterRecord(
                chapterIndex = 0,
                chapterUrl = "ch://applied",
                chapterTitle = "旧标题A",
                applied = true,
                changeSummary = "- [错字] A",
                diffLine = "原文 100 字 → 校对后 100 字（0），变动段落约 1 处",
                now = 100L,
            )
            .upsertChapterRecord(
                chapterIndex = 1,
                chapterUrl = "ch://unapplied",
                chapterTitle = "未应用章B",
                applied = false,
                changeSummary = "- [漏字] B",
                diffLine = "原文 120 字 → 校对后 121 字（+1），变动段落约 1 处",
                now = 200L,
            )
            .markChapterProofread(chapterIndex = 2, chapterUrl = "ch://legacy")

        val reloaded = BookProofreadContext.fromJsonString(ctx.toJsonString())
        assertEquals("- [错字] A", reloaded.findChapterRecord(chapterIndex = 5, chapterUrl = "ch://applied")?.changeSummary)
        assertNull(reloaded.findChapterRecord(chapterIndex = 0, chapterUrl = "ch://inserted"))

        // 目录前插后索引漂移，buildProofreadCatalogEntries 仍按 URL 精确匹配最新标题与索引
        val toc = listOf(
            BookChapter(url = "ch://inserted", title = "序章", bookUrl = "book://cat", index = 0),
            BookChapter(url = "ch://applied", title = "第一章 新标题A", bookUrl = "book://cat", index = 1),
            BookChapter(url = "ch://unapplied", title = "第二章 B", bookUrl = "book://cat", index = 2),
            BookChapter(url = "ch://legacy", title = "第三章 历史已应用", bookUrl = "book://cat", index = 3),
        )
        val liveState = AiProofreadTaskState(
            bookUrl = "book://cat",
            chapterIndex = 4,
            status = AiProofreadTaskState.Status.SUCCEEDED,
            outcome = AiProofreadOutcome(
                originalContent = "原",
                proofreadContent = "新",
                changeSummary = "- [实时] C",
                diffLine = "原文 1 字 → 校对后 1 字（0）",
                previousChapterCountUsed = 0,
                previousContextEntityCount = 0,
                extractedDelta = BookContextDelta(),
                mergedContext = reloaded,
                chapterUrl = "ch://live-only",
            ),
            autoApplied = false,
            chapterUrl = "ch://live-only",
        )
        val entries = BookProofreadContext.buildProofreadCatalogEntries(reloaded, toc, listOf(liveState))
        assertEquals(4, entries.size)
        assertEquals("ch://applied", entries[0].chapterUrl)
        assertEquals(1, entries[0].chapterIndex)
        assertEquals("第一章 新标题A", entries[0].chapterTitle)
        assertTrue(entries[0].applied)
        assertEquals("- [错字] A", entries[0].changeSummary)

        assertEquals("ch://unapplied", entries[1].chapterUrl)
        assertFalse(entries[1].applied)
        assertEquals("- [漏字] B", entries[1].changeSummary)

        assertEquals("ch://legacy", entries[2].chapterUrl)
        assertTrue(entries[2].applied)

        assertEquals("ch://live-only", entries[3].chapterUrl)
        assertFalse(entries[3].inCurrentToc)
        assertFalse(entries[3].applied)
        assertEquals("- [实时] C", entries[3].changeSummary)

        // 还原后同时移除 chapterRecords 中的对应记录
        val afterRestore = reloaded.markChapterRestored(chapterIndex = 1, chapterUrl = "ch://applied")
        assertNull(afterRestore.findChapterRecord(chapterIndex = 1, chapterUrl = "ch://applied"))
    }

    @Test
    fun backgroundAutoDisableDecisionRequiresExhaustedRetriesAndIgnoresCancel() {
        assertTrue(
            AiProofreadTaskManager.shouldRetryBackgroundFailure(
                attemptNumber = 1,
                maxRetries = 2,
                autoBackgroundEnabled = true,
                tokenActive = true,
                explicitlyCancelled = false,
            )
        )
        assertTrue(
            AiProofreadTaskManager.shouldRetryBackgroundFailure(
                attemptNumber = 2,
                maxRetries = 2,
                autoBackgroundEnabled = true,
                tokenActive = true,
                explicitlyCancelled = false,
            )
        )
        assertFalse(
            AiProofreadTaskManager.shouldRetryBackgroundFailure(
                attemptNumber = 3,
                maxRetries = 2,
                autoBackgroundEnabled = true,
                tokenActive = true,
                explicitlyCancelled = false,
            )
        )
        assertTrue(
            AiProofreadTaskManager.shouldAutoDisableBackgroundAfterFailure(
                attemptsUsed = 3,
                maxRetries = 2,
                autoBackgroundEnabled = true,
                tokenActive = true,
                explicitlyCancelled = false,
            )
        )
        assertFalse(
            AiProofreadTaskManager.shouldAutoDisableBackgroundAfterFailure(
                attemptsUsed = 2,
                maxRetries = 2,
                autoBackgroundEnabled = true,
                tokenActive = true,
                explicitlyCancelled = false,
            )
        )
        assertFalse(
            AiProofreadTaskManager.shouldAutoDisableBackgroundAfterFailure(
                attemptsUsed = 3,
                maxRetries = 2,
                autoBackgroundEnabled = true,
                tokenActive = true,
                explicitlyCancelled = true,
            )
        )
        assertFalse(
            AiProofreadTaskManager.shouldAutoDisableBackgroundAfterFailure(
                attemptsUsed = 3,
                maxRetries = 2,
                autoBackgroundEnabled = true,
                tokenActive = false,
                explicitlyCancelled = false,
            )
        )
        assertFalse(
            AiProofreadTaskManager.shouldAutoDisableBackgroundAfterFailure(
                attemptsUsed = 3,
                maxRetries = 2,
                autoBackgroundEnabled = false,
                tokenActive = true,
                explicitlyCancelled = false,
            )
        )
    }
}
