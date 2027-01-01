package io.legado.app.help.ai

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import io.legado.app.constant.BookType
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.book.BookHelp
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Android 端到端本地回环隔离测试（不依赖外网和真实 API Key，可在雷电模拟器或真机直接运行）。
 * 覆盖：
 * 1. 生僻字代理对、全角缩进与末尾换行原样往返
 * 2. maxChunkChars=0 默认整章不预拆分（单次请求）
 * 3. 断流续写（resumeTwin 保留固有叠词 + 无法判定重复拦截保护原文）
 * 4. finish_reason=length 先续写、仍不足再二分拆小兜底，以及短章（<=800）直接拦截
 * 5. 换章后即使强制覆盖也必须拦截，以及同章写回 + 离线还原
 * 6. 实验性局部补丁与段落纠序（成功应用 + 非法补丁自动回退全文校对）
 */
@RunWith(AndroidJUnit4::class)
class AiProofreadLoopbackTest {

    private val createdBooks = ArrayList<Book>()
    private val servers = ArrayList<LocalSseServer>()

    private inline fun quiet(block: () -> Unit) {
        try {
            block()
        } catch (_: Throwable) {
        }
    }

    @After
    fun tearDown() {
        servers.forEach { quiet { it.close() } }
        servers.clear()
        createdBooks.forEach { book ->
            quiet { AiProofreadTaskManager.cancel(book.bookUrl, 0) }
            quiet { AiProofreadEngine.clearChunkCheckpoint(book.bookUrl) }
            quiet { BookOriginalBackupStore.deleteBackup(book.bookUrl, 0) }
            quiet { BookContextMemoryStore.clear(book.bookUrl) }
            quiet { BookHelp.clearCache(book) }
            quiet { appDb.bookChapterDao.delByBook(book.bookUrl) }
            quiet { appDb.bookDao.delete(book) }
        }
        createdBooks.clear()
    }

    private fun createBookAndChapter(
        content: String,
        chapterUrlSuffix: String = "ch0",
    ): Pair<Book, BookChapter> {
        val id = UUID.randomUUID().toString()
        val book = Book(
            bookUrl = "local-loopback-book-$id",
            name = "回环测试书-$id",
            author = "测试作者",
            origin = "local-loopback-origin",
            originName = "回环测试源",
            type = BookType.text or BookType.notShelf,
        )
        val chapter = BookChapter(
            url = "local-loopback-chapter-$id-$chapterUrlSuffix",
            title = "第一章 测试",
            bookUrl = book.bookUrl,
            index = 0,
        )
        appDb.bookDao.insert(book)
        appDb.bookChapterDao.insert(chapter)
        BookHelp.saveText(book, chapter, content)
        createdBooks.add(book)
        return book to chapter
    }

    private fun localSettings(
        baseUrl: String,
        maxChunkChars: Int = AiProofreadConfig.DEFAULT_MAX_CHUNK_CHARS,
        experimentalPatchMode: Boolean = false,
    ): AiProofreadSettings = AiProofreadSettings(
        apiUrl = "$baseUrl/v1/chat/completions",
        apiKey = "",
        model = "loopback-mock-model",
        previousChapterCount = 0,
        maxContextChars = 4000,
        timeoutSeconds = 30,
        temperature = 0.2f,
        includeContext = false,
        autoExtractContext = false,
        disableThinking = true,
        autoBackground = false,
        autoApply = false,
        includeBookMemo = false,
        customPrompt = "",
        maxChunkChars = maxChunkChars,
        experimentalPatchMode = experimentalPatchMode,
    )

    @Test
    fun echoRoundTripPreservesSurrogatesFullWidthIndentsAndTrailingNewline() = runBlocking {
        val server = startServer { req ->
            val rawChunk = extractChunkFromPrompt(req.firstUserMessage)
            SseReply(
                chunks = listOf("${AiProofreadProtocol.CONTENT_START}\n$rawChunk\n${AiProofreadProtocol.CONTENT_END}"),
                finishReason = "stop",
            )
        }

        // 1) lineSpace：2200 个「甲」+ 换行 + 两个全角空格 + 200 个「乙」（显式配置 1800 触发跨边界分片）
        val lineSpace = "甲".repeat(2200) + "\n　　" + "乙".repeat(200)
        val (book1, ch1) = createBookAndChapter(lineSpace)
        val out1 = AiProofreadEngine.proofreadChapter(
            book = book1,
            chapter = ch1,
            settings = localSettings(server.baseUrl, maxChunkChars = 1800),
        )
        assertEquals(lineSpace, out1.proofreadContent)
        assertEquals(2403, out1.proofreadContent.length)

        // 2) outerSpace：两个全角空格 +「甲乙丙。」+ 末尾换行
        val outerSpace = "　　甲乙丙。\n"
        val (book2, ch2) = createBookAndChapter(outerSpace)
        val out2 = AiProofreadEngine.proofreadChapter(
            book = book2,
            chapter = ch2,
            settings = localSettings(server.baseUrl, maxChunkChars = 2200),
        )
        assertEquals(outerSpace, out2.proofreadContent)
        assertEquals(7, out2.proofreadContent.length)

        // 3) longRare：2199 个「甲」+「𠮷」(代理对跨 2200 切点) + 399 个「乙」
        val longRare = "甲".repeat(2199) + "𠮷" + "乙".repeat(399)
        val (book3, ch3) = createBookAndChapter(longRare)
        val out3 = AiProofreadEngine.proofreadChapter(
            book = book3,
            chapter = ch3,
            settings = localSettings(server.baseUrl, maxChunkChars = 2200),
        )
        assertEquals(longRare, out3.proofreadContent)
    }

