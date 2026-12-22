"""Run a fixed loopback workload on disposable Ubuntu runners. Publish only its measurements."""
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
TARGET = "com.oneul.shareroom.auth.ServiceReliabilityTest"
PREFIXES = ("LOAD ", "COHORT ", "SESSIONS ", "PHASE ", "SAMPLE ", "RESULT ",
            "BACKLOG ", "COMMITS ", "RECOVERY ")


def settings(mode, sha):
    if not re.fullmatch(r"[0-9a-f]{40}", sha):
        raise ValueError("Expected the checked-out GitHub revision")
    env = {"SR_REVISION": sha, "SR_FOCUS": "spread", "SR_RATE": "120"}
    if mode == "baseline":
        return dict(env, SHAREROOM_RELIABILITY="steady", SR_SECONDS="7200")
    if mode == "soak":
        return dict(env, SHAREROOM_RELIABILITY="soak")
    if mode not in {"plain", "surge", "probe", "delay", "smoke"}:
        raise ValueError("Unknown comparison")
    return dict(env, SHAREROOM_RELIABILITY="burst", SR_OBSERVATION=mode)


def report(folder):
    files = list(folder.glob("TEST-*.xml"))
    if len(files) != 1:
        raise ValueError("Expected one JUnit XML file")
    suite = ET.parse(files[0]).getroot()
    cases = suite.findall("testcase")
    if (suite.get("name") != TARGET or suite.get("tests") != "1" or len(cases) != 1
            or cases[0].get("classname") != TARGET
            or cases[0].get("name") != "verifySyntheticWorkload()"
            or any(suite.get(k) != "0" for k in ("skipped", "failures", "errors"))
            or any(suite.find(".//" + tag) is not None for tag in ("failure", "error", "skipped"))):
        raise ValueError("Expected a single passing workload")
    return "\n".join(line.strip() for line in suite.findtext("system-out", "").splitlines()
                     if line.strip().startswith(PREFIXES))


def interrupted(folder):
    """Keep partial, non-identifying counts when the normal success gate cannot run."""
    files = list(folder.glob("TEST-*.xml"))
    if len(files) != 1:
        return {"measurements": "unavailable"}
    suite = ET.parse(files[0]).getroot()
    summary = {"phases": [], "queue": "unmeasured"}
    trace = suite.findtext(".//failure", "")
    found = re.search(r"(ServiceJourneys|ServiceReliabilityTest|ReliabilityLoad|FixtureApi)\.java:(\d+)", trace)
    if found:
        summary["location"] = found.group(1) + ":" + found.group(2)
    for line in suite.findtext("system-out", "").splitlines():
        token, _, body = line.strip().partition(" ")
        if token not in ("RESULT", "BACKLOG"):
            continue
        row = json.loads(body)
        if token == "RESULT":
            phase = {k: v for k, v in row.items() if k in
                     ("planned", "started", "completed", "unstarted", "dropped", "lateOver100ms")
                     and type(v) is int}
            phase["unfinished"] = len(row.get("unfinished", {}))
            summary["phases"].append(phase)
        else:
            summary["queue"] = {k: v for k, v in row.items() if k in ("ai", "push_paused")
                                and type(v) is int}
    return summary


def available_kib():
    with open("/proc/meminfo", encoding="ascii") as f:
        for line in f:
            if line.startswith("MemAvailable:"):
                return int(line.split()[1])
    raise RuntimeError("Missing Linux memory telemetry")


def execute(env, path):
    # Jobs are on new VMs. Avoid reusing a prior report even in a manually repeated build.
    args = ["./gradlew", "--no-daemon", "--console=plain", "--no-build-cache",
            "--rerun-tasks", "--max-workers=1", "test", "--tests", TARGET]
    low = available_kib()
    if low < 1536 * 1024:
        raise RuntimeError("Insufficient memory to start a trial")
    with path.open("wb") as output, subprocess.Popen(
        args, cwd=ROOT / "backend", env=env, stdout=output, stderr=subprocess.STDOUT
    ) as build:
        while True:
            try:
                code = build.wait(timeout=10)
                break
            except subprocess.TimeoutExpired:
                low = min(low, available_kib())
                if low < 368 * 1024:
                    build.kill()
                    raise RuntimeError("Host memory below the trial floor")
    print("MIN_AVAILABLE_KIB", low, flush=True)
    if code or not any(line.startswith("BUILD SUCCESSFUL") for line in path.read_text(
            encoding="utf8", errors="replace").splitlines()):
        raise RuntimeError("Gradle did not complete a successful trial")


def main(mode):
    sha = os.environ["GITHUB_SHA"]
    config = settings(mode, sha)
    actual = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
    if actual != sha or any(key.startswith("SR_") for key in os.environ):
        raise ValueError("Revision mismatch or inherited test settings")
    with tempfile.TemporaryDirectory() as name:
        build = Path(name) / "build.log"
        folder = ROOT / "backend/build/test-results/test"
        try:
            execute({**os.environ, **config}, build)
            body = report(folder)
        except (RuntimeError, ValueError):
            print("INTERRUPTED", json.dumps(interrupted(folder)), flush=True)
            raise
        summary = Path(name) / "measurements.txt"
        summary.write_text(body + "\nBUILD SUCCESSFUL\n", encoding="utf8")
        subprocess.run(["node", "scripts/reliability/observe.mjs", mode, str(summary)],
                       cwd=ROOT, check=True)


if __name__ == "__main__":
    main(sys.argv[1])
