package io.legado.app.help.update

import okhttp3.Headers.Companion.headersOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UpdateRateLimitTest {

    @Test
    fun forbiddenAloneDoesNotProveRateLimiting() {
        assertNull(gitHubUpdateRateLimit(403, headersOf()))
        assertNull(gitHubUpdateRateLimit(403, headersOf(
            "X-RateLimit-Remaining", "22", "X-RateLimit-Reset", "1200"
        ), 1000))
        assertNull(gitHubUpdateRateLimit(503, headersOf("Retry-After", "60")))
        assertNull(gitHubUpdateRateLimit(200, headersOf("X-RateLimit-Remaining", "0")))
    }

    @Test
    fun primaryLimitUsesServerClockAndRoundsUpToTheNextMinute() {
        val headers = headersOf(
            "Date", "Thu, 01 Jan 1970 00:10:00 GMT",
            "x-ratelimit-remaining", "0",
            "x-ratelimit-reset", "661"
        )
        assertEquals(UpdateRateLimit(2), gitHubUpdateRateLimit(403, headers, 1200))
        assertEquals(UpdateRateLimit(2), gitHubUpdateRateLimit(429, headers, 1200))
    }

    @Test
    fun retryAfterAcceptsDelayOrHttpDateAndHonorsLongerReset() {
        assertEquals(UpdateRateLimit(1), gitHubUpdateRateLimit(403, headersOf("Retry-After", "60")))
        assertEquals(UpdateRateLimit(3), gitHubUpdateRateLimit(429, headersOf(
            "Retry-After", "Thu, 01 Jan 1970 00:12:01 GMT"
        ), 600))
        assertEquals(UpdateRateLimit(4), gitHubUpdateRateLimit(403, headersOf(
            "Retry-After", "120", "X-RateLimit-Remaining", "0", "X-RateLimit-Reset", "830"
        ), 600))
    }

    @Test
    fun missingStaleAndMalformedHintsDoNotInventARetryTime() {
        assertEquals(UpdateRateLimit(null), gitHubUpdateRateLimit(429, headersOf()))
        for (reset in listOf("500", "bad", Long.MAX_VALUE.toString())) {
            val headers = headersOf("X-RateLimit-Remaining", "0", "X-RateLimit-Reset", reset)
            assertEquals(UpdateRateLimit(null), gitHubUpdateRateLimit(403, headers, 600))
        }
    }
}