    @Test
    fun defaultMaxChunkChars4000SoftToleranceAndBalancedSplitAndExplicitZero() = runBlocking {
        val server = startServer { req ->
            val rawChunk = extractChunkFromPrompt(req.firstUserMessage)
            SseReply(
                chunks = listOf("${AiProofreadProtocol.CONTENT_START}\n$rawChunk\n${AiProofreadProtocol.CONTENT_END}"),
                finishReason = "stop",
            )
        }
        // 1) 4420 字落在默认 4000 + 15% 容差（4600）内，单次请求整章完成
        val chapter4420 = "　　林清风沿着青石小径缓缓前行。\n".repeat(260) // 4420 字
        val (book1, ch1) = createBookAndChapter(chapter4420)
        val out4420 = AiProofreadEngine.proofreadChapter(
            book = book1,
            chapter = ch1,
            settings = localSettings(server.baseUrl),
        )
        assertEquals(1, server.requestCount)
        assertEquals(chapter4420, out4420.proofreadContent)

        // 2) 6120 字超过 4600 容差，默认 4000 下自动均衡拆成 2 次请求
        val chapter6120 = "　　林清风沿着青石小径缓缓前行。\n".repeat(360) // 6120 字
        val (book2, ch2) = createBookAndChapter(chapter6120)
        val before6120 = server.requestCount
        val out6120 = AiProofreadEngine.proofreadChapter(
            book = book2,
            chapter = ch2,
            settings = localSettings(server.baseUrl),
        )
        assertEquals(2, server.requestCount - before6120)
        assertEquals(chapter6120, out6120.proofreadContent)

        // 3) 显式配置 0 时，6120 字仍单次整章发送
        val (book3, ch3) = createBookAndChapter(chapter6120)
        val beforeZero = server.requestCount
        val outZero = AiProofreadEngine.proofreadChapter(
            book = book3,
            chapter = ch3,
            settings = localSettings(server.baseUrl, maxChunkChars = 0),
        )
        assertEquals(1, server.requestCount - beforeZero)
        assertEquals(chapter6120, outZero.proofreadContent)
    }

    @Test
    fun disconnectContinuationPreservesResumeTwinAndBlocksAmbiguousOverlap() = runBlocking {
        // 1) resumeTwin：原文固有叠词跨断点不得误删，最终仍为 100 字
        val twinOriginal = "甲".repeat(46) + "快走快走快走快走" + "乙".repeat(46)
        val twinServer = startServer { req ->
            if (req.requestIndex == 0) {
                SseReply(
                    chunks = listOf("${AiProofreadProtocol.CONTENT_START}\n" + "甲".repeat(46) + "快走快走"),
                    finishReason = null,
                    dropConnectionMidStream = true,
                )
            } else {
                SseReply(
                    chunks = listOf("快走快走" + "乙".repeat(46) + "\n${AiProofreadProtocol.CONTENT_END}"),
                    finishReason = "stop",
                )
            }
        }
        val (book1, ch1) = createBookAndChapter(twinOriginal)
        val twinOutcome = AiProofreadEngine.proofreadChapter(
            book = book1,
            chapter = ch1,
            settings = localSettings(twinServer.baseUrl),
        )
        assertEquals(2, twinServer.requestCount)
        assertEquals(twinOriginal, twinOutcome.proofreadContent)
        assertEquals(100, twinOutcome.proofreadContent.length)

        // 2) 原文并无成对叠词但续写重复了末尾片段 -> 必须抛出异常中止写回并保留原文
        val plainOriginal = "甲".repeat(46) + "天色已晚" + "乙".repeat(46)
        val ambiguousServer = startServer { req ->
            if (req.requestIndex == 0) {
                SseReply(
                    chunks = listOf("${AiProofreadProtocol.CONTENT_START}\n" + "甲".repeat(46) + "天色已晚"),
                    finishReason = null,
                    dropConnectionMidStream = true,
                )
            } else {
                SseReply(
                    chunks = listOf("天色已晚" + "乙".repeat(46) + "\n${AiProofreadProtocol.CONTENT_END}"),
                    finishReason = "stop",
                )
            }
        }
        val (book2, ch2) = createBookAndChapter(plainOriginal)
        try {
            AiProofreadEngine.proofreadChapter(
                book = book2,
                chapter = ch2,
                settings = localSettings(ambiguousServer.baseUrl),
            )
            fail("Expected ambiguous continuation overlap to fail")
        } catch (e: NoStackTraceException) {
            assertTrue(e.message.orEmpty().contains("重复片段"))
        }
        assertEquals(plainOriginal, BookHelp.getContent(book2, ch2))
    }

    @Test
    fun lengthLimitContinuesFirstThenFallsBackToHalfSplitAndRejectsShortChapter() = runBlocking {
        // 1) 长章触发 finish_reason=length，先尝试续写且一次成功（总计仅 2 次调用，无需拆分）
        val longText = "甲".repeat(600) + "乙".repeat(600)
        val continueOkServer = startServer { req ->
            if (req.requestIndex == 0) {
                SseReply(
                    chunks = listOf("${AiProofreadProtocol.CONTENT_START}\n" + "甲".repeat(600)),
                    finishReason = "length",
                )
            } else {
                assertTrue(req.lastUserMessage.contains("finish_reason=length"))
                SseReply(
                    chunks = listOf("乙".repeat(600) + "\n${AiProofreadProtocol.CONTENT_END}"),
                    finishReason = "stop",
                )
            }
        }
        val (book1, ch1) = createBookAndChapter(longText)
        val out1 = AiProofreadEngine.proofreadChapter(
            book = book1,
            chapter = ch1,
            settings = localSettings(continueOkServer.baseUrl),
        )
        assertEquals(2, continueOkServer.requestCount)
        assertEquals(longText, out1.proofreadContent)

        // 2) 长章含生僻字跨二分点，续写持续触发 length -> 自动兜底二分拆小并逐字无损拼回
        val retryRare = "甲".repeat(599) + "𠮷" + "乙".repeat(599)
        val fallbackSplitServer = startServer { req ->
            val chunk = extractChunkFromPrompt(req.firstUserMessage)
            if (chunk.length > 700) {
                // 模拟服务端单次输出上限不足，即使续写仍触发 length
                SseReply(
                    chunks = listOf("${AiProofreadProtocol.CONTENT_START}\n" + chunk.take(200)),
                    finishReason = "length",
                )
            } else {
                SseReply(
                    chunks = listOf("${AiProofreadProtocol.CONTENT_START}\n$chunk\n${AiProofreadProtocol.CONTENT_END}"),
                    finishReason = "stop",
                )
            }
        }
        val (book2, ch2) = createBookAndChapter(retryRare)
        val out2 = AiProofreadEngine.proofreadChapter(
            book = book2,
            chapter = ch2,
            settings = localSettings(fallbackSplitServer.baseUrl),
        )
        assertEquals(retryRare, out2.proofreadContent)
        assertTrue(fallbackSplitServer.requestCount >= 4)

        // 3) 短章（<= 800 字）触发 finish_reason=length 必须直接失败（1 次调用，既不续写也不拆分）
        val shortText = "白纸上写着甲。".repeat(20)
        val shortServer = startServer { _ ->
            SseReply(
                chunks = listOf("${AiProofreadProtocol.CONTENT_START}\n白纸上写着甲。"),
                finishReason = "length",
            )
        }
        val (book3, ch3) = createBookAndChapter(shortText)
        try {
            AiProofreadEngine.proofreadChapter(
                book = book3,
                chapter = ch3,
                settings = localSettings(shortServer.baseUrl),
            )
            fail("Expected short chapter length limit to fail immediately")
        } catch (e: NoStackTraceException) {
            assertTrue(e.message.orEmpty().contains("finish_reason=length"))
        }
        assertEquals(1, shortServer.requestCount)
        assertEquals(shortText, BookHelp.getContent(book3, ch3))
    }

