#!/usr/bin/env python3
"""python3 tools/perf/test_perf.py     the calculations of the measuring tools, without a phone or a browser"""
import importlib.util
import json
import math
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent


def load(name):
    spec = importlib.util.spec_from_file_location(name.replace("-", "_"), HERE / f"{name}.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


import sys  # noqa: E402
sys.path.insert(0, str(HERE))
aap, e2e, power, relay, report = (load(n) for n in ("aap", "e2e", "power", "relay", "drive-report"))


class Power(unittest.TestCase):
    def test_a_rail_that_counts_one_joule_in_ten_seconds_draws_100_mw(self):
        second = 10**9
        samples = [("gpu", 0, 5e6), ("gpu", 5 * second, 5.5e6), ("gpu", 10 * second, 6e6), ("gpu", 99 * second, 9e9)]
        self.assertAlmostEqual(power.rail_milliwatts(samples, 0, 10 * second)["gpu"], 100)

    def test_a_regulator_behind_another_is_not_counted_twice(self):
        groups = power.grouped({"ddr.a": 10, "ddr.b": 7, "cpu.big": 100, "ldo.sub": 5})
        self.assertEqual((groups["DRAM"], groups["CPU big"], groups["SUM of the rails"]), (17, 100, 115))


class Radio(unittest.TestCase):
    def test_the_pauses_are_those_of_the_bench(self):
        # idealP50, P95 and P99 as tesmaps-wt-bench printed them for these seeds.
        for seed, expected in {1: (11.3, 32.7, 118.0), 2: (11.7, 48.0, 411.3), 3: (11.7, 49.7, 171.3)}.items():
            pauses = relay.pauses("lossy", seed, 60)
            stale = e2e.ideal([(a, b) for a, b in pauses], 0, 60_000)
            self.assertEqual(tuple(round(e2e.percentile(stale, p), 1) for p in (.5, .95, .99)), expected, seed)


class Pictures(unittest.TestCase):
    def test_the_age_of_the_screen_grows_until_a_newer_picture_comes(self):
        stale = e2e.staleness([(10, 8), (14, 12), (15, 9)], 10, 17)  # The last one is older: it changes nothing.
        self.assertEqual(stale, sorted([2, 3, 4, 5, 2, 3, 4]))


class Protocol(unittest.TestCase):
    def test_fields_survive_a_round_trip(self):
        data = aap.proto((1, 300), (2, "map"), (3, aap.proto((1, -7))), (1, 0))
        fields = aap.parse(data)
        self.assertEqual((fields[1], fields[2]), ([300, 0], [b"map"]))
        self.assertEqual(aap.parse(fields[3][0])[1][0], (1 << 64) - 7)


class Drives(unittest.TestCase):
    def session(self, pages, samples):
        lines = [{"kind": "event", "event": "session_start", "tsMs": 0, "data": {"appVersion": "9.9 (1)"}}]
        lines += [{"kind": "sample", "clientConnected": True, "videoHeight": 720, "videoBitrateKbps": 1000, "batteryCharging": False,
                   "batteryPct": 50, "thermalStatus": 0, "videoEncodedFps": 60} | s for s in samples]
        lines += [{"kind": "event", "event": "browser_telemetry", "tsMs": 1000 * i, "data": p} for i, p in enumerate(pages)]
        with tempfile.TemporaryDirectory() as folder:
            file = Path(folder) / "tesmaps-session-20260102-030405.jsonl"
            file.write_text("\n".join(json.dumps(line) for line in lines) + "\n{broken")
            return report.session(file)

    def test_counts_over_a_reload_of_the_page(self):
        pages = [{"rxTotal": rx, "drawnTotal": drawn, "freezes": f} for rx, drawn, f in [(100, 100, 3), (200, 190, 4), (50, 50, 0), (150, 140, 2)]]
        row = self.session(pages, [{"tsMs": 5000 * i} for i in range(3)])
        self.assertAlmostEqual(row["not drawn %"], 100 * (250 - 230) / 250)
        self.assertAlmostEqual(row["freezes per minute"], 3 / (4 / 60))

    def test_a_still_map_is_not_a_fault(self):
        pages = [{"rxTotal": 10, "drawnTotal": 10, "freezes": 0}] * 4
        still = self.session(pages, [{"tsMs": 5000 * i, "videoEncodedFps": 0} for i in range(3)])
        moving = self.session(pages, [{"tsMs": 5000 * i} for i in range(3)])
        self.assertEqual((still["  while Android Auto was sending"], moving["  while Android Auto was sending"]), (0, 3))

    def test_battery_leaves_out_a_charger_that_android_does_not_count(self):
        def sample(minute, percent):
            return {"tsMs": minute * 60_000, "batteryPct": percent, "batteryCharging": False}
        slow_charger = [sample(m / 2, 40 + m // 30) for m in range(60)]
        on_battery = [sample(m / 2 + 100, 50 - m // 12) for m in range(61)]
        percent, minutes = report.battery_per_hour(slow_charger + on_battery)
        self.assertAlmostEqual(percent, 10)
        self.assertAlmostEqual(minutes, 30)

    def test_reads_a_log_without_the_newer_fields(self):
        row = self.session([{"rxFps": 60, "renderFps": 54}] * 3, [{"tsMs": 0, "thermalStatus": None}])
        self.assertIsNone(row["freezes per minute"])
        self.assertAlmostEqual(row["not drawn %"], 10)


if __name__ == "__main__":
    unittest.main()
