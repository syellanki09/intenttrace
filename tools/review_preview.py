"""Review an unpublished preview from clean source without assigning a release date or publishing."""

import argparse
from collections import Counter
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ElementTree
import zipfile

from build_central_bundle import write_bundle
from prepare_release_assets import file_sha256, prepare_release_assets
from release_metadata import VERSION_PATTERN, check
from run_suite import run_logged, run_suite
from verify_results import exact_integer, load_json
from verify_suite import verify_suite

NAMESPACE = "io.github.syellanki09"
ARTIFACTS = {"intenttrace-detector", "intenttrace-detector-otel"}
HOST_HANDLED_CASES = {("duplicate-replay", "idempotent-replay"),
                      ("missing-context", "recorded-degradation")}


def check_agreement(path, suite):
    """Cross-check identities, harness statuses and scoring, not the detector's findings themselves."""
    path = Path(path)
    if path.stat().st_size > 16 * 1024 * 1024:
        raise ValueError("Detector agreement exceeds the 16 MiB review limit")
    expected = {(family, row.get("caseId", row.get("execution", "").lower())): row["status"]
                for family, cases in suite["scenarios"].items()
                for row in cases}
    # Legacy preview summaries omit the IDs already checked by their raw-evidence verifiers.
    summary_classes = {"stale-context": "stale-context", "contract-unit-drift": "contract-incompatibility"}
    classes = {row.get("failureClassId", summary_classes.get(family))
               for family, cases in suite["scenarios"].items() for row in cases}
    records = [load_json(line) for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]
    seen, outcomes = set(), Counter()
    for row in records:
        key = row["family"], row["caseId"]
        if key in seen or key not in expected:
            raise ValueError("Detector agreement contains a duplicate or unknown case")
        seen.add(key)
        if (not exact_integer(row["schemaVersion"], 1) or row["sourceCommitSha"] != suite["sourceCommitSha"]
                or row["groundTruthStatus"] != expected[key]):
            raise ValueError("Detector agreement disagrees with the verified clean-source ground truth")
        findings = row["findingClassIds"]
        if (not isinstance(findings, list) or any(not isinstance(item, str) or item not in classes for item in findings)
                or type(row["detected"]) is not bool or row["detected"] != bool(findings)):
            raise ValueError("Detector observations must be explicit booleans consistent with canonical findings")
        if row["groundTruthStatus"] == "VIOLATED":
            outcome = "true-positive" if row["detected"] else "false-negative"
        elif row["detected"]:
            outcome = "detected-and-prevented" if key in HOST_HANDLED_CASES else "false-positive"
        else:
            outcome = "true-negative"
        if row["outcome"] != outcome:
            raise ValueError("Detector agreement outcome disagrees with its observations and ground truth")
        outcomes[outcome] += 1
    if seen != set(expected):
        raise ValueError("Detector agreement does not cover all supported suite cases")
    return {"recordCount": len(records), "outcomes": dict(sorted(outcomes.items())),
            "scope": "Fixed synthetic observations; findings are not independently replayed by this check. "
                     "Detected-and-prevented includes host-handled conditions, not detector causality."}


