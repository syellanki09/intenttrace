package io.intenttrace.detector

import java.time.Instant
import java.util.Collections

/** Scalar kinds supported by the declaration check; nested schemas and numeric ranges are not modeled. */
enum class ContractWireType { INT64, FLOAT64, STRING, BOOLEAN }

/** [unit] is an agreed, case-sensitive identifier. Null explicitly means unitless, not unknown. */
data class ContractField(val wireType: ContractWireType, val unit: String? = null) {
    init {
        require(unit == null || unit.isNotBlank()) { "A declared unit must not be blank" }
    }
}

/**
 * An immutable contract declaration. Consumer fields are requirements for this
 * observation; unused or optional fields should be omitted. Extra producer fields
 * are compatible. Version labels identify declarations but do not decide compatibility.
 */
class ContractSchema(val id: String, val version: String, fields: Map<String, ContractField>) {
    val fields: Map<String, ContractField> = Collections.unmodifiableMap(fields.toSortedMap())

    init {
        require(id.isNotBlank() && version.isNotBlank()) { "Contract id and version must not be blank" }
        require(fields.keys.none { it.isBlank() }) { "Contract field names must not be blank" }
    }
}

/** Producer meaning and consumer requirements supplied by the host for one decision. */
data class ContractRead(
    val decisionId: String,
    val contextKey: String,
    val producer: ContractSchema,
    val consumer: ContractSchema
) {
    init {
        require(decisionId.isNotBlank() && contextKey.isNotBlank()) { "Decision id and context key must not be blank" }
    }
}

/**
 * Compares declared contract identity, required fields, scalar kinds and units.
 * It does not parse payloads, infer units, convert values, or use harness outcomes.
 * Findings are confirmed only assuming the host supplied accurate declarations.
 */
class ContractCompatibilityCheck {
    fun check(read: ContractRead, detectedAt: Instant): List<Finding> {
        val common = mapOf(
            "producerContractId" to read.producer.id,
            "producerVersion" to read.producer.version,
            "consumerContractId" to read.consumer.id,
            "consumerVersion" to read.consumer.version
        )
        if (read.producer.id != read.consumer.id) {
            return listOf(finding(read, detectedAt, "Producer and consumer declared different contracts.",
                common + ("reason" to "contract-id-mismatch")))
        }
        return read.consumer.fields.mapNotNull { (name, consumer) ->
            val producer = read.producer.fields[name]
            val reasons = buildList {
                if (producer == null) add("missing-field") else {
                    if (producer.wireType != consumer.wireType) add("wire-type-mismatch")
                    if (producer.unit != consumer.unit) add("unit-mismatch")
                }
            }
            if (reasons.isEmpty()) null else finding(read, detectedAt,
                "Producer and consumer declarations disagree on field $name: ${reasons.joinToString(", ")}.",
                common + mapOf(
                    "field" to name,
                    "reason" to reasons.joinToString(","),
                    "producerFieldPresent" to (producer != null).toString(),
                    "producerWireType" to (producer?.wireType?.name ?: ""),
                    "consumerWireType" to consumer.wireType.name,
                    "producerUnit" to (producer?.unit ?: ""),
                    "consumerUnit" to (consumer.unit ?: "")
                ))
        }
    }

    private fun finding(read: ContractRead, at: Instant, explanation: String, evidence: Map<String, String>) = Finding(
        FailureClassId.CONTRACT_INCOMPATIBILITY, Confidence.CONFIRMED, read.contextKey, at,
        explanation, decisionId = read.decisionId, evidence = evidence
    )
}
