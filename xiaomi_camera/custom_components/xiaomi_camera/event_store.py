"""运动事件存储、日/周统计与报表：纯 Python，不依赖 Home Assistant，便于离线测试。

手机端米家控制台 / xiaomicamera-cpp 在事件收尾时 POST 一个 JSON 到 webhook；
本模块负责校验、去重、按日滚动、**落盘持久化（jsonl，重启不丢）**、
时段聚类（把一天切成「活跃段」）、近 7 天统计，并生成深色 HTML 日报/周报
与 Agent bundle（schema 与 xiaomicamera-cpp 的 AGENT_IO.md 对齐：xc-agent-bundle/1.0）。
"""
from __future__ import annotations

import html
import json
import threading
import time
from datetime import date, datetime, timedelta

BUNDLE_SCHEMA = "xc-agent-bundle/1.0"
MAX_BUNDLE_EVENTS = 5000
HOURS = 24


def _number(value, default=0.0):
    try:
        if isinstance(value, bool):
            return default
        return float(value)
    except (TypeError, ValueError):
        return default


def parse_hms(value: str) -> int | None:
    """「HH:MM:SS」→ 当天秒数；解析不了返回 None。"""
    try:
        parts = str(value).strip().split(":")
        if len(parts) != 3:
            return None
        h, m, s = (int(p) for p in parts)
        if not (0 <= h < 24 and 0 <= m < 60 and 0 <= s < 60):
            return None
        return h * 3600 + m * 60 + s
    except (TypeError, ValueError):
        return None


def _fmt_hms(sec: int) -> str:
    sec = max(0, int(sec))
    return f"{sec // 3600:02d}:{sec % 3600 // 60:02d}:{sec % 60:02d}"


def _fmt_duration(seconds: float) -> str:
    seconds = int(seconds)
    if seconds < 60:
        return f"{seconds} 秒"
    return f"{seconds // 60} 分 {seconds % 60:02d} 秒"


def cluster_sessions(events: list[dict], gap_sec: int = 1500) -> list[dict]:
    """把按时间排序的事件按间隔聚成活跃段（间隔 > gap_sec 开新段）。

    这是 cpp 版「时序场景聚类」在 HA 侧的等价物：HA 拿不到画面指纹，
    但可以回答「今天分几段在活动、每段从几点到几点」。
    """
    rows = []
    for e in events:
        start = parse_hms(e.get("start", ""))
        if start is None:
            continue
        rows.append((start, max(start, start + int(e.get("seconds") or 0)), e))
    rows.sort(key=lambda r: r[0])
    sessions: list[dict] = []
    cur: dict | None = None
    for start, end, e in rows:
        if cur is not None and start - cur["end_sec"] <= gap_sec:
            cur["end_sec"] = max(cur["end_sec"], end)
            cur["count"] += 1
            cur["active_sec"] += int(e.get("seconds") or 0)
        else:
            cur = {
                "start_sec": start,
                "end_sec": end,
                "count": 1,
                "active_sec": int(e.get("seconds") or 0),
            }
            sessions.append(cur)
    return [
        {
            "start": _fmt_hms(s["start_sec"]),
            "end": _fmt_hms(s["end_sec"]),
            "events": s["count"],
            "active_sec": s["active_sec"],
        }
        for s in sessions
    ]


