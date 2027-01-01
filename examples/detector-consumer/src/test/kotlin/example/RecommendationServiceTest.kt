package example

import io.intenttrace.detector.CollectingFindingSink
import io.intenttrace.detector.ContractCompatibilityCheck
import io.intenttrace.detector.ContractField
import io.intenttrace.detector.ContractRead
import io.intenttrace.detector.ContractSchema
import io.intenttrace.detector.ContractWireType
import io.intenttrace.detector.FailureClassId
import io.intenttrace.detector.IntentTraceDetector
import io.intenttrace.detector.SourceAgreementCheck
import io.intenttrace.detector.SourceRead
import io.intenttrace.detector.SourceValue
import io.intenttrace.detector.otel.IntentTraceAttributes
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals

class RecommendationServiceTest {
    private val start = Instant.parse("2026-01-01T09:00:00Z")

    @Test fun `a missed cache update and a redelivery are both reported`() {
        val spans = InMemorySpanExporter.create()
        val openTelemetry = OpenTelemetrySdk.builder()
            .setTracerProvider(SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(spans)).build())
            .build()
        val findings = CollectingFindingSink()
        val service = RecommendationService(openTelemetry, Clock.fixed(start.plusSeconds(60), ZoneOffset.UTC), listOf(findings))

        val first = ProfileUpdate("evt-1", Profile("user-42", 1, start, listOf("hiking")), "sha256:a1")
        val second = ProfileUpdate("evt-2", Profile("user-42", 2, start.plusSeconds(10), listOf("hiking", "travel")), "sha256:b2")
        service.onUpdate(first)
        service.onUpdate(second, applyToCache = false)
        service.onUpdate(second)
        val picks = service.recommend("request-1", "user-42", start.plusSeconds(30))

        assertEquals(listOf("top picks in hiking"), picks, "the cache still serves version 1")
        assertEquals(listOf(FailureClassId.DUPLICATE_REPLAY, FailureClassId.STALE_CONTEXT),
            findings.findings().map { it.failureClass })
        val event = spans.finishedSpanItems.single().events.single()
        assertEquals("stale-context", event.attributes.get(IntentTraceAttributes.FAILURE_CLASS))
        openTelemetry.close()
    }

    @Test fun `a fresh read is quiet`() {
        val findings = CollectingFindingSink()
        val service = RecommendationService(io.opentelemetry.api.OpenTelemetry.noop(),
            Clock.fixed(start.plusSeconds(60), ZoneOffset.UTC), listOf(findings))
        service.onUpdate(ProfileUpdate("evt-1", Profile("user-7", 1, start, listOf("music")), "sha256:c3"))
        assertEquals(listOf("top picks in music"), service.recommend("request-2", "user-7", start.plusSeconds(5)))
        assertEquals(emptyList(), findings.findings())
    }

    @Test fun `contract checks are usable through the published artifacts without the harness`() {
        val findings = CollectingFindingSink()
        val detector = IntentTraceDetector(listOf(findings), contract = ContractCompatibilityCheck())
        val producer = ContractSchema("session-duration", "1", mapOf(
            "duration" to ContractField(ContractWireType.INT64, "milliseconds")))
        val consumer = ContractSchema("session-duration", "1", mapOf(
            "duration" to ContractField(ContractWireType.INT64, "seconds")))
        detector.checkContract(ContractRead("request-contract", "session-1", producer, consumer))
        assertEquals(listOf(FailureClassId.CONTRACT_INCOMPATIBILITY), findings.findings().map { it.failureClass })
        assertEquals("unit-mismatch", findings.findings().single().evidence["reason"])
    }

    @Test fun `source agreement checks are usable through the published artifacts without the harness`() {
        val findings = CollectingFindingSink()
        val detector = IntentTraceDetector(listOf(findings), sources = SourceAgreementCheck())
        detector.checkSources(SourceRead("request-sources", "account-17", start, listOf(
            SourceValue("primary", 7, "sha256:500"), SourceValue("cache", 7, "sha256:750"))))
        assertEquals(listOf(FailureClassId.CONFLICTING_VALUES), findings.findings().map { it.failureClass })
        assertEquals("cache,primary", findings.findings().single().evidence["sources"])
    }
}
