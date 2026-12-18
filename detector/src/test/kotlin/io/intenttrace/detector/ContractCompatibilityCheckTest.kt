package io.intenttrace.detector

import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ContractCompatibilityCheckTest {
    private val now = Instant.parse("2026-01-01T00:10:00Z")
    private val millis = ContractField(ContractWireType.INT64, "milliseconds")
    private val seconds = ContractField(ContractWireType.INT64, "seconds")
    private fun schema(version: String = "1", field: ContractField = millis) =
        ContractSchema("session-duration", version, mapOf("duration" to field))
    private fun read(producer: ContractSchema = schema(), consumer: ContractSchema = schema()) =
        ContractRead("decision-1", "session-1", producer, consumer)
    private fun findings(producer: ContractSchema = schema(), consumer: ContractSchema = schema()) =
        ContractCompatibilityCheck().check(read(producer, consumer), now)

    @Test fun `matching declarations and changed versions with unchanged meaning are compatible`() {
        assertTrue(findings().isEmpty())
        assertTrue(findings(schema("2"), schema("1")).isEmpty())
        assertTrue(findings(schema("1"), schema("2")).isEmpty())
    }

    @Test fun `changed units are detected under both changed and identical versions`() {
        for (version in listOf("1", "2")) {
            val finding = findings(schema(version), schema("1", seconds)).single()
            assertEquals(FailureClassId.CONTRACT_INCOMPATIBILITY, finding.failureClass)
            assertEquals(Confidence.CONFIRMED, finding.confidence)
            assertEquals("decision-1", finding.decisionId)
            assertEquals("session-1", finding.contextKey)
            assertEquals(now, finding.detectedAt)
            assertNull(finding.eventId)
            assertEquals("unit-mismatch", finding.evidence["reason"])
            assertEquals("milliseconds", finding.evidence["producerUnit"])
            assertEquals("seconds", finding.evidence["consumerUnit"])
            assertEquals(version, finding.evidence["producerVersion"])
        }
    }

    @Test fun `a compatible upgrade can change units when both ends agree`() {
        assertTrue(findings(schema("2", seconds), schema("2", seconds)).isEmpty())
    }

    @Test fun `unitless is explicit and never inferred from a version label`() {
        val unitless = ContractField(ContractWireType.INT64)
        assertTrue(findings(schema(field = unitless), schema(field = unitless)).isEmpty())
        assertEquals("unit-mismatch", findings(schema(field = unitless), schema()).single().evidence["reason"])
        assertEquals("", findings(schema(field = unitless), schema()).single().evidence["producerUnit"])
    }

    @Test fun `wire type disagreement is reported even if units match`() {
        val text = ContractField(ContractWireType.STRING, "milliseconds")
        val finding = findings(consumer = schema(field = text)).single()
        assertEquals("wire-type-mismatch", finding.evidence["reason"])
        assertEquals("INT64", finding.evidence["producerWireType"])
        assertEquals("STRING", finding.evidence["consumerWireType"])
    }

    @Test fun `multiple disagreements on one field produce one attributable finding`() {
        val finding = findings(consumer = schema(field = ContractField(ContractWireType.STRING, "seconds"))).single()
        assertEquals("wire-type-mismatch,unit-mismatch", finding.evidence["reason"])
        assertEquals("duration", finding.evidence["field"])
    }

    @Test fun `required fields must exist but producer-only fields are compatible`() {
        val empty = ContractSchema("session-duration", "1", emptyMap())
        val missing = findings(empty, schema()).single()
        assertEquals("missing-field", missing.evidence["reason"])
        assertEquals("false", missing.evidence["producerFieldPresent"])
        val extra = ContractSchema("session-duration", "2", mapOf("duration" to millis,
            "label" to ContractField(ContractWireType.STRING)))
        assertTrue(findings(extra, schema()).isEmpty())
        assertTrue(findings(schema(), empty).isEmpty())
    }

    @Test fun `different contract identities are not silently compared as matching declarations`() {
        val finding = findings(consumer = ContractSchema("other-contract", "1", mapOf("duration" to millis))).single()
        assertEquals("contract-id-mismatch", finding.evidence["reason"])
        assertEquals("other-contract", finding.evidence["consumerContractId"])
    }

    @Test fun `declarations snapshot caller maps and expose immutable fields`() {
        val fields = mutableMapOf("duration" to millis)
        val producer = ContractSchema("session-duration", "1", fields)
        fields["duration"] = seconds
        fields.clear()
        assertTrue(findings(producer, schema()).isEmpty())
        assertFailsWith<UnsupportedOperationException> {
            (producer.fields as MutableMap<String, ContractField>)["duration"] = seconds
        }
    }

    @Test fun `field order and repeated calls cannot change the findings`() {
        val producer = ContractSchema("c", "1", linkedMapOf("z" to millis, "a" to millis))
        val consumer = ContractSchema("c", "1", linkedMapOf("z" to seconds, "a" to seconds))
        val expected = findings(producer, consumer)
        assertEquals(listOf("a", "z"), expected.map { it.evidence["field"] })
        repeat(3) { assertEquals(expected, findings(producer, consumer)) }
    }

    @Test fun `blank identifiers units and field names are programming errors`() {
        assertFailsWith<IllegalArgumentException> { ContractField(ContractWireType.INT64, " ") }
        assertFailsWith<IllegalArgumentException> { ContractSchema("", "1", emptyMap()) }
        assertFailsWith<IllegalArgumentException> { ContractSchema("c", "", emptyMap()) }
        assertFailsWith<IllegalArgumentException> { ContractSchema("c", "1", mapOf("" to millis)) }
        assertFailsWith<IllegalArgumentException> { read().copy(decisionId = " ") }
        assertFailsWith<IllegalArgumentException> { read().copy(contextKey = " ") }
    }

    @Test fun `the facade publishes contract findings counts them and isolates failing sinks`() {
        val sink = CollectingFindingSink()
        val detector = IntentTraceDetector(listOf(FindingSink { error("sink unavailable") }, sink),
            clock = Clock.fixed(now, ZoneOffset.UTC), contract = ContractCompatibilityCheck())
        val result = detector.checkContract(read(consumer = schema(field = seconds)))
        assertEquals(result, sink.findings())
        assertEquals(1, detector.findingCounts()[FailureClassId.CONTRACT_INCOMPATIBILITY])
        assertEquals(1, detector.sinkFailures)
        assertEquals(0, detector.checkFailures)
        assertTrue(detector.checkContract(read()).isEmpty())
    }

    @Test fun `unconfigured contract calls fail explicitly and the existing positional clock still compiles`() {
        val detector = IntentTraceDetector(emptyList(), null, null, EventTimeMonitor(), Clock.fixed(now, ZoneOffset.UTC))
        assertFailsWith<IllegalStateException> { detector.checkContract(read()) }
        assertFalse(detector.findingCounts().values.any { it != 0L })
    }

    @Test fun `a failed contract check clock does not break the host path`() {
        val clock = object : Clock() {
            override fun getZone(): ZoneId = ZoneOffset.UTC
            override fun withZone(zone: ZoneId): Clock = this
            override fun instant(): Instant = error("clock unavailable")
        }
        val detector = IntentTraceDetector(emptyList(), clock = clock, contract = ContractCompatibilityCheck())
        assertTrue(detector.checkContract(read()).isEmpty())
        assertEquals(1, detector.checkFailures)
        assertEquals(0, detector.findingCounts()[FailureClassId.CONTRACT_INCOMPATIBILITY])
    }
}
