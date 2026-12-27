package io.legado.app.data

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import fi.iki.elonen.NanoHTTPD
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.BookSourceBlacklist
import io.legado.app.data.entities.Cache
import io.legado.app.data.entities.rule.ContentRule
import io.legado.app.data.entities.rule.SearchRule
import io.legado.app.data.entities.rule.TocRule
import io.legado.app.help.source.BookSourceRevisionTarget
import io.legado.app.help.source.SourceHelp
import io.legado.app.help.storage.Restore
import io.legado.app.model.similarity.BookSourceUrlNormalizer
import io.legado.app.model.similarity.SimilarityFilterBenchmark
import io.legado.app.model.similarity.SimilarityFilterStatus
import io.legado.app.model.similarity.SourceSimilarityFilterManager
import io.legado.app.service.SourceSimilarityFilterService
import io.legado.app.utils.GSON
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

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
    fun staleFilterResultDoesNotDeleteOrBlacklistReplacedSourceAndPreservesVariables() {
        val db = openDb()
        val urlReplaced = "https://replaced.example"
        val urlUnchanged = "https://unchanged.example"
        val urlMissing = "https://missing.example"

        val sourceA = BookSource(
            bookSourceUrl = urlReplaced,
            bookSourceName = "Old Source A",
            searchUrl = "/search?q={{key}}",
        )
        val sourceKeepDelete = BookSource(
            bookSourceUrl = urlUnchanged,
            bookSourceName = "Bad Source C",
            searchUrl = "/search?q={{key}}",
        )
        db.bookSourceDao.insert(sourceA, sourceKeepDelete)

        val oldSnapshotA = db.bookSourceDao.getBookSourcePart(urlReplaced)!!
        val snapshotC = db.bookSourceDao.getBookSourcePart(urlUnchanged)!!
        assertTrue(oldSnapshotA.sourceRevision.isNotBlank())
        assertTrue(snapshotC.sourceRevision.isNotBlank())

        // 离开结果页后，通过导入/Web 用同 URL 修订版 B 替换 A，并写入 B 的源变量
        val sourceB = sourceA.copy(
            bookSourceName = "New Source B",
            searchUrl = "/v2/search?q={{key}}",
            lastUpdateTime = 2000L,
        )
        db.bookSourceDao.insert(sourceB)
        db.cacheDao.insert(Cache(key = "sourceVariable_$urlReplaced", value = "token-B"))
        db.cacheDao.insert(Cache(key = "sourceVariable_$urlUnchanged", value = "token-C"))

        val currentPartB = db.bookSourceDao.getBookSourcePart(urlReplaced)!!
        assertNotEquals(oldSnapshotA.sourceRevision, currentPartB.sourceRevision)

        val cleanedUrls = mutableSetOf<String>()
        val result = SourceHelp.deleteBookSourcesAndBlacklistIfRevisionMatches(
            targets = listOf(
                BookSourceRevisionTarget(
                    bookSourceUrl = urlReplaced,
                    expectedRevision = oldSnapshotA.sourceRevision,
                    blacklistEntry = BookSourceBlacklist(
                        normalizedUrl = BookSourceUrlNormalizer.normalize(urlReplaced),
                        bookSourceUrl = urlReplaced,
                        bookSourceName = oldSnapshotA.bookSourceName,
                        reason = SimilarityFilterStatus.LOW_SIMILARITY.name,
                    ),
                ),
                BookSourceRevisionTarget(
                    bookSourceUrl = urlUnchanged,
                    expectedRevision = snapshotC.sourceRevision,
                    blacklistEntry = BookSourceBlacklist(
                        normalizedUrl = BookSourceUrlNormalizer.normalize(urlUnchanged),
                        bookSourceUrl = urlUnchanged,
                        bookSourceName = snapshotC.bookSourceName,
                        reason = SimilarityFilterStatus.BOOK_NOT_FOUND.name,
                    ),
                ),
                BookSourceRevisionTarget(
                    bookSourceUrl = urlMissing,
                    expectedRevision = "rev-missing",
                    blacklistEntry = BookSourceBlacklist(
                        normalizedUrl = BookSourceUrlNormalizer.normalize(urlMissing),
                        bookSourceUrl = urlMissing,
                        bookSourceName = "Deleted Source",
                        reason = SimilarityFilterStatus.BOOK_NOT_FOUND.name,
                    ),
                ),
            ),
            db = db,
            onAfterDeleteCommit = { cleanedUrls.addAll(it) },
        )

        assertEquals(setOf(urlUnchanged), result.succeededUrls)
        assertEquals(setOf(urlReplaced), result.skippedChangedUrls)
        assertEquals(setOf(urlMissing), result.skippedMissingUrls)
        assertEquals(1, result.succeededCount)
        assertEquals(2, result.skippedCount)
        assertEquals(setOf(urlUnchanged), cleanedUrls)

        // 新书源 B 及其源变量完好保留且未入黑名单；仅版本匹配的 C 被删除、清变量并加黑
        assertEquals("New Source B", db.bookSourceDao.getBookSource(urlReplaced)?.bookSourceName)
        assertEquals("token-B", db.cacheDao.get("sourceVariable_$urlReplaced")?.value)
        assertNull(db.bookSourceBlacklistDao.getByNormalizedUrl(BookSourceUrlNormalizer.normalize(urlReplaced)))

        assertNull(db.bookSourceDao.getBookSource(urlUnchanged))
        assertNull(db.cacheDao.get("sourceVariable_$urlUnchanged"))
        assertNotNull(db.bookSourceBlacklistDao.getByNormalizedUrl(BookSourceUrlNormalizer.normalize(urlUnchanged)))
        assertNull(db.bookSourceBlacklistDao.getByNormalizedUrl(BookSourceUrlNormalizer.normalize(urlMissing)))
    }

    @Test
    fun backupRestoreRoundTripClearsEmptyBlacklistAndPreservesLegacyCompatibility() {
        val db = openDb()
        val backupDir = File(context.cacheDir, "blacklist-restore-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            val sourceA = BookSource(
                bookSourceUrl = "https://source-a.example",
                bookSourceName = "Source A",
            )
            db.bookSourceDao.insert(sourceA)

            // 1. 模拟新备份：A 可用且黑名单为空 -> 写出 bookSource.json 与空数组 bookSourceBlacklist.json
            File(backupDir, "bookSource.json").writeText(GSON.toJson(db.bookSourceDao.all))
            File(backupDir, "bookSourceBlacklist.json").writeText(GSON.toJson(db.bookSourceBlacklistDao.getAll()))

            // 之后删除并加黑 A，且本地再拉黑一个 C
            val partA = db.bookSourceDao.getBookSourcePart(sourceA.bookSourceUrl)!!
            SourceHelp.deleteBookSourcesAndBlacklistIfRevisionMatches(
                targets = listOf(
                    BookSourceRevisionTarget(
                        bookSourceUrl = partA.bookSourceUrl,
                        expectedRevision = partA.sourceRevision,
                        blacklistEntry = BookSourceBlacklist(
                            normalizedUrl = BookSourceUrlNormalizer.normalize(partA.bookSourceUrl),
                            bookSourceUrl = partA.bookSourceUrl,
                            bookSourceName = partA.bookSourceName,
                            reason = SimilarityFilterStatus.LOW_SIMILARITY.name,
                        ),
                    )
                ),
                db = db,
                onAfterDeleteCommit = {},
            )
            db.bookSourceBlacklistDao.insert(
                BookSourceBlacklist(
                    normalizedUrl = "https://source-c.example",
                    bookSourceUrl = "https://source-c.example",
                    bookSourceName = "Source C",
                )
            )
            assertNull(db.bookSourceDao.getBookSource(sourceA.bookSourceUrl))
            assertEquals(2, db.bookSourceBlacklistDao.count())

            // 2. 恢复新备份：A 恢复可用，且显式空黑名单清空历史黑名单，不再产生冲突
            Restore.restoreBookSourcesAndBlacklist(backupDir.absolutePath, db = db)
            assertNotNull(db.bookSourceDao.getBookSource(sourceA.bookSourceUrl))
            assertEquals(0, db.bookSourceBlacklistDao.count())

            // 3. 模拟旧备份（无 bookSourceBlacklist.json）：本地黑名单含 A 和 D，恢复含 A 的旧备份后
            //    A 的冲突被解除，但无关本地黑名单 D 必须保留
            val legacyDir = File(context.cacheDir, "blacklist-legacy-${UUID.randomUUID()}").apply { mkdirs() }
            try {
                File(legacyDir, "bookSource.json").writeText(GSON.toJson(listOf(sourceA)))
                db.bookSourceDao.delete(sourceA.bookSourceUrl)
                db.bookSourceBlacklistDao.insert(
                    listOf(
                        BookSourceBlacklist(
                            normalizedUrl = "https://source-a.example",
                            bookSourceUrl = "https://source-a.example",
                            bookSourceName = "Source A",
                        ),
                        BookSourceBlacklist(
                            normalizedUrl = "https://source-d.example",
                            bookSourceUrl = "https://source-d.example",
                            bookSourceName = "Source D",
                        ),
                    )
                )
                Restore.restoreBookSourcesAndBlacklist(legacyDir.absolutePath, db = db)
                assertNotNull(db.bookSourceDao.getBookSource(sourceA.bookSourceUrl))
                assertNull(db.bookSourceBlacklistDao.getByNormalizedUrl("https://source-a.example"))
                assertNotNull(db.bookSourceBlacklistDao.getByNormalizedUrl("https://source-d.example"))
            } finally {
                legacyDir.deleteRecursively()
            }
        } finally {
            backupDir.deleteRecursively()
        }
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
            )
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
            )
            assertFalse(result2.fromCache)
            assertEquals(SimilarityFilterStatus.PASSED, result2.status)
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
            )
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
            )
            assertFalse(run2.fromCache)
            assertEquals(SimilarityFilterStatus.PASSED, run2.status)
            assertTrue("Expected candidate 2 similarity >= 0.95, got ${run2.similarity}", run2.similarity >= 0.95f)
        } finally {
            server.stop()
        }
    }

    @Test
    fun deleteAndBlacklistSkipsBlacklistEntryWhenNormalizedKeySiblingSurvives() {
        val db = openDb()
        val keepUrl = "https://a.test"
        val deleteUrl = "https://a.test/"
        db.bookSourceDao.insert(
            BookSource(bookSourceUrl = keepUrl, bookSourceName = "Keep A"),
            BookSource(bookSourceUrl = deleteUrl, bookSourceName = "Delete A Slash"),
        )
        val deletePart = db.bookSourceDao.getBookSourcePart(deleteUrl)!!

        val result = SourceHelp.deleteBookSourcesAndBlacklistIfRevisionMatches(
            targets = listOf(
                BookSourceRevisionTarget(
                    bookSourceUrl = deleteUrl,
                    expectedRevision = deletePart.sourceRevision,
                    blacklistEntry = BookSourceBlacklist(
                        normalizedUrl = BookSourceUrlNormalizer.normalize(deleteUrl),
                        bookSourceUrl = deleteUrl,
                        bookSourceName = deletePart.bookSourceName,
                        reason = SimilarityFilterStatus.LOW_SIMILARITY.name,
                    ),
                )
            ),
            db = db,
            onAfterDeleteCommit = {},
        )

        assertEquals(setOf(deleteUrl), result.succeededUrls)
        assertEquals(setOf(deleteUrl), result.skippedBlacklistConflictUrls)
        assertNull(db.bookSourceDao.getBookSource(deleteUrl))
        assertNotNull(db.bookSourceDao.getBookSource(keepUrl))
        assertNull(db.bookSourceBlacklistDao.getByNormalizedUrl(BookSourceUrlNormalizer.normalize(keepUrl)))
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
            )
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
            )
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