    @Test
    fun chapterChangeBlocksForceOverwriteWhileSameChapterAppliesAndRestores() = runBlocking {
        val originalA = "　　章节A原正文。\n"
        val (book, chapterA) = createBookAndChapter(originalA, chapterUrlSuffix = "chA")

        // 请求期间同索引 0 被替换成章节 B，并带有手工编辑正文
        val chapterB = chapterA.copy(
            url = "${book.bookUrl}-chB",
            title = "第一章 B",
        )
        val manualB = "　　章节B手工修改正文。\n"
        appDb.bookChapterDao.delByBook(book.bookUrl)
        appDb.bookChapterDao.insert(chapterB)
        BookHelp.saveText(book, chapterB, manualB)

        // 即使 forceOverwrite = true，换章也必须返回 CONFLICT_CHAPTER_CHANGED，保护 B 正文
        val blockedStatus = AiProofreadEngine.applyResult(
            book = book,
            chapter = chapterA,
            proofreadContent = "　　章节A校对后正文。\n",
            extractedDelta = null,
            saveContext = false,
            expectedChapterUrl = chapterA.url,
            expectedSourceRaw = originalA,
            forceOverwrite = true,
        )
        assertEquals(ApplyResultStatus.CONFLICT_CHAPTER_CHANGED, blockedStatus)
        assertEquals(manualB, BookHelp.getContent(book, chapterB))

        // 同章正常写回 -> 备份成功 -> 离线还原精确恢复原文本并标记已还原
        val proofreadB = "　　章节B校对后正文。\n"
        val appliedStatus = AiProofreadEngine.applyResult(
            book = book,
            chapter = chapterB,
            proofreadContent = proofreadB,
            extractedDelta = null,
            saveContext = false,
            expectedChapterUrl = chapterB.url,
            expectedSourceRaw = manualB,
            forceOverwrite = false,
        )
        assertEquals(ApplyResultStatus.APPLIED, appliedStatus)
        assertEquals(proofreadB, BookHelp.getContent(book, chapterB))
        assertTrue(BookOriginalBackupStore.hasBackup(book.bookUrl, chapterB.index, chapterB.url))

        val restored = AiProofreadEngine.restoreOriginal(book, chapterB)
        assertTrue(restored)
        assertEquals(manualB, BookHelp.getContent(book, chapterB))
        val ctx = BookContextMemoryStore.load(book.bookUrl, book.name)
        assertTrue(ctx.isChapterRestored(chapterB.index))
        assertFalse(ctx.isChapterProofread(chapterB.index))
    }

    @Test
    fun experimentalPatchModeAppliesEditsAndReorderingAndFallsBackWhenInvalid() = runBlocking {
        val original = "　　第二段先出场了，主角林青风推开木门。\n\n　　第一段其实应该在前面，院中落叶满地。\n"

        // 1) 合法 JSON 补丁 + 段落纠序 [1, 0]：单次请求完成并保留原有空行与缩进
        val okPatchServer = startServer { _ ->
            val reply = """
                ${AiProofreadProtocol.PATCH_START}
                {"order":[1,0],"edits":[{"p":0,"find":"主角林青风","replace":"主角林清风"}]}
                ${AiProofreadProtocol.PATCH_END}
                ${AiProofreadProtocol.SUMMARY_START}
                - [错字] “林青风” -> “林清风”
                - [段落纠序] 交换第 0、1 段顺序
                ${AiProofreadProtocol.SUMMARY_END}
            """.trimIndent()
            SseReply(chunks = listOf(reply), finishReason = "stop")
        }
        val (book1, ch1) = createBookAndChapter(original)
        val okOut = AiProofreadEngine.proofreadChapter(
            book = book1,
            chapter = ch1,
            settings = localSettings(okPatchServer.baseUrl, experimentalPatchMode = true),
        )
        assertEquals(1, okPatchServer.requestCount)
        assertEquals(
            "　　第一段其实应该在前面，院中落叶满地。\n\n　　第二段先出场了，主角林清风推开木门。\n",
            okOut.proofreadContent,
        )

        // 2) 非法补丁（order 重复索引）-> 自动无损回退到标准全文校对模式
        val fallbackFixed = "　　第二段先出场了，主角林清风推开木门。\n\n　　第一段其实应该在前面，院中落叶满地。\n"
        val fallbackServer = startServer { req ->
            if (req.requestIndex == 0) {
                SseReply(
                    chunks = listOf("${AiProofreadProtocol.PATCH_START}\n{\"order\":[0,0],\"edits\":[]}\n${AiProofreadProtocol.PATCH_END}"),
                    finishReason = "stop",
                )
            } else {
                SseReply(
                    chunks = listOf("${AiProofreadProtocol.CONTENT_START}\n$fallbackFixed\n${AiProofreadProtocol.CONTENT_END}"),
                    finishReason = "stop",
                )
            }
        }
        val (book2, ch2) = createBookAndChapter(original)
        val fallbackOut = AiProofreadEngine.proofreadChapter(
            book = book2,
            chapter = ch2,
            settings = localSettings(fallbackServer.baseUrl, experimentalPatchMode = true),
        )
        assertEquals(2, fallbackServer.requestCount)
        assertEquals(fallbackFixed, fallbackOut.proofreadContent)
    }

    @Test
    fun multiChunkRetryResumesFromCompletedCheckpointWithoutResendingFirstChunk() = runBlocking {
        val part1 = "甲".repeat(1000)
        val part2 = "乙".repeat(1000)
        val fullText = "$part1\n$part2"
        val (book, ch) = createBookAndChapter(fullText)

        val sentChunks = CopyOnWriteArrayList<String>()
        val server = startServer { req ->
            val chunk = extractChunkFromPrompt(req.firstUserMessage)
            sentChunks.add(chunk)
            if (req.requestIndex == 1) {
                // 第 2 段首次请求直接模拟息屏断网导致失败
                SseReply(chunks = listOf("断"), finishReason = null, dropConnectionMidStream = true)
            } else {
                SseReply(
                    chunks = listOf("${AiProofreadProtocol.CONTENT_START}\n$chunk\n${AiProofreadProtocol.CONTENT_END}"),
                    finishReason = "stop",
                )
            }
        }
        val settings = localSettings(server.baseUrl, maxChunkChars = 1200)

        try {
            AiProofreadEngine.proofreadChapter(book = book, chapter = ch, settings = settings)
            fail("Expected first attempt to fail on chunk 2")
        } catch (_: NoStackTraceException) {
        }
        assertEquals(2, server.requestCount)

        // 重试应直接复用第 1 段断点，只重发第 2 段（总计 3 次请求而非 4 次）
        val resumedOutcome = AiProofreadEngine.proofreadChapter(book = book, chapter = ch, settings = settings)
        assertEquals(3, server.requestCount)
        assertEquals(part2, sentChunks.last())
        assertEquals(fullText, resumedOutcome.proofreadContent)
    }

