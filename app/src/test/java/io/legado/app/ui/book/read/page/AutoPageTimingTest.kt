package io.legado.app.ui.book.read.page

import io.legado.app.ui.book.read.page.entities.PageDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoPageTimingTest {

    @Test
    fun metricsCountVisibleNonWhitespaceCodePointsAndIgnoreRulePlaceholder() {
        val metrics = AutoPageContentMetrics.fromTextParts(
            listOf(" A\n", "中 文", "😀", "———"),
            imageCount = 2,
        )

        assertEquals(4, metrics.textCharacters)
        assertEquals(2, metrics.imageCount)
    }

    @Test
    fun referenceUsesMedianOfAvailableNonEmptyTextPages() {
        assertEquals(
            500.0,
            medianReferenceCharacters(
                listOf(
                    AutoPageContentMetrics(100, 0),
                    AutoPageContentMetrics(900, 0),
                    AutoPageContentMetrics(500, 2),
                )
            )!!,
            0.0,
        )
        assertEquals(
            300.0,
            medianReferenceCharacters(
                listOf(AutoPageContentMetrics(100, 0), AutoPageContentMetrics(500, 0))
            )!!,
            0.0,
        )
        assertEquals(null, medianReferenceCharacters(listOf(AutoPageContentMetrics(0, 3))))
    }

    @Test
    fun estimateScalesTextAndAddsDwellForEachImage() {
        assertEquals(
            11.0,
            estimateAutoPageBaseSeconds(
                configuredSeconds = 10,
                metrics = AutoPageContentMetrics(250, 2),
                referenceCharacters = 500.0,
            ),
            0.0,
        )
    }

    @Test
    fun estimateUsesConfiguredFallbackAndClampsToExistingSliderRange() {
        assertEquals(15.0, estimateAutoPageBaseSeconds(15, null, null), 0.0)
        assertEquals(
            15.0,
            estimateAutoPageBaseSeconds(15, AutoPageContentMetrics(0, 0), null),
            0.0,
        )
        assertEquals(
            1.0,
            estimateAutoPageBaseSeconds(0, AutoPageContentMetrics(1, 0), 10_000.0),
            0.0,
        )
        assertEquals(
            120.0,
            estimateAutoPageBaseSeconds(120, AutoPageContentMetrics(10_000, 50), 1.0),
            0.0,
        )
    }

    @Test
    fun imageReviewDecorationsAreExcludedButFullImageLinesCount() {
        assertTrue(isContentImage(lineIsImage = false, isReviewDecoration = false))
        assertFalse(isContentImage(lineIsImage = false, isReviewDecoration = true))
        assertTrue(isContentImage(lineIsImage = true, isReviewDecoration = true))
    }

    @Test
    fun samePageRefreshKeepsCountdownButChangedPositionOrContentRestartsEstimate() {
        val page = AutoPageIdentity(chapterIndex = 3, pageIndex = 7, pageStartPosition = 1200)
        val metrics = AutoPageContentMetrics.fromTextParts(listOf("same text"), imageCount = 1)

        assertFalse(hasAutoPageChanged(page, page, metrics, metrics))
        assertTrue(
            hasAutoPageChanged(
                page,
                page.copy(pageIndex = 8),
                metrics,
                metrics,
            )
        )
        assertTrue(
            hasAutoPageChanged(
                page,
                page,
                metrics,
                AutoPageContentMetrics.fromTextParts(listOf("other text"), imageCount = 1),
            )
        )
        assertTrue(hasAutoPageChanged(page, page, null, metrics))
    }

    @Test
    fun earlyForwardLeaveLearnsElapsedTimeForEquivalentNextPage() {
        val timing = AutoPageTiming()
        val metrics = AutoPageContentMetrics(500, 0)
        timing.beginPage(rawDurationSeconds = 10.0, metrics = metrics, nowMillis = 0L)

        assertEquals(6_000L, timing.remainingMillis(4_000L))
        assertTrue(timing.learnFromForwardLeave(4_000L))
        assertEquals(0.4, timing.paceScale, 0.0001)

        timing.beginPage(rawDurationSeconds = 20.0, metrics = metrics, nowMillis = 5_000L)
        assertEquals(8_000L, timing.pageDurationMillis)
    }

    @Test
    fun fullAutomaticPageDoesNotChangeLearnedPaceAndIdleWithoutLeaveDoesNotSample() {
        val timing = AutoPageTiming()
        val metrics = AutoPageContentMetrics(300, 1)
        timing.beginPage(rawDurationSeconds = 10.0, metrics = metrics, nowMillis = 0L)

        // Merely reaching the deadline does not record a sample.
        assertEquals(1.0, timing.paceScale, 0.0)
        assertFalse(timing.learnFromPageLeave(PageDirection.NEXT, true, 10_000L))
        assertEquals(1.0, timing.paceScale, 0.0)
    }

    @Test
    fun computeSlowedSecondsAppliesFactorAndMinimumStepWithinBounds() {
        assertEquals(3.0, computeSlowedAutoPageSeconds(1.0), 0.0001)
        assertEquals(6.0, computeSlowedAutoPageSeconds(4.0), 0.0001)
        assertEquals(12.5, computeSlowedAutoPageSeconds(10.0), 0.0001)
        assertEquals(13, toConfiguredAutoReadSpeed(computeSlowedAutoPageSeconds(10.0)))
        assertEquals(25.0, computeSlowedAutoPageSeconds(20.0), 0.0001)
        assertEquals(120.0, computeSlowedAutoPageSeconds(110.0), 0.0001)
        assertEquals(120.0, computeSlowedAutoPageSeconds(120.0), 0.0001)
    }

    @Test
    fun previousPageSlowsDownAndRevisitedForwardLeaveDoesNotSpeedBackUp() {
        val timing = AutoPageTiming()
        val metrics = AutoPageContentMetrics(300, 0)
        timing.beginPage(10.0, metrics, nowMillis = 0L)

        // Manual PREV slows down 10s -> 13s and marks the returned page as revisited.
        assertTrue(timing.learnFromPageLeave(PageDirection.PREV, false, 4_000L, baseSeconds = 10))
        assertEquals(1.3, timing.paceScale, 0.0001)
        assertEquals(13, toConfiguredAutoReadSpeed(timing.effectiveBaseSeconds(10)))

        // Finishing the leftover lines on the returned page and tapping NEXT keeps 13s.
        timing.beginPage(10.0, metrics, nowMillis = 4_000L)
        assertEquals(13_000L, timing.pageDurationMillis)
        assertFalse(timing.learnFromPageLeave(PageDirection.NEXT, false, 5_500L, baseSeconds = 10))
        assertEquals(1.3, timing.paceScale, 0.0001)

        // On the next fresh page, manual NEXT resumes normal forward speed learning.
        timing.beginPage(10.0, metrics, nowMillis = 5_500L)
        assertTrue(timing.learnFromPageLeave(PageDirection.NEXT, false, 13_500L, baseSeconds = 10))
        assertEquals(0.8, timing.paceScale, 0.0001)
        assertEquals(8, toConfiguredAutoReadSpeed(timing.effectiveBaseSeconds(10)))
    }

    @Test
    fun consecutivePreviousPagesSlowDownCumulativelyAndProtectAllRevisitedPages() {
        val timing = AutoPageTiming()
        val metrics = AutoPageContentMetrics(400, 0)
        timing.beginPage(10.0, metrics, nowMillis = 0L)

        assertTrue(timing.learnFromPageLeave(PageDirection.PREV, false, 2_000L, baseSeconds = 10))
        assertEquals(13, toConfiguredAutoReadSpeed(timing.effectiveBaseSeconds(10)))

        timing.beginPage(10.0, metrics, nowMillis = 2_000L)
        assertTrue(timing.learnFromPageLeave(PageDirection.PREV, false, 3_000L, baseSeconds = 10))
        assertEquals(16, toConfiguredAutoReadSpeed(timing.effectiveBaseSeconds(10)))

        // Two forward leaves pass back through the two revisited pages without speeding up.
        timing.beginPage(10.0, metrics, nowMillis = 3_000L)
        assertFalse(timing.learnFromPageLeave(PageDirection.NEXT, false, 4_000L, baseSeconds = 10))
        timing.beginPage(10.0, metrics, nowMillis = 4_000L)
        assertFalse(timing.learnFromPageLeave(PageDirection.NEXT, true, 20_000L, baseSeconds = 10))
        assertEquals(16, toConfiguredAutoReadSpeed(timing.effectiveBaseSeconds(10)))

        // Fresh page learns again.
        timing.beginPage(10.0, metrics, nowMillis = 20_000L)
        assertTrue(timing.learnFromPageLeave(PageDirection.NEXT, false, 30_000L, baseSeconds = 10))
        assertEquals(10, toConfiguredAutoReadSpeed(timing.effectiveBaseSeconds(10)))
    }

    @Test
    fun slowDownFromClampedOneSecondEscapesImmediately() {
        val timing = AutoPageTiming()
        val metrics = AutoPageContentMetrics(500, 0)
        timing.beginPage(10.0, metrics, nowMillis = 0L)
        assertTrue(timing.learnFromPageLeave(PageDirection.NEXT, false, 200L, baseSeconds = 10))
        assertEquals(1, toConfiguredAutoReadSpeed(timing.effectiveBaseSeconds(10)))

        timing.beginPage(10.0, metrics, nowMillis = 200L)
        assertEquals(1_000L, timing.pageDurationMillis)

        // One PREV tap from clamped 1s jumps straight to 3s rather than staying stuck at 0.025x.
        assertTrue(timing.learnFromPageLeave(PageDirection.PREV, false, 500L, baseSeconds = 10))
        assertEquals(3, toConfiguredAutoReadSpeed(timing.effectiveBaseSeconds(10)))
        timing.beginPage(10.0, metrics, nowMillis = 500L)
        assertEquals(3_000L, timing.pageDurationMillis)
    }

    @Test
    fun menuSlowDownExtendsCurrentPageAndSuppressesPartialForwardSample() {
        val timing = AutoPageTiming()
        val metrics = AutoPageContentMetrics(400, 0)
        timing.beginPage(10.0, metrics, nowMillis = 0L)
        timing.pause(4_000L)

        assertTrue(timing.slowDownForMenu(baseSeconds = 10))
        assertEquals(13, toConfiguredAutoReadSpeed(timing.effectiveBaseSeconds(10)))
        assertEquals(13_000L, timing.pageDurationMillis)
        assertEquals(9_000L, timing.remainingMillis(8_000L))

        timing.resume(8_000L)
        // Tapping NEXT right after reading during menu open must not undo the slowdown.
        assertFalse(timing.learnFromPageLeave(PageDirection.NEXT, false, 9_000L, baseSeconds = 10))
        assertEquals(13, toConfiguredAutoReadSpeed(timing.effectiveBaseSeconds(10)))

        // Next fresh page learns normally.
        timing.beginPage(10.0, metrics, nowMillis = 9_000L)
        assertTrue(timing.learnFromPageLeave(PageDirection.NEXT, false, 16_000L, baseSeconds = 10))
        assertEquals(7, toConfiguredAutoReadSpeed(timing.effectiveBaseSeconds(10)))
    }

    @Test
    fun manualSliderUpdateRecomputesDurationWithoutResettingElapsedTime() {
        val timing = AutoPageTiming()
        val metrics = AutoPageContentMetrics(400, 0)
        timing.beginPage(10.0, metrics, nowMillis = 0L)
        timing.pause(4_000L)
        timing.resetLearning()
        timing.updateRawDuration(20.0)

        assertEquals(20_000L, timing.pageDurationMillis)
        assertEquals(4_000L, timing.elapsedMillis(9_000L))
        assertEquals(16_000L, timing.remainingMillis(9_000L))
    }

    @Test
    fun automaticallyReachedClampedDurationDoesNotOverwriteManualPaceSample() {
        val timing = AutoPageTiming()
        val metrics = AutoPageContentMetrics(500, 0)
        timing.beginPage(10.0, metrics, nowMillis = 0L)
        assertTrue(timing.learnFromPageLeave(PageDirection.NEXT, false, 200L))
        assertEquals(0.02, timing.paceScale, 0.0001)

        timing.beginPage(10.0, metrics, nowMillis = 200L)
        assertEquals(1_000L, timing.pageDurationMillis)
        assertFalse(timing.learnFromPageLeave(PageDirection.NEXT, true, 1_200L))
        assertEquals(0.02, timing.paceScale, 0.0001)
    }

    @Test
    fun pauseTimeIsExcludedAndRemainingCountdownIsPreserved() {
        val timing = AutoPageTiming()
        timing.beginPage(10.0, AutoPageContentMetrics(100, 0), nowMillis = 0L)
        timing.pause(3_000L)

        assertEquals(3_000L, timing.elapsedMillis(8_000L))
        assertEquals(7_000L, timing.remainingMillis(8_000L))
        assertFalse(timing.learnFromForwardLeave(8_000L))

        timing.resume(8_000L)
        assertEquals(5_000L, timing.elapsedMillis(10_000L))
        assertEquals(5_000L, timing.remainingMillis(10_000L))
    }

    @Test
    fun resetLearningAndStopClearSessionPace() {
        val timing = AutoPageTiming()
        timing.beginPage(10.0, AutoPageContentMetrics(100, 0), nowMillis = 0L)
        timing.learnFromForwardLeave(5_000L)
        assertEquals(0.5, timing.paceScale, 0.0001)

        timing.resetLearning()
        assertEquals(1.0, timing.paceScale, 0.0)

        timing.learnFromForwardLeave(10_000L)
        timing.clear()
        assertEquals(1.0, timing.paceScale, 0.0)
    }
}
