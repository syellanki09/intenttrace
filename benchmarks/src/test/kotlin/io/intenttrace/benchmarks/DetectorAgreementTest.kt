package io.intenttrace.benchmarks

import io.intenttrace.evaluation.InvariantStatus
import io.intenttrace.provenance.ContractProvenanceRecord
import io.intenttrace.provenance.ReproductionMetadata
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DetectorAgreementTest {
    private fun metadata(name: String) = ReproductionMetadata(name, "1", "a".repeat(40), null,
        "test runtime", "17", "test OS", mapOf("sourceDirty" to "false"))

    private fun records(contracts: List<ContractProvenanceRecord> = contractRecords(metadata("contract-unit-drift"))) =
        detectorAgreementRecords(StaleContextScenario().run(metadata("stale-context")),
        replayRecords(metadata("duplicate-replay")), eventTimeRecords(metadata("event-time-ordering")),
        missingContextRecords(metadata("missing-context")), conflictingValuesRecords(metadata("conflicting-values")),
        "a".repeat(40), contracts)

    @Test fun `runtime detector outcomes against harness ground truth on every covered fixture`() {
        val expected = listOf(
            listOf("stale-context", "control", "SATISFIED", "", "true-negative"),
            listOf("stale-context", "injected", "VIOLATED", "stale-context", "true-positive"),
            listOf("duplicate-replay", "control", "SATISFIED", "", "true-negative"),
            listOf("duplicate-replay", "naive-replay", "VIOLATED", "duplicate-replay", "true-positive"),
            listOf("duplicate-replay", "idempotent-replay", "SATISFIED", "duplicate-replay", "detected-and-prevented"),
            listOf("event-time-ordering", "control", "SATISFIED", "", "true-negative"),
            listOf("event-time-ordering", "reordered-arrival", "VIOLATED", "stale-context", "true-positive"),
            listOf("event-time-ordering", "event-time-reconciliation", "SATISFIED", "", "true-negative"),
            listOf("event-time-ordering", "late-arrival", "VIOLATED", "delayed-events", "true-positive"),
            listOf("missing-context", "control", "SATISFIED", "", "true-negative"),
            listOf("missing-context", "silent-default", "VIOLATED", "missing-context", "true-positive"),
            listOf("missing-context", "recorded-degradation", "SATISFIED", "missing-context", "detected-and-prevented"),
            listOf("conflicting-values", "control", "SATISFIED", "", "true-negative"),
            listOf("conflicting-values", "last-arrival-wins", "VIOLATED", "conflicting-values", "true-positive"),
            listOf("conflicting-values", "recorded-resolution", "SATISFIED", "", "true-negative"),
            // The freshness oracle sees matching versions; the source check sees two values under version 7.
            listOf("conflicting-values", "same-version-divergence", "VIOLATED", "conflicting-values", "true-positive"),
            listOf("contract-unit-drift", "compatible-upgrade", "SATISFIED", "", "true-negative"),
            listOf("contract-unit-drift", "unit-drift", "VIOLATED", "contract-incompatibility", "true-positive"),
            listOf("contract-unit-drift", "same-version-drift", "VIOLATED", "contract-incompatibility", "true-positive")
        )
        assertEquals(expected, records().map {
            listOf(it.family, it.caseId, it.groundTruthStatus.name, it.findingClassIds.joinToString(","), it.outcome)
        })
    }

    @Test fun `agreement is deterministic`() {
        repeat(3) { assertEquals(records(), records()) }
    }

    @Test fun `contract findings do not depend on the harness status or reference outcome`() {
        val contracts = contractRecords(metadata("contract-unit-drift"))
        val changed = contracts.map { it.copy(status = InvariantStatus.SATISFIED,
            reference = it.reference.copy(outcome = "deliberately unrelated reference")) }
        val before = records(contracts).filter { it.family == "contract-unit-drift" }
        val after = records(changed).filter { it.family == "contract-unit-drift" }
        assertEquals(before.map { it.findingClassIds }, after.map { it.findingClassIds })
        assertEquals(listOf("true-negative", "false-positive", "false-positive"), after.map { it.outcome })
        assertEquals(listOf(null, null, null), contracts.map { it.detected })
    }

    @Test fun `the original sixteen observations are preserved when contract records are appended`() {
        assertEquals(records(emptyList()), records().take(16))
    }

    @Test fun `declaration disagreements can be false positives against a zero-input outcome comparison`() {
        val zero = ContractUnitDriftScenario().run(0).zip(contractRecords(metadata("contract-unit-drift")))
            .map { (experiment, record) -> record.copy(logicalDurationMillis = 0,
                wirePayload = experiment.wirePayload, referenceWirePayload = experiment.referenceWirePayload,
                reference = record.reference.copy(outcome = experiment.evaluation.reference.outcome),
                observed = record.observed.copy(outcome = experiment.evaluation.observed.outcome),
                status = experiment.evaluation.status) }
        val results = records(zero).filter { it.family == "contract-unit-drift" }
        assertEquals(List(3) { InvariantStatus.SATISFIED }, results.map { it.groundTruthStatus })
        assertEquals(listOf("true-negative", "false-positive", "false-positive"), results.map { it.outcome })
    }

    @Test fun `outcome labels cover every combination`() {
        assertEquals("false-negative", agreementOutcome(InvariantStatus.VIOLATED, false, false))
        assertEquals("false-positive", agreementOutcome(InvariantStatus.SATISFIED, true, false))
        assertEquals("true-negative", agreementOutcome(InvariantStatus.NOT_APPLICABLE, false, false))
    }

    @Test fun `runner rejects unsupported arguments`() {
        DetectorAgreementMain.main(arrayOf("--help"))
        for (args in listOf(arrayOf("--unknown", "x"), arrayOf("--output"))) {
            assertFailsWith<IllegalArgumentException> { DetectorAgreementMain.main(args) }
        }
    }
}