def review_preview(repository, output, proposed_version, suite=None):
    repository, output = Path(repository).resolve(), Path(output).resolve()
    reused_suite = suite is not None
    if re.fullmatch(VERSION_PATTERN, proposed_version) is None:
        raise ValueError(f"Not a proposed release version: {proposed_version}")
    if output.exists():
        raise FileExistsError(f"Choose a new review directory; output already exists: {output}")
    if output.is_relative_to(repository) and (output == repository / "build"
                                             or not output.is_relative_to(repository / "build")):
        raise ValueError("Review output inside the checkout must be under the ignored root build directory")

    def git(*args):
        return subprocess.check_output(["git", *args], cwd=repository, text=True).strip()

    source = git("rev-parse", "HEAD")
    if git("status", "--porcelain"):
        raise ValueError("Start from a clean Git checkout; commit or set aside changes first")
    metadata = check(repository)
    if suite is not None:
        suite = Path(suite).resolve()
        report = verify_suite(suite)
        if not exact_integer(report["suiteReportVersion"], 3) or report["sourceCommitSha"] != source:
            raise ValueError("Reused evidence must be a complete suite from this exact clean source")

    # This path is deliberately unsigned even when the caller's shell has release credentials.
    environment = {key: value for key, value in os.environ.items()
                   if key not in ("INTENTTRACE_SIGNING_KEY", "INTENTTRACE_SIGNING_PASSWORD")}
    output.mkdir(parents=True)
    gradle = str(repository / ("gradlew.bat" if os.name == "nt" else "gradlew"))
    try:
        with (output / "review.log").open("w", encoding="utf-8") as log:
            if suite is None:
                log.write("Running complete suite; its build log is retained inside the verified evidence archive.\n")
                log.flush()
                generated = run_suite(repository, env=environment)
                suite = generated / "suite.zip"
            report = prepare_release_assets(suite, output / "evidence", source)
            agreement = output / "detector-agreement.jsonl"
            run_logged([gradle, ":benchmarks:runDetectorAgreement", "--no-daemon"],
                       repository, log, "detector agreement", env=environment)
            shutil.copyfile(repository / "benchmarks/build/results/detector-agreement/results.jsonl", agreement)
            agreement_summary = check_agreement(agreement, report)

            staging = output / "maven"
            run_logged([gradle, "publishAllPublicationsToCentralStagingRepository", "--no-daemon",
                        f"-PintenttraceStagingRepository={staging}"],
                       repository, log, "unsigned library staging", env=environment)
            components = write_bundle(staging, output / "libraries-unsigned.zip", NAMESPACE,
                                      metadata["gradleVersion"], require_signatures=False)
            if {artifact for artifact, _ in components} != ARTIFACTS:
                raise ValueError("The review must stage exactly the detector core and OpenTelemetry adapter")
            run_logged([gradle, "-p", "examples/detector-consumer", "clean", "test", "run", "--no-daemon",
                        "--refresh-dependencies", f"-PintenttraceRepository={staging}",
                        f"-PintenttraceVersion={metadata['gradleVersion']}"],
                       repository, log, "standalone consumer", env=environment)
            if git("rev-parse", "HEAD") != source or git("status", "--porcelain"):
                raise ValueError("Source changed during preview review")
        review = {"reviewReportVersion": 1, "status": "unpublished-review", "sourceCommitSha": source,
                  "sourceDirty": False, "proposedVersion": proposed_version,
                  "buildVersion": metadata["gradleVersion"], "publicationDate": None,
                  "suiteExecution": "reused-verified-evidence" if reused_suite else "executed",
                  "suite": {"suiteReportVersion": report["suiteReportVersion"],
                            "recordCount": sum(len(rows) for rows in report["scenarios"].values()),
                            "scenarioCounts": {name: len(rows) for name, rows in report["scenarios"].items()}},
                  "detectorAgreement": agreement_summary,
                  "libraries": [f"{NAMESPACE}:{artifact}:{version}" for artifact, version in components],
                  "standaloneConsumer": "passed-against-local-staging",
                  "signaturesVerified": False, "publicRepositoryResolutionVerified": False,
                  "ciVerified": False, "publicationAuthorized": False}
        (output / "candidate-review.json").write_text(json.dumps(review, indent=2, sort_keys=True) + "\n",
                                                      encoding="utf-8")
        files = sorted(path for path in output.rglob("*") if path.is_file())
        (output / "SHA256SUMS").write_text(
            "".join(f"{file_sha256(path)}  {path.relative_to(output).as_posix()}\n" for path in files), encoding="utf-8")
    except Exception:
        (output / "candidate-review.json").unlink(missing_ok=True)
        (output / "SHA256SUMS").unlink(missing_ok=True)
        print(f"Preview review incomplete. Diagnostics: {output / 'review.log'}", file=sys.stderr)
        raise
    return review


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", required=True, type=Path, help="New directory under build/ or outside the checkout")
    parser.add_argument("--proposed-version", required=True, help="Review target, not an assigned or published version")
    parser.add_argument("--suite", type=Path, help="Reuse an independently verified suite from the exact current source")
    args = parser.parse_args(argv)
    repository = Path(__file__).resolve().parents[1]
    try:
        review = review_preview(repository, args.output, args.proposed_version, args.suite)
    except (ValueError, KeyError, TypeError, OSError, subprocess.CalledProcessError, zipfile.BadZipFile,
            ElementTree.ParseError, RuntimeError) as error:
        detail = error.stderr if isinstance(error, subprocess.CalledProcessError) and error.stderr else str(error)
        parser.exit(1, f"Unable to review preview: {detail}\n")
    print(f"Reviewed proposed {review['proposedVersion']} at {review['sourceCommitSha']}; "
          f"actual build version: {review['buildVersion']}.")
    print(f"Review: {args.output.resolve() / 'candidate-review.json'}")
    print("Unsigned local review only. No release metadata, tag, publication, CI approval or archival deposit is assigned.")


if __name__ == "__main__":
    main()
