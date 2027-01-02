package io.intenttrace.detector

import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SourceAgreementCheckTest {
    private val now = Instant.parse("2026-01-01T00:10:00Z")
    private val decidedAt = Instant.parse("2026-01-01T00:08:00Z")
    private fun read(vararg observations: SourceValue) =
        SourceRead("decision-1", "account-17", decidedAt, observations.toList())
    private fun findings(vararg observations: SourceValue) = SourceAgreementCheck().check(read(*observations), now)

    @Test fun `agreeing sources and a single source report nothing`() {
        assertTrue(findings(SourceValue("primary", 7, "v500"), SourceValue("cache", 7, "v500")).isEmpty())
        assertTrue(findings(SourceValue("primary", 7, "v500")).isEmpty())
        assertTrue(findings().isEmpty())
    }

    @Test fun `different values under different versions are left to the freshness check`() {
        assertTrue(findings(SourceValue("primary", 7, "v500"), SourceValue("cache", 8, "v750")).isEmpty())
    }

    @Test fun `different values under the same version are a confirmed conflict`() {
        val finding = findings(SourceValue("primary", 7, "v500"), SourceValue("cache", 7, "v750")).single()
        assertEquals(FailureClassId.CONFLICTING_VALUES, finding.failureClass)
        assertEquals(Confidence.CONFIRMED, finding.confidence)
        assertEquals("account-17", finding.contextKey)
        assertEquals("decision-1", finding.decisionId)
        assertEquals(now, finding.detectedAt)
        assertEquals(mapOf(
            "decidedAt" to decidedAt.toString(),
            "distinctValues" to "2",
            "sources" to "cache,primary",
            "valueFingerprint.cache" to "v750",
            "valueFingerprint.primary" to "v500",
            "version" to "7"
        ), finding.evidence)
    }

    @Test fun `each conflicting version is reported once and only its sources are named`() {
        val result = findings(
            SourceValue("primary", 7, "a"), SourceValue("cache", 7, "b"), SourceValue("replica", 7, "b"),
            SourceValue("search", 9, "c"), SourceValue("edge", 9, "d"), SourceValue("audit", 8, "e")
        )
        assertEquals(listOf("7", "9"), result.map { it.evidence["version"] })
        assertEquals(listOf("cache,primary,replica", "edge,search"), result.map { it.evidence["sources"] })
        assertEquals(listOf("2", "2"), result.map { it.evidence["distinctValues"] })
    }

    @Test fun `observation order and repeated calls cannot change the findings`() {
        val a = SourceValue("primary", 7, "v500")
        val b = SourceValue("cache", 7, "v750")
        val expected = findings(a, b)
        assertEquals(expected, findings(b, a))
        repeat(3) { assertEquals(expected, findings(a, b)) }
    }

    @Test fun `reads snapshot their observations`() {
        val observations = mutableListOf(SourceValue("primary", 7, "v500"))
        val read = SourceRead("decision-1", "account-17", decidedAt, observations)
        observations += SourceValue("cache", 7, "v750")
        assertEquals(1, read.observations.size)
        assertTrue(SourceAgreementCheck().check(read, now).isEmpty())
    }

    @Test fun `invalid observations and repeated sources are programming errors`() {
        assertFailsWith<IllegalArgumentException> { SourceValue(" ", 7, "v") }
        assertFailsWith<IllegalArgumentException> { SourceValue("primary", 0, "v") }
        assertFailsWith<IllegalArgumentException> { SourceValue("primary", 7, " ") }
        assertFailsWith<IllegalArgumentException> { SourceRead(" ", "k", decidedAt, emptyList()) }
        assertFailsWith<IllegalArgumentException> { SourceRead("d", " ", decidedAt, emptyList()) }
        assertFailsWith<IllegalArgumentException> {
            read(SourceValue("primary", 7, "a"), SourceValue("primary", 7, "b"))
        }
    }

    @Test fun `the facade publishes source findings counts them and isolates failing sinks`() {
        val sink = CollectingFindingSink()
        val detector = IntentTraceDetector(listOf(FindingSink { error("sink unavailable") }, sink),
            clock = Clock.fixed(now, ZoneOffset.UTC), sources = SourceAgreementCheck())
        val result = detector.checkSources(read(SourceValue("primary", 7, "v500"), SourceValue("cache", 7, "v750")))
        assertEquals(result, sink.findings())
        assertEquals(1, detector.findingCounts()[FailureClassId.CONFLICTING_VALUES])
        assertEquals(1, detector.sinkFailures)
        assertEquals(0, detector.checkFailures)
        assertTrue(detector.checkSources(read(SourceValue("primary", 7, "v500"))).isEmpty())
    }

    @Test fun `unconfigured source calls fail explicitly`() {
        val detector = IntentTraceDetector(emptyList(), freshness = FreshnessCheck(maxAge = java.time.Duration.ofMinutes(5)))
        assertFailsWith<IllegalStateException> { detector.checkSources(read()) }
    }

    @Test fun `a failed source check clock does not break the host path`() {
        val clock = object : Clock() {
            override fun getZone(): ZoneId = ZoneOffset.UTC
            override fun withZone(zone: ZoneId): Clock = this
            override fun instant(): Instant = error("clock unavailable")
        }
        val detector = IntentTraceDetector(emptyList(), clock = clock, sources = SourceAgreementCheck())
        assertTrue(detector.checkSources(read(SourceValue("primary", 7, "a"), SourceValue("cache", 7, "b"))).isEmpty())
        assertEquals(1, detector.checkFailures)
        assertEquals(0, detector.findingCounts()[FailureClassId.CONFLICTING_VALUES])
    }
}
