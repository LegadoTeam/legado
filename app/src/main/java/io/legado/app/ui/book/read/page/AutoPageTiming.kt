package io.legado.app.ui.book.read.page

import io.legado.app.help.TextViewTagHandler.Companion.HR_PLACE_STR
import io.legado.app.ui.book.read.page.entities.PageDirection
import io.legado.app.ui.book.read.page.entities.TextPage
import io.legado.app.ui.book.read.page.entities.column.ImageColumn
import io.legado.app.ui.book.read.page.entities.column.TextBaseColumn
import io.legado.app.ui.book.read.page.entities.column.parseImageReviewOption
import kotlin.math.roundToInt
import kotlin.math.roundToLong

internal const val AUTO_PAGE_IMAGE_SECONDS = 3.0
internal const val AUTO_PAGE_MIN_SECONDS = 1.0
internal const val AUTO_PAGE_MAX_SECONDS = 120.0
internal const val AUTO_PAGE_SLOW_DOWN_FACTOR = 1.25
internal const val AUTO_PAGE_SLOW_DOWN_MIN_STEP_SECONDS = 2.0

internal data class AutoPageContentMetrics(
    val textCharacters: Int,
    val imageCount: Int,
    val contentFingerprint: Long? = null,
) {
    val hasReadableContent: Boolean
        get() = textCharacters > 0 || imageCount > 0

    companion object {
        fun fromTextParts(
            textParts: Iterable<String>,
            imageCount: Int,
            imageFingerprints: Iterable<String> = emptyList(),
        ): AutoPageContentMetrics {
            val visibleText = textParts.asSequence()
                .filterNot { it == HR_PLACE_STR }
                .joinToString("")
            val characters = countReadableCharacters(visibleText).coerceAtLeast(0)
            return AutoPageContentMetrics(
                characters,
                imageCount.coerceAtLeast(0),
                fingerprintContent(visibleText, imageFingerprints),
            )
        }
    }
}

internal data class AutoPageIdentity(
    val chapterIndex: Int,
    val pageIndex: Int,
    val pageStartPosition: Int?,
)

internal fun hasAutoPageChanged(
    previousIdentity: AutoPageIdentity?,
    currentIdentity: AutoPageIdentity,
    previousMetrics: AutoPageContentMetrics?,
    currentMetrics: AutoPageContentMetrics?,
): Boolean = previousIdentity != currentIdentity || previousMetrics != currentMetrics

private fun fingerprintContent(text: String, imageFingerprints: Iterable<String>): Long {
    var hash = -3750763034362895579L
    fun mix(value: Char) {
        hash = (hash xor value.code.toLong()) * 1099511628211L
    }

    text.forEach(::mix)
    mix('\u0000')
    imageFingerprints.forEach { image ->
        image.forEach(::mix)
        mix('\u0000')
    }
    return hash
}

internal fun countReadableCharacters(text: String): Int {
    if (text == HR_PLACE_STR) return 0
    var count = 0
    var index = 0
    while (index < text.length) {
        val codePoint = Character.codePointAt(text, index)
        if (!Character.isWhitespace(codePoint) && !Character.isSpaceChar(codePoint)) {
            count++
        }
        index += Character.charCount(codePoint)
    }
    return count
}

internal fun medianReferenceCharacters(metrics: Iterable<AutoPageContentMetrics?>): Double? {
    val values = metrics.mapNotNull { it?.textCharacters?.takeIf { count -> count > 0 } }
        .sorted()
    if (values.isEmpty()) return null
    val middle = values.size / 2
    return if (values.size % 2 == 1) {
        values[middle].toDouble()
    } else {
        (values[middle - 1].toDouble() + values[middle]) / 2.0
    }
}

internal fun estimateAutoPageBaseSeconds(
    configuredSeconds: Int,
    metrics: AutoPageContentMetrics?,
    referenceCharacters: Double?,
): Double {
    val base = configuredSeconds.coerceIn(1, 120).toDouble()
    if (metrics == null || !metrics.hasReadableContent) return base

    val textSeconds = when {
        metrics.textCharacters <= 0 -> 0.0
        referenceCharacters != null && referenceCharacters > 0.0 ->
            base * metrics.textCharacters / referenceCharacters
        else -> base
    }
    val estimate = textSeconds + metrics.imageCount * AUTO_PAGE_IMAGE_SECONDS
    return estimate.coerceIn(AUTO_PAGE_MIN_SECONDS, AUTO_PAGE_MAX_SECONDS)
}