    @Test
    fun wholeChapterDisconnectRetryResumesDirectlyFromPartialStreamCheckpoint() = runBlocking {
        val firstHalf = "甲".repeat(500)
        val secondHalf = "乙".repeat(500)
        val fullText = "$firstHalf\n$secondHalf"
        val (book, ch) = createBookAndChapter(fullText)

        val retryPhase = AtomicBoolean(false)
        val server = startServer { req ->
            when {
                req.requestIndex == 0 -> SseReply(
                    // 首次请求流式输出前半段后模拟息屏断网
                    chunks = listOf("${AiProofreadProtocol.CONTENT_START}\n$firstHalf"),
                    finishReason = null,
                    dropConnectionMidStream = true,
                )
                !retryPhase.get() -> SseReply(
                    // 同次任务内的立即续写仍处于息屏无网状态，继续断流导致本次任务失败并保存段内断点
                    chunks = emptyList(),
                    finishReason = null,
                    dropConnectionMidStream = true,
                )
                else -> {
                    // 亮屏重试时必须直接携带 assistant 半截内容发起续写，不再重头请求
                    assertTrue(req.lastUserMessage.contains("中断"))
                    SseReply(
                        chunks = listOf("\n$secondHalf\n${AiProofreadProtocol.CONTENT_END}"),
                        finishReason = "stop",
                    )
                }
            }
        }
        val settings = localSettings(server.baseUrl, maxChunkChars = 0)

        try {
            AiProofreadEngine.proofreadChapter(book = book, chapter = ch, settings = settings)
            fail("Expected first attempt to fail after disconnect")
        } catch (_: NoStackTraceException) {
        }
        val requestsAfterFirstAttempt = server.requestCount
        retryPhase.set(true)

        val resumed = AiProofreadEngine.proofreadChapter(book = book, chapter = ch, settings = settings)
        // 重试仅发起 1 次续写请求即可补全整章，无需重头重新生成前半段
        assertEquals(requestsAfterFirstAttempt + 1, server.requestCount)
        assertEquals(fullText, resumed.proofreadContent)
    }

    @Test
    fun providerOrContextSwitchDiscardsCheckpointAndPreventsLeakage() = runBlocking {
        val original = "　　" + "甲".repeat(120) + "\n"
        val (book, ch) = createBookAndChapter(original)
        val memoMarker = "MEMO_SECRET_MARKER_A"

        // 服务 A 开启上下文与备忘录，返回含虚构备忘录标记的半截回复后断流
        val serverA = startServer { _ ->
            SseReply(
                chunks = listOf("${AiProofreadProtocol.CONTENT_START}\n$memoMarker" + "甲".repeat(40)),
                finishReason = null,
                dropConnectionMidStream = true,
            )
        }
        val settingsA = localSettings(serverA.baseUrl, maxChunkChars = 0).copy(
            includeContext = true,
            autoExtractContext = true,
            includeBookMemo = true,
        )
        try {
            AiProofreadEngine.proofreadChapter(book = book, chapter = ch, settings = settingsA)
            fail("Expected server A disconnect to fail")
        } catch (_: NoStackTraceException) {
        }

        // 切到服务 B 并关闭上下文：必须丢弃 A 的断点，B 仅收到 2 条消息（system + user）且不含 A 的半截标记
        val capturedMessages = CopyOnWriteArrayList<CapturedRequest>()
        val serverB = startServer { req ->
            capturedMessages.add(req)
            SseReply(
                chunks = listOf("${AiProofreadProtocol.CONTENT_START}\n$original\n${AiProofreadProtocol.CONTENT_END}"),
                finishReason = "stop",
            )
        }
        val settingsB = localSettings(serverB.baseUrl, maxChunkChars = 0).copy(
            includeContext = false,
            autoExtractContext = false,
            includeBookMemo = false,
        )
        val outB = AiProofreadEngine.proofreadChapter(book = book, chapter = ch, settings = settingsB)
        assertEquals(1, serverB.requestCount)
        assertEquals(2, capturedMessages.single().messageCount)
        assertFalse(capturedMessages.single().fullBody.contains(memoMarker))
        assertEquals(original, outB.proofreadContent)
    }

    @Test
    fun shortChapterLengthLimitDiscardsCheckpointSoRetrySendsFreshRequest() = runBlocking {
        val shortChapter = "　　" + "林清风推开石门，看见案上青玉令牌。".repeat(8) // 约 138 字（<= 800）
        val (book, ch) = createBookAndChapter(shortChapter)
        val server = startServer { req ->
            if (req.requestIndex == 0) {
                SseReply(
                    chunks = listOf("${AiProofreadProtocol.CONTENT_START}\n" + shortChapter.take(60)),
                    finishReason = "length",
                )
            } else {
                SseReply(
                    chunks = listOf("${AiProofreadProtocol.CONTENT_START}\n$shortChapter\n${AiProofreadProtocol.CONTENT_END}"),
                    finishReason = "stop",
                )
            }
        }
        val settings = localSettings(server.baseUrl, maxChunkChars = 0)

        try {
            AiProofreadEngine.proofreadChapter(book = book, chapter = ch, settings = settings)
            fail("Expected first short-chapter length truncation to fail")
        } catch (_: NoStackTraceException) {
        }
        assertEquals(1, server.requestCount)

        // 第二次重试不得卡在不可恢复的段内断点上，必须真实发出第 2 次请求并成功
        val retried = AiProofreadEngine.proofreadChapter(book = book, chapter = ch, settings = settings)
        assertEquals(2, server.requestCount)
        assertEquals(shortChapter, retried.proofreadContent)
    }

