"""EventStore 纯逻辑测试：不 import homeassistant，可在普通 Python 下跑。

v0.9.0 新增：day_stats（24h/区域/活跃段）、week_stats、落盘持久化、
Agent bundle（xc-agent-bundle/1.0 对齐）与新版日报/周报 HTML。
"""
from __future__ import annotations

import importlib.util
import json
import pathlib
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location(
    "xc_event_store", ROOT / "custom_components" / "xiaomi_camera" / "event_store.py"
)
MOD = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MOD)
EventStore = MOD.EventStore
cluster_sessions = MOD.cluster_sessions
parse_hms = MOD.parse_hms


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

    def test_optional_scene_field(self):
        s = EventStore()
        ev = s.accept(payload(scene="B"))
        self.assertEqual(ev["scene"], "B")
        self.assertNotIn("scene", s.accept(payload()) or {})
        # 没带 scene 不报错、也不落 key
        self.assertIsNone(s.accept(payload(scene="B")))  # device+start+end 去重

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
        self.assertIn("50 秒", html)
        self.assertIn("<svg", html)

    def test_report_escapes_html(self):
        s = EventStore()
        s.accept(payload(region="<script>alert(1)</script>"))
        html = s.report_html()
        self.assertNotIn("<script>", html)
        self.assertIn("&lt;script&gt;", html)

    def test_empty_report(self):
        html = EventStore().report_html()
        self.assertIn("今天还没有运动事件", html)
        self.assertIn("0<small>", html)


class TestDayStats(unittest.TestCase):
    def _store(self):
        s = EventStore()
        s.accept(payload("07:10:00", "07:10:20", seconds=20, peak=0.10, region="左上"))
        s.accept(payload("07:25:00", "07:25:30", seconds=30, peak=0.20, region="中"))
        s.accept(payload("07:40:00", "07:40:05", seconds=5, peak=0.05, region="左上"))
        s.accept(payload("22:00:00", "22:01:00", seconds=60, peak=0.40, region="右下"))
        return s

    def test_hourly_and_peak(self):
        st = self._store().day_stats()
        self.assertEqual(st["count"], 4)
        self.assertEqual(st["active_sec"], 115)
        self.assertEqual(st["hourly_counts"][7], 3)
        self.assertEqual(st["hourly_counts"][22], 1)
        self.assertEqual(st["hourly_active"][7], 55)
        self.assertEqual(st["peak_hour"], 22)  # 按活动秒数
        self.assertAlmostEqual(st["peak"], 0.40)
        self.assertEqual(st["first"], "07:10:00")
        self.assertEqual(st["last"], "22:01:00")

    def test_zones_sorted_by_active(self):
        st = self._store().day_stats()
        self.assertEqual(st["zones"][0]["zone"], "右下")  # 60s 最大
        self.assertEqual(st["zones"][0]["active_sec"], 60)
        self.assertEqual(st["zones"][1]["zone"], "中")  # 30s
        self.assertEqual(st["zones"][1]["active_sec"], 30)
        self.assertEqual(st["zones"][2]["zone"], "左上")  # 20+5=25s

    def test_sessions_gap_clustering(self):
        st = self._store().day_stats()
        self.assertEqual(len(st["sessions"]), 2)  # 07 点三连 + 22 点孤段
        self.assertEqual(st["sessions"][0]["events"], 3)
        self.assertEqual(st["sessions"][0]["start"], "07:10:00")
        self.assertEqual(st["sessions"][1]["end"], "22:01:00")

    def test_cluster_sessions_direct(self):
        events = [
            {"start": "10:00:00", "seconds": 5},
            {"start": "10:10:00", "seconds": 5},
            {"start": "12:00:00", "seconds": 5},
        ]
        sessions = cluster_sessions(events, gap_sec=1500)
        self.assertEqual(len(sessions), 2)
        self.assertEqual(sessions[0]["events"], 2)
        self.assertEqual(sessions[0]["active_sec"], 10)
        self.assertEqual(sessions[1]["start"], "12:00:00")
        # 乱序输入也能收敛
        self.assertEqual(
            len(cluster_sessions(list(reversed(events)), gap_sec=1500)), 2
        )

    def test_parse_hms(self):
        self.assertEqual(parse_hms("10:30:03"), 37803)
        self.assertIsNone(parse_hms("10:30"))
        self.assertIsNone(parse_hms("25:00:00"))
        self.assertIsNone(parse_hms("junk"))