internal fun isContentImage(lineIsImage: Boolean, isReviewDecoration: Boolean): Boolean =
    lineIsImage || !isReviewDecoration

internal fun computeSlowedAutoPageSeconds(currentSeconds: Double): Double {
    val clamped = currentSeconds.coerceIn(AUTO_PAGE_MIN_SECONDS, AUTO_PAGE_MAX_SECONDS)
    val slowed = maxOf(
        clamped * AUTO_PAGE_SLOW_DOWN_FACTOR,
        clamped + AUTO_PAGE_SLOW_DOWN_MIN_STEP_SECONDS,
    )
    return slowed.coerceIn(AUTO_PAGE_MIN_SECONDS, AUTO_PAGE_MAX_SECONDS)
}

internal fun toConfiguredAutoReadSpeed(seconds: Double): Int =
    seconds.coerceIn(AUTO_PAGE_MIN_SECONDS, AUTO_PAGE_MAX_SECONDS)
        .roundToInt()
        .coerceIn(AUTO_PAGE_MIN_SECONDS.toInt(), AUTO_PAGE_MAX_SECONDS.toInt())

/** Tracks active reading time and adapts pace from forward leaves, prev turns, and menu pauses. */
internal class AutoPageTiming {
    var paceScale: Double = 1.0
        private set

    var pageDurationMillis: Long = 10_000L
        private set

    private var rawDurationMillis = pageDurationMillis
    private var pageMetrics: AutoPageContentMetrics? = null
    private var activeSinceMillis: Long? = null
    private var accumulatedActiveMillis = 0L
    private var isPaused = false
    private var revisitSkipCount = 0
    private var currentPageWasInterrupted = false

    fun beginPage(
        rawDurationSeconds: Double,
        metrics: AutoPageContentMetrics?,
        nowMillis: Long,
    ) {
        rawDurationMillis = rawDurationSeconds
            .coerceIn(AUTO_PAGE_MIN_SECONDS, AUTO_PAGE_MAX_SECONDS)
            .times(1000.0)
            .roundToLong()
            .coerceAtLeast(1L)
        recomputePageDurationMillis()
        pageMetrics = metrics
        accumulatedActiveMillis = 0L
        currentPageWasInterrupted = false
        activeSinceMillis = if (isPaused) null else nowMillis
    }

    fun updateRawDuration(rawDurationSeconds: Double) {
        rawDurationMillis = rawDurationSeconds
            .coerceIn(AUTO_PAGE_MIN_SECONDS, AUTO_PAGE_MAX_SECONDS)
            .times(1000.0)
            .roundToLong()
            .coerceAtLeast(1L)
        recomputePageDurationMillis()
    }

    fun effectiveBaseSeconds(baseSeconds: Int): Double =
        (baseSeconds.coerceIn(1, 120) * paceScale)
            .coerceIn(AUTO_PAGE_MIN_SECONDS, AUTO_PAGE_MAX_SECONDS)

    fun elapsedMillis(nowMillis: Long): Long {
        val liveElapsed = activeSinceMillis?.let { (nowMillis - it).coerceAtLeast(0L) } ?: 0L
        return accumulatedActiveMillis + liveElapsed
    }

    fun remainingMillis(nowMillis: Long): Long =
        (pageDurationMillis - elapsedMillis(nowMillis)).coerceAtLeast(0L)

    fun pause(nowMillis: Long) {
        val activeSince = activeSinceMillis ?: return
        accumulatedActiveMillis += (nowMillis - activeSince).coerceAtLeast(0L)
        activeSinceMillis = null
        isPaused = true
    }

    fun resume(nowMillis: Long) {
        if (!isPaused) return
        activeSinceMillis = nowMillis
        isPaused = false
    }