    @Test
    fun movedChapterKeepsIdentityManualEditBlocksRestoreAndUnchangedKeepsReverseMarker() = runBlocking {
        // 1) moved：校对 A 后在目录前插 B，A 从 0 移到 1，A 仍保有备份与已校对状态，B 不会被标成已校对
        val origA = "　　第一章A原文。\n"
        val fixedA = "　　第一章A校对后。\n"
        val (book, chA) = createBookAndChapter(origA, chapterUrlSuffix = "movedA")
        val applyA = AiProofreadEngine.applyResult(
            book = book,
            chapter = chA,
            proofreadContent = fixedA,
            extractedDelta = null,
            saveContext = false,
            expectedChapterUrl = chA.url,
            expectedSourceRaw = origA,
        )
        assertEquals(ApplyResultStatus.APPLIED, applyA)

        val chB = chA.copy(url = "${book.bookUrl}-insertedB", title = "新序章 B", index = 0)
        val movedA = chA.copy(index = 1)
        appDb.bookChapterDao.delByBook(book.bookUrl)
        appDb.bookChapterDao.insert(chB, movedA)
        BookHelp.saveText(book, chB, "　　新序章B正文。\n")
        BookHelp.saveText(book, movedA, fixedA)

        assertTrue(BookOriginalBackupStore.hasBackup(book.bookUrl, movedA.index, movedA.url))
        assertFalse(BookOriginalBackupStore.hasBackup(book.bookUrl, chB.index, chB.url))
        assertTrue(BookContextMemoryStore.isChapterProofread(book.bookUrl, movedA.index, movedA.url))
        assertFalse(BookContextMemoryStore.isChapterProofread(book.bookUrl, chB.index, chB.url))
        assertTrue(BookContextMemoryStore.isChapterProofread(book.bookUrl, movedA.index))
        assertFalse(BookContextMemoryStore.isChapterProofread(book.bookUrl, chB.index))

        // 2) edit：校对后再手工编辑 A，直接还原必须识别冲突并保留手改内容与备份，显式强制覆盖才还原
        val manualEditedA = "　　第一章A校对后又被用户手工润色。\n"
        BookHelp.saveText(book, movedA, manualEditedA)
        assertEquals(
            RestoreResultStatus.CONFLICT_MODIFIED_AFTER_PROOFREAD,
            AiProofreadEngine.restoreOriginalChecked(book, movedA, forceOverwrite = false),
        )
        assertFalse(AiProofreadEngine.restoreOriginal(book, movedA))
        assertEquals(manualEditedA, BookHelp.getContent(book, movedA))
        assertTrue(BookOriginalBackupStore.hasBackup(book.bookUrl, movedA.index, movedA.url))

        assertTrue(AiProofreadEngine.restoreOriginal(book, movedA, forceOverwrite = true))
        assertEquals(origA, BookHelp.getContent(book, movedA))
        assertFalse(BookOriginalBackupStore.hasBackup(book.bookUrl, movedA.index, movedA.url))

        // 3) reverse：已反转章节原样回写时必须跳过正文落盘，保留反转标记且可精确再反转回原正文
        val origRev = "　　第一段反转测试。\n　　第二段反转测试。\n"
        val (revBook, revCh) = createBookAndChapter(origRev, chapterUrlSuffix = "rev0")
        assertTrue(BookHelp.reverseContent(revBook, revCh))
        assertTrue(BookHelp.isContentReversed(revBook, revCh))
        val reversedText = BookHelp.getContent(revBook, revCh)!!
        val revApply = AiProofreadEngine.applyResult(
            book = revBook,
            chapter = revCh,
            proofreadContent = reversedText,
            extractedDelta = null,
            saveContext = false,
            expectedChapterUrl = revCh.url,
            expectedSourceRaw = reversedText,
        )
        assertEquals(ApplyResultStatus.APPLIED, revApply)
        assertTrue("Reversed marker must remain intact on unchanged writeback", BookHelp.isContentReversed(revBook, revCh))
        assertTrue(BookHelp.reverseContent(revBook, revCh))
        assertFalse(BookHelp.isContentReversed(revBook, revCh))
        assertEquals(origRev, BookHelp.getContent(revBook, revCh))
    }

    @Test
    fun explicitCancelPreventsOnReaderResumedFromRevivingTask() = runBlocking {
        val original = "　　" + "取消恢复对照测试正文。".repeat(12) + "\n"
        val (book, ch) = createBookAndChapter(original, chapterUrlSuffix = "cancelResume")
        val firstRequestStarted = CountDownLatch(1)
        val releaseFirstRequest = CountDownLatch(1)
        val server = startServer { req ->
            if (req.requestIndex == 0) {
                firstRequestStarted.countDown()
                releaseFirstRequest.await(5, TimeUnit.SECONDS).let { }
            }
            SseReply(
                chunks = listOf("${AiProofreadProtocol.CONTENT_START}\n$original\n${AiProofreadProtocol.CONTENT_END}"),
                finishReason = "stop",
            )
        }

        val prevProviders = AiProofreadConfig.getProviders()
        val prevActiveId = AiProofreadConfig.activeProviderId
        val prevAutoBg = AiProofreadConfig.autoBackground
        val prevAutoApply = AiProofreadConfig.autoApply
        try {
            val testProvider = AiProofreadProvider(
                id = "cancel-resume-test",
                name = "CancelResumeMock",
                apiUrl = "${server.baseUrl}/v1/chat/completions",
                apiKey = "",
                model = "loopback-mock-model",
                timeoutSeconds = 30,
                disableThinking = true,
            )
            AiProofreadConfig.saveProviders(listOf(testProvider), testProvider.id)
            AiProofreadConfig.autoBackground = true
            AiProofreadConfig.autoApply = false

            AiProofreadTaskManager.scheduleBackgroundProofread(book.bookUrl, ch.index)
            assertTrue("Expected initial background request to start", firstRequestStarted.await(5, TimeUnit.SECONDS))

            // 首次请求进行中显式取消，随后释放首请求并调用 onReaderResumed
            AiProofreadTaskManager.cancel(book.bookUrl, ch.index)
            releaseFirstRequest.countDown()
            AiProofreadTaskManager.onReaderResumed(book.bookUrl, ch.index)
            Thread.sleep(600)

            // 明确取消的任务绝不能被 onReaderResumed 自动复活
            assertEquals(1, server.requestCount)
            assertEquals(null, AiProofreadTaskManager.currentFor(book.bookUrl, ch.index))
        } finally {
            releaseFirstRequest.countDown()
            AiProofreadConfig.saveProviders(prevProviders, prevActiveId)
            AiProofreadConfig.autoBackground = prevAutoBg
            AiProofreadConfig.autoApply = prevAutoApply
        }
    }

