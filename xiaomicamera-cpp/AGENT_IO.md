# AGENT_IO.md — xiaomicamera-cpp 的 Agent I/O 契约

本文是写给**下游 AI agent** 的机器契约：如何向 xiaomicamera-cpp 提交分析任务、
如何拿到结构化结果。所有字段含义内嵌在产物 `data_dictionary` 里，本文只讲流程与格式。

隐私边界：所有数据都在本机产生与落盘（`--out` 目录），工具自身**不联网上传**；
agent 通过 HTTP 读取时也只访问本机 127.0.0.1。

## 1. 拿结果（输出契约）

两种方式，内容相同：

- **文件**：`<out>/agent/latest.json`（每次导出覆盖；历史带时间戳同目录保留）
- **HTTP**：`GET http://127.0.0.1:<port>/api/bundle?from=YYYY-MM-DD&to=YYYY-MM-DD`

生成方式（三选一）：

```bash
xiaomicamera-cpp.exe --export                       # 全量
xiaomicamera-cpp.exe --export --from 2026-11-01 --to 2026-11-10
xiaomicamera-cpp.exe --task task.json               # 任务模式自动导出（见 §2）
```

### bundle 结构（schema: `xc-agent-bundle/1.0`）

```jsonc
{
  "schema": "xc-agent-bundle/1.0",
  "generated_at": "2026-11-12T03:40:00",
  "device": "livingroom",
  "preset": "balanced",                // 采样密度：fast≈0.5fps / balanced 1fps / fine 2fps
  "range": {"from": "", "to": ""},
  "data_dictionary": { "...每个字段的含义、单位、取值域..." },
  "summary": {
    "total_events": 12, "total_active_sec": 66.0,
    "days_with_events": 1, "first_event": "...", "last_event": "...",
    "busiest_hour": 10, "longest_event_start": "...", "longest_event_sec": 5.5,
    "scene_count": 3, "truncated": false
  },
  "hourly": [24 个数：各小时累计活动秒数],
  "daily":  [{"date":"2026-11-10","events":12,"active_sec":66.0}],
  "top_zones": [{"zone":"中下","events":8,"active_sec":40.0}],
  "scenes": [{"label":"A","start":"...","end":"...","duration_sec":...,"segments":3,"files":3}],
  "events": [
    {"date","start","end","start_hms","duration_sec","samples","zone",
     "peak_motion","mean_motion","scene","source_path","source_file",
     "clip_offset_sec","centroids":[[秒,x,y],...]}
  ],
  "truncated": false,
  "counts": {"events":12,"scenes":3,"daily":1}
}
```

要点：

- **自包含**：不用回读 HTML 报表或原始 JSONL；`data_dictionary` 解释了所有字段
  （单位、取值域、scene 编号规则、运动判定口径）。
- **归一化**：events 已剔除对分析无意义的占位字段；时间一律 ISO 本地时区；
  比例字段 0~1；坐标归一化 0~1（y=0 是画面顶部）。
- **scene 语义**：摆放阶段按时序编号，A→B 之后不会回到 A——这是领域规则，
  分析用户「搬家/挪摄像头」时间线时可直接把 label 序列当作阶段序列。
- `truncated=true` 时 events 被截到 `max_events`（默认 5000，可用 task 参数调大）。

## 2. 提任务（输入契约）

写一个任务 JSON 文件，然后：

```bash
xiaomicamera-cpp.exe --task task.json
```

- 退出码：0 成功 / 2 任务文件不可读 / 3 任务执行失败
- **stdout 最后一行** = 结果 JSON（`xc-task-result/1.0`），可直接程序化解析
- 结果同时写到 `<out>/agent/result_latest.json`

### task 规格（schema: `xc-task/1.0`）

```jsonc
{
  "schema": "xc-task/1.0",
  "op": "export",              // export | analyze_folder | analyze_source | scene_report | week_report
  "source": {"type":"folder","path":"D:/recordings"},   // analyze_* 必填
  "preset": "balanced",        // fast | balanced | fine（可选）
  "jobs": 8,                   // 并行 worker 数（可选，0=自动）
  "force": false,              // 重跑已处理文件（可选）
  "range": {"from":"2026-11-01","to":"2026-11-10"},     // bundle 范围（可选）
  "max_events": 5000,          // bundle 事件上限（可选）
  "max_seconds": 60,           // analyze_source 且 rtsp 时强制上限（默认 60）
  "out_dir": "out",            // 数据根目录（可选）
  "days": 7,                   // week_report 的天数（可选）
  "question": "统计最近一周每天的活跃时段分布"   // 自由文本，原样带回 result，供下游串联
}
```

### result 结构（schema: `xc-task-result/1.0`）

```jsonc
{
  "schema": "xc-task-result/1.0",
  "ok": true,
  "op": "analyze_folder",
  "bundle": "out/agent/latest.json",     // 拿结论读它
  "artifacts": ["out/reports/scenes.html", "..."],   // 给人类看的报表
  "question": "统计最近一周每天的活跃时段分布",
  "elapsed_sec": 6.3,
  "out_dir": "out",
  "files_processed": 12,                  // op 相关的过程统计（extra 字段）
  "scene_count": 3
}
```

### HTTP 等价接口（控制台模式 `--console` 时）

```
GET  /api/bundle?from=...&to=...        → bundle JSON
POST /api/task                          → body = task JSON
    快任务（export/scene_report/week_report）同步返回 result JSON
    分析任务返回 {"job_id":"task-N","result_path":"..."}，之后：
GET  /api/task-result?id=task-N         → 结果 JSON（未完成时 404，轮询）
```

## 3. 典型用法（给 agent 的建议路径）

1. 「分析这批录像里我的活动规律」→ 写 task（`analyze_folder` + preset balanced/fine
   + question），跑 `--task`，读 stdout 末行 result，读 `bundle` → `summary` +
   `hourly` + `top_zones` 直接回答；细看再看 `events`。
2. 「我这些年摄像头挪过几次 / 现在是什么摆放」→ 读 bundle `scenes`（label 序列即
   阶段序列，duration_sec 即各阶段跨度）。
3. 「某天发生了什么」→ task `export` + range 限定那一天，读 `events`；
   要看画面用 `events[].source_file + clip_offset_sec` 定位源录像。
4. 时间范围大事件多 → 先 `export`（max_events 默认 5000）看 summary，再按需缩小
   range 或调大 max_events。

## 4. 稳定性承诺

- `schema` 字段带版本：`xc-agent-bundle/1.0` / `xc-task/1.0` / `xc-task-result/1.0`。
  字段新增不升版本；语义变更或删除才升版本。
- bundle 是纯函数产物：同一份 data 目录 + 同参数 → 字节级一致的结论
  （`generated_at` 除外）。
- 文件路径以 `out_dir` 为根；`latest.json` / `result_latest.json` 固定名，可轮询。
