import json
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from datetime import datetime, UTC, timedelta, timezone
from pathlib import Path

from watch import CAP, DAY, REVIEW, assess, boundary, gb, iso


class Alerts(unittest.TestCase):
    def setUp(self):
        self.db = sqlite3.connect(":memory:")
        self.addCleanup(self.db.close)
        self.start = boundary("2026-12-01")
        self.end = boundary("2027-01-01")

    def add(self, amount, day=0, hour=0, provider="render", delay=0):
        time = self.start + day*DAY + 3600*hour
        return assess(self.db, provider, self.start, self.end, amount, time, time + delay)

    def test_decimal_not_binary(self):
        self.assertEqual(gb("3.177"), 3_177_000_000)
        self.assertEqual(gb("0.000000001"), 1)
        for x in ("NaN", "inf", "-1", "1e6", "1.1234567890", "1,50", "5 GB"):
            with self.assertRaises(ValueError):
                gb(x)

    def test_exact_percent_edges_and_dedup(self):
        # A short sequence with no daily trend.
        for hour, (n, expect) in enumerate(((0,None), (3_499_999_999,None),
             (3_500_000_000,"watch"), (4_249_999_999,None),
             (4_250_000_000,"urgent"), (4_999_999_999,None),
             (CAP,"exhausted"), (gb("5.33"),None))):
            stamp = self.start + hour * 60
            self.assertEqual(assess(self.db,"render",self.start,self.end,n,stamp,stamp)["notify"],expect)

    def test_scopes_do_not_add(self):
        self.assertEqual(self.add(gb("5.33"))["notify"], "exhausted")
        s = self.add(gb("3.177"), provider="supabase")
        self.assertEqual((s["remainingBytes"],s["level"]),(1_823_000_000,"normal"))
        self.assertIsNone(s["dailyBytes"])

    def test_daily_line(self):
        self.add(0)
        self.assertEqual(self.add(REVIEW, day=1)["reasons"], [])
        s = self.add(2*REVIEW + 1, day=2)
        self.assertEqual(s["reasons"], ["rate-over-145MB"])
        self.assertEqual(self.add(2*REVIEW + 1, day=3)["notify"], "recovered")

    def test_velocity_before_threshold(self):
        self.add(0)
        s = self.add(gb("0.2"), day=1)
        self.assertEqual(s["notify"],"watch")
        self.assertEqual(s["projectedBytes"], gb("6.2"))
        self.assertEqual(s["exhaustUtc"], iso(self.start + 25*DAY))
        self.assertIsNone(self.add(gb("0.4"), day=2)["notify"])

    def test_forecast_exact_boundary_and_escalation(self):
        self.add(gb("4.6"), day=27)
        s = self.add(gb("4.7"), day=28)
        self.assertIn("forecast-limit",s["reasons"])
        self.assertEqual(s["exhaustUtc"],iso(self.end))
        self.assertEqual(s["dailyBytes"],100_000_000)

    def test_short_history_and_urgent(self):
        self.add(0)
        self.assertIsNone(self.add(1, hour=12)["dailyBytes"])
        self.assertEqual(self.add(gb("2.0"), day=1)["notify"],"urgent")

    def test_missing_does_not_mean_zero_or_clear(self):
        self.add(gb("5.33"))
        s = self.add(None,day=1)
        self.assertEqual((s["level"],s["notify"]),("exhausted","check-data"))
        self.assertIsNone(self.add(None,day=1,hour=1)["notify"])
        s = self.add(gb("5.33"),day=1,hour=2)
        self.assertEqual(s["notify"],"data-restored")
        self.assertEqual(s["level"],"exhausted")

    def test_gap_and_rollover(self):
        self.add(gb("4.99"))
        self.assertEqual(self.add(CAP,day=2)["fault"],"observation-gap")
        self.add(CAP,day=30)
        self.start,self.end = self.end,boundary("2027-02-01")
        s = self.add(0)
        self.assertEqual((s["notify"],s["dailyBytes"]),("new-cycle",None))
        self.assertEqual(self.add(0, day=1)["dailyBytes"],0)

    def test_gap_does_not_clear_forecast(self):
        self.add(0)
        self.add(gb("0.3"), day=1)
        s = self.add(gb("0.3"),day=4)
        self.assertEqual((s["level"],s["fault"]),("watch","observation-gap"))
        self.assertIn("forecast-limit",s["reasons"])

    def test_duplicate_conflict_and_reset(self):
        self.add(80, day=1)
        self.assertTrue(self.add(80,day=1)["duplicate"])
        self.assertEqual(self.add(81,day=1)["fault"],"counter-conflict")
        self.assertEqual(self.add(90)["fault"],"out-of-order")
        self.assertEqual(self.add(79,day=2)["fault"],"counter-conflict")
        self.start+=DAY
        self.assertEqual(self.add(100,day=1)["fault"],"inconsistent-cycle")
        self.assertEqual(self.db.execute("SELECT count(*) FROM readings").fetchone()[0],1)

    def test_stale_and_bad_inputs(self):
        for delay in (7201,-1):
            self.assertEqual(self.add(0,delay=delay)["fault"],"stale-or-future")
        for x in (True, -1, 1.5):
            with self.assertRaises(ValueError):
                self.add(x)
        with self.assertRaises(ValueError):
            self.add(12,provider="web")
        with self.assertRaises(ValueError):
            self.add(200,day=31)
        with self.assertRaises(ValueError):
            self.add(100,day=-1)

    def test_surge_before_first_daily_window(self):
        self.add(gb("0.2"))
        s = self.add(gb("3.4"),hour=6)
        self.assertEqual(s["notify"],"urgent")
        self.assertIn("near-term-limit",s["reasons"])
        self.assertEqual(s["exhaustUtc"],iso(self.start + 9*3600))
        self.assertIsNone(s["projectedBytes"])
        self.assertEqual(self.add(gb("5.25"),hour=12)["notify"],"exhausted")

    def test_last_good_is_current(self):
        s = self.add(1)
        self.assertEqual(s["lastGoodUtc"],s["observedUtc"])
        self.assertEqual(self.add(None, hour=3)["lastGoodUtc"],s["observedUtc"])

    def test_fast_exhaustion_even_with_daily_sample(self):
        self.add(gb("0.1"))
        self.add(gb("0.2"),hour=22)
        s = self.add(gb("1.2"),day=1)
        self.assertIn("near-term-limit",s["reasons"])
        self.assertEqual(s["notify"],"urgent")
        self.assertEqual(s["exhaustUtc"],iso(self.start+DAY+27360))
        self.assertEqual(s["projectedBytes"],gb("34.2"))

    def test_no_short_alert_across_cycles(self):
        self.add(0,day=30,hour=23)
        self.start,self.end=self.end,boundary("2027-02-01")
        self.assertIsNone(self.add(gb("2"))["notify"])

    def test_cli_local_persistence(self):
        now = datetime.now(UTC)
        start = (now-timedelta(days=7)).date()
        with tempfile.TemporaryDirectory() as tmp:
            cmd=[sys.executable,"-I","-B",str(Path(__file__).with_name("watch.py")),
                 "supabase","--state",str(Path(tmp)/"m.db")]
            capture = [*cmd,"--gb","3.5","--start",str(start),"--end",
                       str(start+timedelta(days=31)),"--observed",
                       now.astimezone(timezone(timedelta(hours=9))).isoformat()]
            for notification in ("watch",None):
                result=json.loads(subprocess.check_output(capture))
                self.assertEqual(result["notify"],notification)
            missing=subprocess.run([*cmd,"--missing"],capture_output=True)
            self.assertEqual(missing.returncode,2)
            self.assertEqual(json.loads(missing.stdout)["level"],"watch")


if __name__ == "__main__":
    unittest.main()
