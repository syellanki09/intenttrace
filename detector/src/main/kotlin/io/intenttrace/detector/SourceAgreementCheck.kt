package io.intenttrace.detector

import java.time.Instant
import java.util.Collections

/**
 * What one source reported for a context key when a decision was made: the
 * version it holds and a fingerprint of the value under that version. The host
 * chooses the fingerprint, for example a hash of the serialized value; equal
 * values must produce equal fingerprints.
 */
data class SourceValue(val source: String, val version: Long, val valueFingerprint: String) {
    init {
        require(source.isNotBlank()) { "Source name must not be blank" }
        require(version > 0) { "Source version must be greater than zero" }
        require(valueFingerprint.isNotBlank()) { "Value fingerprint must not be blank" }
    }
}

/** The answers the decision path had from every source it consulted for one key. */
class SourceRead(
    val decisionId: String,
    val contextKey: String,
    val decidedAt: Instant,
    observations: List<SourceValue>
) {
    /** The observations in the order supplied, protected from later caller mutation. */
    val observations: List<SourceValue> = Collections.unmodifiableList(observations.toList())

    init {
        require(decisionId.isNotBlank()) { "Decision id must not be blank" }
        require(contextKey.isNotBlank()) { "Context key must not be blank" }
        require(this.observations.map { it.source }.toSet().size == this.observations.size) {
            "Each source must be reported once"
        }
    }

    override fun equals(other: Any?): Boolean =
        this === other || (other is SourceRead && decisionId == other.decisionId &&
            contextKey == other.contextKey && decidedAt == other.decidedAt && observations == other.observations)

    override fun hashCode(): Int = listOf(decisionId, contextKey, decidedAt, observations).hashCode()

    override fun toString(): String =
        "SourceRead(decisionId=$decisionId, contextKey=$contextKey, decidedAt=$decidedAt, observations=$observations)"
}

/**
 * Reports sources that hold different values under the same version.
 *
 * A version is assumed to identify exactly one committed value, as
 * [FreshnessCheck] also assumes. Two sources that report one version with
 * different fingerprints therefore contradict each other, whichever of them the
 * decision used. Sources at different versions are not compared: whether the
 * decision used a stale one is [FreshnessCheck]'s question. The check compares
 * only the fingerprints the host supplies, so it cannot tell which value is
 * right and does not see a conflict the fingerprints hide.
 */
class SourceAgreementCheck {
    fun check(read: SourceRead, detectedAt: Instant): List<Finding> =
        read.observations.groupBy { it.version }.toSortedMap().mapNotNull { (version, sameVersion) ->
            val fingerprints = sameVersion.map { it.valueFingerprint }.toSet()
            if (fingerprints.size < 2) return@mapNotNull null
            val sources = sameVersion.map { it.source }.sorted()
            Finding(
                FailureClassId.CONFLICTING_VALUES, Confidence.CONFIRMED, read.contextKey, detectedAt,
                "Sources ${sources.joinToString(", ")} reported version $version with " +
                    "${fingerprints.size} different values.",
                decisionId = read.decisionId,
                evidence = mapOf(
                    "decidedAt" to read.decidedAt.toString(),
                    "version" to version.toString(),
                    "sources" to sources.joinToString(","),
                    "distinctValues" to fingerprints.size.toString()
                ) + sameVersion.associate { "valueFingerprint.${it.source}" to it.valueFingerprint }
            )
        }
}
