package io.legado.app.data

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import fi.iki.elonen.NanoHTTPD
import io.legado.app.constant.BookSourceType
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.rule.ContentRule
import io.legado.app.data.entities.rule.SearchRule
import io.legado.app.data.entities.rule.TocRule
import io.legado.app.help.config.AppConfig
import io.legado.app.help.source.BookSourceRevisionTarget
import io.legado.app.help.source.SourceHelp
import io.legado.app.model.similarity.ContentNormalizer
import io.legado.app.model.similarity.SimilarityFilterBenchmark
import io.legado.app.model.similarity.SimilarityFilterItemResult
import io.legado.app.model.similarity.SimilarityFilterSessionState
import io.legado.app.model.similarity.SimilarityFilterStatus
import io.legado.app.model.similarity.SourceSimilarityFilterManager
import io.legado.app.service.SourceSimilarityFilterService
import io.legado.app.ui.book.source.filter.buildConfirmedBatchActionSnapshot
import io.legado.app.ui.book.source.filter.computeDuplicateSelection
import io.legado.app.ui.book.source.filter.evaluateDisableConfirmationPreview
import io.legado.app.ui.book.source.filter.isBatchActionSnapshotStillValid
import io.legado.app.ui.book.source.filter.isNeedsManualReview
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class SourceSimilarityRevisionAndRestoreTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dbName = "similarity-review-${UUID.randomUUID()}"
    private var database: AppDatabase? = null

    private fun openDb(): AppDatabase = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
        .addMigrations(*DatabaseMigrations.migrations)
        .allowMainThreadQueries()
        .build()
        .also { database = it }

    @After
    fun tearDown() {
        database?.close()
        context.deleteDatabase(dbName)
    }

    @Test
    fun staleFilterResultDoesNotDisableReplacedSource() {
        val db = openDb()
        val urlReplaced = "https://replaced.example"
        val urlUnchanged = "https://unchanged.example"
        val urlMissing = "https://missing.example"

        val sourceA = BookSource(
            bookSourceUrl = urlReplaced,
            bookSourceName = "Old Source A",
            searchUrl = "/search?q={{key}}",
            enabled = true,
        )
        val sourceC = BookSource(
            bookSourceUrl = urlUnchanged,
            bookSourceName = "Bad Source C",
            searchUrl = "/search?q={{key}}",
            enabled = true,
        )
        db.bookSourceDao.insert(sourceA, sourceC)

        val oldSnapshotA = db.bookSourceDao.getBookSourcePart(urlReplaced)!!
        val snapshotC = db.bookSourceDao.getBookSourcePart(urlUnchanged)!!
        assertTrue(oldSnapshotA.sourceRevision.isNotBlank())
        assertTrue(snapshotC.sourceRevision.isNotBlank())

        // 离开结果页后，用同 URL 修订版 B 替换 A
        val sourceB = sourceA.copy(
            bookSourceName = "New Source B",
            searchUrl = "/v2/search?q={{key}}",
            lastUpdateTime = 2000L,
            enabled = true,
        )
        db.bookSourceDao.insert(sourceB)

        val currentPartB = db.bookSourceDao.getBookSourcePart(urlReplaced)!!
        assertNotEquals(oldSnapshotA.sourceRevision, currentPartB.sourceRevision)

        val result = SourceHelp.disableBookSourcesIfRevisionMatches(
            targets = listOf(
                BookSourceRevisionTarget(
                    bookSourceUrl = urlReplaced,
                    expectedRevision = oldSnapshotA.sourceRevision,
                ),
                BookSourceRevisionTarget(
                    bookSourceUrl = urlUnchanged,
                    expectedRevision = snapshotC.sourceRevision,
                ),
                BookSourceRevisionTarget(
                    bookSourceUrl = urlMissing,
                    expectedRevision = "rev-missing",
                ),
            ),
            db = db,
        )

        assertEquals(setOf(urlUnchanged), result.succeededUrls)
        assertEquals(setOf(urlReplaced), result.skippedChangedUrls)
        assertEquals(setOf(urlMissing), result.skippedMissingUrls)
        assertEquals(1, result.succeededCount)
        assertEquals(2, result.skippedCount)

        // 新书源 B 保持启用；仅版本匹配的 C 被禁用
        val preservedB = db.bookSourceDao.getBookSource(urlReplaced)!!
        assertEquals("New Source B", preservedB.bookSourceName)
        assertTrue(preservedB.enabled)

        val disabledC = db.bookSourceDao.getBookSource(urlUnchanged)!!
        assertFalse(disabledC.enabled)
    }

    @Test
    fun localHttp503Then200IsNotCachedAsBookNotFoundAndRecoversOnIncrementalRun() = runBlocking {
        val db = openDb()
        val failWith503 = AtomicBoolean(true)
        val chapterText = buildSampleChapterBody()
        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                if (failWith503.get()) {
                    return newFixedLengthResponse(
                        Response.Status.SERVICE_UNAVAILABLE,
                        "text/html; charset=utf-8",
                        "<html><body><h1>503 Service Unavailable</h1></body></html>",
                    )
                }
                val html = when (session.uri) {
                    "/search" -> """
                        <html><body>
                          <div class="item">
                            <a class="name" href="/book/1">青石河谷纪事</a>
                            <span class="author">示例作者</span>
                          </div>
                        </body></html>
                    """.trimIndent()
                    "/book/1" -> """
                        <html><body>
                          <ul class="toc">
                            <li><a href="/chapter/1">第2章 归途</a></li>
                          </ul>
                        </body></html>
                    """.trimIndent()
                    "/chapter/1" -> """
                        <html><body>
                          <div class="content">$chapterText</div>
                        </body></html>
                    """.trimIndent()
                    else -> "<html><body>Not Found</body></html>"
                }
                return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html)
            }
        }
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.listeningPort}"
            val source = BookSource(
                bookSourceUrl = baseUrl,
                bookSourceName = "Local 503 Source",
                searchUrl = "$baseUrl/search?q={{key}}",
                ruleSearch = SearchRule(
                    bookList = "class.item",
                    name = "class.name@text",
                    author = "class.author@text",
                    bookUrl = "class.name@href",
                ),
                ruleToc = TocRule(
                    chapterList = "class.toc@tag.li",
                    chapterName = "tag.a@text",
                    chapterUrl = "tag.a@href",
                ),
                ruleContent = ContentRule(
                    content = "class.content@text",
                ),
            )
            db.bookSourceDao.insert(source)
            val part = db.bookSourceDao.getBookSourcePart(baseUrl)!!
            val service = SourceSimilarityFilterService()

            val benchmarkRun1 = SimilarityFilterBenchmark(
                bookName = "青石河谷纪事",
                author = "示例作者",
                chapterTitle = "第2章 归途",
                rawContent = chapterText,
                timeoutSeconds = 15,
                incrementalOnly = false,
            )
            val result1 = service.evaluateOneSource(
                selected = part,
                benchmark = benchmarkRun1,
                benchmarkHash = benchmarkRun1.benchmarkHash,
                benchmarkClean = benchmarkRun1.normalizedContent.cleanText,
                benchmarkCleanLen = benchmarkRun1.normalizedContent.cleanLength,
                cachedRecord = null,
                globalSemaphore = Semaphore(2),
                hostSemaphores = ConcurrentHashMap(),
                perHostLimit = 2,
                db = db,
            )!!
            assertEquals(SimilarityFilterStatus.NETWORK_OR_ERROR, result1.status)
            assertFalse(result1.status.isContentMismatch)

            // 服务端恢复 200，增量模式不复用 503 异常记录，重新抓取并顺利通过
            failWith503.set(false)
            val cached = db.sourceSimilarityFilterRecordDao
                .getByBenchmarkHash(benchmarkRun1.benchmarkHash)
                .single { it.bookSourceUrl == baseUrl }
            val benchmarkRun2 = benchmarkRun1.copy(incrementalOnly = true)
            val result2 = service.evaluateOneSource(
                selected = part,
                benchmark = benchmarkRun2,
                benchmarkHash = benchmarkRun2.benchmarkHash,
                benchmarkClean = benchmarkRun2.normalizedContent.cleanText,
                benchmarkCleanLen = benchmarkRun2.normalizedContent.cleanLength,
                cachedRecord = cached,
                globalSemaphore = Semaphore(2),
                hostSemaphores = ConcurrentHashMap(),
                perHostLimit = 2,
                db = db,
            )!!
            assertFalse(result2.fromCache)
            assertEquals(SimilarityFilterStatus.PASSED, result2.status)
            assertEquals("青石河谷纪事", result2.matchedBookName)
            assertEquals("示例作者", result2.matchedAuthor)
            assertTrue(result2.similarity >= 0.95f)
        } finally {
            server.stop()
        }
    }

    @Test
    fun tightenedThresholdIncrementalRunRechecksSecondCandidateAfterEarlyPass() = runBlocking {
        val db = openDb()
        val exactBody = buildSampleChapterBody()
        // 构造约 72% 相似度的候选 1（每 14 字替换 1 字）与 100% 相似度的候选 2
        val chars = exactBody.toCharArray()
        for (i in chars.indices step 14) {
            if (chars[i] != '\n') chars[i] = '丙'
        }
        val noisyBody = String(chars)

        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                val html = when (session.uri) {
                    "/search" -> """
                        <html><body>
                          <div class="item">
                            <a class="name" href="/book/1">青石河谷纪事</a>
                            <span class="author">甲</span>
                          </div>
                          <div class="item">
                            <a class="name" href="/book/2">青石河谷纪事</a>
                            <span class="author">乙</span>
                          </div>
                        </body></html>
                    """.trimIndent()
                    "/book/1" -> """<html><body><ul class="toc"><li><a href="/ch/1">第2章 归途</a></li></ul></body></html>"""
                    "/book/2" -> """<html><body><ul class="toc"><li><a href="/ch/2">第2章 归途</a></li></ul></body></html>"""
                    "/ch/1" -> """<html><body><div class="content">$noisyBody</div></body></html>"""
                    "/ch/2" -> """<html><body><div class="content">$exactBody</div></body></html>"""
                    else -> "<html><body>404</body></html>"
                }
                return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html)
            }
        }
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.listeningPort}"
            val source = BookSource(
                bookSourceUrl = baseUrl,
                bookSourceName = "Two Candidate Source",
                searchUrl = "$baseUrl/search?q={{key}}",
                ruleSearch = SearchRule(
                    bookList = "class.item",
                    name = "class.name@text",
                    author = "class.author@text",
                    bookUrl = "class.name@href",
                ),
                ruleToc = TocRule(
                    chapterList = "class.toc@tag.li",
                    chapterName = "tag.a@text",
                    chapterUrl = "tag.a@href",
                ),
                ruleContent = ContentRule(
                    content = "class.content@text",
                ),
            )
            db.bookSourceDao.insert(source)
            val part = db.bookSourceDao.getBookSourcePart(baseUrl)!!
            val service = SourceSimilarityFilterService()

            // Run 1: minSimilarity = 0.65，候选 1 命中并通过后提前返回
            val benchLoose = SimilarityFilterBenchmark(
                bookName = "青石河谷纪事",
                chapterTitle = "第2章 归途",
                rawContent = exactBody,
                minSimilarity = 0.65f,
                timeoutSeconds = 15,
                incrementalOnly = false,
            )
            val run1 = service.evaluateOneSource(
                selected = part,
                benchmark = benchLoose,
                benchmarkHash = benchLoose.benchmarkHash,
                benchmarkClean = benchLoose.normalizedContent.cleanText,
                benchmarkCleanLen = benchLoose.normalizedContent.cleanLength,
                cachedRecord = null,
                globalSemaphore = Semaphore(2),
                hostSemaphores = ConcurrentHashMap(),
                perHostLimit = 2,
                db = db,
            )!!
            assertEquals(SimilarityFilterStatus.PASSED, run1.status)
            assertTrue("Expected candidate 1 similarity in [0.65, 0.85), got ${run1.similarity}", run1.similarity in 0.65f..0.84f)

            // Run 2: 阈值收紧至 0.85 + 增量模式，不得直接改判失败，应重查并命中候选 2 通过
            val cached = db.sourceSimilarityFilterRecordDao
                .getByBenchmarkHash(benchLoose.benchmarkHash)
                .single { it.bookSourceUrl == baseUrl }
            val benchStrict = benchLoose.copy(minSimilarity = 0.85f, incrementalOnly = true)
            val run2 = service.evaluateOneSource(
                selected = part,
                benchmark = benchStrict,
                benchmarkHash = benchStrict.benchmarkHash,
                benchmarkClean = benchStrict.normalizedContent.cleanText,
                benchmarkCleanLen = benchStrict.normalizedContent.cleanLength,
                cachedRecord = cached,
                globalSemaphore = Semaphore(2),
                hostSemaphores = ConcurrentHashMap(),
                perHostLimit = 2,
                db = db,
            )!!
            assertFalse(run2.fromCache)
            assertEquals(SimilarityFilterStatus.PASSED, run2.status)
            assertTrue("Expected candidate 2 similarity >= 0.95, got ${run2.similarity}", run2.similarity >= 0.95f)
        } finally {
            server.stop()
        }
    }

    @Test
    fun relaxedLengthRatioRechecksShorterCandidateAndLowSimilarityPreservesFingerprintForClustering() = runBlocking {
        val db = openDb()
        val unit = "甲乙丙丁戊"
        val benchBody = unit.repeat(200) // 1000 字
        val cand1200 = unit.repeat(240)  // 1200 字 (1.2x)
        val cand3000 = unit.repeat(600)  // 3000 字 (3.0x)

        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                val html = when (session.uri) {
                    "/search" -> """
                        <html><body>
                          <div class="item"><a class="name" href="/book/1">青石河谷纪事</a><span class="author">甲</span></div>
                          <div class="item"><a class="name" href="/book/2">青石河谷纪事</a><span class="author">乙</span></div>
                        </body></html>
                    """.trimIndent()
                    "/book/1" -> """<html><body><ul class="toc"><li><a href="/ch/1">第2章 归途</a></li></ul></body></html>"""
                    "/book/2" -> """<html><body><ul class="toc"><li><a href="/ch/2">第2章 归途</a></li></ul></body></html>"""
                    "/ch/1" -> """<html><body><div class="content">$cand1200</div></body></html>"""
                    "/ch/2" -> """<html><body><div class="content">$cand3000</div></body></html>"""
                    else -> "<html><body>404</body></html>"
                }
                return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html)
            }
        }
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.listeningPort}"
            val source = BookSource(
                bookSourceUrl = baseUrl,
                bookSourceName = "Multi Length Source",
                searchUrl = "$baseUrl/search?q={{key}}",
                ruleSearch = SearchRule(
                    bookList = "class.item",
                    name = "class.name@text",
                    author = "class.author@text",
                    bookUrl = "class.name@href",
                ),
                ruleToc = TocRule(
                    chapterList = "class.toc@tag.li",
                    chapterName = "tag.a@text",
                    chapterUrl = "tag.a@href",
                ),
                ruleContent = ContentRule(content = "class.content@text"),
            )
            db.bookSourceDao.insert(source)
            val part = db.bookSourceDao.getBookSourcePart(baseUrl)!!
            val service = SourceSimilarityFilterService()

            // Run 1: maxLengthRatio = 1.1 -> 两个候选均超长，优先缓存较接近 1.0x 的 1200 字候选并标记多候选
            val benchStrict = SimilarityFilterBenchmark(
                bookName = "青石河谷纪事",
                chapterTitle = "第2章 归途",
                rawContent = benchBody,
                maxLengthRatio = 1.1f,
                timeoutSeconds = 15,
                incrementalOnly = false,
            )
            val run1 = service.evaluateOneSource(
                selected = part,
                benchmark = benchStrict,
                benchmarkHash = benchStrict.benchmarkHash,
                benchmarkClean = benchStrict.normalizedContent.cleanText,
                benchmarkCleanLen = benchStrict.normalizedContent.cleanLength,
                cachedRecord = null,
                globalSemaphore = Semaphore(2),
                hostSemaphores = ConcurrentHashMap(),
                perHostLimit = 2,
                db = db,
            )!!
            assertEquals(SimilarityFilterStatus.LENGTH_MISMATCH, run1.status)
            assertEquals(1200, run1.candidateCleanLength)

            // Run 2: maxLengthRatio 放宽至 2.0 + 增量模式 -> 重查并通过 1200 字候选，与全量一致
            val cached = db.sourceSimilarityFilterRecordDao
                .getByBenchmarkHash(benchStrict.benchmarkHash)
                .single { it.bookSourceUrl == baseUrl }
            assertTrue(cached.hasMultipleCandidates)
            val benchRelaxed = benchStrict.copy(maxLengthRatio = 2.0f, incrementalOnly = true)
            val run2 = service.evaluateOneSource(
                selected = part,
                benchmark = benchRelaxed,
                benchmarkHash = benchRelaxed.benchmarkHash,
                benchmarkClean = benchRelaxed.normalizedContent.cleanText,
                benchmarkCleanLen = benchRelaxed.normalizedContent.cleanLength,
                cachedRecord = cached,
                globalSemaphore = Semaphore(2),
                hostSemaphores = ConcurrentHashMap(),
                perHostLimit = 2,
                db = db,
            )!!
            assertFalse(run2.fromCache)
            assertEquals(SimilarityFilterStatus.PASSED, run2.status)
            assertEquals(1200, run2.candidateCleanLength)
            assertNotNull(run2.contentFingerprint)

            // 验证不同域低分缓存升格通过后仍具备一致指纹并归入同一聚类
            val clusterAnnotated = SourceSimilarityFilterManager.annotateDuplicatePassedSources(
                listOf(
                    run2.copy(hostKey = "domain-a.example"),
                    run2.copy(
                        source = part.copy(bookSourceUrl = "https://domain-b.example", bookSourceName = "Domain B"),
                        hostKey = "domain-b.example",
                    ),
                )
            )
            assertEquals(1, clusterAnnotated.map { it.duplicateClusterId }.distinct().size)
        } finally {
            server.stop()
        }
    }

    @Test
    fun retainedSourceDisabledExternallySkipsClusterInPreCheckAndTransaction() {
        val db = openDb()
        val urlA = "https://same-site.example/a"
        val urlB = "https://same-site.example/b"
        db.bookSourceDao.insert(
            BookSource(bookSourceUrl = urlA, bookSourceName = "Source A", searchUrl = "/s?q={{key}}", enabled = true),
            BookSource(bookSourceUrl = urlB, bookSourceName = "Source B", searchUrl = "/s?q={{key}}", enabled = true),
        )
        val partA = db.bookSourceDao.getBookSourcePart(urlA)!!
        val partB = db.bookSourceDao.getBookSourcePart(urlB)!!

        val fp = 0x1234_5678_9ABC_DEF0L
        val results = SourceSimilarityFilterManager.annotateDuplicatePassedSources(
            listOf(
                SimilarityFilterItemResult(
                    source = partA,
                    status = SimilarityFilterStatus.PASSED,
                    similarity = 0.98f,
                    respondTime = 100L,
                    hostKey = "same-site.example",
                    contentFingerprint = fp,
                ),
                SimilarityFilterItemResult(
                    source = partB,
                    status = SimilarityFilterStatus.PASSED,
                    similarity = 0.95f,
                    respondTime = 180L,
                    hostKey = "same-site.example",
                    contentFingerprint = fp,
                ),
            )
        )
        val sessionState = SimilarityFilterSessionState(
            sessionId = 101L,
            running = false,
            finished = true,
            results = results,
            stateVersion = 1L,
        )

        // 对照组：A 保持启用 -> 勾选 B 并禁用，执行后仅剩 A 启用
        val liveControl = SourceHelp.loadLiveBookSourceSnapshots(listOf(urlA, urlB), db)
        val (selectedControl, resControl) = computeDuplicateSelection(results, emptySet(), emptyMap(), liveControl)
        assertEquals(setOf(urlB), selectedControl)
        assertEquals(1, resControl.added)
        val snapshotControl = buildConfirmedBatchActionSnapshot(sessionState, selectedControl)!!
        val execControl = SourceHelp.disableBookSourcesIfRevisionMatches(
            targets = snapshotControl.revisionTargets,
            db = db,
            clusterGuards = snapshotControl.clusterGuards,
        )
        assertEquals(setOf(urlB), execControl.succeededUrls)
        assertTrue(db.bookSourceDao.getBookSource(urlA)!!.enabled)
        assertFalse(db.bookSourceDao.getBookSource(urlB)!!.enabled)

        // 变化组：恢复 B 启用后，在书源管理里停用 A -> 勾选同站重复源跳过 B，预检报风险且事务拒绝禁用 B
        db.bookSourceDao.enable(urlB, true)
        db.bookSourceDao.enable(urlA, false)

        val liveAfterDisableA = SourceHelp.loadLiveBookSourceSnapshots(listOf(urlA, urlB), db)
        val (selectedAfterDisableA, resAfterDisableA) = computeDuplicateSelection(
            results = results,
            currentSelectedUrls = emptySet(),
            bookshelfCounts = emptyMap(),
            liveSourcesByUrl = liveAfterDisableA,
        )
        assertTrue(selectedAfterDisableA.isEmpty())
        assertEquals(0, resAfterDisableA.added)
        assertEquals(1, resAfterDisableA.skippedRetainedChanged)

        val preview = evaluateDisableConfirmationPreview(sessionState, setOf(urlB), liveAfterDisableA)!!
        assertEquals(1, preview.depletedClusterCount)
        assertEquals(1, preview.retainedChangedClusterCount)
        assertEquals(0, preview.actionableTargetCount)

        // 即使跳过 UI 预检直接提交旧快照，事务内保留源校验仍会跳过该组，保证启用数不为 0
        val execBlocked = SourceHelp.disableBookSourcesIfRevisionMatches(
            targets = snapshotControl.revisionTargets,
            db = db,
            clusterGuards = snapshotControl.clusterGuards,
        )
        assertEquals(0, execBlocked.succeededCount)
        assertEquals(setOf(urlB), execBlocked.skippedRetainedChangedUrls)
        assertFalse(db.bookSourceDao.getBookSource(urlA)!!.enabled)
        assertTrue(db.bookSourceDao.getBookSource(urlB)!!.enabled)
    }

    @Test
    fun queuedSourceReplacedWithNonTextIsExcludedFromEvaluationAndDisable() = runBlocking {
        val db = openDb()
        val url = "https://queued-type-change.example"
        db.bookSourceDao.insert(
            BookSource(
                bookSourceUrl = url,
                bookSourceName = "Originally Text",
                bookSourceType = BookSourceType.default,
                searchUrl = "/s?q={{key}}",
                enabled = true,
            )
        )
        val queuedSnapshot = db.bookSourceDao.getBookSourcePart(url)!!

        // 排队期间同 URL 被替换为听书（非文本）书源
        db.bookSourceDao.insert(
            BookSource(
                bookSourceUrl = url,
                bookSourceName = "Replaced Audio Source",
                bookSourceType = BookSourceType.audio,
                searchUrl = "/s?q={{key}}",
                enabled = true,
            )
        )
        val currentAudioPart = db.bookSourceDao.getBookSourcePart(url)!!

        val service = SourceSimilarityFilterService()
        val benchmark = SimilarityFilterBenchmark(
            bookName = "青石河谷纪事",
            chapterTitle = "第2章 归途",
            rawContent = buildSampleChapterBody(),
            timeoutSeconds = 15,
            incrementalOnly = false,
        )
        val evalResult = service.evaluateOneSource(
            selected = queuedSnapshot,
            benchmark = benchmark,
            benchmarkHash = benchmark.benchmarkHash,
            benchmarkClean = benchmark.normalizedContent.cleanText,
            benchmarkCleanLen = benchmark.normalizedContent.cleanLength,
            cachedRecord = null,
            globalSemaphore = Semaphore(2),
            hostSemaphores = ConcurrentHashMap(),
            perHostLimit = 2,
            db = db,
        )
        assertNull("排队时转为非文本的书源应直接排除而不进入结果列表", evalResult)

        // 即使直接拿最新 revision 调用批量禁用事务，也必须跳过非文本书源
        val disableResult = SourceHelp.disableBookSourcesIfRevisionMatches(
            targets = listOf(BookSourceRevisionTarget(url, currentAudioPart.sourceRevision)),
            db = db,
        )
        assertEquals(0, disableResult.succeededCount)
        assertEquals(setOf(url), disableResult.skippedNonTextUrls)
        assertTrue(db.bookSourceDao.getBookSource(url)!!.enabled)
    }

    @Test
    fun incompleteHalfChapterMeetingThresholdsStillRoutesToNeedsReview() = runBlocking {
        val db = openDb()
        val fullBody = buildSampleChapterBody()
        val halfBody = fullBody.take(fullBody.length / 2)

        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                val html = when (session.uri) {
                    "/search" -> """
                        <html><body>
                          <div class="item">
                            <a class="name" href="/book/1">青石河谷纪事</a>
                            <span class="author">示例作者</span>
                          </div>
                        </body></html>
                    """.trimIndent()
                    "/book/1" -> """
                        <html><body>
                          <ul class="toc">
                            <li><a href="/ch/1">第2章 归途(1/2)</a></li>
                          </ul>
                        </body></html>
                    """.trimIndent()
                    "/ch/1" -> """<html><body><div class="content">$halfBody</div></body></html>"""
                    else -> "<html><body>404</body></html>"
                }
                return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html)
            }
        }
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.listeningPort}"
            db.bookSourceDao.insert(buildLocalSource(baseUrl, "Half Chapter Source"))
            val part = db.bookSourceDao.getBookSourcePart(baseUrl)!!
            val service = SourceSimilarityFilterService()
            val benchmark = SimilarityFilterBenchmark(
                bookName = "青石河谷纪事",
                author = "示例作者",
                chapterTitle = "第2章 归途",
                rawContent = fullBody,
                timeoutSeconds = 15,
                incrementalOnly = false,
            )
            val result = service.evaluateOneSource(
                selected = part,
                benchmark = benchmark,
                benchmarkHash = benchmark.benchmarkHash,
                benchmarkClean = benchmark.normalizedContent.cleanText,
                benchmarkCleanLen = benchmark.normalizedContent.cleanLength,
                cachedRecord = null,
                globalSemaphore = Semaphore(2),
                hostSemaphores = ConcurrentHashMap(),
                perHostLimit = 2,
                db = db,
            )!!
            assertTrue("前半章默认阈值下相似度应 >= 0.65，实际 ${result.similarity}", result.similarity >= 0.65f)
            assertEquals(SimilarityFilterStatus.NETWORK_OR_ERROR, result.status)
            assertTrue(isNeedsManualReview(result))
            assertTrue(result.detail.contains("待复核"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun mismatchedSplitTotalsTwoVsThreeRoutesToNeedsReviewInsteadOfLowSimilarity() = runBlocking {
        val db = openDb()
        val fullBody = buildSampleChapterBody()
        val partTwoOfTwo = fullBody.substring(fullBody.length / 2)
        val third = fullBody.length / 3
        val part1Of3 = fullBody.substring(0, third)
        val part2Of3 = fullBody.substring(third, third * 2)
        val part3Of3 = fullBody.substring(third * 2)

        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                val html = when (session.uri) {
                    "/search" -> """
                        <html><body>
                          <div class="item">
                            <a class="name" href="/book/1">青石河谷纪事</a>
                            <span class="author">示例作者</span>
                          </div>
                        </body></html>
                    """.trimIndent()
                    "/book/1" -> """
                        <html><body>
                          <ul class="toc">
                            <li><a href="/ch/1">第2章 归途(1/3)</a></li>
                            <li><a href="/ch/2">第2章 归途(2/3)</a></li>
                            <li><a href="/ch/3">第2章 归途(3/3)</a></li>
                          </ul>
                        </body></html>
                    """.trimIndent()
                    "/ch/1" -> """<html><body><div class="content">$part1Of3</div></body></html>"""
                    "/ch/2" -> """<html><body><div class="content">$part2Of3</div></body></html>"""
                    "/ch/3" -> """<html><body><div class="content">$part3Of3</div></body></html>"""
                    else -> "<html><body>404</body></html>"
                }
                return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html)
            }
        }
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.listeningPort}"
            db.bookSourceDao.insert(buildLocalSource(baseUrl, "Three Split Source"))
            val part = db.bookSourceDao.getBookSourcePart(baseUrl)!!
            val service = SourceSimilarityFilterService()
            val benchmark = SimilarityFilterBenchmark(
                bookName = "青石河谷纪事",
                author = "示例作者",
                chapterTitle = "第2章 归途(2/2)",
                rawContent = partTwoOfTwo,
                timeoutSeconds = 15,
                incrementalOnly = false,
            )
            val result = service.evaluateOneSource(
                selected = part,
                benchmark = benchmark,
                benchmarkHash = benchmark.benchmarkHash,
                benchmarkClean = benchmark.normalizedContent.cleanText,
                benchmarkCleanLen = benchmark.normalizedContent.cleanLength,
                cachedRecord = null,
                globalSemaphore = Semaphore(2),
                hostSemaphores = ConcurrentHashMap(),
                perHostLimit = 2,
                db = db,
            )!!
            assertEquals(SimilarityFilterStatus.NETWORK_OR_ERROR, result.status)
            assertFalse(result.status.isContentMismatch)
            assertTrue(isNeedsManualReview(result))
            assertTrue(result.detail.contains("待复核"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun localHttp403Then200IsNotCachedAsBookNotFoundAndRecoversOnIncrementalRun() = runBlocking {
        val db = openDb()
        val failWith403 = AtomicBoolean(true)
        val searchHits = AtomicInteger(0)
        val chapterText = buildSampleChapterBody()
        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                if (session.uri == "/search") {
                    searchHits.incrementAndGet()
                    if (failWith403.get()) {
                        return newFixedLengthResponse(
                            Response.Status.FORBIDDEN,
                            "text/html; charset=utf-8",
                            "<html><body><h1>403 Forbidden</h1></body></html>",
                        )
                    }
                }
                val html = when (session.uri) {
                    "/search" -> """
                        <html><body>
                          <div class="item">
                            <a class="name" href="/book/1">青石河谷纪事</a>
                            <span class="author">示例作者</span>
                          </div>
                        </body></html>
                    """.trimIndent()
                    "/book/1" -> """<html><body><ul class="toc"><li><a href="/ch/1">第2章 归途</a></li></ul></body></html>"""
                    "/ch/1" -> """<html><body><div class="content">$chapterText</div></body></html>"""
                    else -> "<html><body>404</body></html>"
                }
                return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html)
            }
        }
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.listeningPort}"
            db.bookSourceDao.insert(buildLocalSource(baseUrl, "Local 403 Source"))
            val part = db.bookSourceDao.getBookSourcePart(baseUrl)!!
            val service = SourceSimilarityFilterService()

            val benchRun1 = SimilarityFilterBenchmark(
                bookName = "青石河谷纪事",
                author = "示例作者",
                chapterTitle = "第2章 归途",
                rawContent = chapterText,
                timeoutSeconds = 15,
                incrementalOnly = false,
            )
            val result1 = service.evaluateOneSource(
                selected = part,
                benchmark = benchRun1,
                benchmarkHash = benchRun1.benchmarkHash,
                benchmarkClean = benchRun1.normalizedContent.cleanText,
                benchmarkCleanLen = benchRun1.normalizedContent.cleanLength,
                cachedRecord = null,
                globalSemaphore = Semaphore(2),
                hostSemaphores = ConcurrentHashMap(),
                perHostLimit = 2,
                db = db,
            )!!
            assertEquals(SimilarityFilterStatus.NETWORK_OR_ERROR, result1.status)
            assertFalse(result1.status.isContentMismatch)
            assertEquals(1, searchHits.get())

            // 恢复 200 后，增量模式不得复用 403 为搜不到书，应重查并通过
            failWith403.set(false)
            val cached = db.sourceSimilarityFilterRecordDao
                .getByBenchmarkHash(benchRun1.benchmarkHash)
                .single { it.bookSourceUrl == baseUrl }
            val result2 = service.evaluateOneSource(
                selected = part,
                benchmark = benchRun1.copy(incrementalOnly = true),
                benchmarkHash = benchRun1.benchmarkHash,
                benchmarkClean = benchRun1.normalizedContent.cleanText,
                benchmarkCleanLen = benchRun1.normalizedContent.cleanLength,
                cachedRecord = cached,
                globalSemaphore = Semaphore(2),
                hostSemaphores = ConcurrentHashMap(),
                perHostLimit = 2,
                db = db,
            )!!
            assertFalse(result2.fromCache)
            assertEquals(SimilarityFilterStatus.PASSED, result2.status)
            assertEquals(2, searchHits.get())
        } finally {
            server.stop()
        }
    }

    @Test
    fun restoringRetainedSourceWhileConfirmDialogOpenDoesNotExpandDisableScopeBeyondConfirmedActionableUrls() {
        val db = openDb()
        val urlA = "https://same-site.example/a"
        val urlB = "https://same-site.example/b"
        val urlC = "https://independent.example/c"
        db.bookSourceDao.insert(
            BookSource(bookSourceUrl = urlA, bookSourceName = "Source A", searchUrl = "/s?q={{key}}", enabled = true),
            BookSource(bookSourceUrl = urlB, bookSourceName = "Source B", searchUrl = "/s?q={{key}}", enabled = true),
            BookSource(bookSourceUrl = urlC, bookSourceName = "Source C", searchUrl = "/s?q={{key}}", enabled = true),
        )
        val partA = db.bookSourceDao.getBookSourcePart(urlA)!!
        val partB = db.bookSourceDao.getBookSourcePart(urlB)!!
        val partC = db.bookSourceDao.getBookSourcePart(urlC)!!
        val fp = 0x1357_2468_9ACE_BDF0L
        val results = SourceSimilarityFilterManager.annotateDuplicatePassedSources(
            listOf(
                SimilarityFilterItemResult(
                    source = partA,
                    status = SimilarityFilterStatus.PASSED,
                    similarity = 0.98f,
                    respondTime = 100L,
                    hostKey = "same-site.example",
                    contentFingerprint = fp,
                ),
                SimilarityFilterItemResult(
                    source = partB,
                    status = SimilarityFilterStatus.PASSED,
                    similarity = 0.95f,
                    respondTime = 150L,
                    hostKey = "same-site.example",
                    contentFingerprint = fp,
                ),
                SimilarityFilterItemResult(
                    source = partC,
                    status = SimilarityFilterStatus.LOW_SIMILARITY,
                    similarity = 0.15f,
                    respondTime = 120L,
                    hostKey = "independent.example",
                ),
            )
        )
        val sessionState = SimilarityFilterSessionState(
            sessionId = 201L,
            running = false,
            finished = true,
            results = results,
            stateVersion = 1L,
        )

        // 筛选完成后停用保留源 A，手动勾选 B 与 C，生成弹窗预览
        db.bookSourceDao.enable(urlA, false)
        val selected = setOf(urlB, urlC)
        val liveAtPreview = SourceHelp.loadLiveBookSourceSnapshots(listOf(urlA, urlB, urlC), db)
        val preview = evaluateDisableConfirmationPreview(sessionState, selected, liveAtPreview)!!
        assertEquals(1, preview.actionableTargetCount)
        assertEquals(setOf(urlC), preview.snapshot.actionableTargetUrls)
        assertEquals(setOf(urlB), preview.snapshot.previewExcludedUrls)
        assertTrue(isBatchActionSnapshotStillValid(preview.snapshot, sessionState, selected))
        assertFalse(isBatchActionSnapshotStillValid(preview.snapshot, sessionState, setOf(urlC)))

        // 弹窗保持打开期间通过 DAO 恢复 A，再执行已确认快照 -> 仅禁用 C，不得扩大禁用 B
        db.bookSourceDao.enable(urlA, true)
        val execRestored = SourceHelp.disableBookSourcesIfRevisionMatches(
            targets = preview.snapshot.revisionTargets,
            db = db,
            clusterGuards = preview.snapshot.actionableClusterGuards,
        )
        assertEquals(setOf(urlC), execRestored.succeededUrls)
        assertEquals(1, execRestored.succeededCount)
        assertTrue("保留源恢复不得扩大本次写入范围导致 B 被禁用", db.bookSourceDao.getBookSource(urlB)!!.enabled)
        assertFalse(db.bookSourceDao.getBookSource(urlC)!!.enabled)

        // 对照组：A 保持停用时执行同样仅禁用 C
        db.bookSourceDao.enable(urlC, true)
        db.bookSourceDao.enable(urlA, false)
        val execControl = SourceHelp.disableBookSourcesIfRevisionMatches(
            targets = preview.snapshot.revisionTargets,
            db = db,
            clusterGuards = preview.snapshot.actionableClusterGuards,
        )
        assertEquals(setOf(urlC), execControl.succeededUrls)
        assertTrue(db.bookSourceDao.getBookSource(urlB)!!.enabled)
        assertFalse(db.bookSourceDao.getBookSource(urlC)!!.enabled)
    }

    @Test
    fun adOnlySecondSplitPartRoutesToNeedsReviewAndDoesNotReuseAsPassedOnIncrementalRun() = runBlocking {
        val db = openDb()
        val fullBody = buildSampleChapterBody()
        val firstHalf = fullBody.take(fullBody.length / 2)
        val secondHalf = fullBody.substring(fullBody.length / 2)
        val secondPartAdOnly = AtomicBoolean(true)

        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                val html = when (session.uri) {
                    "/search" -> """
                        <html><body>
                          <div class="item">
                            <a class="name" href="/book/1">青石河谷纪事</a>
                            <span class="author">示例作者</span>
                          </div>
                        </body></html>
                    """.trimIndent()
                    "/book/1" -> """
                        <html><body>
                          <ul class="toc">
                            <li><a href="/ch/1">第2章 归途(1/2)</a></li>
                            <li><a href="/ch/2">第2章 归途(2/2)</a></li>
                          </ul>
                        </body></html>
                    """.trimIndent()
                    "/ch/1" -> """<html><body><div class="content">$firstHalf</div></body></html>"""
                    "/ch/2" -> {
                        val body = if (secondPartAdOnly.get()) "请记住本站域名" else secondHalf
                        """<html><body><div class="content">$body</div></body></html>"""
                    }
                    else -> "<html><body>404</body></html>"
                }
                return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html)
            }
        }
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.listeningPort}"
            db.bookSourceDao.insert(buildLocalSource(baseUrl, "Ad Only Split Source"))
            val part = db.bookSourceDao.getBookSourcePart(baseUrl)!!
            val service = SourceSimilarityFilterService()
            val benchmark = SimilarityFilterBenchmark(
                bookName = "青石河谷纪事",
                author = "示例作者",
                chapterTitle = "第2章 归途",
                rawContent = fullBody,
                timeoutSeconds = 15,
                incrementalOnly = false,
            )

            // Run 1：第二节清洗后为空 -> 即使前半章满足 0.65 相似度与 0.5x 字数比也必须转待复核
            val run1 = service.evaluateOneSource(
                selected = part,
                benchmark = benchmark,
                benchmarkHash = benchmark.benchmarkHash,
                benchmarkClean = benchmark.normalizedContent.cleanText,
                benchmarkCleanLen = benchmark.normalizedContent.cleanLength,
                cachedRecord = null,
                globalSemaphore = Semaphore(2),
                hostSemaphores = ConcurrentHashMap(),
                perHostLimit = 2,
                db = db,
            )!!
            assertTrue("前半章默认阈值下相似度应 >= 0.65，实际 ${run1.similarity}", run1.similarity >= 0.65f)
            assertEquals(SimilarityFilterStatus.NETWORK_OR_ERROR, run1.status)
            assertTrue(isNeedsManualReview(run1))
            assertTrue(run1.matchedChapterTitle.contains("缺节"))
            assertTrue(run1.detail.contains("清洗后无正文"))

            // Run 2（增量）：第二节仍为广告，不得复用为 PASSED，持续转待复核
            val cached1 = db.sourceSimilarityFilterRecordDao
                .getByBenchmarkHash(benchmark.benchmarkHash)
                .single { it.bookSourceUrl == baseUrl }
            val run2 = service.evaluateOneSource(
                selected = part,
                benchmark = benchmark.copy(incrementalOnly = true),
                benchmarkHash = benchmark.benchmarkHash,
                benchmarkClean = benchmark.normalizedContent.cleanText,
                benchmarkCleanLen = benchmark.normalizedContent.cleanLength,
                cachedRecord = cached1,
                globalSemaphore = Semaphore(2),
                hostSemaphores = ConcurrentHashMap(),
                perHostLimit = 2,
                db = db,
            )!!
            assertFalse(run2.fromCache)
            assertEquals(SimilarityFilterStatus.NETWORK_OR_ERROR, run2.status)

            // Run 3（增量）：服务端恢复第二节真实正文 -> 重查并通过
            secondPartAdOnly.set(false)
            val cached2 = db.sourceSimilarityFilterRecordDao
                .getByBenchmarkHash(benchmark.benchmarkHash)
                .single { it.bookSourceUrl == baseUrl }
            val run3 = service.evaluateOneSource(
                selected = part,
                benchmark = benchmark.copy(incrementalOnly = true),
                benchmarkHash = benchmark.benchmarkHash,
                benchmarkClean = benchmark.normalizedContent.cleanText,
                benchmarkCleanLen = benchmark.normalizedContent.cleanLength,
                cachedRecord = cached2,
                globalSemaphore = Semaphore(2),
                hostSemaphores = ConcurrentHashMap(),
                perHostLimit = 2,
                db = db,
            )!!
            assertFalse(run3.fromCache)
            assertEquals(SimilarityFilterStatus.PASSED, run3.status)
            assertEquals("第2章 归途(1/2) + 第2章 归途(2/2)", run3.matchedChapterTitle)
            assertTrue(run3.similarity >= 0.99f)
        } finally {
            server.stop()
        }
    }

    @Test
    fun paginatedContentObeysSingleConcurrencyAndPerHostLimitDuringFilter() = runBlocking {
        val db = openDb()
        val fullBody = buildSampleChapterBody()
        val third = fullBody.length / 3
        val page1 = fullBody.substring(0, third)
        val page2 = fullBody.substring(third, third * 2)
        val page3 = fullBody.substring(third * 2)
        val inFlight = AtomicInteger(0)
        val maxInFlight = AtomicInteger(0)

        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                if (session.uri == "/ch/1/p2" || session.uri == "/ch/1/p3") {
                    val cur = inFlight.incrementAndGet()
                    while (true) {
                        val prev = maxInFlight.get()
                        if (cur <= prev || maxInFlight.compareAndSet(prev, cur)) break
                    }
                    try {
                        Thread.sleep(400L)
                    } finally {
                        inFlight.decrementAndGet()
                    }
                }
                val html = when (session.uri) {
                    "/search" -> """
                        <html><body>
                          <div class="item">
                            <a class="name" href="/book/1">青石河谷纪事</a>
                            <span class="author">示例作者</span>
                          </div>
                        </body></html>
                    """.trimIndent()
                    "/book/1" -> """<html><body><ul class="toc"><li><a href="/ch/1">第2章 归途</a></li></ul></body></html>"""
                    "/ch/1" -> """
                        <html><body>
                          <div class="content">$page1</div>
                          <div class="next-pages">
                            <a class="next" href="/ch/1/p2">第2页</a>
                            <a class="next" href="/ch/1/p3">第3页</a>
                          </div>
                        </body></html>
                    """.trimIndent()
                    "/ch/1/p2" -> """<html><body><div class="content">$page2</div></body></html>"""
                    "/ch/1/p3" -> """<html><body><div class="content">$page3</div></body></html>"""
                    else -> "<html><body>404</body></html>"
                }
                return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html)
            }
        }
        server.start()
        val previousThreadCount = AppConfig.threadCount
        AppConfig.threadCount = 3
        try {
            val baseUrl = "http://127.0.0.1:${server.listeningPort}"
            val source = buildLocalSource(baseUrl, "Paginated Content Source").copy(
                ruleContent = ContentRule(
                    content = "class.content@text",
                    nextContentUrl = "class.next@href",
                ),
            )
            db.bookSourceDao.insert(source)
            val part = db.bookSourceDao.getBookSourcePart(baseUrl)!!
            val service = SourceSimilarityFilterService()
            val benchmark = SimilarityFilterBenchmark(
                bookName = "青石河谷纪事",
                author = "示例作者",
                chapterTitle = "第2章 归途",
                rawContent = fullBody,
                concurrency = 1,
                perHostLimit = 1,
                timeoutSeconds = 15,
                incrementalOnly = false,
            )

            val result = service.evaluateOneSource(
                selected = part,
                benchmark = benchmark,
                benchmarkHash = benchmark.benchmarkHash,
                benchmarkClean = benchmark.normalizedContent.cleanText,
                benchmarkCleanLen = benchmark.normalizedContent.cleanLength,
                cachedRecord = null,
                globalSemaphore = Semaphore(1),
                hostSemaphores = ConcurrentHashMap(),
                perHostLimit = 1,
                db = db,
            )!!
            assertEquals(SimilarityFilterStatus.PASSED, result.status)
            assertTrue("Expected similarity >= 0.99, got ${result.similarity}", result.similarity >= 0.99f)
            assertEquals(benchmark.normalizedContent.cleanLength, result.candidateCleanLength)
            assertEquals("总并发与同域上限为 1 时分页请求不得并发突破 1", 1, maxInFlight.get())
        } finally {
            AppConfig.threadCount = previousThreadCount
            server.stop()
        }
    }

    @Test
    fun searchRuleWithRetryOptionStopsImmediateRetryOn403InStrictFilterMode() = runBlocking {
        val db = openDb()
        val failWith403 = AtomicBoolean(true)
        val searchHits = AtomicInteger(0)
        val chapterText = buildSampleChapterBody()
        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                if (session.uri == "/search") {
                    searchHits.incrementAndGet()
                    if (failWith403.get()) {
                        return newFixedLengthResponse(
                            Response.Status.FORBIDDEN,
                            "text/html; charset=utf-8",
                            "<html><body><h1>403 Forbidden</h1></body></html>",
                        )
                    }
                }
                val html = when (session.uri) {
                    "/search" -> """
                        <html><body>
                          <div class="item">
                            <a class="name" href="/book/1">青石河谷纪事</a>
                            <span class="author">示例作者</span>
                          </div>
                        </body></html>
                    """.trimIndent()
                    "/book/1" -> """<html><body><ul class="toc"><li><a href="/ch/1">第2章 归途</a></li></ul></body></html>"""
                    "/ch/1" -> """<html><body><div class="content">$chapterText</div></body></html>"""
                    else -> "<html><body>404</body></html>"
                }
                return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html)
            }
        }
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.listeningPort}"
            val sourceWithRetry = buildLocalSource(baseUrl, "Retry 403 Source").copy(
                searchUrl = """$baseUrl/search?q={{key}},{"retry":2}""",
            )
            db.bookSourceDao.insert(sourceWithRetry)
            val part = db.bookSourceDao.getBookSourcePart(baseUrl)!!
            val service = SourceSimilarityFilterService()
            val benchmark = SimilarityFilterBenchmark(
                bookName = "青石河谷纪事",
                author = "示例作者",
                chapterTitle = "第2章 归途",
                rawContent = chapterText,
                timeoutSeconds = 15,
                incrementalOnly = false,
            )

            val run1 = service.evaluateOneSource(
                selected = part,
                benchmark = benchmark,
                benchmarkHash = benchmark.benchmarkHash,
                benchmarkClean = benchmark.normalizedContent.cleanText,
                benchmarkCleanLen = benchmark.normalizedContent.cleanLength,
                cachedRecord = null,
                globalSemaphore = Semaphore(2),
                hostSemaphores = ConcurrentHashMap(),
                perHostLimit = 2,
                db = db,
            )!!
            assertEquals(SimilarityFilterStatus.NETWORK_OR_ERROR, run1.status)
            assertEquals("严格过滤模式下 {\"retry\":2} 遇到 403 应停止底层立即重试，仅发 1 次请求", 1, searchHits.get())

            // 恢复 200 后增量重查通过，总请求数为 2
            failWith403.set(false)
            val cached = db.sourceSimilarityFilterRecordDao
                .getByBenchmarkHash(benchmark.benchmarkHash)
                .single { it.bookSourceUrl == baseUrl }
            val run2 = service.evaluateOneSource(
                selected = part,
                benchmark = benchmark.copy(incrementalOnly = true),
                benchmarkHash = benchmark.benchmarkHash,
                benchmarkClean = benchmark.normalizedContent.cleanText,
                benchmarkCleanLen = benchmark.normalizedContent.cleanLength,
                cachedRecord = cached,
                globalSemaphore = Semaphore(2),
                hostSemaphores = ConcurrentHashMap(),
                perHostLimit = 2,
                db = db,
            )!!
            assertFalse(run2.fromCache)
            assertEquals(SimilarityFilterStatus.PASSED, run2.status)
            assertEquals(2, searchHits.get())
        } finally {
            server.stop()
        }
    }

    @Test
    fun singleThreadPureJsSourceAjaxAllAndAjaxTestAllDoNotDeadlockAndHonorSingleConcurrency() = runBlocking {
        val db = openDb()
        val hits = AtomicInteger(0)
        val inFlight = AtomicInteger(0)
        val maxInFlight = AtomicInteger(0)
        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                hits.incrementAndGet()
                val cur = inFlight.incrementAndGet()
                while (true) {
                    val prev = maxInFlight.get()
                    if (cur <= prev || maxInFlight.compareAndSet(prev, cur)) break
                }
                try {
                    Thread.sleep(250L)
                } finally {
                    inFlight.decrementAndGet()
                }
                return newFixedLengthResponse(Response.Status.OK, "text/plain; charset=utf-8", "ok-${session.uri}")
            }
        }
        server.start()
        val prevThreadCount = AppConfig.threadCount
        AppConfig.threadCount = 3
        val singleThreadDispatcher = Executors.newFixedThreadPool(1).asCoroutineDispatcher()
        try {
            val baseUrl = "http://127.0.0.1:${server.listeningPort}"
            val jsSource = BookSource(
                bookSourceUrl = baseUrl,
                bookSourceName = "Pure JS AjaxAll Source",
                mainJs = """
                    function search(key, page) {
                        java.ajaxAll(["$baseUrl/a1", "$baseUrl/a2"]);
                        java.ajaxTestAll(["$baseUrl/t1", "$baseUrl/t2"], 3000);
                        return [];
                    }
                """.trimIndent(),
            )
            db.bookSourceDao.insert(jsSource)
            val part = db.bookSourceDao.getBookSourcePart(baseUrl)!!
            val service = SourceSimilarityFilterService()
            val benchmark = SimilarityFilterBenchmark(
                bookName = "青石河谷纪事",
                chapterTitle = "第2章 归途",
                rawContent = buildSampleChapterBody(),
                concurrency = 1,
                perHostLimit = 1,
                timeoutSeconds = 5,
                incrementalOnly = false,
            )

            // 复用与服务 concurrency=1 相同的单线程调度器，验证不死锁且并发峰值严格为 1
            val result = withContext(singleThreadDispatcher) {
                withTimeout(5_000L) {
                    service.evaluateOneSource(
                        selected = part,
                        benchmark = benchmark,
                        benchmarkHash = benchmark.benchmarkHash,
                        benchmarkClean = benchmark.normalizedContent.cleanText,
                        benchmarkCleanLen = benchmark.normalizedContent.cleanLength,
                        cachedRecord = null,
                        globalSemaphore = Semaphore(1),
                        hostSemaphores = ConcurrentHashMap(),
                        perHostLimit = 1,
                        db = db,
                    )!!
                }
            }
            assertEquals(SimilarityFilterStatus.BOOK_NOT_FOUND, result.status)
            assertEquals("单线程纯 JS 源 ajaxAll + ajaxTestAll 应完整执行全部 4 个请求", 4, hits.get())
            assertEquals("单线程过滤下 JS 批量请求并发峰值不得超过 1", 1, maxInFlight.get())
        } finally {
            singleThreadDispatcher.close()
            AppConfig.threadCount = prevThreadCount
            server.stop()
        }
    }

    @Test
    fun hexTypedSearchUrlWithRetryOn403RoutesToNeedsReviewAndRecoversOnIncrementalRun() = runBlocking {
        val db = openDb()
        val failWith403 = AtomicBoolean(true)
        val searchHits = AtomicInteger(0)
        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                if (session.uri == "/search") {
                    searchHits.incrementAndGet()
                    if (failWith403.get()) {
                        return newFixedLengthResponse(
                            Response.Status.FORBIDDEN,
                            "text/html; charset=utf-8",
                            "<html><body>403 Forbidden</body></html>",
                        )
                    }
                    return newFixedLengthResponse(
                        Response.Status.OK,
                        "application/octet-stream",
                        "ok-bytes",
                    )
                }
                return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "404")
            }
        }
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.listeningPort}"
            val hexSource = buildLocalSource(baseUrl, "Hex Search Source").copy(
                searchUrl = """$baseUrl/search?q={{key}},{"type":"hex","retry":2}""",
            )
            db.bookSourceDao.insert(hexSource)
            val part = db.bookSourceDao.getBookSourcePart(baseUrl)!!
            val service = SourceSimilarityFilterService()
            val benchmark = SimilarityFilterBenchmark(
                bookName = "青石河谷纪事",
                chapterTitle = "第2章 归途",
                rawContent = buildSampleChapterBody(),
                timeoutSeconds = 15,
                incrementalOnly = false,
            )

            // Run 1：type=hex 遇 403 必须在字节转换前识别受限状态并停止重试，落待复核而非搜不到书
            val run1 = service.evaluateOneSource(
                selected = part,
                benchmark = benchmark,
                benchmarkHash = benchmark.benchmarkHash,
                benchmarkClean = benchmark.normalizedContent.cleanText,
                benchmarkCleanLen = benchmark.normalizedContent.cleanLength,
                cachedRecord = null,
                globalSemaphore = Semaphore(2),
                hostSemaphores = ConcurrentHashMap(),
                perHostLimit = 2,
                db = db,
            )!!
            assertEquals(SimilarityFilterStatus.NETWORK_OR_ERROR, run1.status)
            assertFalse(run1.status.isContentMismatch)
            assertEquals(1, searchHits.get())

            // Run 2（增量）：服务端恢复 200 后，不得复用缓存，必须重新发起第 2 次请求
            failWith403.set(false)
            val cached = db.sourceSimilarityFilterRecordDao
                .getByBenchmarkHash(benchmark.benchmarkHash)
                .single { it.bookSourceUrl == baseUrl }
            val run2 = service.evaluateOneSource(
                selected = part,
                benchmark = benchmark.copy(incrementalOnly = true),
                benchmarkHash = benchmark.benchmarkHash,
                benchmarkClean = benchmark.normalizedContent.cleanText,
                benchmarkCleanLen = benchmark.normalizedContent.cleanLength,
                cachedRecord = cached,
                globalSemaphore = Semaphore(2),
                hostSemaphores = ConcurrentHashMap(),
                perHostLimit = 2,
                db = db,
            )!!
            assertFalse(run2.fromCache)
            assertEquals(SimilarityFilterStatus.BOOK_NOT_FOUND, run2.status)
            assertEquals(2, searchHits.get())
        } finally {
            server.stop()
        }
    }

    @Test
    fun paginationPromptOnlySecondSplitPartRoutesToNeedsReviewAndRecoversOnIncrementalRun() = runBlocking {
        val fullBody = buildSampleChapterBody()
        verifyPaginationPromptRecovery(fullBody, splitAt = fullBody.length / 2)
    }

    @Test
    fun incrementalRunKeepsShortSecondPartAfterPaginationPrompt() = runBlocking {
        val firstPart = buildSampleChapterBody()
        verifyPaginationPromptRecovery(
            fullBody = firstPart + "林远转身离去。",
            splitAt = firstPart.length,
            restoredPrefix = "【本章未完，请点击下一页继续阅读】",
        )
    }

    private suspend fun verifyPaginationPromptRecovery(
        fullBody: String,
        splitAt: Int,
        restoredPrefix: String = "",
    ) {
        val db = openDb()
        val firstPart = fullBody.take(splitAt)
        val secondPart = restoredPrefix + fullBody.substring(splitAt)
        val secondPartPromptOnly = AtomicBoolean(true)

        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                val html = when (session.uri) {
                    "/search" -> """
                        <html><body>
                          <div class="item">
                            <a class="name" href="/book/1">青石河谷纪事</a>
                            <span class="author">示例作者</span>
                          </div>
                        </body></html>
                    """.trimIndent()
                    "/book/1" -> """
                        <html><body>
                          <ul class="toc">
                            <li><a href="/ch/1">第2章 归途(1/2)</a></li>
                            <li><a href="/ch/2">第2章 归途(2/2)</a></li>
                          </ul>
                        </body></html>
                    """.trimIndent()
                    "/ch/1" -> """<html><body><div class="content">$firstPart</div></body></html>"""
                    "/ch/2" -> {
                        val body = if (secondPartPromptOnly.get()) "本章未完，请点击下一页继续阅读" else secondPart
                        """<html><body><div class="content">$body</div></body></html>"""
                    }
                    else -> "<html><body>404</body></html>"
                }
                return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html)
            }
        }
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.listeningPort}"
            db.bookSourceDao.insert(buildLocalSource(baseUrl, "Pagination Prompt Split Source"))
            val part = db.bookSourceDao.getBookSourcePart(baseUrl)!!
            val service = SourceSimilarityFilterService()
            val benchmark = SimilarityFilterBenchmark(
                bookName = "青石河谷纪事",
                author = "示例作者",
                chapterTitle = "第2章 归途",
                rawContent = fullBody,
                timeoutSeconds = 15,
                incrementalOnly = false,
            )

            // Run 1：第二节仅为「本章未完，请点击下一页继续阅读」-> 完整清洗为空节并转待复核
            val run1 = service.evaluateOneSource(
                selected = part,
                benchmark = benchmark,
                benchmarkHash = benchmark.benchmarkHash,
                benchmarkClean = benchmark.normalizedContent.cleanText,
                benchmarkCleanLen = benchmark.normalizedContent.cleanLength,
                cachedRecord = null,
                globalSemaphore = Semaphore(2),
                hostSemaphores = ConcurrentHashMap(),
                perHostLimit = 2,
                db = db,
            )!!
            assertEquals(SimilarityFilterStatus.NETWORK_OR_ERROR, run1.status)
            assertTrue(isNeedsManualReview(run1))
            assertTrue(run1.matchedChapterTitle.contains("缺节"))
            assertEquals(ContentNormalizer.normalize(firstPart).cleanLength, run1.candidateCleanLength)

            // Run 2（增量）：服务端恢复第二节真实正文 -> 重查并通过
            secondPartPromptOnly.set(false)
            val cached = db.sourceSimilarityFilterRecordDao
                .getByBenchmarkHash(benchmark.benchmarkHash)
                .single { it.bookSourceUrl == baseUrl }
            val run2 = service.evaluateOneSource(
                selected = part,
                benchmark = benchmark.copy(incrementalOnly = true),
                benchmarkHash = benchmark.benchmarkHash,
                benchmarkClean = benchmark.normalizedContent.cleanText,
                benchmarkCleanLen = benchmark.normalizedContent.cleanLength,
                cachedRecord = cached,
                globalSemaphore = Semaphore(2),
                hostSemaphores = ConcurrentHashMap(),
                perHostLimit = 2,
                db = db,
            )!!
            assertFalse(run2.fromCache)
            assertEquals(SimilarityFilterStatus.PASSED, run2.status)
            assertEquals(benchmark.normalizedContent.cleanLength, run2.candidateCleanLength)
            assertTrue(run2.similarity >= 0.99f)
        } finally {
            server.stop()
        }
    }

    @Test
    fun incompleteSingleSplitPartReturningEmptyBodyRoutesToNeedsReviewAndRecoversOnIncrementalRun() = runBlocking {
        val db = openDb()
        val fullBody = buildSampleChapterBody()
        val firstHalf = fullBody.take(fullBody.length / 2)
        val secondHalf = fullBody.substring(fullBody.length / 2)
        val brokenIncomplete = AtomicBoolean(true)

        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                val html = when (session.uri) {
                    "/search" -> """
                        <html><body>
                          <div class="item">
                            <a class="name" href="/book/1">青石河谷纪事</a>
                            <span class="author">示例作者</span>
                          </div>
                        </body></html>
                    """.trimIndent()
                    "/book/1" -> if (brokenIncomplete.get()) {
                        """
                            <html><body>
                              <ul class="toc">
                                <li><a href="/ch/1">第2章 归途(1/2)</a></li>
                              </ul>
                            </body></html>
                        """.trimIndent()
                    } else {
                        """
                            <html><body>
                              <ul class="toc">
                                <li><a href="/ch/1">第2章 归途(1/2)</a></li>
                                <li><a href="/ch/2">第2章 归途(2/2)</a></li>
                              </ul>
                            </body></html>
                        """.trimIndent()
                    }
                    "/ch/1" -> if (brokenIncomplete.get()) {
                        """<html><body><div class="content"></div></body></html>"""
                    } else {
                        """<html><body><div class="content">$firstHalf</div></body></html>"""
                    }
                    "/ch/2" -> """<html><body><div class="content">$secondHalf</div></body></html>"""
                    else -> "<html><body>404</body></html>"
                }
                return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html)
            }
        }
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.listeningPort}"
            db.bookSourceDao.insert(buildLocalSource(baseUrl, "Empty Incomplete Split Source"))
            val part = db.bookSourceDao.getBookSourcePart(baseUrl)!!
            val service = SourceSimilarityFilterService()
            val benchmark = SimilarityFilterBenchmark(
                bookName = "青石河谷纪事",
                author = "示例作者",
                chapterTitle = "第2章 归途",
                rawContent = fullBody,
                timeoutSeconds = 15,
                incrementalOnly = false,
            )

            // Run 1：目录仅有 (1/2) 且该节为空（触发 ContentEmptyException）-> 归入待复核而非确定字数不符
            val run1 = service.evaluateOneSource(
                selected = part,
                benchmark = benchmark,
                benchmarkHash = benchmark.benchmarkHash,
                benchmarkClean = benchmark.normalizedContent.cleanText,
                benchmarkCleanLen = benchmark.normalizedContent.cleanLength,
                cachedRecord = null,
                globalSemaphore = Semaphore(2),
                hostSemaphores = ConcurrentHashMap(),
                perHostLimit = 2,
                db = db,
            )!!
            assertEquals(SimilarityFilterStatus.NETWORK_OR_ERROR, run1.status)
            assertFalse(run1.status.isContentMismatch)
            assertTrue(isNeedsManualReview(run1))

            // Run 2（增量）：补齐两节正常正文后增量重查必须通过
            brokenIncomplete.set(false)
            val cached = db.sourceSimilarityFilterRecordDao
                .getByBenchmarkHash(benchmark.benchmarkHash)
                .single { it.bookSourceUrl == baseUrl }
            val run2 = service.evaluateOneSource(
                selected = part,
                benchmark = benchmark.copy(incrementalOnly = true),
                benchmarkHash = benchmark.benchmarkHash,
                benchmarkClean = benchmark.normalizedContent.cleanText,
                benchmarkCleanLen = benchmark.normalizedContent.cleanLength,
                cachedRecord = cached,
                globalSemaphore = Semaphore(2),
                hostSemaphores = ConcurrentHashMap(),
                perHostLimit = 2,
                db = db,
            )!!
            assertFalse(run2.fromCache)
            assertEquals(SimilarityFilterStatus.PASSED, run2.status)
            assertTrue(run2.similarity >= 0.99f)
        } finally {
            server.stop()
        }
    }

    private fun buildLocalSource(baseUrl: String, name: String): BookSource = BookSource(
        bookSourceUrl = baseUrl,
        bookSourceName = name,
        searchUrl = "$baseUrl/search?q={{key}}",
        ruleSearch = SearchRule(
            bookList = "class.item",
            name = "class.name@text",
            author = "class.author@text",
            bookUrl = "class.name@href",
        ),
        ruleToc = TocRule(
            chapterList = "class.toc@tag.li",
            chapterName = "tag.a@text",
            chapterUrl = "tag.a@href",
        ),
        ruleContent = ContentRule(
            content = "class.content@text",
        ),
    )

    private fun buildSampleChapterBody(): String {
        val base = listOf(
            "青石河谷中部偏南，是青石河与两条支流交汇的冲积平原，肥沃河谷孕育了密布城镇与商路。",
            "白塔城矗立在河流分岔的高地之上，青灰石块筑成的内墙历经多次围城依然坚不可摧。",
            "城主府深处的议事厅里，长桌上铺开大幅手绘地形图，标注着北境关隘与东岸渡口。",
            "林远放下手中炭笔，目光落在南侧山谷隘口，分析对方骑兵补给线与泥泞山道风险。",
            "周明站在窗边俯瞰校场上整齐列阵的守城士卒，连弩盾牌在午后阳光下泛着冷光。",
        )
        return buildString {
            val stages = listOf("拂晓", "正午", "黄昏", "子夜")
            for (s in stages) {
                for (line in base) {
                    appendLine("${s}时分，守军回报：$line")
                }
            }
        }
    }
}