    @Test
    fun backgroundTaskManagerEvictsStaleIndexStateAfterTocPrependSoInsertedChapterRuns() = runBlocking {
        val origA = "　　第一章A后台校对前原文。".repeat(6) + "\n"
        val fixedA = "　　第一章A后台校对后正文。".repeat(6) + "\n"
        val origB = "　　前插新序章B未校对原文。".repeat(6) + "\n"
        val fixedB = "　　前插新序章B后台校对后。".repeat(6) + "\n"
        val (book, chA) = createBookAndChapter(origA, chapterUrlSuffix = "bgMovedA")

        val requestedPrompts = CopyOnWriteArrayList<String>()
        val doneLatchA = CountDownLatch(1)
        val doneLatchB = CountDownLatch(1)
        val server = startServer { req ->
            val chunk = extractChunkFromPrompt(req.lastUserMessage)
            requestedPrompts.add(chunk)
            val replyBody = if (chunk.contains("新序章B")) fixedB else fixedA
            if (chunk.contains("新序章B")) doneLatchB.countDown() else doneLatchA.countDown()
            SseReply(
                chunks = listOf("${AiProofreadProtocol.CONTENT_START}\n$replyBody\n${AiProofreadProtocol.CONTENT_END}"),
                finishReason = "stop",
            )
        }

        val prevProviders = AiProofreadConfig.getProviders()
        val prevActiveId = AiProofreadConfig.activeProviderId
        val prevAutoBg = AiProofreadConfig.autoBackground
        val prevAutoApply = AiProofreadConfig.autoApply
        try {
            val testProvider = AiProofreadProvider(
                id = "bg-moved-test",
                name = "BgMovedMock",
                apiUrl = "${server.baseUrl}/v1/chat/completions",
                apiKey = "",
                model = "loopback-mock-model",
                timeoutSeconds = 30,
                disableThinking = true,
            )
            AiProofreadConfig.saveProviders(listOf(testProvider), testProvider.id)
            AiProofreadConfig.autoBackground = true
            AiProofreadConfig.autoApply = true

            // 1) A 在索引 0 完成后台校对并缓存 SUCCEEDED 状态
            AiProofreadTaskManager.scheduleBackgroundProofread(book.bookUrl, 0)
            assertTrue("Expected A background request", doneLatchA.await(5, TimeUnit.SECONDS))
            val deadlineA = System.currentTimeMillis() + 3000L
            while (System.currentTimeMillis() < deadlineA &&
                AiProofreadTaskManager.currentFor(book.bookUrl, 0, chA.url)?.status != AiProofreadTaskState.Status.SUCCEEDED
            ) {
                Thread.sleep(50)
            }
            assertEquals(fixedA, BookHelp.getContent(book, chA))

            // 2) 目录前插新章 B（索引 0），原章 A 移至索引 1
            val chB = chA.copy(url = "${book.bookUrl}-bgInsertedB", title = "新序章 B", index = 0)
            val movedA = chA.copy(index = 1)
            appDb.bookChapterDao.delByBook(book.bookUrl)
            appDb.bookChapterDao.insert(chB, movedA)
            BookHelp.saveText(book, chB, origB)
            BookHelp.saveText(book, movedA, fixedA)

            // currentFor 带新章节 URL 时绝不返回旧章 A 的内存态快照
            assertEquals(null, AiProofreadTaskManager.currentFor(book.bookUrl, 0, chB.url))

            // 3) 再次从索引 0 触发后台校对：必须自动淘汰索引 0 上属于 A 的旧 SUCCEEDED 状态，校对 B 且跳过索引 1 的 A
            AiProofreadTaskManager.scheduleBackgroundProofread(book.bookUrl, 0)
            assertTrue("Expected inserted B at index 0 to be proofread", doneLatchB.await(5, TimeUnit.SECONDS))
            val deadlineB = System.currentTimeMillis() + 3000L
            while (System.currentTimeMillis() < deadlineB && BookHelp.getContent(book, chB) != fixedB) {
                Thread.sleep(50)
            }
            assertEquals(fixedB, BookHelp.getContent(book, chB))
            assertEquals(2, server.requestCount)
        } finally {
            AiProofreadConfig.saveProviders(prevProviders, prevActiveId)
            AiProofreadConfig.autoBackground = prevAutoBg
            AiProofreadConfig.autoApply = prevAutoApply
        }
    }

    @Test
    fun backgroundAutoProofreadRetriesAndAutoDisablesAfterRepeatedFailures() = runBlocking {
        val orig0 = "　　后台自动重试测试第一章原文。".repeat(6) + "\n"
        val fixed0 = "　　后台自动重试测试第一章已修。".repeat(6) + "\n"
        val (book1, ch1) = createBookAndChapter(orig0, chapterUrlSuffix = "bgRetryOk")
        val retryOkServer = startServer { req ->
            if (req.requestIndex == 0) {
                SseReply(chunks = listOf("断"), finishReason = null, dropConnectionMidStream = true)
            } else {
                val reply = buildString {
                    appendLine(AiProofreadProtocol.CONTENT_START)
                    append(fixed0)
                    appendLine()
                    appendLine(AiProofreadProtocol.CONTENT_END)
                    appendLine(AiProofreadProtocol.SUMMARY_START)
                    appendLine("- [错字] “原文” -> “已修”")
                    append(AiProofreadProtocol.SUMMARY_END)
                }
                SseReply(chunks = listOf(reply), finishReason = "stop")
            }
        }

        val (book2, ch2_0) = createBookAndChapter("　　持续失败测试第一章。".repeat(6) + "\n", chapterUrlSuffix = "bgFail0")
        val ch2_1 = BookChapter(
            url = "local-loopback-chapter-${book2.bookUrl}-bgFail1",
            title = "第二章 测试",
            bookUrl = book2.bookUrl,
            index = 1,
        )
        appDb.bookChapterDao.insert(ch2_1)
        BookHelp.saveText(book2, ch2_1, "　　持续失败测试第二章。".repeat(6) + "\n")
        val alwaysFailServer = startServer { _ ->
            SseReply(chunks = listOf("断"), finishReason = null, dropConnectionMidStream = true)
        }

        val prevProviders = AiProofreadConfig.getProviders()
        val prevActiveId = AiProofreadConfig.activeProviderId
        val prevAutoBg = AiProofreadConfig.autoBackground
        val prevAutoApply = AiProofreadConfig.autoApply
        val prevDelayMs = AiProofreadTaskManager.backgroundRetryDelayMs
        try {
            AiProofreadTaskManager.backgroundRetryDelayMs = 50L
            val providerOk = AiProofreadProvider(
                id = "bg-retry-ok",
                name = "BgRetryOk",
                apiUrl = "${retryOkServer.baseUrl}/v1/chat/completions",
                apiKey = "",
                model = "loopback-mock-model",
                timeoutSeconds = 30,
                disableThinking = true,
            )
            AiProofreadConfig.saveProviders(listOf(providerOk), providerOk.id)
            AiProofreadConfig.autoBackground = true
            AiProofreadConfig.autoApply = true
            AiProofreadTaskManager.onBackgroundAutoEnabled()

            // 1) 偶发断流后自动重试成功：不关闭后台自动校对，并持久化修改说明
            AiProofreadTaskManager.scheduleBackgroundProofread(book1.bookUrl, ch1.index)
            val deadline1 = System.currentTimeMillis() + 5000L
            while (System.currentTimeMillis() < deadline1 &&
                AiProofreadTaskManager.currentFor(book1.bookUrl, ch1.index, ch1.url)?.status != AiProofreadTaskState.Status.SUCCEEDED
            ) {
                Thread.sleep(50)
            }
            assertEquals(2, retryOkServer.requestCount)
            assertTrue("Transient failure recovered by retry must keep autoBackground enabled", AiProofreadConfig.autoBackground)
            assertEquals(fixed0, BookHelp.getContent(book1, ch1))
            val savedRec = BookContextMemoryStore.load(book1.bookUrl, book1.name)
                .findChapterRecord(ch1.index, ch1.url)
            assertTrue(savedRec != null && savedRec.applied && savedRec.changeSummary.contains("已修"))

            // 2) 连续失败（首次 + 2 次自动重试）仍失败：自动关闭后台自动校对，且不再发起第二章请求
            val providerFail = providerOk.copy(
                id = "bg-retry-fail",
                name = "BgRetryFail",
                apiUrl = "${alwaysFailServer.baseUrl}/v1/chat/completions",
            )
            AiProofreadConfig.saveProviders(listOf(providerFail), providerFail.id)
            AiProofreadConfig.autoBackground = true
            AiProofreadTaskManager.onBackgroundAutoEnabled()
            AiProofreadTaskManager.scheduleBackgroundProofread(book2.bookUrl, ch2_0.index)

            val deadline2 = System.currentTimeMillis() + 6000L
            while (System.currentTimeMillis() < deadline2 && AiProofreadConfig.autoBackground) {
                Thread.sleep(50)
            }
            Thread.sleep(300)
            assertFalse("Persistent background failures must auto-disable autoBackground", AiProofreadConfig.autoBackground)
            assertEquals(1 + AiProofreadTaskManager.MAX_BACKGROUND_AUTO_RETRIES, alwaysFailServer.requestCount)
            assertEquals(
                AiProofreadTaskState.Status.FAILED,
                AiProofreadTaskManager.currentFor(book2.bookUrl, ch2_0.index, ch2_0.url)?.status,
            )
        } finally {
            quiet { AiProofreadTaskManager.cancel(book2.bookUrl, ch2_1.index, ch2_1.url) }
            AiProofreadTaskManager.backgroundRetryDelayMs = prevDelayMs
            AiProofreadConfig.saveProviders(prevProviders, prevActiveId)
            AiProofreadConfig.autoBackground = prevAutoBg
            AiProofreadConfig.autoApply = prevAutoApply
            AiProofreadTaskManager.onBackgroundAutoEnabled()
        }
    }

