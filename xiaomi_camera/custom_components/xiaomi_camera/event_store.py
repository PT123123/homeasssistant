"""运动事件存储与日报：纯 Python，不依赖 Home Assistant，便于离线测试。

手机端米家控制台在事件收尾时 POST 一个 JSON 到这里注册的 webhook；
本模块负责校验、去重、按日滚动、维护「运动进行中」状态并生成 HTML 日报。
"""
from __future__ import annotations

import html
import threading
import time
from datetime import date


def _number(value, default=0.0):
    try:
        if isinstance(value, bool):
            return default
        return float(value)
    except (TypeError, ValueError):
        return default


class EventStore:
    """线程安全的当日事件集合（webhook 在 HA 事件循环里调用，日报服务在 executor 里读）。"""

    def __init__(self, device: str = "livingroom", cooldown: int = 30, clock=None):
        self.device = device or "livingroom"
        self.cooldown = max(1, int(cooldown))
        self._clock = clock or time.time
        self._lock = threading.Lock()
        self._day = date.today().isoformat()
        self._events: list[dict] = []
        self._seen: set[tuple[str, str, str]] = set()
        self._motion_until = 0.0
        self.frames = 0
        self.last_error = ""

    def _rollover(self) -> None:
        today = date.today().isoformat()
        if today != self._day:
            self._day = today
            self._events = []
            self._seen = set()
            self._motion_until = 0.0

    def accept(self, payload) -> dict | None:
        """接收一次上报，返回归一化后的事件；无效或重复返回 None。"""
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
        key = (event["device"], event["start"], event["end"])
        with self._lock:
            self._rollover()
            if key in self._seen:
                return None
            self._seen.add(key)
            self._events.append(event)
            self._motion_until = self._clock() + self.cooldown
        return event

    def note_frames(self, frames: int) -> None:
        self.frames = max(0, int(frames))

    def note_error(self, message: str) -> None:
        self.last_error = message or ""

    def motion_active(self) -> bool:
        with self._lock:
            return self._clock() < self._motion_until

    def events(self) -> list[dict]:
        with self._lock:
            self._rollover()
            return list(self._events)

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

    def report_html(self) -> str:
        """生成与原项目风格一致的深色日报。"""
        s = self.summary()
        rows = []
        for e in reversed(self.events()):
            rows.append(
                "<tr><td>{start} – {end}</td><td>{seconds}s</td><td>{peak}</td>"
                "<td>{region}</td><td>{label}</td></tr>".format(
                    start=html.escape(str(e["start"])),
                    end=html.escape(str(e["end"])),
                    seconds=html.escape(str(e["seconds"])),
                    peak=html.escape("{:.4f}".format(e["peak"])),
                    region=html.escape(str(e["region"])),
                    label=html.escape(str(e["label"])),
                )
            )
        if not rows:
            rows.append('<tr><td colspan="5" class="empty">今天还没有运动事件</td></tr>')
        last = s["last"]
        last_text = "—" if not last else f"{last['start']} · {last['region']}"
        error = (
            f'<p class="warn">{html.escape(str(s["error"]))}</p>' if s["error"] else ""
        )
        return """<!doctype html>
<html lang="zh-CN"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>小米摄像头日报 {day}</title>
<style>
body{{background:#0b1217;color:#e9f3f0;font-family:system-ui,-apple-system,'Segoe UI',sans-serif;margin:0;padding:28px;line-height:1.6}}
.wrap{{max-width:820px;margin:0 auto}} h1{{font-size:22px;font-weight:500;margin:0 0 4px}}
.sub{{color:#8aa09d;font-size:13px;margin-bottom:24px}}
.cards{{display:flex;gap:12px;flex-wrap:wrap;margin-bottom:22px}}
.card{{background:#162229;border:1px solid #22323a;border-radius:12px;padding:14px 18px;min-width:130px;flex:1}}
.card .k{{color:#8aa09d;font-size:12px}} .card .v{{font-size:22px;margin-top:4px;color:#71ebc6}}
table{{width:100%;border-collapse:collapse;background:#162229;border-radius:12px;overflow:hidden}}
th,td{{text-align:left;padding:10px 14px;font-size:13px;border-bottom:1px solid #22323a}}
th{{color:#8aa09d;font-weight:500}} tr:last-child td{{border-bottom:0}}
.empty{{text-align:center;color:#8aa09d;padding:26px}} .warn{{color:#ffc46b;font-size:13px}}
.foot{{color:#687c7a;font-size:12px;margin-top:20px}}
</style></head><body><div class="wrap">
<h1>小米摄像头日报</h1><div class="sub">{day} · 设备 {device} · 数据来源：米家控制台 webhook</div>
<div class="cards">
<div class="card"><div class="k">今日事件</div><div class="v">{count}</div></div>
<div class="card"><div class="k">累计时长</div><div class="v">{seconds}s</div></div>
<div class="card"><div class="k">峰值强度</div><div class="v">{peak}</div></div>
<div class="card"><div class="k">最近一次</div><div class="v" style="font-size:15px">{last_text}</div></div>
</div>{error}
<table><thead><tr><th>时间</th><th>时长</th><th>峰值</th><th>区域</th><th>类型</th></tr></thead>
<tbody>{rows}</tbody></table>
<div class="foot">由 homeassistant/xiaomi_camera 集成生成 · 仅本地数据，不上传云端</div>
</div></body></html>
""".format(
            day=html.escape(str(s["day"])),
            device=html.escape(str(s["device"])),
            count=s["count"],
            seconds=s["seconds"],
            peak="{:.4f}".format(s["peak"]),
            last_text=html.escape(last_text),
            error=error,
            rows="".join(rows),
        )
