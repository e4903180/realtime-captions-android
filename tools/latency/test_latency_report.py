"""python3 -m unittest discover tools/latency"""
import os
import sys
import unittest
from datetime import timezone

sys.path.insert(0, os.path.dirname(__file__))
import latency_report as lr  # noqa: E402

LOG = """# captions-latency v1
# started_ms=1764419700000
# engine=azure
# device=OPPO PKH110
at_ms,elapsed_s,kind,first,sent_s,result_end_s,backlog_s,lag_s,chars,network
1764419701000,1.000,P,1,1.000,0.500,0.000,0.500,1,wifi
1764419702000,2.000,F,0,2.000,1.800,0.000,0.200,4,wifi
1764419707000,7.000,P,1,7.000,2.200,0.000,4.800,3,cellular
1764419707500,7.500,P,0,7.500,4.000,0.000,3.500,6,cellular
1764419708000,8.000,F,0,8.000,7.200,0.000,0.800,9,cellular

# captions-latency v1
# started_ms=1764419800000
# engine=sherpa-onnx
at_ms,elapsed_s,kind,first,sent_s,result_end_s,backlog_s,lag_s,chars,network
1764419801000,1.000,P,1,1.000,,3.500,3.500,1,none
"""


class LatencyReportTest(unittest.TestCase):
    def test_parses_several_sessions(self):
        s = lr.parse(LOG)
        self.assertEqual(2, len(s))
        self.assertEqual("azure", s[0].info["engine"])
        self.assertEqual(5, len(s[0].samples))
        self.assertIsNone(s[1].samples[0].result_end)

    def test_report_finds_the_slow_stretch_and_where(self):
        text = lr.report(lr.parse(LOG), timezone.utc, 3.0)
        self.assertIn("慢 3 秒以上：1 段", text)
        self.assertIn("最慢 4.80s", text)
        self.assertIn("主要卡在網路/雲端", text)
        self.assertIn("主要卡在手機", text)

    def test_a_slow_final_after_partials_is_not_a_slow_stretch(self):
        log = """# captions-latency v1
# engine=azure
1,9.000,P,1,9.000,8.400,0.000,0.600,2,wifi
2,14.400,F,0,14.400,9.760,0.000,4.640,8,wifi
"""
        text = lr.report(lr.parse(log), timezone.utc, 3.0)
        self.assertIn("慢 3 秒以上：0 段", text)
        self.assertIn("定稿（說完後等斷句，不算慢）：中位數 4.64s", text)

    def test_percentile(self):
        self.assertEqual(2, lr.pct([3, 1, 2], 0.5))
        self.assertIsNone(lr.pct([], 0.5))


if __name__ == "__main__":
    unittest.main()