    @Test
    fun proofreadCatalogAndChangeSummarySurviveMemoryEvictionAndDistinguishAppliedVsUnapplied() = runBlocking {
        val original = "　　林青风推开旧木门，看见案上青玉令牌。\n"
        val fixed = "　　林清风推开旧木门，看见案上青玉令牌。\n"
        val (book, ch) = createBookAndChapter(original, chapterUrlSuffix = "catalogPersist")
        val server = startServer { _ ->
            val reply = """
                ${AiProofreadProtocol.CONTENT_START}
                $fixed${AiProofreadProtocol.CONTENT_END}
                ${AiProofreadProtocol.SUMMARY_START}
                - [错字] “林青风” -> “林清风”
                ${AiProofreadProtocol.SUMMARY_END}
            """.trimIndent()
            SseReply(chunks = listOf(reply), finishReason = "stop")
        }

        val prevAutoApply = AiProofreadConfig.autoApply
        try {
            AiProofreadConfig.autoApply = false
            val settings = localSettings(server.baseUrl, maxChunkChars = 0)
            AiProofreadTaskManager.start(
                bookUrl = book.bookUrl,
                chapterIndex = ch.index,
                sourceContent = null,
                initialStatusText = "连接中",
                missingChapterError = "缺章",
                settings = settings,
            )
            val deadline = System.currentTimeMillis() + 5000L
            while (System.currentTimeMillis() < deadline &&
                AiProofreadTaskManager.currentFor(book.bookUrl, ch.index, ch.url)?.status != AiProofreadTaskState.Status.SUCCEEDED
            ) {
                Thread.sleep(50)
            }
            val succeededOutcome = AiProofreadTaskManager.currentFor(book.bookUrl, ch.index, ch.url)?.outcome
            assertTrue(succeededOutcome != null)

            // 模拟内存 LRU 淘汰 / 应用重启：清空进程内任务状态
            AiProofreadTaskManager.clearState(book.bookUrl, ch.index)
            assertEquals(null, AiProofreadTaskManager.currentFor(book.bookUrl, ch.index, ch.url))

            val toc = appDb.bookChapterDao.getChapterList(book.bookUrl)
            val unappliedEntries = BookProofreadContext.buildProofreadCatalogEntries(
                context = BookContextMemoryStore.load(book.bookUrl, book.name),
                tocChapters = toc,
                liveStates = emptyList(),
            )
            assertEquals(1, unappliedEntries.size)
            assertFalse(unappliedEntries[0].applied)
            assertTrue(unappliedEntries[0].changeSummary.contains("林清风"))
            assertTrue(unappliedEntries[0].diffLine.isNotBlank())

            // 应用并保存：状态切换为已应用，且修改说明继续保留
            val status = AiProofreadEngine.applyResult(
                book = book,
                chapter = ch,
                proofreadContent = succeededOutcome!!.proofreadContent,
                extractedDelta = succeededOutcome.extractedDelta,
                saveContext = false,
                expectedChapterUrl = ch.url,
                expectedSourceRaw = original,
                changeSummary = succeededOutcome.changeSummary,
                diffLine = succeededOutcome.diffLine,
            )
            assertEquals(ApplyResultStatus.APPLIED, status)
            val appliedEntries = BookProofreadContext.buildProofreadCatalogEntries(
                context = BookContextMemoryStore.load(book.bookUrl, book.name),
                tocChapters = toc,
                liveStates = emptyList(),
            )
            assertEquals(1, appliedEntries.size)
            assertTrue(appliedEntries[0].applied)
            assertTrue(appliedEntries[0].changeSummary.contains("林清风"))

            // 还原原文后应从已校对目录移除
            assertTrue(AiProofreadEngine.restoreOriginal(book, ch))
            val afterRestore = BookProofreadContext.buildProofreadCatalogEntries(
                context = BookContextMemoryStore.load(book.bookUrl, book.name),
                tocChapters = toc,
                liveStates = emptyList(),
            )
            assertTrue(afterRestore.isEmpty())
        } finally {
            AiProofreadConfig.autoApply = prevAutoApply
        }
    }

