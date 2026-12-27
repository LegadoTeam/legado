package io.legado.app.model.similarity

import java.security.MessageDigest

enum class SimilarityFilterStatus(val isContentMismatch: Boolean) {
    PASSED(false),
    BOOK_NOT_FOUND(true),
    CHAPTER_NOT_FOUND(true),
    LENGTH_MISMATCH(true),
    LOW_SIMILARITY(true),
    NETWORK_OR_ERROR(false),
    UNSUPPORTED_NO_SEARCH(false);

    companion object {
        fun fromNameOrDefault(name: String): SimilarityFilterStatus {
            return entries.firstOrNull { it.name == name } ?: NETWORK_OR_ERROR
        }
    }
}

data class SimilarityEvaluation(
    val status: SimilarityFilterStatus,
    val similarity: Float,
    val jaccard: Float,
    val containment: Float,
    val lengthRatio: Float,
    val candidateCleanLength: Int,
    val benchmarkCleanLength: Int,
    val contentFingerprint: Long?,
)

/**
 * 文本相似度计算、字数比初筛与 64-bit FNV-1a SimHash 指纹工具（无 Android 依赖）。
 */
object TextSimilarity {

    private const val FNV1A_64_OFFSET_BASIS: Long = -3750763034362895579L // 0xcbf29ce484222325UL
    private const val FNV1A_64_PRIME: Long = 1099511628211L              // 0x100000001b3UL

    const val DEFAULT_MIN_LENGTH_RATIO = 0.50f
    const val DEFAULT_MAX_LENGTH_RATIO = 2.00f
    const val DEFAULT_MIN_SIMILARITY = 0.65f
    const val DEFAULT_SIMHASH_MAX_HAMMING_DISTANCE = 3

    /**
     * 对清洗后的有效文本计算字数比、3-gram Jaccard、Containment 与综合相似度。
     */
    fun evaluate(
        benchmarkCleanText: String,
        candidateCleanText: String,
        minLengthRatio: Float = DEFAULT_MIN_LENGTH_RATIO,
        maxLengthRatio: Float = DEFAULT_MAX_LENGTH_RATIO,
        minSimilarity: Float = DEFAULT_MIN_SIMILARITY,
    ): SimilarityEvaluation {
        val benchLen = benchmarkCleanText.length
        val candLen = candidateCleanText.length
        if (benchLen == 0 || candLen == 0) {
            return SimilarityEvaluation(
                status = SimilarityFilterStatus.LENGTH_MISMATCH,
                similarity = 0f,
                jaccard = 0f,
                containment = 0f,
                lengthRatio = 0f,
                candidateCleanLength = candLen,
                benchmarkCleanLength = benchLen,
                contentFingerprint = null,
            )
        }

        val ratio = candLen.toFloat() / benchLen.toFloat()
        if (ratio < minLengthRatio || ratio > maxLengthRatio) {
            return SimilarityEvaluation(
                status = SimilarityFilterStatus.LENGTH_MISMATCH,
                similarity = 0f,
                jaccard = 0f,
                containment = 0f,
                lengthRatio = ratio,
                candidateCleanLength = candLen,
                benchmarkCleanLength = benchLen,
                contentFingerprint = null,
            )
        }

        val benchShingles = buildShingleHashes(benchmarkCleanText)
        val candShingles = buildShingleHashes(candidateCleanText)

        var intersection = 0
        val (smaller, larger) = if (benchShingles.size <= candShingles.size) {
            benchShingles to candShingles
        } else {
            candShingles to benchShingles
        }
        for (hash in smaller) {
            if (hash in larger) intersection++
        }

        val union = benchShingles.size + candShingles.size - intersection
        val jaccard = if (union > 0) intersection.toFloat() / union.toFloat() else 0f
        val minSize = minOf(benchShingles.size, candShingles.size)
        val containment = if (minSize > 0) intersection.toFloat() / minSize.toFloat() else 0f
        val score = 0.6f * jaccard + 0.4f * containment

        val passed = score >= minSimilarity
        return SimilarityEvaluation(
            status = if (passed) SimilarityFilterStatus.PASSED else SimilarityFilterStatus.LOW_SIMILARITY,
            similarity = score,
            jaccard = jaccard,
            containment = containment,
            lengthRatio = ratio,
            candidateCleanLength = candLen,
            benchmarkCleanLength = benchLen,
            contentFingerprint = computeSimHash64FromHashes(candShingles),
        )
    }

