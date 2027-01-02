# Runtime Detector

**Status:** experimental, unreleased. The API may change before a stable release.

The benchmark harness knows ground truth because it controls every input. A
production system does not. The `detector` module is the part of IntentTrace a
host system runs itself: it reports information-integrity findings at runtime
from evidence the host already has, and the `detector-otel` module publishes
those findings through OpenTelemetry.

The core module depends only on the Kotlin standard library.

## What it checks

| Check | Host calls | Reports | Confidence |
| --- | --- | --- | --- |
| `FreshnessCheck` with an oracle | `checkDecision` with the version the decision read | `stale-context` when the authoritative latest eligible version is more than `maxVersionLag` newer; `missing-context` when the decision read nothing although context was eligible; `conflicting-values` when the read is newer than the oracle | Confirmed, except the disagreement case |
| `FreshnessCheck` with `maxAge` | `checkDecision` | `stale-context` when no oracle verdict is available and the read is older than `maxAge` | Suspected |
| `ReplayGuard` | `onDelivery` for every delivery, with a payload fingerprint | `duplicate-replay` for a repeated identity and payload; `conflicting-values` for a repeated identity with a different payload. Returns whether to apply | Confirmed |
| `EventTimeMonitor` | `onArrival`, `onApplied`, and decisions through `checkDecision` | `stale-context` when an older event replaced newer state; `delayed-events` when an event that occurred before a recorded decision arrived after it | Confirmed |
| `SourceAgreementCheck` | `checkSources` with each consulted source's version and a value fingerprint | `conflicting-values` when two or more sources hold different values under the same version | Confirmed, assuming versions identify one value and fingerprints are accurate |
| `ContractCompatibilityCheck` | `checkContract` with producer and consumer declarations | `contract-incompatibility` for different contract identities, missing required fields, scalar type or unit disagreements | Confirmed, assuming accurate declarations |

The contract check does not parse payloads or decide compatibility from version labels.

## Integration example

```kotlin
val detector = IntentTraceDetector(
    sinks = listOf(OpenTelemetryFindingSink(openTelemetry)),
    freshness = FreshnessCheck(oracle = { key, at -> primary.latestVersion(key, at) }),
    replay = ReplayGuard(retention = Duration.ofHours(1)),
    eventTime = EventTimeMonitor(),
    contract = ContractCompatibilityCheck(),
    sources = SourceAgreementCheck()
)

// In the decision path, after reading context from a cache or replica:
detector.checkDecision(ContextRead(requestId, userId, now, VersionStamp(read.version, read.committedAt)))

// When the decision path consulted more than one source for the same key:
detector.checkSources(SourceRead(requestId, userId, now, listOf(
    SourceValue("primary", primaryRead.version, primaryRead.valueSha256),
    SourceValue("cache", cacheRead.version, cacheRead.valueSha256)
)))

// In the event consumer:
val delivery = detector.onDelivery(userId, event.id, event.payloadSha256)
detector.onArrival(userId, event.id, event.occurredAt)
if (delivery.shouldApply) {
    try {
        state.apply(event)
    } catch (e: Exception) {
        detector.onApplicationFailed(delivery) // so the retry is applied
        throw e
    }
    detector.onApplied(userId, event.id, event.occurredAt)
}
```

`ExampleIntegrationTest` in `detector-otel` keeps the first part of this example
compiling and checks that a stale read appears on the request span.

## Contract Declarations

A host can compare producer wire meaning with the consumer's interpretation before
normalizing the value. The declarations come from the host's registry or SDK
configuration, not from harness ground truth or a reference outcome:

```kotlin
val producer = ContractSchema("session-duration", "1", mapOf(
    "duration" to ContractField(ContractWireType.INT64, "milliseconds")
))
val consumer = ContractSchema("session-duration", "1", mapOf(
    "duration" to ContractField(ContractWireType.INT64, "seconds")
))
detector.checkContract(ContractRead(requestId, sessionId, producer, consumer))
```

This reports `contract-incompatibility` with the field, both versions, types and
units. The same-version mismatch is deliberate: a shared version label does not
make different interpretations compatible. Different version labels are allowed
when declarations agree. Extra producer fields are compatible; every field listed
by the consumer is required for this observation, so omit unused or optional
fields. Declarations defensively snapshot their field maps.

Supported scalar kinds are `INT64`, `FLOAT64`, `STRING` and `BOOLEAN`. Unit IDs are
explicit and case-sensitive; null means unitless, not an unknown unit. The check
does not infer units from a numeric payload, perform conversions, negotiate schemas,
or validate nested structures, numeric ranges, encodings or business semantics.
Both incorrect declarations can agree and hide a real problem. No finding is not
proof of universal compatibility. A contract-only detector is supported by setting
`contract = ContractCompatibilityCheck()` without enabling other checks.
Declaration disagreement and input-specific outcome divergence are different
conditions: zero can produce matching outputs despite mismatched units. Such a
finding is a false positive against the harness's per-input outcome comparison,
not evidence that the harness should change its ground truth.

The integration tests check the finding on an OpenTelemetry span, and the separate
consumer build tests the API through staged Maven artifacts without harness dependencies.

## OpenTelemetry output

- Metric `intenttrace.findings` (counter, unit `{finding}`) with only
  `intenttrace.failure_class` and `intenttrace.confidence` as attributes, so
  cardinality stays bounded.
- When a span is current, an `intenttrace.finding` span event with the context
  key, decision and event identifiers, explanation, and evidence under
  `intenttrace.evidence.*`.

