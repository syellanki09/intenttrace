import copy
import hashlib
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from unittest.mock import patch

import test_build_central_bundle as central_fixtures
import test_suite as suite_fixtures
from release_metadata import ROOT, read_metadata
from review_preview import NAMESPACE, check_agreement, main, review_preview


class PreviewReviewTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name).resolve()
        self.output = self.root / "build/review"
        for name in ("build.gradle.kts", "CITATION.cff", "CHANGELOG.md"):
            shutil.copyfile(ROOT / name, self.root / name)
        self.metadata = {name: (self.root / name).read_bytes()
                         for name in ("build.gradle.kts", "CITATION.cff", "CHANGELOG.md")}
        self.version = read_metadata(self.root)["gradleVersion"]
        self.fixture = suite_fixtures.SuiteTest()
        self.fixture.setUp()
        self.addCleanup(self.fixture.doCleanups)
        self.report = self.fixture.collect()
        self.agreement = []
        for family, cases in self.report["scenarios"].items():
            for row in cases:
                self.agreement.append(dict(schemaVersion=1, sourceCommitSha="a" * 40, family=family,
                                           caseId=row.get("caseId", row.get("execution", "").lower()),
                                           groundTruthStatus=row["status"], detected=False, findingClassIds=[],
                                           outcome="false-negative" if row["status"] == "VIOLATED" else "true-negative"))
        self.agreement_path = self.root / "agreement.jsonl"
        self.central = central_fixtures.CentralBundleTest()
        self.central.setUp()
        self.addCleanup(self.central.doCleanups)

    def write_agreement(self, path=None):
        path = path or self.agreement_path
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("".join(json.dumps(row) + "\n" for row in self.agreement), encoding="utf-8")

    def execute(self, command, repository, log, label, *, env=None):
        self.assertNotIn("INTENTTRACE_SIGNING_KEY", env)
        self.assertNotIn("INTENTTRACE_SIGNING_PASSWORD", env)
        log.write(label + "\n")
        if label == "detector agreement":
            self.write_agreement(self.root / "benchmarks/build/results/detector-agreement/results.jsonl")
        elif label == "unsigned library staging":
            self.central.staging = self.output / "maven"
            for artifact in ("intenttrace-detector", "intenttrace-detector-otel"):
                self.central.component(artifact, self.version, group=NAMESPACE, signed=False)
            self.assertIn(f"-PintenttraceStagingRepository={self.output / 'maven'}", command)
        elif label == "standalone consumer":
            self.assertIn("--refresh-dependencies", command)
            self.assertIn(f"-PintenttraceRepository={self.output / 'maven'}", command)
            self.assertIn(f"-PintenttraceVersion={self.version}", command)
        else:
            self.fail(f"Unexpected command: {command}")

    def review(self, *, reuse=True, git=None, execute=None):
        with patch("review_preview.subprocess.check_output", side_effect=git or ["a" * 40, "", "a" * 40, ""]), \
             patch("review_preview.run_logged", side_effect=execute or self.execute) as commands, \
             patch("review_preview.run_suite", return_value=self.fixture.destination) as suite, \
             redirect_stdout(io.StringIO()), redirect_stderr(io.StringIO()):
            result = review_preview(self.root, self.output, "0.1.0-preview.2",
                                    self.fixture.archive if reuse else None)
        return result, commands, suite

    def test_reused_evidence_artifacts_and_consumer_share_source_without_changing_metadata(self):
        result, commands, suite = self.review()
        suite.assert_not_called()
        self.assertEqual(3, commands.call_count)
        self.assertEqual("a" * 40, result["sourceCommitSha"])
        self.assertEqual("reused-verified-evidence", result["suiteExecution"])
        self.assertEqual(19, result["suite"]["recordCount"])
        self.assertEqual(19, result["detectorAgreement"]["recordCount"])
        self.assertGreater(result["detectorAgreement"]["outcomes"]["false-negative"], 0)
        self.assertEqual("0.1.0-preview.2", result["proposedVersion"])
        self.assertEqual(self.version, result["buildVersion"])
        self.assertIsNone(result["publicationDate"])
        for key in ("sourceDirty", "ciVerified", "publicationAuthorized", "signaturesVerified",
                    "publicRepositoryResolutionVerified"):
            self.assertIs(result[key], False)
        for name, content in self.metadata.items():
            self.assertEqual(content, (self.root / name).read_bytes())
        self.assertEqual(result, json.loads((self.output / "candidate-review.json").read_text()))
        for line in (self.output / "SHA256SUMS").read_text().splitlines():
            digest, name = line.split("  ", 1)
            self.assertEqual(digest, hashlib.sha256((self.output / name).read_bytes()).hexdigest())
        self.assertEqual(self.fixture.archive.read_bytes(), (self.output / "evidence/suite.zip").read_bytes())

    def test_default_runs_the_complete_suite_with_signing_credentials_removed(self):
        with patch.dict(os.environ, {"INTENTTRACE_SIGNING_KEY": "test-only-key",
                                     "INTENTTRACE_SIGNING_PASSWORD": "test-only-password"}):
            result, _, suite = self.review(reuse=False)
            self.assertEqual("test-only-key", os.environ["INTENTTRACE_SIGNING_KEY"])
        self.assertEqual("executed", result["suiteExecution"])
        self.assertEqual((self.root.resolve(),), suite.call_args.args)
        self.assertNotIn("INTENTTRACE_SIGNING_KEY", suite.call_args.kwargs["env"])

    def test_existing_outputs_and_unignored_source_paths_are_refused_before_builds(self):
        self.output.mkdir(parents=True)
        marker = self.output / "keep.txt"
        marker.write_text("previous evidence")
        with self.assertRaises(FileExistsError):
            self.review()
        self.assertEqual("previous evidence", marker.read_text())
        with self.assertRaisesRegex(ValueError, "ignored root build"):
            review_preview(self.root, self.root / "untracked-review", "0.1.0-preview.2")
        with self.assertRaisesRegex(ValueError, "Not a proposed release version"):
            review_preview(self.root, self.root / "other", "next")

    def test_dirty_source_and_mixed_commit_evidence_leave_no_review_output(self):
        with self.assertRaisesRegex(ValueError, "clean Git checkout"):
            self.review(git=["a" * 40, " M build.gradle.kts"])
        self.assertFalse(self.output.exists())
        with patch("review_preview.verify_suite", return_value=dict(self.report, sourceCommitSha="b" * 40)):
            with self.assertRaisesRegex(ValueError, "exact clean source"):
                self.review()
        self.assertFalse(self.output.exists())

    def test_source_changes_or_failed_commands_never_leave_a_success_report(self):
        with self.assertRaisesRegex(ValueError, "Source changed"):
            self.review(git=["a" * 40, "", "b" * 40, ""])
        self.assertFalse((self.output / "candidate-review.json").exists())
        self.assertFalse((self.output / "SHA256SUMS").exists())
        self.assertTrue((self.output / "review.log").exists())
        self.output = self.root / "build/failed-command"
        error = subprocess.CalledProcessError(7, "gradle", stderr="standalone consumer failed")
        def fail(*args, **kwargs):
            raise error
        with self.assertRaises(subprocess.CalledProcessError):
            self.review(execute=fail)
        self.assertFalse((self.output / "candidate-review.json").exists())

    def test_tampered_staged_artifacts_fail_before_consumer_or_success_report(self):
        def tamper(command, repository, log, label, *, env=None):
            self.execute(command, repository, log, label, env=env)
            if label == "unsigned library staging":
                next((self.output / "maven").rglob("*-sources.jar")).write_bytes(b"tampered")
        with self.assertRaisesRegex(ValueError, "does not match"):
            self.review(execute=tamper)
        self.assertFalse((self.output / "candidate-review.json").exists())

    def test_agreement_keeps_actual_misses_separate_from_ground_truth(self):
        self.write_agreement()
        summary = check_agreement(self.agreement_path, self.report)
        self.assertEqual(19, summary["recordCount"])
        self.assertGreater(summary["outcomes"]["false-negative"], 0)
        self.assertTrue(all(row["detected"] is None for cases in self.report["scenarios"].values() for row in cases))

    def test_agreement_retains_false_positives_and_labels_host_handled_conditions(self):
        self.agreement[0].update(detected=True, findingClassIds=["stale-context"], outcome="false-positive")
        handled = next(row for row in self.agreement if row["caseId"] == "recorded-degradation")
        handled.update(detected=True, findingClassIds=["missing-context"], outcome="detected-and-prevented")
        self.write_agreement()
        summary = check_agreement(self.agreement_path, self.report)
        self.assertEqual(1, summary["outcomes"]["false-positive"])
        self.assertEqual(1, summary["outcomes"]["detected-and-prevented"])
        self.assertIn("not detector causality", summary["scope"])

    def test_current_review_requires_contract_observations_without_inventing_detection(self):
        contracts = [row for row in self.agreement if row["family"] == "contract-unit-drift"]
        self.assertEqual(3, len(contracts))
        self.assertTrue(all(row["detected"] is False for row in contracts))
        self.write_agreement()
        self.assertGreater(check_agreement(self.agreement_path, self.report)["outcomes"]["false-negative"], 0)
        self.agreement = [row for row in self.agreement if row["family"] != "contract-unit-drift"]
        self.write_agreement()
        with self.assertRaisesRegex(ValueError, "all supported"):
            check_agreement(self.agreement_path, self.report)

    def test_contract_findings_use_the_canonical_id_omitted_by_legacy_preview_summaries(self):
        findings = [row for row in self.agreement
                    if row["family"] == "contract-unit-drift" and row["groundTruthStatus"] == "VIOLATED"]
        self.assertEqual(2, len(findings))
        for row in findings:
            row.update(detected=True, findingClassIds=["contract-incompatibility"], outcome="true-positive")
        self.write_agreement()
        self.assertEqual(2, check_agreement(self.agreement_path, self.report)["outcomes"]["true-positive"])
        findings[0]["findingClassIds"] = ["contract-unit-drift"]
        self.write_agreement()
        with self.assertRaisesRegex(ValueError, "canonical findings"):
            check_agreement(self.agreement_path, self.report)

    def test_agreement_rejects_changed_source_status_observations_and_scoring(self):
        for field, value in [("sourceCommitSha", "b" * 40), ("groundTruthStatus", "VIOLATED"),
                             ("detected", None), ("detected", True), ("outcome", "true-positive"),
                             ("findingClassIds", ["unknown-class"]), ("schemaVersion", True)]:
            original = copy.deepcopy(self.agreement)
            self.agreement[0][field] = value
            self.write_agreement()
            with self.subTest(field=field, value=value), self.assertRaises(ValueError):
                check_agreement(self.agreement_path, self.report)
            self.agreement = original
        self.agreement.append(copy.deepcopy(self.agreement[0]))
        self.write_agreement()
        with self.assertRaisesRegex(ValueError, "duplicate"):
            check_agreement(self.agreement_path, self.report)
        self.agreement = self.agreement[:-2]
        self.write_agreement()
        with self.assertRaisesRegex(ValueError, "all supported"):
            check_agreement(self.agreement_path, self.report)

    def test_cli_reports_failures_without_claiming_a_completed_review(self):
        stderr = io.StringIO()
        with patch("review_preview.review_preview", side_effect=ValueError("dirty source")), redirect_stderr(stderr):
            with self.assertRaises(SystemExit) as error:
                main(["--output", "build/review", "--proposed-version", "0.1.0-preview.2"])
        self.assertEqual(1, error.exception.code)
        self.assertIn("dirty source", stderr.getvalue())


if __name__ == "__main__":
    unittest.main()