    /**
     * 使用当前阈值重算已缓存指标的状态（增量过滤复用记录时使用）。
     * 返回 null 表示无法仅靠缓存判定（例如原 LENGTH_MISMATCH 因阈值放宽现需补算相似度、
     * 原 PASSED 因阈值收紧需重查剩余候选、多同名候选在阈值变更后需重查、或通过结果缺少内容指纹），需要重新抓取。
     */
    fun reclassifyWithThresholds(
        cachedStatus: SimilarityFilterStatus,
        candidateCleanLength: Int,
        lengthRatio: Float,
        similarity: Float,
        minLengthRatio: Float,
        maxLengthRatio: Float,
        minSimilarity: Float,
        hasContentFingerprint: Boolean = true,
        hasMultipleCandidates: Boolean = false,
        evaluatedMinLengthRatio: Float = 0f,
        evaluatedMaxLengthRatio: Float = 0f,
        evaluatedMinSimilarity: Float = 0f,
    ): SimilarityFilterStatus? {
        if (hasMultipleCandidates &&
            (cachedStatus == SimilarityFilterStatus.PASSED ||
                cachedStatus == SimilarityFilterStatus.LOW_SIMILARITY ||
                cachedStatus == SimilarityFilterStatus.LENGTH_MISMATCH)
        ) {
            val thresholdsUnchanged = evaluatedMinLengthRatio > 0f &&
                evaluatedMaxLengthRatio > 0f &&
                evaluatedMinSimilarity > 0f &&
                minLengthRatio == evaluatedMinLengthRatio &&
                maxLengthRatio == evaluatedMaxLengthRatio &&
                minSimilarity == evaluatedMinSimilarity
            if (!thresholdsUnchanged) {
                return null
            }
        }
        return when (cachedStatus) {
            SimilarityFilterStatus.NETWORK_OR_ERROR -> null
            SimilarityFilterStatus.LENGTH_MISMATCH -> {
                if (candidateCleanLength <= 0 || lengthRatio < minLengthRatio || lengthRatio > maxLengthRatio) {
                    SimilarityFilterStatus.LENGTH_MISMATCH
                } else {
                    // 字数比区间被放宽，历史记录未计算过相似度，需要重新抓取
                    null
                }
            }
            SimilarityFilterStatus.PASSED -> {
                if (candidateCleanLength > 0 &&
                    lengthRatio >= minLengthRatio &&
                    lengthRatio <= maxLengthRatio &&
                    similarity >= minSimilarity &&
                    hasContentFingerprint
                ) {
                    SimilarityFilterStatus.PASSED
                } else {
                    // 阈值收紧导致原 PASSED 不再通过或缺少指纹：需重查剩余候选/补算指纹
                    null
                }
            }
            SimilarityFilterStatus.LOW_SIMILARITY -> {
                if (candidateCleanLength <= 0 || lengthRatio < minLengthRatio || lengthRatio > maxLengthRatio) {
                    // 字数比区间收紧且可能同时调整了相似度阈值，保守重查避免漏掉其他候选
                    null
                } else if (similarity < minSimilarity) {
                    SimilarityFilterStatus.LOW_SIMILARITY
                } else if (hasContentFingerprint) {
                    SimilarityFilterStatus.PASSED
                } else {
                    // 旧缓存低分记录缺少内容指纹，放宽阈值升格为通过时需重抓补算，保证增量与全量聚类一致
                    null
                }
            }
            else -> cachedStatus
        }
    }

    /**
     * 基于 FNV-1a 64-bit 的 3-gram SimHash 指纹，完整利用 64 位位宽。
     */
    fun computeSimHash64(cleanText: String): Long {
        if (cleanText.isEmpty()) return 0L
        return computeSimHash64FromHashes(buildShingleHashes(cleanText))
    }

    private fun computeSimHash64FromHashes(shingleHashes: Set<Long>): Long {
        if (shingleHashes.isEmpty()) return 0L
        val weights = IntArray(64)
        for (hash in shingleHashes) {
            for (bit in 0 until 64) {
                if (((hash ushr bit) and 1L) != 0L) {
                    weights[bit]++
                } else {
                    weights[bit]--
                }
            }
        }
        var fingerprint = 0L
        for (bit in 0 until 64) {
            if (weights[bit] > 0) {
                fingerprint = fingerprint or (1L shl bit)
            }
        }
        return fingerprint
    }

    fun hammingDistance(a: Long, b: Long): Int {
        return java.lang.Long.bitCount(a xor b)
    }

    internal fun buildShingleHashes(cleanText: String, n: Int = 3): HashSet<Long> {
        val len = cleanText.length
        if (len == 0) return HashSet()
        val effectiveN = if (len < n) 1 else n
        val count = len - effectiveN + 1
        val set = HashSet<Long>(count * 4 / 3 + 1)
        for (i in 0 until count) {
            set.add(fnv1a64(cleanText, i, effectiveN))
        }
        return set
    }

    internal fun fnv1a64(text: String, start: Int, length: Int): Long {
        var hash = FNV1A_64_OFFSET_BASIS
        val end = start + length
        for (i in start until end) {
            val ch = text[i].code
            hash = hash xor (ch and 0xFF).toLong()
            hash *= FNV1A_64_PRIME
            hash = hash xor ((ch ushr 8) and 0xFF).toLong()
            hash *= FNV1A_64_PRIME
        }
        return hash
    }

    fun computeBenchmarkHash(
        normalizedBookName: String,
        normalizedChapterTitle: String,
        cleanContent: String,
        normalizedAuthor: String = "",
        searchKeyword: String = normalizedBookName,
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(searchKeyword.toByteArray(Charsets.UTF_8))
        digest.update(0)
        digest.update(normalizedBookName.toByteArray(Charsets.UTF_8))
        digest.update(0)
        digest.update(normalizedAuthor.toByteArray(Charsets.UTF_8))
        digest.update(0)
        digest.update(normalizedChapterTitle.toByteArray(Charsets.UTF_8))
        digest.update(0)
        digest.update(cleanContent.toByteArray(Charsets.UTF_8))
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