class EventStore:
    """线程安全的当日 + 历史事件集合（webhook 在 HA 事件循环里调用，报表在 executor 里读）。"""

    def __init__(
        self,
        device: str = "livingroom",
        cooldown: int = 30,
        clock=None,
        events_dir=None,
        history_days: int = 7,
        session_gap_sec: int = 1500,
    ):
        self.device = device or "livingroom"
        self.cooldown = max(1, int(cooldown))
        self._clock = clock or time.time
        self.events_dir = events_dir  # Path | None；给了就落盘
        self.history_days = max(1, int(history_days))
        self.session_gap_sec = max(60, int(session_gap_sec))
        self._lock = threading.Lock()
        self._day = date.today().isoformat()
        # key = 日期 iso → 事件列表；今天的事件也在里面（_events 是今天列表的别名视图）
        self._days: dict[str, list[dict]] = {}
        self._days[self._day] = []
        self._seen: set[tuple[str, str, str]] = set()
        self._motion_until = 0.0
        self.frames = 0
        self.last_error = ""
        self._load_history()

    # ---------- 持久化 ----------

    def _event_file(self, day: str) -> "Path | None":
        if self.events_dir is None:
            return None
        return self.events_dir / f"events_{self.device}_{day}.jsonl"

    def _load_history(self) -> None:
        if self.events_dir is None:
            return
        today = date.today()
        for offset in range(self.history_days - 1, -1, -1):
            day = (today - timedelta(days=offset)).isoformat()
            path = self.events_dir / f"events_{self.device}_{day}.jsonl"
            if not path.exists():
                continue
            try:
                lines = path.read_text(encoding="utf-8").splitlines()
            except OSError as err:
                self.last_error = f"读取历史失败 {path.name}: {err}"
                continue
            events = []
            for line in lines:
                line = line.strip()
                if not line:
                    continue
                try:
                    raw = json.loads(line)
                except ValueError:
                    continue
                # 落盘的是归一化事件本体；套回 webhook 包装格式走同一套校验
                event = self._normalize({"type": "motion_event", "event": raw})
                if event is None:
                    continue
                events.append(event)
                self._seen.add((event["device"], event["start"], event["end"]))
            if events:
                self._days[day] = events

    def _persist(self, event: dict, day: str) -> None:
        path = self._event_file(day)
        if path is None:
            return
        try:
            path.parent.mkdir(parents=True, exist_ok=True)
            with path.open("a", encoding="utf-8") as fh:
                fh.write(json.dumps(event, ensure_ascii=False) + "\n")
        except OSError as err:
            self.last_error = f"落盘失败: {err}"

    # ---------- 事件接收 ----------

    def _normalize(self, payload) -> dict | None:
        if not isinstance(payload, dict) or payload.get("type") != "motion_event":
            return None
        raw = payload.get("event")
        if not isinstance(raw, dict):
            return None
        start = str(raw.get("start", "")).strip()
        end = str(raw.get("end", "")).strip()
        if not start or not end:
            return None
        device = str(payload.get("device") or self.device)
        event = {
            "device": device,
            "start": start,
            "end": end,
            "seconds": max(0, int(_number(raw.get("seconds"), 0))),
            "peak": round(_number(raw.get("peak"), 0.0), 4),
            "region": str(raw.get("region") or "未知"),
            "label": str(raw.get("label") or "motion"),
        }
        scene = str(raw.get("scene") or "").strip()
        if scene:  # 可选：上游（App/cpp）以后带摆放阶段就直接透传
            event["scene"] = scene
        return event

    def accept(self, payload) -> dict | None:
        """接收一次上报，返回归一化后的事件；无效或重复返回 None。"""
        event = self._normalize(payload)
        if event is None:
            return None
        key = (event["device"], event["start"], event["end"])
        with self._lock:
            self._rollover()
            if key in self._seen:
                return None
            self._seen.add(key)
            self._days.setdefault(self._day, []).append(event)
            self._persist(event, self._day)
            self._motion_until = self._clock() + self.cooldown
        return event

    def note_frames(self, frames: int) -> None:
        self.frames = max(0, int(frames))

    def note_error(self, message: str) -> None:
        self.last_error = message or ""

    def _rollover(self) -> None:
        today = date.today().isoformat()
        if today != self._day:
            self._day = today
            self._days.setdefault(today, [])
            self._motion_until = 0.0

    def motion_active(self) -> bool:
        with self._lock:
            return self._clock() < self._motion_until

    def events(self, day: str | None = None) -> list[dict]:
        with self._lock:
            self._rollover()
            key = day or self._day
            return list(self._days.get(key, []))

    def days(self) -> list[str]:
        with self._lock:
            return sorted(self._days)

    # ---------- 统计 ----------

    def day_stats(self, day: str | None = None) -> dict:
        events = self.events(day)
        key = day or self._day
        hourly_counts = [0] * HOURS
        hourly_active = [0.0] * HOURS
        zones: dict[str, dict] = {}
        active_sec = 0
        peak = 0.0
        first = last = None
        longest = None
        for e in events:
            seconds = int(e.get("seconds") or 0)
            active_sec += seconds
            p = float(e.get("peak") or 0.0)
            peak = max(peak, p)
            start = parse_hms(e["start"])
            if start is not None:
                hour = start // 3600
                hourly_counts[hour] += 1
                hourly_active[hour] += seconds
                if first is None:
                    first = e["start"]
                last = e["end"]
            if longest is None or seconds > int(longest.get("seconds") or 0):
                longest = e
            zone = str(e.get("region") or "未知")
            z = zones.setdefault(zone, {"zone": zone, "events": 0, "active_sec": 0})
            z["events"] += 1
            z["active_sec"] += seconds
        zone_list = sorted(
            zones.values(), key=lambda z: (-z["active_sec"], -z["events"])
        )
        peak_hour = max(
            range(HOURS), key=lambda h: hourly_active[h]
        ) if active_sec else None
        return {
            "day": key,
            "count": len(events),
            "active_sec": active_sec,
            "peak": round(peak, 4),
            "first": first,
            "last": last,
            "peak_hour": peak_hour,
            "hourly_counts": hourly_counts,
            "hourly_active": [round(v, 1) for v in hourly_active],
            "zones": zone_list,
            "sessions": cluster_sessions(events, self.session_gap_sec),
            "longest": longest,
            "error": self.last_error,
        }

    def week_stats(self, days: int = 7) -> list[dict]:
        with self._lock:
            self._rollover()
            today = date.today()
            out = []
            for offset in range(int(days) - 1, -1, -1):
                key = (today - timedelta(days=offset)).isoformat()
                events = self._days.get(key, [])
                active = sum(int(e.get("seconds") or 0) for e in events)
                peaks = [float(e.get("peak") or 0.0) for e in events]
                starts = [
                    parse_hms(e["start"]) // 3600
                    for e in events
                    if parse_hms(e["start"]) is not None
                ]
                busy = max(set(starts), key=starts.count) if starts else None
                out.append(
                    {
                        "date": key,
                        "count": len(events),
                        "active_sec": active,
                        "peak": round(max(peaks), 4) if peaks else 0.0,
                        "busiest_hour": busy,
                    }
                )
            return out

    def summary(self) -> dict:
        events = self.events()
        peaks = [e["peak"] for e in events]
        seconds = sum(e["seconds"] for e in events)
        return {
            "day": self._day,
            "device": self.device,
            "count": len(events),
            "seconds": seconds,
            "peak": round(max(peaks), 4) if peaks else 0.0,
            "last": events[-1] if events else None,
            "frames": self.frames,
            "motion": self.motion_active(),
            "error": self.last_error,
        }

    # ---------- Agent bundle（与 xiaomicamera-cpp AGENT_IO.md 对齐） ----------

    def agent_bundle(self, days: int = 7) -> dict:
        """自包含 JSON bundle：summary / hourly / daily / top_zones / sessions / events。

        schema 沿用 xc-agent-bundle/1.0（字段新增不升版本），多一个
        source: "homeassistant" 标明来源；scene 字段只有上游上报时才有。
        """
        with self._lock:
            self._rollover()
            today = date.today()
            week = []
            for offset in range(int(days) - 1, -1, -1):
                key = (today - timedelta(days=offset)).isoformat()
                week.append((key, list(self._days.get(key, []))))
        all_events = [e for _day, evs in week for e in evs]
        total_active = sum(int(e.get("seconds") or 0) for e in all_events)
        hourly = [0.0] * HOURS
        daily = []
        for key, evs in week:
            daily_active = sum(int(e.get("seconds") or 0) for e in evs)
            peaks = [float(e.get("peak") or 0.0) for e in evs]
            daily.append(
                {
                    "date": key,
                    "events": len(evs),
                    "active_sec": daily_active,
                    "peak": round(max(peaks), 4) if peaks else 0.0,
                }
            )
            for e in evs:
                start = parse_hms(e["start"])
                if start is not None:
                    hourly[start // 3600] += int(e.get("seconds") or 0)
        busiest = max(range(HOURS), key=lambda h: hourly[h]) if total_active else None
        zones: dict[str, dict] = {}
        for e in all_events:
            z = zones.setdefault(
                str(e.get("region") or "未知"),
                {"zone": str(e.get("region") or "未知"), "events": 0, "active_sec": 0},
            )
            z["events"] += 1
            z["active_sec"] += int(e.get("seconds") or 0)
        top_zones = sorted(
            zones.values(), key=lambda z: (-z["active_sec"], -z["events"])
        )[:8]
        longest = None
        for e in all_events:
            if longest is None or int(e.get("seconds") or 0) > int(
                longest.get("seconds") or 0
            ):
                longest = e
        today_sessions = cluster_sessions(week[-1][1], self.session_gap_sec)
        events_out = all_events[:MAX_BUNDLE_EVENTS]
        started = [
            e["start"] for e in all_events if parse_hms(e["start"]) is not None
        ]
        ended = [e["end"] for e in all_events if parse_hms(e["end"]) is not None]
        return {
            "schema": BUNDLE_SCHEMA,
            "source": "homeassistant",
            "generated_at": datetime.now().isoformat(timespec="seconds"),
            "device": self.device,
            "range": {"from": week[0][0], "to": week[-1][0]},
            "data_dictionary": {
                "seconds": "事件持续秒数（整数）",
                "peak": "运动峰值强度，0~1，4 位小数",
                "region": "3×3 区域名（左上/中/右下…），未知=画面整体变化",
                "label": "事件类型，当前统一 motion；scene=摆放阶段编号（可选，上游上报才有）",
                "hourly": "24 个数：各小时累计活动秒数（本地时区）",
                "sessions": "活跃段：间隔超过 gap 分钟的事件归为一段",
                "events[].start/end": "本地时区 HH:MM:SS",
                "active_sec": "累计活动秒数",
            },
            "summary": {
                "total_events": len(all_events),
                "total_active_sec": total_active,
                "days_with_events": sum(1 for d in daily if d["events"]),
                "first_event": started[0] if started else None,
                "last_event": ended[-1] if ended else None,
                "busiest_hour": busiest,
                "longest_event_start": longest["start"] if longest else None,
                "longest_event_sec": int(longest["seconds"]) if longest else 0,
                "session_count": len(today_sessions),
                "truncated": len(all_events) > MAX_BUNDLE_EVENTS,
            },
            "hourly": [round(v, 1) for v in hourly],
            "daily": daily,
            "top_zones": top_zones,
            "sessions": today_sessions,
            "events": events_out,
            "truncated": len(all_events) > MAX_BUNDLE_EVENTS,
            "counts": {
                "events": len(events_out),
                "daily": len(daily),
                "sessions": len(today_sessions),
            },
        }

    # ---------- HTML 报表 ----------

    _SVG_BAR = "#22c55e"
    _SVG_BAR_DIM = "#2ea86e"
    _SVG_BASE = "#1c2b22"
    _SVG_TEXT = "#8ba79a"
    _SVG_BG = "#161f1b"

    def report_html(self, day: str | None = None) -> str:
        """深色日报：摘要卡 + 24h SVG 分布 + 活跃段 + 区域 + 明细表。"""
        s = self.day_stats(day)
        events = self.events(day)
        week = self.week_stats(7)

        # 24h 柱状图
        max_count = max(s["hourly_counts"]) if s["count"] else 0
        bars = []
        bar_w, gap, chart_h = 22, 8, 110
        for hour, cnt in enumerate(s["hourly_counts"]):
            act = s["hourly_active"][hour]
            h = 0 if not cnt else max(6, int(cnt / max_count * (chart_h - 26)))
            x = 34 + hour * (bar_w + gap)
            y = chart_h - 18 - h
            color = self._SVG_BAR if cnt and hour == s["peak_hour"] else (
                self._SVG_BAR_DIM if cnt else self._SVG_BASE
            )
            tip = f"{hour:02d}:00 · {cnt} 次 · {act:.0f} 秒"
            bars.append(
                f'<rect x="{x}" y="{y}" width="{bar_w}" height="{h}" rx="4" '
                f'fill="{color}"><title>{html.escape(tip)}</title></rect>'
            )
            if hour % 6 == 0 or hour == 23:
                bars.append(
                    f'<text x="{x + bar_w / 2}" y="{chart_h - 4}" fill="{self._SVG_TEXT}" '
                    f'font-size="10" text-anchor="middle">{hour:02d}</text>'
                )
        chart = (
            f'<svg viewBox="0 0 {34 + 24 * (bar_w + gap)} {chart_h}" class="chart">'
            f'<line x1="34" y1="{chart_h - 18}" x2="{34 + 24 * (bar_w + gap) - gap}" '
            f'y2="{chart_h - 18}" stroke="#233629"/>'
            + "".join(bars) + "</svg>"
        )

        # 活跃段
        session_rows = []
        for seg in s["sessions"]:
            session_rows.append(
                "<tr><td>{start} – {end}</td><td>{events} 次</td><td>{dur}</td></tr>".format(
                    start=html.escape(seg["start"]),
                    end=html.escape(seg["end"]),
                    events=seg["events"],
                    dur=_fmt_duration(seg["active_sec"]),
                )
            )
        if not session_rows:
            session_rows.append('<tr><td colspan="3" class="empty">今天还没有活跃段</td></tr>')

        # 区域分布
        zone_rows = []
        max_zone = s["zones"][0]["active_sec"] if s["zones"] else 1
        for z in s["zones"][:6]:
            pct = int(z["active_sec"] / max_zone * 100) if max_zone else 0
            zone_rows.append(
                "<tr><td>{zone}</td><td class='num'>{events} 次</td>"
                "<td><div class='bar' style='width:{pct}%'></div></td>"
                "<td class='num'>{dur}</td></tr>".format(
                    zone=html.escape(z["zone"]),
                    events=z["events"],
                    pct=max(pct, 6),
                    dur=_fmt_duration(z["active_sec"]),
                )
            )
        if not zone_rows:
            zone_rows.append('<tr><td colspan="4" class="empty">暂无区域数据</td></tr>')

        # 事件明细
        rows = []
        for e in reversed(events):
            rows.append(
                "<tr><td>{start} – {end}</td><td>{seconds}s</td><td>{peak}</td>"
                "<td>{region}</td><td>{label}{scene}</td></tr>".format(
                    start=html.escape(str(e["start"])),
                    end=html.escape(str(e["end"])),
                    seconds=html.escape(str(e["seconds"])),
                    peak=html.escape("{:.4f}".format(e["peak"])),
                    region=html.escape(str(e["region"])),
                    label=html.escape(str(e["label"])),
                    scene=html.escape(f" · 场景 {e['scene']}" if e.get("scene") else ""),
                )
            )
        if not rows:
            rows.append('<tr><td colspan="5" class="empty">今天还没有运动事件</td></tr>')

        last = s["last"] or "—"
        peak_hour_text = (
            f"{s['peak_hour']:02d}:00 前后" if s["peak_hour"] is not None else "—"
        )
        busiest_day = max(week, key=lambda d: d["count"]) if any(d["count"] for d in week) else None
        week_trend = (
            f"近 7 天最活跃的一天是 <b>{busiest_day['date']}</b>"
            f"（{busiest_day['count']} 次）。" if busiest_day else ""
        )
        error = (
            f'<p class="warn">{html.escape(str(s["error"]))}</p>' if s["error"] else ""
        )
        return f"""<!doctype html>
<html lang="zh-CN"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>小米摄像头日报 {html.escape(s['day'])}</title>
<style>
body{{background:#0b100d;color:#e8f2ec;font-family:system-ui,-apple-system,'Segoe UI','Microsoft YaHei',sans-serif;margin:0;padding:28px;line-height:1.6}}
.wrap{{max-width:860px;margin:0 auto}} h1{{font-size:22px;font-weight:500;margin:0 0 4px}}
h2{{font-size:15px;font-weight:500;color:#4ade80;margin:30px 0 12px}}
.sub{{color:#8ba79a;font-size:13px;margin-bottom:24px}}
.cards{{display:flex;gap:12px;flex-wrap:wrap;margin-bottom:8px}}
.card{{background:#161f1b;border:1px solid #233629;border-radius:14px;padding:14px 18px;min-width:130px;flex:1}}
.card .k{{color:#8ba79a;font-size:12px}} .card .v{{font-size:22px;margin-top:4px;color:#4ade80}}
.card .v small{{font-size:12px;color:#8ba79a}}
.chart{{width:100%;background:#161f1b;border:1px solid #233629;border-radius:14px}}
table{{width:100%;border-collapse:collapse;background:#161f1b;border:1px solid #233629;border-radius:14px;overflow:hidden}}
th,td{{text-align:left;padding:10px 14px;font-size:13px;border-bottom:1px solid #233629}}
th{{color:#8ba79a;font-weight:500}} tr:last-child td{{border-bottom:0}}
td.num{{text-align:right;font-variant-numeric:tabular-nums}}
.bar{{height:10px;background:linear-gradient(90deg,#22c55e,#38bdf8);border-radius:6px;min-width:6px}}
.empty{{text-align:center;color:#8ba79a;padding:26px}} .warn{{color:#ffc46b;font-size:13px}}
.foot{{color:#687c7a;font-size:12px;margin-top:22px}}
</style></head><body><div class="wrap">
<h1>🟢 小米摄像头日报</h1>
<div class="sub">{html.escape(s['day'])} · 设备 {html.escape(self.device)} · 数据来源 webhook，本机落盘不上传</div>
{error}
<div class="cards">
<div class="card"><div class="k">今日事件</div><div class="v">{s['count']}<small> 次</small></div></div>
<div class="card"><div class="k">累计活跃</div><div class="v">{_fmt_duration(s['active_sec'])}</div></div>
<div class="card"><div class="k">峰值强度</div><div class="v">{s['peak']:.4f}</div></div>
<div class="card"><div class="k">最活跃时段</div><div class="v" style="font-size:17px">{peak_hour_text}</div></div>
<div class="card"><div class="k">最近一次</div><div class="v" style="font-size:15px">{html.escape(str(last))}</div></div>
</div>
<h2>24 小时分布</h2>
{chart}
<h2>活跃段（间隔 &gt; 25 分钟算新段）</h2>
<table><thead><tr><th>时段</th><th>事件</th><th>累计</th></tr></thead><tbody>{''.join(session_rows)}</tbody></table>
<h2>区域分布</h2>
<table><thead><tr><th>区域</th><th>次数</th><th>占比</th><th>累计</th></tr></thead><tbody>{''.join(zone_rows)}</tbody></table>
<h2>事件明细（{s['count']} 条）</h2>
<table><thead><tr><th>时间</th><th>时长</th><th>峰值</th><th>区域</th><th>类型</th></tr></thead>
<tbody>{''.join(rows)}</tbody></table>
<div class="foot">由 homeassistant/xiaomi_camera v0.9.0 生成 · {week_trend}仅本地数据，不上传云端</div>
</div></body></html>"""

    def week_report_html(self, days: int = 7) -> str:
        """深色周报：7 天趋势 + 每天摘要 + 每天活跃段。"""
        week = self.week_stats(days)
        total = sum(d["count"] for d in week)
        total_active = sum(d["active_sec"] for d in week)
        with_events = [d for d in week if d["count"]]
        max_count = max((d["count"] for d in week), default=0)

        bars = []
        bar_w, gap, chart_h = 46, 22, 130
        for idx, d in enumerate(week):
            h = 0 if not d["count"] else max(6, int(d["count"] / max_count * (chart_h - 34)))
            x = 30 + idx * (bar_w + gap)
            y = chart_h - 24 - h
            color = self._SVG_BAR if d["count"] else self._SVG_BASE
            tip = f"{d['date']} · {d['count']} 次 · {_fmt_duration(d['active_sec'])} · 峰值 {d['peak']:.4f}"
            bars.append(
                f'<rect x="{x}" y="{y}" width="{bar_w}" height="{h}" rx="6" fill="{color}">'
                f"<title>{html.escape(tip)}</title></rect>"
            )
            bars.append(
                f'<text x="{x + bar_w / 2}" y="{chart_h - 6}" fill="{self._SVG_TEXT}" '
                f'font-size="11" text-anchor="middle">{d["date"][5:]}</text>'
            )
            if d["count"]:
                bars.append(
                    f'<text x="{x + bar_w / 2}" y="{y - 6}" fill="#4ade80" font-size="11" '
                    f'text-anchor="middle">{d["count"]}</text>'
                )
        chart = (
            f'<svg viewBox="0 0 {30 + len(week) * (bar_w + gap)} {chart_h}" class="chart">'
            f'<line x1="30" y1="{chart_h - 24}" x2="{30 + len(week) * (bar_w + gap) - gap}" '
            f'y2="{chart_h - 24}" stroke="#233629"/>'
            + "".join(bars) + "</svg>"
        )

        day_sections = []
        for d in reversed(week):
            events = self.events(d["date"])
            sessions = cluster_sessions(events, self.session_gap_sec)
            busy = f"{d['busiest_hour']:02d}:00 前后" if d["busiest_hour"] is not None else "—"
            seg_rows = "".join(
                f"<tr><td>{html.escape(seg['start'])} – {html.escape(seg['end'])}</td>"
                f"<td>{seg['events']} 次</td><td>{_fmt_duration(seg['active_sec'])}</td></tr>"
                for seg in sessions
            ) or '<tr><td colspan="3" class="empty">无事件</td></tr>'
            day_sections.append(
                "<details><summary>{date} · {count} 次 · {dur} · 最活跃 {busy}</summary>"
                "<table><thead><tr><th>时段</th><th>事件</th><th>累计</th></tr></thead>"
                "<tbody>{rows}</tbody></table></details>".format(
                    date=html.escape(d["date"]),
                    count=d["count"],
                    dur=_fmt_duration(d["active_sec"]),
                    busy=busy,
                    rows=seg_rows,
                )
            )
        avg = total / max(len(week), 1)
        busiest = max(week, key=lambda d: d["count"]) if with_events else None
        busiest_text = (
            f"最活跃的一天是 <b>{busiest['date']}</b>（{busiest['count']} 次）。"
            if busiest
            else "这周还没有事件。"
        )
        return f"""<!doctype html>
<html lang="zh-CN"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>小米摄像头周报</title>
<style>
body{{background:#0b100d;color:#e8f2ec;font-family:system-ui,-apple-system,'Segoe UI','Microsoft YaHei',sans-serif;margin:0;padding:28px;line-height:1.6}}
.wrap{{max-width:860px;margin:0 auto}} h1{{font-size:22px;font-weight:500;margin:0 0 4px}}
h2{{font-size:15px;font-weight:500;color:#4ade80;margin:30px 0 12px}}
.sub{{color:#8ba79a;font-size:13px;margin-bottom:24px}}
.cards{{display:flex;gap:12px;flex-wrap:wrap;margin-bottom:8px}}
.card{{background:#161f1b;border:1px solid #233629;border-radius:14px;padding:14px 18px;min-width:130px;flex:1}}
.card .k{{color:#8ba79a;font-size:12px}} .card .v{{font-size:22px;margin-top:4px;color:#4ade80}}
.chart{{width:100%;background:#161f1b;border:1px solid #233629;border-radius:14px}}
table{{width:100%;border-collapse:collapse;background:#161f1b;border:1px solid #233629;border-radius:14px;overflow:hidden}}
th,td{{text-align:left;padding:10px 14px;font-size:13px;border-bottom:1px solid #233629}}
th{{color:#8ba79a;font-weight:500}} tr:last-child td{{border-bottom:0}}
details{{background:#161f1b;border:1px solid #233629;border-radius:14px;padding:6px 14px;margin-bottom:10px}}
summary{{cursor:pointer;font-size:14px;padding:8px 0}}
details table{{margin:8px 0}}
.empty{{text-align:center;color:#8ba79a;padding:26px}}
.foot{{color:#687c7a;font-size:12px;margin-top:22px}}
</style></head><body><div class="wrap">
<h1>🟢 小米摄像头周报</h1>
<div class="sub">近 {len(week)} 天 · 设备 {html.escape(self.device)} · 数据来源 webhook，本机落盘不上传</div>
<div class="cards">
<div class="card"><div class="k">总事件</div><div class="v">{total}<small> 次</small></div></div>
<div class="card"><div class="k">总活跃</div><div class="v">{_fmt_duration(total_active)}</div></div>
<div class="card"><div class="k">日均</div><div class="v">{avg:.1f}<small> 次/天</small></div></div>
</div>
<p class="sub">{busiest_text}</p>
<h2>每天事件数</h2>
{chart}
<h2>每天的活跃段</h2>
{''.join(day_sections)}
<div class="foot">由 homeassistant/xiaomi_camera v0.9.0 生成 · 仅本地数据，不上传云端</div>
</div></body></html>"""
