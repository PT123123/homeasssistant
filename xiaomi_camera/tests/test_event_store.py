"""EventStore 纯逻辑测试：不 import homeassistant，可在普通 Python 下跑。"""
from __future__ import annotations

import importlib.util
import pathlib
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location(
    "xc_event_store", ROOT / "custom_components" / "xiaomi_camera" / "event_store.py"
)
MOD = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MOD)
EventStore = MOD.EventStore


def payload(start="16:42:03", end="16:42:19", **kw):
    event = {
        "start": start,
        "end": end,
        "seconds": 16,
        "peak": 0.0312,
        "region": "中左",
        "label": "motion",
    }
    event.update(kw)
    return {"type": "motion_event", "device": "livingroom", "event": event}


class FakeClock:
    def __init__(self, now=1000.0):
        self.now = now

    def __call__(self):
        return self.now

    def advance(self, seconds):
        self.now += seconds


class TestEventStore(unittest.TestCase):
    def test_accept_valid(self):
        s = EventStore()
        ev = s.accept(payload())
        self.assertIsNotNone(ev)
        self.assertEqual(ev["seconds"], 16)
        self.assertEqual(ev["region"], "中左")
        self.assertEqual(s.summary()["count"], 1)
        self.assertEqual(s.summary()["last"]["start"], "16:42:03")

    def test_duplicate_is_ignored(self):
        s = EventStore()
        self.assertIsNotNone(s.accept(payload()))
        self.assertIsNone(s.accept(payload()))
        self.assertEqual(s.summary()["count"], 1)

    def test_invalid_payloads(self):
        s = EventStore()
        for bad in (
            None,
            {},
            {"type": "other", "event": {}},
            {"type": "motion_event"},
            payload(start="", end="x"),
            payload(start="a", end=""),
        ):
            self.assertIsNone(s.accept(bad), f"应忽略: {bad!r}")
        self.assertEqual(s.summary()["count"], 0)

    def test_bad_numbers_fall_back_to_zero(self):
        s = EventStore()
        ev = s.accept(payload(seconds="oops", peak=None))
        self.assertEqual(ev["seconds"], 0)
        self.assertEqual(ev["peak"], 0.0)

    def test_motion_cooldown(self):
        clock = FakeClock()
        s = EventStore(cooldown=30, clock=clock)
        self.assertFalse(s.motion_active())
        s.accept(payload())
        self.assertTrue(s.motion_active())
        clock.advance(29)
        self.assertTrue(s.motion_active())
        clock.advance(2)
        self.assertFalse(s.motion_active())

    def test_statistics_and_report(self):
        s = EventStore()
        s.accept(payload("08:00:00", "08:00:10", seconds=10, peak=0.02, region="左上"))
        s.accept(payload("09:00:00", "09:00:40", seconds=40, peak=0.08, region="中右"))
        s.note_frames(1234)
        summary = s.summary()
        self.assertEqual(summary["count"], 2)
        self.assertEqual(summary["seconds"], 50)
        self.assertAlmostEqual(summary["peak"], 0.08)
        self.assertEqual(summary["frames"], 1234)
        html = s.report_html()
        self.assertIn("小米摄像头日报", html)
        self.assertIn("09:00:00", html)
        self.assertIn("中右", html)
        self.assertIn("50s", html)

    def test_report_escapes_html(self):
        s = EventStore()
        s.accept(payload(region="<script>alert(1)</script>"))
        html = s.report_html()
        self.assertNotIn("<script>", html)
        self.assertIn("&lt;script&gt;", html)

    def test_empty_report(self):
        html = EventStore().report_html()
        self.assertIn("今天还没有运动事件", html)
        self.assertIn(">0</div>", html)


if __name__ == "__main__":
    unittest.main()
