"""Self-test the required-test gate without starting Gradle or a database."""
import json
import runpy
import tempfile
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

gate = runpy.run_path(str(Path(__file__).with_name("verify-results.py")))
verify = gate["verify"]


class GateTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.folder = Path(temp.name)
        self.file = self.folder / "TEST-fixture.xml"
        self.suite = ET.Element("testsuite", name="com.example.ServiceReliabilityTest")
        self.output = ET.SubElement(self.suite, "system-out")
        digest = "a" * 32
        self.output.text = f"COHORT seed=20261221 mode=small days=7 fingerprint={digest} smallRollback={digest}"
        self.output.text += "".join(f"\nOBSERVER pool=4 observer=1 waiting={n} closed=true" for n in (1,2,3,1,2))
        for name in sorted(gate["REQUIRED"]):
            cls, method = name.split(".")
            self.case = ET.SubElement(self.suite, "testcase", classname=cls, name=method+"()")

    def check(self, status, mode="small"):
        ET.ElementTree(self.suite).write(self.file)
        self.assertEqual(verify(self.folder, mode)[0], status)

    def test_absent(self):
        self.assertEqual(verify(self.folder, "small")[0], "미실행")
        self.check("통과")
        self.suite.remove(self.case)
        self.check("미실행")

    def test_each_boundary_needs_all_of_its_cases(self):
        self.check("통과")
        report = verify(self.folder, "small")[1]
        self.assertEqual(report["boundaryGroups"], {f"B{i:02d}": "통과" for i in range(1,37)})
        media = [case for case in self.suite.findall("testcase") if case.get("name").startswith("B26 ")]
        self.assertEqual(len(media), 6)
        self.suite.remove(media[0])
        self.check("미실행")
        self.assertEqual(verify(self.folder, "small")[1]["boundaryGroups"]["B26"], "미실행")
        ET.SubElement(media[1], "failure")
        self.check("실패")
        self.assertEqual(verify(self.folder, "small")[1]["boundaryGroups"]["B26"], "실패")

    def test_disabled_and_failed(self):
        skip = ET.SubElement(self.case, "skipped")
        self.check("미실행")
        self.case.remove(skip)
        ET.SubElement(self.case, "failure")
        self.check("실패")

    def test_clock_case_and_seed(self):
        case = self.suite.find("testcase[@name='midnightDefaultSurvivesConcurrentSessionsAndScheduler()']")
        case.set("name", "missing()")
        self.check("미실행")
        case.set("name", "midnightDefaultSurvivesConcurrentSessionsAndScheduler()")
        previous = self.output.text
        self.output.text = previous.replace("waiting=3 closed=true", "waiting=3 closed=false")
        self.check("미실행")
        self.output.text = previous.replace("smallRollback=a", "smallRollback=b")
        self.check("실패")

    def test_sanity(self):
        row = dict(phase="sanity", planned=100, started=100, completed=100, unstarted=0, dropped=0,
                   lateOver100ms=0, unfinished={}, stop="none", journeys=gate["JOURNEYS"], http={})
        prefix = self.output.text.replace("small days=7", "sanity days=90") + "\nSAMPLE {}\nRESULT "
        self.output.text = prefix + json.dumps(row)
        self.check("미실행", "sanity")
        counts = {route: 1 for route in gate["ROUTES"]}
        counts.update({"today": 35, "ai.create": 3})
        row["http"] = {"responses": {k+"/200": v for k, v in counts.items()},
                       "bytes": dict(counts),
                       "milliseconds": {k: dict(n=v, p50=1, p95=2, p99=3) for k, v in counts.items()}}
        self.output.text = prefix + json.dumps(row)
        self.check("미실행", "sanity")
        sample = dict.fromkeys(gate["GAUGES"], 1)
        sample["phase"] = "sanity"
        prefix = prefix.replace("SAMPLE {}", "SAMPLE " + json.dumps(sample))
        self.output.text = prefix + json.dumps(row)
        self.check("통과", "sanity")
        row["http"]["milliseconds"]["today"]["n"] -= 1
        self.output.text = prefix + json.dumps(row)
        self.check("미실행", "sanity")
        row["dropped"] = 1
        self.output.text = prefix + json.dumps(row)
        self.check("실패", "sanity")


if __name__ == "__main__":
    unittest.main()
