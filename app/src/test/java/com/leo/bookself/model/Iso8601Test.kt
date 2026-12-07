package com.leo.bookself.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant
import kotlin.math.abs

/**
 * Record timestamps are wire-compatible with iOS ISO8601DateFormatter:
 * `yyyy-MM-ddTHH:mm:ssZ`, UTC, no fractional seconds.
 */
class Iso8601Test {

    private val canonical = Regex("""\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z""")

    @Test
    fun iso8601NowMatchesCanonicalUtcShape() {
        val now = iso8601Now()
        assertEquals(20, now.length)
        assertTrue("not canonical ISO-8601: $now", canonical.matches(now))
        assertTrue("must end with literal Z: $now", now.endsWith("Z"))
    }

    @Test
    fun iso8601NowParsesAsInstant() {
        val parsed = Instant.parse(iso8601Now())
        val drift = abs(Duration.between(parsed, Instant.now()).seconds)
        assertTrue("iso8601Now is $drift s away from the clock", drift <= 60)
    }

    @Test
    fun iso8601ParseAcceptsCanonicalValue() {
        assertEquals(
            Instant.parse("2026-01-02T03:04:05Z"),
            iso8601Parse("2026-01-02T03:04:05Z"),
        )
        assertEquals(null, iso8601Parse("not-a-date"))
        assertEquals(null, iso8601Parse(null))
    }

    @Test
    fun roundTripPreservesSeconds() {
        val parsed = Instant.parse(iso8601Now())
        val rendered = parsed.toString()
        // Instant.toString() may add fractional seconds; the formatter contract
        // only guarantees second precision, and parse must accept its output.
        assertEquals(parsed, Instant.parse(rendered))
    }
}
