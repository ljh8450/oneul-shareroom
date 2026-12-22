"""Check the mode mapping and JUnit extraction without a VM or external services."""
import tempfile
import unittest
from unittest.mock import patch
from contextlib import redirect_stdout, redirect_stderr
from io import StringIO
import json
import os
from pathlib import Path
import xml.etree.ElementTree as ET

import recovery


class ObserveTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.folder = Path(tmp.name)
        self.path = self.folder / "TEST-synthetic.xml"
        self.suite = ET.Element("testsuite", name=recovery.TARGET, tests="1", skipped="0",
                                errors="0", failures="0")
        self.case = ET.SubElement(self.suite, "testcase", classname=recovery.TARGET,
                                  name="verifySyntheticWorkload()")
        ET.SubElement(self.suite, "system-out").text = "\n".join([
            "example outside the observation", "  PHASE start=2026-12-21T00:00:00Z",
            'SAMPLE {"phase":"after"}', 'ignored RESULT {}', "BACKLOG {}",
            "BUILD SUCCESSFUL", "REQUEST example"
        ])

    def write(self):
        ET.ElementTree(self.suite).write(self.path)

    def test_only_expected_records(self):
        self.write()
        self.assertEqual(recovery.report(self.folder).splitlines(), [
            "PHASE start=2026-12-21T00:00:00Z", 'SAMPLE {"phase":"after"}', "BACKLOG {}"
        ])

    def test_missing_and_multiple_files(self):
        with self.assertRaises(ValueError):
            recovery.report(self.folder)
        self.write()
        (self.folder / "TEST-other.xml").write_bytes(self.path.read_bytes())
        with self.assertRaises(ValueError):
            recovery.report(self.folder)

    def test_wrong_test_or_skip(self):
        self.case.set("name", "other")
        self.write()
        with self.assertRaises(ValueError):
            recovery.report(self.folder)
        self.case.set("name", "verifySyntheticWorkload()")
        ET.SubElement(self.case, "skipped")
        self.write()
        with self.assertRaises(ValueError):
            recovery.report(self.folder)

    def test_only_bounded_fields_are_retained_on_failure(self):
        ET.SubElement(self.case, "failure").text = "example at (FixtureApi.java:52)"
        self.suite.find("system-out").text = (
            'RESULT {"started":2,"completed":1,"unfinished":{"2":"test private content"}}\n'
            'BACKLOG {"ai":1,"push_paused":2,"other":5}')
        self.write()
        self.assertEqual(recovery.interrupted(self.folder), {
            "phases": [{"started": 2, "completed": 1, "unfinished": 1}],
            "queue": {"ai": 1, "push_paused": 2}, "location": "FixtureApi:52",
        })

    def test_run_settings_are_closed(self):
        sha = "a" * 40
        baseline = recovery.settings("baseline", sha)
        self.assertEqual(baseline["SR_SECONDS"], "7200")
        self.assertEqual(baseline["SHAREROOM_RELIABILITY"], "steady")
        self.assertEqual(recovery.settings("soak", sha)["SHAREROOM_RELIABILITY"], "soak")
        for mode in ["plain", "surge", "probe", "delay", "smoke"]:
            self.assertEqual(recovery.settings(mode, sha),
                             dict(SR_REVISION=sha, SR_FOCUS="spread", SR_RATE="120",
                                  SHAREROOM_RELIABILITY="burst", SR_OBSERVATION=mode))
        with self.assertRaises(ValueError):
            recovery.settings("random", sha)
        with self.assertRaises(ValueError):
            recovery.settings("baseline", "main")

    def test_classifies_only_known_gradle_evidence(self):
        build = self.folder / "build.log"
        for log, task, signal in [
            ("Downloading https://PRIVATE/gradle.zip\njava.net.SocketTimeoutException", "unknown", "timeout"),
            ("> Task :compileJava FAILED\nCould not resolve all files for PRIVATE", "compileJava", "resolution"),
            ("> Task :compileTestJava FAILED\nPRIVATE.java:14: error: PRIVATE", "compileTestJava", "compiler"),
            ("> Task :test\nGradle build daemon disappeared unexpectedly", "test", "daemon"),
            ("> Task :testPRIVATE\nPRIVATE", "unknown", "unknown"),
        ]:
            build.write_text(log, encoding="utf8")
            with self.subTest(task=task, signal=signal):
                self.assertEqual(recovery.build_state(build, 1),
                                 {"lastTask": task, "signal": signal, "exitCode": 1})

    def test_incomplete_xml_does_not_hide_build_failure(self):
        for xml in ["<PRIVATE", '<testsuite><system-out>RESULT PRIVATE</system-out></testsuite>',
                    '<testsuite><system-out>BACKLOG []</system-out></testsuite>']:
            self.path.write_text(xml, encoding="utf8")
            self.assertEqual(recovery.interrupted(self.folder), {"measurements": "unreadable"})

    def test_nonzero_build_stays_failed_and_never_echoes_log(self):
        buf = StringIO()
        def fail(env, path):
            path.write_text("> Task :test FAILED\nPRIVATE", encoding="utf8")
            return 1
        sha = "b" * 40
        with patch.dict(os.environ, {"GITHUB_SHA": sha}, clear=True), \
                patch.object(recovery.subprocess, "check_output", return_value=sha), \
                patch.object(recovery, "execute", side_effect=fail) as run, \
                patch.object(recovery, "ROOT", self.folder), redirect_stdout(buf):
            with self.assertRaisesRegex(RuntimeError, "Gradle"):
                recovery.main("baseline")
        run.assert_called_once()
        self.assertNotIn("PRIVATE", buf.getvalue())
        record = json.loads(buf.getvalue().split("INTERRUPTED ", 1)[1])
        self.assertEqual(record["measurements"], "unavailable")
        self.assertEqual(record["stage"], "gradle")
        self.assertEqual(record["build"], {"lastTask": "test", "signal": "unknown", "exitCode": 1})

    def test_existing_report_stops_before_build(self):
        self.path = self.folder / "backend/build/test-results/test/TEST-old.xml"
        self.path.parent.mkdir(parents=True)
        self.write()
        sha = "a" * 40
        with patch.dict(os.environ, {"GITHUB_SHA": sha}, clear=True), \
                patch.object(recovery.subprocess, "check_output", return_value=sha), \
                patch.object(recovery, "execute") as run, patch.object(recovery, "ROOT", self.folder):
            with self.assertRaisesRegex(ValueError, "clean runner"):
                recovery.main("baseline")
        run.assert_not_called()

    def test_cli_rejects_bad_reports_without_echoing_errors(self):
        self.path = self.folder / "backend/build/test-results/test/TEST-current.xml"
        self.path.parent.mkdir(parents=True)
        sha = "c" * 40
        for stage in ("gradle", "junit", "observation"):
            def produce(env, path):
                path.write_text("PRIVATE" if stage == "gradle" else "BUILD SUCCESSFUL", encoding="utf8")
                if stage == "junit":
                    self.path.write_text("<root>&PRIVATE;</root>", encoding="utf8")
                elif stage == "observation":
                    self.write()
                return 0
            out, err = StringIO(), StringIO()
            rejected = recovery.subprocess.CalledProcessError(1, ["PRIVATE"])
            with self.subTest(stage=stage), patch.dict(os.environ, {"GITHUB_SHA": sha}, clear=True), \
                    patch.object(recovery.subprocess, "check_output", return_value=sha), \
                    patch.object(recovery.subprocess, "run", side_effect=rejected), \
                    patch.object(recovery, "execute", side_effect=produce), \
                    patch.object(recovery.sys, "argv", ["recovery.py", "baseline"]), \
                    patch.object(recovery, "ROOT", self.folder), redirect_stdout(out), redirect_stderr(err):
                self.assertEqual(recovery.cli(), 1)
                self.assertNotIn("PRIVATE", out.getvalue() + err.getvalue())
                self.assertEqual(err.getvalue(), "Isolated recovery trial failed\n")
                self.assertEqual(json.loads(out.getvalue().split("INTERRUPTED ", 1)[1])["stage"], stage)
            self.path.unlink(missing_ok=True)


if __name__ == "__main__":
    unittest.main()