    private fun extractChunkFromPrompt(userMessage: String): String {
        val marker = "=== 待校对的当前章节正文 ===\n"
        val raw = if (userMessage.contains(marker)) {
            userMessage.substringAfter(marker)
        } else {
            userMessage
        }
        return raw.removeSuffix("\n/no_think").removeSuffix("/no_think")
    }

    private fun startServer(handler: (CapturedRequest) -> SseReply): LocalSseServer {
        val server = LocalSseServer(handler)
        server.start()
        servers.add(server)
        return server
    }

    private data class CapturedRequest(
        val requestIndex: Int,
        val firstUserMessage: String,
        val lastUserMessage: String,
        val messageCount: Int,
        val fullBody: String = "",
    )

    private data class SseReply(
        val chunks: List<String>,
        val finishReason: String? = "stop",
        val dropConnectionMidStream: Boolean = false,
    )

    /**
     * 零外部依赖的轻量本地 SSE Mock 服务，绑定本机回环随机空闲端口。
     */
    private class LocalSseServer(
        private val handler: (CapturedRequest) -> SseReply,
    ) {
        private val gson = Gson()
        private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        private val serverSocket = ServerSocket(0, 16, loopback)
        private val counter = AtomicInteger(0)
        private val activeSockets = CopyOnWriteArrayList<Socket>()

        @Volatile
        private var closed = false

        val baseUrl: String
            get() = URI("http", null, loopback.hostAddress, serverSocket.localPort, null, null, null).toString()

        val requestCount: Int
            get() = counter.get()

        fun start() {
            thread(isDaemon = true, name = "ai-proofread-loopback-${serverSocket.localPort}") {
                while (!closed) {
                    val socket = try {
                        serverSocket.accept()
                    } catch (_: Exception) {
                        break
                    }
                    activeSockets.add(socket)
                    thread(isDaemon = true) {
                        try {
                            handleClient(socket)
                        } catch (_: Exception) {
                        } finally {
                            activeSockets.remove(socket)
                            try { socket.close() } catch (_: Throwable) {}
                        }
                    }
                }
            }
        }

        private fun handleClient(socket: Socket) {
            socket.soTimeout = 10_000
            val input = BufferedInputStream(socket.getInputStream())
            val headerBytes = ByteArrayOutputStream()
            var prev3 = 0
            var prev2 = 0
            var prev1 = 0
            while (true) {
                val b = input.read()
                if (b == -1) return
                headerBytes.write(b)
                if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) {
                    break
                }
                prev3 = prev2
                prev2 = prev1
                prev1 = b
            }
            val headersText = headerBytes.toString(StandardCharsets.UTF_8.name())
            val contentLength = headersText.lines()
                .firstOrNull { it.lowercase().startsWith("content-length:") }
                ?.substringAfter(':')
                ?.trim()
                ?.toIntOrNull()
                ?: 0
            val bodyBuf = ByteArray(contentLength)
            var readTotal = 0
            while (readTotal < contentLength) {
                val n = input.read(bodyBuf, readTotal, contentLength - readTotal)
                if (n <= 0) break
                readTotal += n
            }
            val bodyText = String(bodyBuf, 0, readTotal, StandardCharsets.UTF_8)
            val reqObj = runCatching { gson.fromJson(bodyText, JsonObject::class.java) }.getOrNull()
            val messages = reqObj?.getAsJsonArray("messages") ?: JsonArray()
            val userMessages = ArrayList<String>()
            for (elem in messages) {
                val obj = elem.asJsonObject
                if (obj.get("role")?.asString == "user") {
                    userMessages.add(obj.get("content")?.asString.orEmpty())
                }
            }
            val captured = CapturedRequest(
                requestIndex = counter.getAndIncrement(),
                firstUserMessage = userMessages.firstOrNull().orEmpty(),
                lastUserMessage = userMessages.lastOrNull().orEmpty(),
                messageCount = messages.size(),
                fullBody = bodyText,
            )
            val reply = handler(captured)
            writeSseResponse(socket.getOutputStream(), reply, socket)
        }

        private fun writeSseResponse(out: OutputStream, reply: SseReply, socket: Socket) {
            if (reply.dropConnectionMidStream) {
                // 使用带未完成 Content-Length 的响应并在中途强制 RST 断开，稳定复现 OkHttp 读流 IOException
                val ssePayload = buildSseBody(reply.chunks, finishReason = null, includeDone = false)
                val declaredLength = ssePayload.size + 4096
                val header = (
                    "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: text/event-stream; charset=utf-8\r\n" +
                        "Content-Length: $declaredLength\r\n" +
                        "Connection: close\r\n\r\n"
                    ).toByteArray(StandardCharsets.UTF_8)
                out.write(header)
                out.write(ssePayload)
                out.flush()
                try { socket.setSoLinger(true, 0) } catch (_: Throwable) {}
                try { socket.close() } catch (_: Throwable) {}
                return
            }

            val ssePayload = buildSseBody(reply.chunks, reply.finishReason, includeDone = true)
            val header = (
                "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: text/event-stream; charset=utf-8\r\n" +
                    "Content-Length: ${ssePayload.size}\r\n" +
                    "Connection: close\r\n\r\n"
                ).toByteArray(StandardCharsets.UTF_8)
            out.write(header)
            out.write(ssePayload)
            out.flush()
        }

        private fun buildSseBody(
            chunks: List<String>,
            finishReason: String?,
            includeDone: Boolean,
        ): ByteArray {
            val sb = StringBuilder()
            chunks.forEach { piece ->
                val delta = JsonObject().apply { addProperty("content", piece) }
                val choice = JsonObject().apply { add("delta", delta) }
                val frame = JsonObject().apply {
                    add("choices", JsonArray().apply { add(choice) })
                }
                sb.append("data: ").append(gson.toJson(frame)).append("\n\n")
            }
            if (finishReason != null) {
                val choice = JsonObject().apply {
                    add("delta", JsonObject())
                    addProperty("finish_reason", finishReason)
                }
                val frame = JsonObject().apply {
                    add("choices", JsonArray().apply { add(choice) })
                }
                sb.append("data: ").append(gson.toJson(frame)).append("\n\n")
            }
            if (includeDone) {
                sb.append("data: [DONE]\n\n")
            }
            return sb.toString().toByteArray(StandardCharsets.UTF_8)
        }

        fun close() {
            closed = true
            try { serverSocket.close() } catch (_: Throwable) {}
            activeSockets.forEach { try { it.close() } catch (_: Throwable) {} }
            activeSockets.clear()
        }
    }
}
