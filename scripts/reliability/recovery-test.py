"""Check the mode mapping and JUnit extraction without a VM or external services."""
import tempfile
import unittest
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


if __name__ == "__main__":
    unittest.main()