class TestPersistence(unittest.TestCase):
    def test_events_survive_restart(self):
        with tempfile.TemporaryDirectory() as tmp:
            store1 = EventStore(events_dir=pathlib.Path(tmp))
            store1.accept(payload("08:00:00", "08:00:10", seconds=10, region="左上"))
            store1.accept(payload("09:30:00", "09:30:40", seconds=40, region="中"))
            self.assertEqual(store1.day_stats()["count"], 2)
            # 模拟重启：新实例从落盘文件回读
            store2 = EventStore(events_dir=pathlib.Path(tmp))
            self.assertEqual(store2.day_stats()["count"], 2)
            self.assertEqual(store2.summary()["seconds"], 50)
            # 去重集合也恢复：重复上报仍被拒绝
            self.assertIsNone(store2.accept(payload("08:00:00", "08:00:10")))
            # 新事件可继续追加
            self.assertIsNotNone(store2.accept(payload("10:00:00", "10:00:05", seconds=5)))

    def test_persist_failure_does_not_raise(self):
        # 指向一个文件路径当目录 → 落盘失败但不崩
        with tempfile.NamedTemporaryFile() as tmp:
            store = EventStore(events_dir=pathlib.Path(tmp.name))
            self.assertIsNotNone(store.accept(payload()))
            self.assertIn("落盘失败", store.last_error)


class TestWeekAndBundle(unittest.TestCase):
    def test_week_stats_shape(self):
        s = EventStore()
        s.accept(payload("08:00:00", "08:00:10", seconds=10, peak=0.3))
        week = s.week_stats(7)
        self.assertEqual(len(week), 7)
        self.assertEqual(week[-1]["date"], s.day_stats()["day"])
        self.assertEqual(week[-1]["count"], 1)
        self.assertEqual(week[-1]["active_sec"], 10)
        self.assertEqual(week[-1]["busiest_hour"], 8)
        for d in week[:-1]:
            self.assertEqual(d["count"], 0)

    def test_week_report_html(self):
        s = EventStore()
        s.accept(payload("08:00:00", "08:00:10", seconds=10, region="左上"))
        html = s.week_report_html(7)
        self.assertIn("小米摄像头周报", html)
        self.assertIn("<svg", html)
        self.assertIn("近 7 天", html)

    def test_agent_bundle_structure(self):
        s = EventStore()
        s.accept(payload("08:05:00", "08:05:20", seconds=20, peak=0.25, region="中"))
        s.accept(payload("08:10:00", "08:10:30", seconds=30, peak=0.45, region="中下"))
        s.accept(payload("23:00:00", "23:00:50", seconds=50, peak=0.9, region="右上"))
        b = s.agent_bundle(7)
        self.assertEqual(b["schema"], "xc-agent-bundle/1.0")
        self.assertEqual(b["source"], "homeassistant")
        self.assertEqual(b["summary"]["total_events"], 3)
        self.assertEqual(b["summary"]["total_active_sec"], 100)
        self.assertEqual(b["summary"]["days_with_events"], 1)
        self.assertEqual(b["summary"]["busiest_hour"], 8)
        self.assertEqual(b["summary"]["longest_event_sec"], 50)
        self.assertEqual(len(b["hourly"]), 24)
        self.assertAlmostEqual(b["hourly"][8], 50.0)
        self.assertAlmostEqual(b["hourly"][23], 50.0)
        self.assertEqual(len(b["daily"]), 7)
        self.assertEqual(b["daily"][-1]["events"], 3)
        self.assertEqual(b["top_zones"][0]["zone"], "右上")  # 50s 最大
        self.assertEqual(len(b["sessions"]), 2)
        self.assertEqual(b["counts"]["events"], 3)
        self.assertFalse(b["truncated"])
        # 事件字段自包含
        ev = b["events"][0]
        for key in ("device", "start", "end", "seconds", "peak", "region", "label"):
            self.assertIn(key, ev)
        # data_dictionary 解释所有关键字段（对齐 AGENT_IO.md 承诺）
        for key in ("seconds", "peak", "region", "hourly", "sessions"):
            self.assertIn(key, b["data_dictionary"])


if __name__ == "__main__":
    unittest.main()