These names are IntentTrace's own. They are not OpenTelemetry semantic conventions.

`JsonLinesFindingSink` writes the same findings as deterministic JSONL (schema
version 1) for systems without OpenTelemetry.

## Agreement with ground truth

`./gradlew :benchmarks:runDetectorAgreement --no-daemon` runs the detector over
the stale-context, duplicate-replay, event-time, missing-context,
conflicting-values and contract-unit-drift fixtures, giving it
only what a host would see, and writes one record per case to
`benchmarks/build/results/detector-agreement/results.jsonl`.

| Family | Case | Ground truth | Detector | Outcome |
| --- | --- | --- | --- | --- |
| stale-context | control | SATISFIED | none | true negative |
| stale-context | injected | VIOLATED | stale-context | true positive |
| duplicate-replay | control | SATISFIED | none | true negative |
| duplicate-replay | naive-replay | VIOLATED | duplicate-replay | true positive |
| duplicate-replay | idempotent-replay | SATISFIED | duplicate-replay | detected and prevented |
| event-time-ordering | control | SATISFIED | none | true negative |
| event-time-ordering | reordered-arrival | VIOLATED | stale-context | true positive |
| event-time-ordering | event-time-reconciliation | SATISFIED | none | true negative |
| event-time-ordering | late-arrival | VIOLATED | delayed-events | true positive |
| missing-context | control | SATISFIED | none | true negative |
| missing-context | silent-default | VIOLATED | missing-context | true positive |
| missing-context | recorded-degradation | SATISFIED | missing-context | detected and prevented |
| conflicting-values | control | SATISFIED | none | true negative |
| conflicting-values | last-arrival-wins | VIOLATED | conflicting-values | true positive |
| conflicting-values | recorded-resolution | SATISFIED | none | true negative |
| conflicting-values | same-version-divergence | VIOLATED | conflicting-values | true positive |
| contract-unit-drift | compatible-upgrade | SATISFIED | none | true negative |
| contract-unit-drift | unit-drift | VIOLATED | contract-incompatibility | true positive |
| contract-unit-drift | same-version-drift | VIOLATED | contract-incompatibility | true positive |

These are 19 fixed synthetic cases. They show the checks behave as designed;
they do not measure precision, recall, or overhead on real workloads. The three
contract observations are appended to the original 16, whose records and order
are preserved. Agreement JSONL schema 1 is unchanged. The preview-review command
requires all 19 current observations; historical 16-case reviews retain their
recorded source and should not be relabeled as current evidence.

Two outcomes need a note. In `recorded-degradation` the host already recorded
that it fell back to a default, but the detector cannot see that record, so it
reports the missing read; the run labels this `detected-and-prevented`, as it
does for the idempotent replay. In `same-version-divergence` the cache holds a
different value under the primary's own version. `FreshnessCheck` compares
versions, not values, so it reports nothing; `SourceAgreementCheck` receives both
sources' versions and value fingerprints and reports the conflict. Earlier
revisions of this run, before the source check existed, recorded this case as a
false negative. See [missing context](missing-context.md) and
[conflicting values](conflicting-values.md).

The [system benchmark](system-benchmark.md) measures cost and detection in a
running Kafka and Redis data path under a synthetic workload, including the
trade-off between inline and off-path decision checks.

The existing scenario records keep `detected = null`. Their schemas are
unchanged, and agreement is reported separately.

## Limits

- Freshness detection is only as good as the oracle. An oracle that lags the
  truth produces false negatives; an oracle that reads uncommitted data can
  produce disagreement findings.
- Contract detection is only as good as host-supplied declarations. It checks a
  narrow scalar declaration model, not general schema evolution or payload correctness.
- Freshness context versions must be positive and increase with every commit.
- `ReplayGuard` records an identity when it returns `APPLY`. A host that fails
  to apply that delivery must pass its result to `onApplicationFailed`, or the
  retry is skipped as a duplicate. The result names that one attempt, so a late
  failure from an attempt that already expired or was evicted is ignored. Retention is measured from each identity's own
  delivery time, so out-of-order timestamps still expire on time.
- `ReplayGuard` forgets identities after `retention` or beyond
  `maxTrackedIdentities`. Replays after eviction are not detected;
  `evictedIdentities` shows how often that happened.
- `EventTimeMonitor` assumes comparable clocks and does not correct skew. It
  keeps a bounded number of keys, recent decisions per key and recent arrivals.
- `EventTimeMonitor` judges a redelivered event by its first ingestion and
  reports each event and decision pair once, but only while the event is among
  the `maxTrackedArrivals` most recent arrivals. A redelivery after that can
  report a late arrival that its first delivery did not have.
- Timestamps that fall after the decision, from the read or the oracle, are
  reported as suspected `conflicting-values` findings rather than thrown.
- `FreshnessCheck` compares versions only. Different values under one version
  are reported only when the host also calls `checkSources` with every source it
  consulted; `ReplayGuard` catches a different payload only when it arrives
  under a repeated event identity.
- `SourceAgreementCheck` compares host-supplied fingerprints, not values. It
  cannot say which source is right, does not compare sources at different
  versions, and misses a conflict that equal fingerprints hide or that involves a
  source the host did not report.
- State is in memory and per process. Durable or distributed tracking is not
  implemented.
- A sink or check that throws, such as an oracle whose database is down, is
  isolated from the host path and counted in `sinkFailures` or `checkFailures`.
  The detector then reports nothing for that call, so a failure can hide a
  finding.