    fun slowDown(baseSeconds: Int): Boolean {
        val safeBase = baseSeconds.coerceIn(1, 120).toDouble()
        val currentEffective = effectiveBaseSeconds(baseSeconds)
        val targetSpeed = toConfiguredAutoReadSpeed(computeSlowedAutoPageSeconds(currentEffective))
        val targetEffective = targetSpeed.toDouble()
        val newPaceScale = (targetEffective / safeBase).coerceIn(0.001, AUTO_PAGE_MAX_SECONDS)
        val changed = targetEffective > currentEffective || newPaceScale > paceScale
        paceScale = newPaceScale
        recomputePageDurationMillis()
        return changed
    }

    fun slowDownForMenu(baseSeconds: Int): Boolean {
        currentPageWasInterrupted = true
        return slowDown(baseSeconds)
    }

    fun learnFromForwardLeave(nowMillis: Long): Boolean {
        val metrics = pageMetrics ?: return false
        if (!metrics.hasReadableContent || isPaused || activeSinceMillis == null) return false
        val elapsed = elapsedMillis(nowMillis)
        if (elapsed <= 0L) return false
        return updatePace(elapsed)
    }

    fun learnFromPageLeave(
        direction: PageDirection,
        wasAutomatic: Boolean,
        nowMillis: Long,
        baseSeconds: Int = 10,
    ): Boolean {
        when (direction) {
            PageDirection.PREV -> {
                if (wasAutomatic) return false
                revisitSkipCount++
                return slowDown(baseSeconds)
            }

            PageDirection.NEXT -> {
                if (revisitSkipCount > 0) {
                    revisitSkipCount--
                    return false
                }
                // An automatic turn already used the selected target duration; it adds no
                // independent user-speed signal and must not undo a clamped pace estimate.
                if (wasAutomatic) return false
                // Opening a menu pauses active elapsed time while the page remains visible;
                // do not treat a subsequent manual forward tap on that same page as a fast read.
                if (currentPageWasInterrupted) return false
                return learnFromForwardLeave(nowMillis)
            }

            else -> return false
        }
    }

    private fun updatePace(observedDurationMillis: Long): Boolean {
        if (observedDurationMillis <= 0L) return false
        paceScale = (observedDurationMillis.toDouble() / rawDurationMillis)
            .coerceIn(0.001, AUTO_PAGE_MAX_SECONDS)
        recomputePageDurationMillis()
        return true
    }

    private fun recomputePageDurationMillis() {
        pageDurationMillis = (rawDurationMillis * paceScale)
            .coerceIn(AUTO_PAGE_MIN_SECONDS * 1000.0, AUTO_PAGE_MAX_SECONDS * 1000.0)
            .roundToLong()
    }

    fun resetRevisitHistory() {
        revisitSkipCount = 0
    }

    fun resetLearning() {
        paceScale = 1.0
        revisitSkipCount = 0
        recomputePageDurationMillis()
    }

    fun clear() {
        paceScale = 1.0
        pageDurationMillis = 10_000L
        rawDurationMillis = pageDurationMillis
        pageMetrics = null
        activeSinceMillis = null
        accumulatedActiveMillis = 0L
        isPaused = false
        revisitSkipCount = 0
        currentPageWasInterrupted = false
    }
}

internal fun TextPage.toAutoPageContentMetrics(): AutoPageContentMetrics? {
    if (!isCompleted || isMsgPage) return null
    val textParts = mutableListOf<String>()
    var contentImages = 0
    val imageFingerprints = mutableListOf<String>()
    lines.forEach { line ->
        line.columns.forEach { column ->
            when (column) {
                is TextBaseColumn -> textParts += column.charData
                is ImageColumn -> {
                    val reviewDecoration = parseImageReviewOption(column.src, column.click) != null
                    if (isContentImage(line.isImage, reviewDecoration)) {
                        contentImages++
                        imageFingerprints += "${column.src}\u0000${column.click.orEmpty()}"
                    }
                }
            }
        }
    }
    return AutoPageContentMetrics.fromTextParts(textParts, contentImages, imageFingerprints)
}
