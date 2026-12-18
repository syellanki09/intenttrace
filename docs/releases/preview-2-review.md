# Preview 2 Candidate Review

This checklist prepares `v0.1.0-preview.2` for a maintainer decision. It does not
authorize a tag, release, archival deposit, or external outreach.

## Verified Implementation Baseline

- Main implementation commit: `13a3f780e767c2312113979d655ff67ce5f7c4ac`
  ([PR 37](https://github.com/syellanki09/intenttrace/pull/37)), including the
  runtime detector, Kafka/Redis synthetic benchmark and all six fixed families.
- [Baseline CI](https://github.com/syellanki09/intenttrace/actions/runs/45556622014)
  and [cold-cache reproduction](https://github.com/syellanki09/intenttrace/actions/runs/45556622074)
  succeeded for that exact source. Rerun both for the final reviewed SHA.
- Baseline checks do not validate later metadata or documentation commits.
- That baseline runs six families and 19 cases, with 16 separate detector-agreement
  cases. It predates the runtime contract check; newer source appends the three
  contract observations for 19 total. Validate the counts at the selected source,
  and do not relabel historical 16-case evidence.

## Review Without Assigning Release Metadata

From a clean checkout of the candidate-review tooling, with JDK 17 and Python 3.9+:

```bash
python3 tools/review_preview.py --proposed-version 0.1.0-preview.2 \
  --output build/preview-review
```

This runs the complete suite and its independent verifiers, cross-checks detector
agreement identities/statuses/scoring against that suite, stages both libraries in
a new local Maven repository, checks their metadata and checksums, and builds/tests
the standalone consumer against those exact coordinates. Signing credentials are
removed from child processes. No signing, tag, upload or publication is performed.
Findings are the detector's observations, not inferred from a violated invariant;
the report retains misses, including same-version divergence. This cross-check
does not independently replay the detector, establish production detection rates,
or attribute host-recorded prevention to the detector.

The new output directory contains:

- `candidate-review.json`: source identity, actual build version, proposed version,
  suite counts, observed agreement outcomes and the local consumer result.
- `evidence/`: verified `suite.zip`, `manifest.json`, `suite-report.json`, `SHA256SUMS`.
- `maven/` and `libraries-unsigned.zip`: fresh local artifacts with their actual
  build version. The unsigned ZIP is not publishable to Central.
- `detector-agreement.jsonl`, `review.log` and a root `SHA256SUMS` covering all files.

The proposed version does not rename artifacts or change Gradle, citation or
changelog metadata. Publication date remains null; signing, public resolution and
CI approval remain unverified in the local report. Until coordinated metadata is
approved, the actual build version can still be preview 1. This is preparation,
not final release evidence. Choose a new output directory on each run; failures
preserve diagnostics but never leave a completed review report.

CI reuses an already verified suite from the exact checked-out source with
`--suite build/release-assets/suite.zip`; the report labels this
`reused-verified-evidence` rather than claiming to have rerun suite tests. Existing
directories, dirty source and mixed-source evidence are refused. Inspect exact-SHA
CI separately, and verify the output bytes with `sha256sum --check SHA256SUMS`
(or `shasum -a 256 -c SHA256SUMS` on macOS) from the review directory.

## Settle Metadata Before Final Validation

- [ ] Review the [draft release notes](v0.1.0-preview.2.md) against current main.
- [ ] Confirm the final version with the maintainer.
- [ ] Set the Gradle version, citation version, release URL, and actual publication
  date together in a reviewed metadata change. Preserve author and license.
- [ ] Move the appropriate Unreleased changelog entries to the confirmed version
  and date. Preserve the historical preview-1 description.
- [ ] Do not reuse preview-1's date, fabricate a future date, or add an unconfirmed
  DOI, ORCID, archival identifier, adoption claim, or external-validation claim.
- [ ] Use `python3 tools/release_metadata.py set --version VERSION --date YYYY-MM-DD`
  to make those changes together, then `python3 tools/release_metadata.py check`.
- [ ] Have the maintainer commit and review those changes before selecting the
  final release SHA. Keep that SHA distinct from the implementation baseline.

## Validate the Final Source

Use a clean checkout of the final reviewed source with JDK 17 and Python 3.9+:

```bash
git rev-parse HEAD
git status --short
python3 tools/run_suite.py
```

The command prints the unique output directory. Substitute its actual path below:

```bash
python3 tools/verify_suite.py /path/to/run/suite.zip
```

- [ ] Full Kotlin and Python suites pass; record actual test counts from the logs.
- [ ] Manifest source is the full final SHA and `sourceDirty` is the JSON boolean
  `false`. All six independent verifiers pass.
- [ ] Raw record counts are 2, 3, 3, 4, 3, and 4 in the manifest's scenario order.
- [ ] All expected statuses match the draft notes and all detection values are null.
- [ ] Run a second reproduction from that same clean source. Compare raw evidence,
  manifests, and logical results; allow environment metadata and logs to vary.
- [ ] Ordinary CI and the cold-cache workflow pass for the exact final SHA. Review
  their artifact manifests and retained logs; record the final run URLs.

## Prepare the Exact Attachments

The full validation command can prepare attachments directly:

```bash
python3 tools/run_suite.py --release-assets build/release-assets
```

Ordinary and cold-cache CI use the same export path and check `SHA256SUMS`.
Use a new directory for another local run. For a suite that was already produced,
use the standalone command below without rerunning the experiments.

Use the verified suite from the final-source run and require that exact full SHA:

```bash
python3 tools/prepare_release_assets.py /path/to/run/suite.zip \
  --source-commit FULL_FINAL_SHA --output /path/to/new/attachments
```

The tool independently verifies all 19 cases, requires complete suite report 3,
checks the source SHA, preserves the original ZIP and its exact manifest/report
bytes, and generates `SHA256SUMS`. It creates the new attachment directory only
after validation succeeds and refuses to overwrite an existing directory. It does
not change Git, assign a software version/date, create a tag, or publish anything.

From the resulting attachment directory, check the actual bytes:

```bash
shasum -a 256 -c SHA256SUMS
```

- [ ] Offline suite verification succeeds after copying the attachments.
- [ ] Source identity agrees across the manifest, suite report, raw evidence,
  final Git source, and selected CI execution.
- [ ] Inspect ZIP member names, report schema 3, manifest schema 2, raw record
  counts, and README instructions. Use the current verifier for indexed suites.
- [ ] Keep the artifact checksum file with those attachments; do not substitute
  earlier feature-branch or baseline evidence after the final commit changes.
- [ ] Preserve the reviewed evidence outside temporary CI retention. Retention of
  30 days is not permanent archival storage.

## Library Artifacts

One-time account, key and secret setup is in [maintainer setup](maintainer-setup.md).

- [ ] Run **Release artifacts** for the tag with upload off. It refuses a tag
  whose metadata disagrees, reruns the full suite, signs the artifacts, verifies
  every signature, and builds the outside consumer example from them.
- [ ] Inspect the retained bundle: two artifacts, each with jar, sources, javadoc,
  POM, and `.asc`, `.md5` and `.sha1` files; coordinates under
  `io.github.syellanki09` and the release version.
- [ ] With authorization, rerun with upload on and review the Central Portal
  deployment before pressing Publish. Maven Central publication is permanent.
- [ ] After publication, build `examples/detector-consumer` with no extra
  repository to confirm the public coordinates resolve.

## Archival

- [ ] Zenodo's GitHub integration is switched on for the repository before the
  GitHub release is published.
- [ ] After the deposit appears, record its DOI with
  `python3 tools/release_metadata.py doi DOI` in a reviewed change. Do not retag.

## Maintainer Publication Decision

- [ ] Obtain explicit authorization for tagging and publication.
- [ ] Tag the exact final verified SHA; never move an already published tag.
- [ ] Publish the approved notes and exact verified attachments as a prerelease.
- [ ] Verify the public tag, metadata, attachment hashes, and offline suite check.
- [ ] Consider archival work and independent human reproduction separately.
  Record an archival identifier only after a deposit is explicitly authorized
  and confirmed; do not describe CI as independent external reproduction.

Pending fields intentionally remain unset: final release commit, publication
date, final validation-run URLs, attachment checksums, and any archival identifier.
