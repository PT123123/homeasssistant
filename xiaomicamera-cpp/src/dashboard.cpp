// 控制台仪表盘页面（单页 HTML/JS，深色主题）。作为字符串嵌入，运行时由 WebServer 提供。
// 仅依赖浏览器本身，无任何前端框架/构建步骤。
// 2026-11-12 翻新：分析档位选择器（极速/均衡/精细）、摆放阶段时间线 Tab、视觉全面升级。
#include "dashboard.h"

namespace xc {

const char* DASHBOARD_HTML = R"XIAOCAM(<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>小米摄像头控制台</title>
<style>
  :root{
    --bg:#0a100e; --panel:#111915; --panel2:#17211d; --panel3:#1d2a24; --line:#233629;
    --line2:#2f4a3a; --txt:#e9f3ed; --dim:#8ba79a; --faint:#5c7268;
    --accent:#22c55e; --accent2:#4ade80; --blue:#38bdf8; --violet:#a78bfa;
    --warn:#f59e0b; --bad:#ef4444; --chip:#1b2822;
  }
  *{box-sizing:border-box}
  ::-webkit-scrollbar{width:10px;height:10px}
  ::-webkit-scrollbar-thumb{background:var(--panel3);border-radius:6px}
  ::-webkit-scrollbar-thumb:hover{background:var(--line2)}
  body{margin:0;background:
      radial-gradient(1200px 600px at 80% -10%, #14231c66, transparent),
      radial-gradient(900px 500px at -10% 110%, #12251f55, transparent),
      var(--bg);
    color:var(--txt);font:14px/1.55 -apple-system,"Segoe UI",Roboto,"PingFang SC","Microsoft YaHei",sans-serif}
  header{display:flex;align-items:center;gap:12px;padding:12px 20px;
    background:#0d1512cc;border-bottom:1px solid var(--line);position:sticky;top:0;z-index:10;
    backdrop-filter:blur(10px)}
  .brand{display:flex;align-items:center;gap:10px;font-size:16px;font-weight:700;letter-spacing:.3px}
  .brand .dot{width:26px;height:26px;border-radius:9px;flex:none;
    background:conic-gradient(from 210deg,#22c55e,#38bdf8,#a78bfa,#22c55e);
    box-shadow:0 0 14px #22c55e55}
  .pill{padding:3px 11px;border-radius:999px;font-size:12px;background:var(--chip);color:var(--dim);border:1px solid var(--line)}
  .pill.ok{color:#7fffb0;background:#123326;border-color:#1f5c3d}
  .pill.bad{color:#fecaca;background:#331b1b;border-color:#5c2b2b}
  .pill.info{color:#bae6fd;background:#12293a;border-color:#1f4a66}
  .spacer{flex:1}
  nav{display:flex;gap:4px;padding:10px 20px 0;max-width:1160px;margin:0 auto;flex-wrap:wrap}
  nav button{background:transparent;border:1px solid transparent;color:var(--dim);padding:8px 16px;
    border-radius:10px 10px 0 0;cursor:pointer;font-size:14px;transition:.15s}
  nav button:hover{color:var(--txt);background:var(--panel)}
  nav button.active{background:var(--panel);color:var(--accent2);border-color:var(--line);font-weight:600;
    border-bottom-color:var(--panel)}
  main{padding:16px 20px 40px;max-width:1160px;margin:0 auto}
  section[hidden]{display:none}
  .card{background:linear-gradient(180deg,var(--panel),#101813);border:1px solid var(--line);
    border-radius:14px;padding:16px;margin:14px 0;transition:border-color .15s}
  .card:hover{border-color:var(--line2)}
  .card h2{font-size:14px;margin:0 0 12px;color:var(--txt);display:flex;align-items:center;gap:8px}
  .card h2::before{content:"";width:3px;height:14px;border-radius:2px;background:linear-gradient(var(--accent),var(--blue))}
  .row{display:flex;gap:8px;flex-wrap:wrap;align-items:center;margin-bottom:8px}
  input[type=text],input[type=number],input[type=password],textarea,select{background:var(--panel2);
    border:1px solid var(--line);color:var(--txt);padding:9px 11px;border-radius:9px;font:inherit;flex:1;min-width:160px;outline:none}
  input:focus,textarea:focus,select:focus{border-color:var(--accent)}
  button.act{background:linear-gradient(135deg,#1eb45a,#16a34a);color:#04130b;border:none;
    padding:9px 16px;border-radius:9px;cursor:pointer;font-weight:700;transition:.15s}
  button.act:hover{filter:brightness(1.1)}
  button.act.sec{background:var(--panel2);color:var(--txt);border:1px solid var(--line);font-weight:500}
  button.act:disabled{opacity:.5;cursor:default}
  label.chk{display:inline-flex;gap:6px;align-items:center;color:var(--dim)}
  pre{background:#0a0f0d;border:1px solid var(--line);border-radius:9px;padding:10px;overflow:auto;
    max-height:240px;color:var(--dim);white-space:pre-wrap;font-size:12.5px}
  .grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(230px,1fr));gap:10px}
  .dev{background:var(--panel2);border:1px solid var(--line);border-radius:11px;padding:11px;transition:.15s}
  .dev:hover{border-color:var(--line2)}
  .dev .name{font-weight:600;margin-bottom:4px}
  .dev .st{font-size:12px;color:var(--dim);margin-bottom:8px}
  .badge{display:inline-block;padding:1px 8px;border-radius:6px;font-size:12px;background:var(--chip);color:var(--dim)}
  .badge.on{background:#123326;color:#7fffb0}
  .mini{font-size:12px;padding:5px 10px;border-radius:7px;border:1px solid var(--line);
    background:var(--panel3);color:var(--txt);cursor:pointer;margin:2px;transition:.15s}
  .mini:hover{border-color:var(--accent);color:var(--accent2)}
  table{width:100%;border-collapse:collapse}
  th,td{text-align:left;padding:7px 9px;border-bottom:1px solid var(--line);font-size:13px}
  th{color:var(--dim);font-weight:500}
  tr:last-child td{border-bottom:none}
  iframe{border:1px solid var(--line);border-radius:9px;width:100%;height:540px;background:#fff}
  .logline{font-size:12px;color:var(--dim);padding:1px 0}
  .tag{display:inline-block;background:var(--chip);border-radius:7px;padding:2px 9px;margin:2px;cursor:pointer;font-size:12px}
  .tag:hover{background:var(--accent);color:#04130b}
  .hint{color:var(--dim);font-size:12px;margin:4px 0 8px}
  .ev{display:flex;gap:10px;padding:7px 0;border-bottom:1px solid var(--line);font-size:13px;align-items:center}
  .ev:last-child{border-bottom:none}
  .ev .t{color:var(--accent2);white-space:nowrap;font-variant-numeric:tabular-nums}
  .ok{color:var(--accent2)} .bad{color:var(--bad)}
  /* 统计卡片 */
  .stats{display:grid;grid-template-columns:repeat(auto-fit,minmax(150px,1fr));gap:10px;margin:14px 0 2px}
  .stat{background:linear-gradient(180deg,var(--panel),#101813);border:1px solid var(--line);
    border-radius:13px;padding:14px 16px}
  .stat b{display:block;font-size:22px;font-weight:700;color:var(--accent2);font-variant-numeric:tabular-nums}
  .stat span{font-size:12px;color:var(--dim)}
  /* 档位选择器 */
  .presets{display:grid;grid-template-columns:repeat(3,1fr);gap:8px;margin:6px 0 10px}
  .pbtn{background:var(--panel2);border:1px solid var(--line);border-radius:11px;padding:9px 12px;
    cursor:pointer;text-align:left;color:var(--txt);font:inherit;transition:.15s}
  .pbtn b{display:block;font-size:13px}
  .pbtn span{font-size:11.5px;color:var(--dim)}
  .pbtn:hover{border-color:var(--line2)}
  .pbtn.active{border-color:var(--accent);background:#132a1e;box-shadow:0 0 0 1px var(--accent) inset}
  .pbtn.active b{color:var(--accent2)}
  /* 摆放时间线 */
  .tlbar{display:flex;height:34px;border-radius:9px;overflow:hidden;border:1px solid var(--line);
    background:var(--panel2);margin:8px 0 4px}
  .tlseg{display:flex;align-items:center;justify-content:center;color:#04130b;font-weight:700;font-size:12px;
    min-width:14px;white-space:nowrap;overflow:hidden;transition:filter .15s}
  .tlseg:hover{filter:brightness(1.25)}
  .tlaxis{display:flex;justify-content:space-between;color:var(--faint);font-size:11px;margin-bottom:10px}
  .sbadge{display:inline-block;min-width:24px;text-align:center;border-radius:7px;padding:2px 9px;
    color:#04130b;font-weight:700;font-size:12px}
  a.act{display:inline-block;background:linear-gradient(135deg,#1eb45a,#16a34a);color:#04130b;border:none;
    padding:9px 16px;border-radius:9px;cursor:pointer;font-weight:700;text-decoration:none}
</style>
</head>
<body>
<header>
  <div class="brand"><div class="dot"></div>小米摄像头控制台</div>
  <span id="statusPill" class="pill">加载中…</span>
  <span id="haPill" class="pill">HA 未连接</span>
  <span class="spacer"></span>
  <span class="pill info" id="verPill"></span>
</header>
<nav>
  <button data-tab="cam" class="active">📹 摄像头</button>
  <button data-tab="place">🗺 摆放阶段</button>
  <button data-tab="dev">💡 设备</button>
  <button data-tab="scene">🎬 HA 场景</button>
  <button data-tab="voice">🎙 语音</button>
  <button data-tab="review">🗓 回看</button>
</nav>
<main>
  <!-- 摄像头 -->
  <section id="tab-cam">
    <div class="stats">
      <div class="stat"><b id="stEvents">–</b><span>今日事件</span></div>
      <div class="stat"><b id="stLast">–</b><span>最近活动</span></div>
      <div class="stat"><b id="stScenes">–</b><span>摆放场景</span></div>
      <div class="stat"><b id="stRealtime">–</b><span>实时采集</span></div>
    </div>
    <div class="card">
      <h2>实时采集（RTSP / HTTP 流）</h2>
      <div class="row"><input type="text" id="rtspUrl" placeholder="rtsp://127.0.0.1:8554/cam 或 http://.../stream"></div>
      <div class="presets" id="rtPreset">
        <button data-p="fast" class="pbtn"><b>⚡ 极速</b><span>1fps · 关键帧粗扫</span></button>
        <button data-p="balanced" class="pbtn active"><b>⚖ 均衡</b><span>默认参数</span></button>
        <button data-p="fine" class="pbtn"><b>🔬 精细</b><span>320px · 细窗口</span></button>
      </div>
      <div class="row">
        <input type="number" id="rtspFps" placeholder="采样 fps（留空按档位）" style="max-width:200px">
        <input type="number" id="rtspW" placeholder="宽度（留空按档位）" style="max-width:200px">
        <button class="act" id="rtStart">开始</button>
        <button class="act sec" id="rtStop">停止</button>
        <span id="rtStatus" class="hint"></span>
      </div>
    </div>
    <div class="card">
      <h2>存量录像分析</h2>
      <div class="hint">填写本机录像文件或目录的【绝对路径】。档位是「速度 ↔ 信息量」的权衡：
        极速整盘粗扫最快、边界最粗；精细事件/场景边界最细、质心轨迹加倍，耗时约多一倍。</div>
      <div class="row"><input type="text" id="stockPath" placeholder="D:/recordings 或 C:/clip.mp4"></div>
      <div class="presets" id="stockPreset">
        <button data-p="fast" class="pbtn"><b>⚡ 极速</b><span>快扫 1fps · 场景窗口 20s</span></button>
        <button data-p="balanced" class="pbtn active"><b>⚖ 均衡</b><span>1fps · 场景窗口 10s</span></button>
        <button data-p="fine" class="pbtn"><b>🔬 精细</b><span>2fps 320px · 场景窗口 5s</span></button>
      </div>
      <div class="row">
        <label class="chk"><input type="checkbox" id="stockForce"> 强制重分析（忽略去重）</label>
        <button class="act" id="stockRun">开始分析</button>
      </div>
      <pre id="stockLog">（分析日志将显示在这里）</pre>
    </div>
    <div class="card">
      <h2>Home Assistant 上报</h2>
      <div class="hint">事件结束即 POST 到 HA webhook。地址预置在 config.toml，改动自动保存、下次启动生效。</div>
      <div class="row">
        <span id="haPresetInfo" class="pill">预置加载中…</span>
        <label class="chk"><input type="checkbox" id="haEnabled"> 启用上报</label>
        <label class="chk"><input type="checkbox" id="haDry"> 仅打印（dry-run）</label>
        <button class="act" id="haSave">保存</button>
      </div>
      <details><summary>高级：手填 webhook 地址</summary>
        <div class="row"><input type="text" id="haBase" placeholder="webhook 完整地址 http://ha:8123/api/webhook/ID"></div>
        <div class="row"><input type="text" id="haDevice" placeholder="device 名（默认 livingroom）" style="max-width:240px"></div>
      </details>
      <pre id="haResult">（payload 预览将显示在这里）</pre>
    </div>
    <div class="card">
      <h2>今日实时事件</h2>
      <div id="liveEvents"><span class="hint">（自动刷新）</span></div>
    </div>
  </section>

  <!-- 摆放阶段 -->
  <section id="tab-place" hidden>
    <div class="card">
      <h2>摆放阶段时间线</h2>
      <div class="hint">按时序聚类出的「摄像头摆放阶段」（A→B→C 不回头）。跑一次存量分析后自动生成；
        场景数与阈值可在 config.toml 的 [scene] 调整。</div>
      <div class="tlbar" id="tlBar"><span class="hint">暂无场景数据</span></div>
      <div class="tlaxis" id="tlAxis"></div>
      <div class="row" style="margin-top:6px">
        <button class="act sec" id="tlRefresh">刷新</button>
        <a class="act" href="/api/scene-report" target="_blank">打开完整报告（含指纹）</a>
        <span class="hint">色块宽度 ≈ 该阶段持续时间；悬停查看起止。</span>
      </div>
    </div>
    <div class="card">
      <h2>场景明细</h2>
      <table id="tlTable">
        <thead><tr><th>场景</th><th>开始</th><th>结束</th><th>跨度</th><th>分段</th><th>来源文件数</th></tr></thead>
        <tbody id="tlList"></tbody>
      </table>
    </div>
  </section>

  <!-- 设备 -->
  <section id="tab-dev" hidden>
    <div class="card">
      <div class="row">
        <button class="act" id="devConnect">连接 HA</button>
        <button class="act" id="devDiscover">自动发现</button>
        <button class="act sec" id="devRefresh">刷新</button>
        <span id="devInfo" class="hint"></span>
      </div>
      <div id="discoverBox" class="hint" style="margin:6px 0"></div>
      <details><summary>高级：连接设置（已从 config.toml 预置，改动自动保存）</summary>
        <div class="row"><input type="text" id="ctrlBase" placeholder="http://HA主机:8123（留空 = 启动时自动发现）"></div>
        <div class="row">
          <input type="password" id="ctrlToken" placeholder="长期访问令牌（HA → 用户 → 安全 → 创建令牌）" style="max-width:460px">
          <button class="act" id="ctrlSave">保存并连接</button>
        </div>
      </details>
      <div id="devices"><span class="hint">已预置的连接会自动使用；没配 token 时点「自动发现」找到 HA 后再填一次令牌（只填一次，永久记住）。</span></div>
    </div>
  </section>

  <!-- HA 场景 -->
  <section id="tab-scene" hidden>
    <div class="card">
      <div class="row">
        <button class="act" id="sceneRefresh">刷新</button>
        <span id="sceneInfo" class="hint"></span>
      </div>
      <div id="scenes"><span class="hint">HA 场景 / 脚本 / 自动化列表。</span></div>
    </div>
  </section>

  <!-- 语音 -->
  <section id="tab-voice" hidden>
    <div class="card">
      <h2>语音 / 文字指令</h2>
      <div class="hint">例：打开客厅灯 · 关闭所有灯 · 空调调到26度 · 关窗帘 · 扫地机回充 · 执行回家场景</div>
      <div class="row">
        <textarea id="voiceText" rows="2" placeholder="说点什么，或输入文字指令…"></textarea>
      </div>
      <div class="row">
        <button class="act" id="voiceSend">发送指令</button>
        <button class="act sec" id="voiceMic">🎤 语音输入</button>
      </div>
      <div id="voiceChips"></div>
      <pre id="voiceResult">（解析结果与执行回执将显示在这里）</pre>
    </div>
  </section>

  <!-- 回看 -->
  <section id="tab-review" hidden>
    <div class="card">
      <div class="row">
        <select id="daySel"><option value="">选择日期…</option></select>
        <button class="act" id="dayLoad">加载</button>
      </div>
      <div class="hint">日报（HTML）：</div>
      <iframe id="reportFrame" hidden></iframe>
      <div class="hint">当日事件：</div>
      <table id="eventsTable"><thead><tr><th>时间</th><th>时长</th><th>区域</th><th>峰值</th></tr></thead><tbody></tbody></table>
      <div class="hint" style="margin-top:10px">回看索引（源文件 ↔ 秒数）：</div>
      <pre id="indexMd" hidden></pre>
    </div>
  </section>
</main>

<script>
const $ = id => document.getElementById(id);
let ENTITIES = [];      // 已简化的 HA 实体
let HA_OK = false;

async function apiJson(method, path, body){
  const opt = {method, headers:{'Content-Type':'application/json'}};
  if(body!==undefined) opt.body = JSON.stringify(body);
  const r = await fetch(path, opt);
  const txt = await r.text();
  let j=null; try{ j=JSON.parse(txt); }catch(e){}
  return {ok:r.ok, status:r.status, json:j, text:txt};
}

function show(tab){
  document.querySelectorAll('nav button').forEach(b=>b.classList.toggle('active', b.dataset.tab===tab));
  document.querySelectorAll('main section').forEach(s=>s.hidden = (s.id!=='tab-'+tab));
  if(tab==='review') loadDays();
  if(tab==='place') loadTimeline();
  if(tab==='dev' && HA_OK) loadDevices();
  if(tab==='scene' && HA_OK) loadScenes();
}
document.querySelectorAll('nav button').forEach(b=>b.onclick=()=>show(b.dataset.tab));

// ---- 档位选择器（存量 / 实时两处共用）----
document.querySelectorAll('.presets').forEach(box=>{
  box.querySelectorAll('.pbtn').forEach(b=>b.onclick=()=>{
    box.querySelectorAll('.pbtn').forEach(x=>x.classList.remove('active'));
    b.classList.add('active');
  });
});
const presetOf = id => { const b=$(id).querySelector('.pbtn.active'); return b?b.dataset.p:'balanced'; };

async function loadStatus(){
  const r = await apiJson('GET','/api/status');
  if(r.ok && r.json){
    const s=r.json;
    $('verPill').textContent = s.version||'';
    $('statusPill').textContent = '运行中 · '+ (s.camera_name||'');
    $('statusPill').className = 'pill ok';
    const was = HA_OK;
    HA_OK = !!s.ha && !!s.ha.connected;
    const h=$('haPill');
    if(HA_OK){ h.textContent='HA 已连接 · '+ (s.ha.entity_count||0)+' 实体'; h.className='pill ok'; }
    else { h.textContent='HA 未连接'; h.className='pill bad'; }
    const rt = s.realtime||{};
    const sr=$('stRealtime');
    if(rt.running){ sr.textContent='采集中'; sr.style.color='var(--accent2)'; }
    else { sr.textContent='未开启'; sr.style.color='var(--dim)'; }
    // 启动自动预置（自动发现+自动连接）在后台完成；连上后首次拉取设备/场景
    if(HA_OK && !was){ loadDevices(); loadScenes(); }
  }
}

// ---- 摄像头：实时 ----
$('rtStart').onclick = async ()=>{
  const body={ url:$('rtspUrl').value.trim(), realtime:true, preset:presetOf('rtPreset'),
    fps: parseFloat($('rtspFps').value)||0, width: parseInt($('rtspW').value)||0 };
  if(!body.url){ alert('请填写流地址'); return; }
  const r = await apiJson('POST','/api/realtime/start', body);
  $('rtStatus').textContent = r.ok? '已启动实时采集（档位 '+presetOf('rtPreset')+'）' : ('失败: '+r.text);
  loadStatus();
};
$('rtStop').onclick = async ()=>{
  const r = await apiJson('POST','/api/realtime/stop',{});
  $('rtStatus').textContent = r.ok? '已停止' : ('失败: '+r.text);
  loadStatus();
};

// ---- 摄像头：存量 ----
$('stockRun').onclick = async ()=>{
  const body={ dir:$('stockPath').value.trim(), force:$('stockForce').checked, preset:presetOf('stockPreset') };
  if(!body.dir){ alert('请填写文件或目录路径'); return; }
  $('stockLog').textContent='提交中…（档位 '+presetOf('stockPreset')+'）';
  const r = await apiJson('POST','/api/analyze/folder', body);
  if(!r.ok){ $('stockLog').textContent='失败: '+r.text; return; }
  // 轮询日志
  const id=r.json.job_id;
  const iv=setInterval(async ()=>{
    const j=await apiJson('GET','/api/jobs');
    if(j.ok){
      const job=(j.json.jobs||[]).find(x=>x.id===id);
      if(job){ $('stockLog').textContent = (job.log||[]).join('\n'); if(job.status==='done'||job.status==='error') clearInterval(iv); }
    }
  },1200);
};

// ---- 预置配置（config.toml 自动加载 + 持久化）----
$('haSave').onclick = async ()=>{
  const body={ webhook_url:$('haBase').value.trim(), webhook_device:$('haDevice').value.trim() };
  const r=await apiJson('POST','/api/config', body);
  $('haResult').textContent = r.ok? '已保存到 config.toml：\n'+JSON.stringify(r.json,null,2) : ('失败: '+r.text);
  loadPreset();
};
async function loadPreset(){
  const r=await apiJson('GET','/api/config');
  if(r.ok && r.json){
    const c=r.json;
    $('haBase').value=c.webhook_url||''; $('haDevice').value=c.webhook_device||'';
    $('haEnabled').checked=!!c.webhook_enabled;
    $('ctrlBase').value=c.control_base||''; $('ctrlToken').value=c.control_token||'';
    if($('rtspUrl') && !$('rtspUrl').value) $('rtspUrl').value=c.rtsp||'';
    if($('stockPath') && !$('stockPath').value) $('stockPath').value=c.folder_dir||'';
    let info = c.control_base ? ('HA 地址：'+c.control_base)
                              : 'HA 地址：未设置（启动时自动发现）';
    if(c.discovered) info += '（本次自动发现）';
    info += c.control_token ? ' · token 已预置' : ' · 未配 token';
    $('haPresetInfo').textContent = info;
  }
}

// ---- HA 局域网自动发现 ----
$('devDiscover').onclick = async ()=>{
  const box=$('discoverBox');
  box.innerHTML='<span class="hint">正在扫描本机所在子网（8123 端口，约 1~2 秒）…</span>';
  const r = await apiJson('POST','/api/ha/discover',{});
  if(!r.ok){ box.innerHTML='<span class="bad">扫描失败：'+(r.text||'')+'</span>'; return; }
  const cands=r.json.candidates||[];
  if(!cands.length){
    box.innerHTML='<span class="hint">在子网 '+(r.json.subnet||'?')+'.x 没找到 Home Assistant。'+
      '确认 HA 已开机且端口是 8123；或展开「高级：连接设置」手填地址（填一次就记住）。</span>';
    return;
  }
  box.innerHTML = cands.map(c=>
    `<div class="row"><button class="mini" data-base="${c.base}">选用 ${c.base}</button>`+
    `<span class="hint">${c.hint||''}</span></div>`).join('');
  box.querySelectorAll('[data-base]').forEach(b=>b.onclick=async()=>{
    const base=b.dataset.base;
    box.innerHTML='<span class="hint">正在连接 '+base+' …</span>';
    const ar=await apiJson('POST','/api/ha/discover',{apply:base});
    if(ar.ok && ar.json.connected){
      box.innerHTML='<span class="ok">已选用 '+base+' 并连接成功，地址已写入 config.toml。</span>';
      loadStatus(); loadDevices(); loadPreset();
    } else {
      box.innerHTML='<span class="bad">找到 '+base+' 但连接失败：'+((ar.json&&ar.json.error)||ar.text||'')+
        '。多数情况是还没配 token：展开「高级：连接设置」填一次长期访问令牌（永久记住）。</span>';
      loadPreset();
    }
  });
};
$('ctrlSave').onclick = async ()=>{
  const body={ control_base:$('ctrlBase').value.trim(), control_token:$('ctrlToken').value.trim() };
  const r=await apiJson('POST','/api/config', body);
  if(r.ok){ loadPreset(); const c=await apiJson('POST','/api/ha/connect',{});
    $('devInfo').textContent = c.ok? '已连接（配置已保存）' : ('连接失败：'+((c.json&&c.json.error)||c.text||''));
    if(c.ok){ loadStatus(); loadDevices(); } }
  else $('devInfo').textContent='保存失败：'+r.text;
};

// ---- 摄像头：今日事件轮询 ----
async function loadLive(){
  const d=new Date(); const day=d.getFullYear()+'-'+String(d.getMonth()+1).padStart(2,'0')+'-'+String(d.getDate()).padStart(2,'0');
  const r=await apiJson('GET','/api/events?day='+day);
  if(r.ok && r.json){
    const evs=r.json.events||[];
    const st=$('stEvents'); st.textContent = evs.length;
    const last = evs.length? (evs[evs.length-1].start_hms||'') : '';
    $('stLast').textContent = last || '–';
    $('liveEvents').innerHTML = evs.length? evs.slice(-30).reverse().map(e=>
      `<div class="ev"><span class="t">${e.start_hms||e.start||''}</span>`+
      `<span class="badge">${e.zone||e.region||'-'}</span>`+
      `<span>${ (e.seconds!=null?e.seconds+'s':'') } · 峰值 ${ (e.peak!=null?e.peak.toFixed(4):'-')}</span></div>`
    ).join('') : '<span class="hint">（暂无事件）</span>';
  }
}

// ---- 摆放阶段时间线 ----
function fmtDur(s){
  if(s>=86400*2) return Math.round(s/86400)+' 天';
  if(s>=3600) return (s/3600).toFixed(1)+' 小时';
  if(s>=60) return Math.round(s/60)+' 分钟';
  return Math.round(s)+' 秒';
}
const sceneColor = i => `hsl(${(i*137+95)%360} 55% 52%)`;
async function loadTimeline(){
  const r=await apiJson('GET','/api/scenes');
  if(!r.ok || !r.json){
    $('tlBar').innerHTML='<span class="hint">暂无场景数据（先跑一次存量分析）</span>'; return;
  }
  const scenes=r.json.scenes||[];
  const st=$('stScenes'); st.textContent = scenes.length;
  if(!scenes.length){
    $('tlBar').innerHTML='<span class="hint">暂无场景数据（先跑一次存量分析）</span>';
    $('tlAxis').textContent=''; $('tlList').innerHTML='';
    return;
  }
  const total = scenes.reduce((a,s)=>a+Math.max(1,s.duration_sec),0);
  $('tlBar').innerHTML = scenes.map((s,i)=>
    `<div class="tlseg" style="flex:${Math.max(1,s.duration_sec)};background:${sceneColor(i)}" `+
    `title="${s.label} · ${s.start} → ${s.end} · ${fmtDur(s.duration_sec)}">${scenes.length<=8?s.label:''}</div>`).join('');
  $('tlAxis').innerHTML = `<span>${scenes[0].start}</span><span>${scenes[scenes.length-1].end}</span>`;
  $('tlList').innerHTML = scenes.map((s,i)=>
    `<tr><td><span class="sbadge" style="background:${sceneColor(i)}">${s.label}</span></td>`+
    `<td>${s.start}</td><td>${s.end}</td><td>${fmtDur(s.duration_sec)}</td>`+
    `<td>${s.segments}</td><td>${s.files}</td></tr>`).join('');
}
$('tlRefresh').onclick=loadTimeline;

// ---- 设备 ----
async function loadDevices(){
  const r=await apiJson('GET','/api/ha/states');
  if(!r.ok){ $('devices').innerHTML='<span class="hint">连接失败：'+(r.text||'')+'</span>'; return; }
  ENTITIES = r.json.entities||[];
  const domains=['light','switch','climate','cover','fan','lock','media_player','vacuum','script','scene'];
  const ctrl = ENTITIES.filter(e=>domains.includes(e.domain));
  if(!ctrl.length){ $('devices').innerHTML='<span class="hint">没有可控制的实体。</span>'; return; }
  $('devInfo').textContent = ENTITIES.length+' 个实体，'+ctrl.length+' 个可控';
  let html='<div class="grid">';
  for(const e of ctrl){
    html += `<div class="dev" data-eid="${e.entity_id}"><div class="name">${e.name}</div>`+
      `<div class="st"><span class="badge ${e.state==='on'?'on':''}">${e.state}</span> <span class="badge">${e.domain}</span></div>`+
      controlsHtml(e)+'</div>';
  }
  html+='</div>';
  $('devices').innerHTML=html;
  $('devices').querySelectorAll('[data-act]').forEach(b=>b.onclick=onDeviceAct);
}
function controlsHtml(e){
  const id=e.entity_id, d=e.domain;
  if(d==='light'){
    let h=`<button class="mini" data-act="on" data-eid="${id}">开</button><button class="mini" data-act="off" data-eid="${id}">关</button>`;
    if(e.brightness_pct!=null) h+=`<div class="row" style="margin:6px 0 0"><input type="range" min="0" max="100" value="${e.brightness_pct}" data-eid="${id}" class="bri" style="flex:1"></div>`;
    return h;
  }
  if(d==='switch') return `<button class="mini" data-act="on" data-eid="${id}">开</button><button class="mini" data-act="off" data-eid="${id}">关</button>`;
  if(d==='climate'){
    return `<div class="row" style="margin:4px 0"><button class="mini" data-act="cool" data-eid="${id}">制冷</button><button class="mini" data-act="heat" data-eid="${id}">制热</button><button class="mini" data-act="dry" data-eid="${id}">除湿</button><button class="mini" data-act="fan_only" data-eid="${id}">送风</button><button class="mini" data-act="auto" data-eid="${id}">自动</button></div>`+
      `<div class="row" style="margin:4px 0"><button class="mini" data-act="tminus" data-eid="${id}">−</button><span class="badge">目标 ${e.target_temperature!=null?e.target_temperature:'?'}°</span><button class="mini" data-act="tplus" data-eid="${id}">+</button><span class="badge">当前 ${e.current_temperature!=null?e.current_temperature:'?'}</span></div>`;
  }
  if(d==='cover') return `<button class="mini" data-act="open" data-eid="${id}">打开</button><button class="mini" data-act="stop" data-eid="${id}">停止</button><button class="mini" data-act="close" data-eid="${id}">关闭</button>`;
  if(d==='fan') return `<button class="mini" data-act="on" data-eid="${id}">开</button><button class="mini" data-act="off" data-eid="${id}">关</button>`;
  if(d==='lock') return `<button class="mini" data-act="unlock" data-eid="${id}">开锁</button><button class="mini" data-act="lock" data-eid="${id}">上锁</button>`;
  if(d==='media_player') return `<button class="mini" data-act="play" data-eid="${id}">播放</button><button class="mini" data-act="pause" data-eid="${id}">暂停</button><button class="mini" data-act="off" data-eid="${id}">关</button>`;
  if(d==='vacuum') return `<button class="mini" data-act="start" data-eid="${id}">开始</button><button class="mini" data-act="pause" data-eid="${id}">暂停</button><button class="mini" data-act="return" data-eid="${id}">回充</button>`;
  if(d==='script'||d==='scene') return `<button class="mini" data-act="run" data-eid="${id}">运行</button>`;
  return `<button class="mini" data-act="on" data-eid="${id}">开</button><button class="mini" data-act="off" data-eid="${id}">关</button>`;
}
async function onDeviceAct(ev){
  const b=ev.currentTarget; const eid=b.dataset.eid; const act=b.dataset.act;
  let domain=eid.split('.')[0], service=null, data=null;
  if(act==='on') service='turn_on';
  else if(act==='off') service='turn_off';
  else if(act==='open') service='open_cover';
  else if(act==='close') service='close_cover';
  else if(act==='stop') service='stop_cover';
  else if(act==='unlock') service='unlock';
  else if(act==='lock') service='lock';
  else if(act==='play') service='media_play';
  else if(act==='pause') service='media_pause';
  else if(act==='start') service='start';
  else if(act==='return') service='return_to_base';
  else if(act==='run'){ domain='homeassistant'; service='turn_on'; }
  else if(['cool','heat','dry','fan_only','auto'].includes(act)){ service='set_hvac_mode'; data={hvac_mode:act}; }
  else if(act==='tplus'||act==='tminus'){
    const e=ENTITIES.find(x=>x.entity_id===eid);
    let t=(e&&e.target_temperature!=null)?e.target_temperature:24;
    t += (act==='tplus'?1:-1);
    service='set_temperature'; data={temperature:t};
  }
  const r=await apiJson('POST','/api/ha/service',{domain,service,entity_id:eid,data});
  if(r.ok) setTimeout(loadDevices,500);
}
$('devices').addEventListener('change', async (ev)=>{
  const rng=ev.target;
  if(rng.classList && rng.classList.contains('bri')){
    const eid=rng.dataset.eid;
    await apiJson('POST','/api/ha/service',{domain:'light',service:'turn_on',entity_id:eid,data:{brightness_pct:parseInt(rng.value)}});
  }
});
$('devConnect').onclick = async ()=>{ const r=await apiJson('POST','/api/ha/connect',{}); if(r.ok){HA_OK=true; loadStatus(); loadDevices();} };
$('devRefresh').onclick = loadDevices;

// ---- HA 场景 ----
async function loadScenes(){
  if(!ENTITIES.length){ const r=await apiJson('GET','/api/ha/states'); if(r.ok) ENTITIES=r.json.entities||[]; }
  const list=ENTITIES.filter(e=>['scene','script','automation'].includes(e.domain));
  if(!list.length){ $('scenes').innerHTML='<span class="hint">未发现场景/脚本/自动化。</span>'; return; }
  $('sceneInfo').textContent = list.length+' 项';
  let html='<div class="grid">';
  for(const e of list){
    const canToggle = e.domain==='automation';
    html+=`<div class="dev"><div class="name">${e.name}</div><div class="st"><span class="badge ${e.state==='on'?'on':''}">${e.state}</span> <span class="badge">${e.domain}</span></div>`+
      `<button class="mini" data-run="${e.entity_id}">运行</button>`+
      (canToggle?`<button class="mini" data-auto="on" data-eid="${e.entity_id}">启用</button><button class="mini" data-auto="off" data-eid="${e.entity_id}">停用</button>`:'')+
      `</div>`;
  }
  html+='</div>';
  $('scenes').innerHTML=html;
  $('scenes').querySelectorAll('[data-run]').forEach(b=>b.onclick=async()=>{ await apiJson('POST','/api/ha/service',{domain:'homeassistant',service:'turn_on',entity_id:b.dataset.run}); setTimeout(loadScenes,500); });
  $('scenes').querySelectorAll('[data-auto]').forEach(b=>b.onclick=async()=>{ await apiJson('POST','/api/ha/service',{domain:'automation',service:b.dataset.auto==='on'?'turn_on':'turn_off',entity_id:b.dataset.eid}); setTimeout(loadScenes,500); });
}
$('sceneRefresh').onclick=loadScenes;

// ---- 语音 / 文字指令 ----
const QUICK=['打开客厅灯','关闭所有灯','空调调到26度','关窗帘','扫地机回充','执行回家场景','电视关掉','开锁'];
$('voiceChips').innerHTML = QUICK.map(q=>`<span class="tag">${q}</span>`).join('');
$('voiceChips').querySelectorAll('.tag').forEach(t=>t.onclick=()=>{ $('voiceText').value=t.textContent; voiceSend(); });

function cnNum(s){
  if(/^\d+(\.\d+)?$/.test(s)) return parseFloat(s);
  const m={'零':0,'一':1,'二':2,'两':2,'三':3,'四':4,'五':5,'六':6,'七':7,'八':8,'九':9};
  let total=0,sec=0,num=0;
  for(const ch of s){
    if(m[ch]!==undefined) num=m[ch];
    else if(ch==='十'){ sec+=(num||1)*10; num=0; }
    else if(ch==='百'){ sec+=(num||1)*100; num=0; }
    else if(ch==='千'){ sec+=(num||1)*1000; num=0; }
    else if(ch==='万'){ total+=(sec+num)*10000; sec=0; num=0; }
    else return null;
  }
  return total+sec+num;
}
function extractNum(text){
  const m=text.match(/(\d+(\.\d+)?|[零一二两三四五六七八九十百千]+)/);
  return m? cnNum(m[1]) : null;
}
function findEntities(domain,text){
  return ENTITIES.filter(e=>e.domain===domain && text.includes(e.name));
}
function parseCommand(text){
  const actions=[];
  const wantsOn = /(打开|开启|开灯|开一下|开起|点亮|亮)/.test(text);
  const wantsOff = /(关闭|关掉|关上|关灯|断开|熄灭|关)/.test(text);
  const on = wantsOn && !wantsOff ? true : (wantsOff && !wantsOn ? false : true);
  const push=(domain,service,entity_id,data,label)=>actions.push({domain,service,entity_id,data:data||null,label});
  // 空调
  if(text.includes('空调')){
    findEntities('climate',text).forEach(e=>{
      if(text.includes('制热')) push('climate','set_hvac_mode',e.entity_id,{hvac_mode:'heat'},'空调制热');
      else if(text.includes('制冷')) push('climate','set_hvac_mode',e.entity_id,{hvac_mode:'cool'},'空调制冷');
      else if(text.includes('除湿')) push('climate','set_hvac_mode',e.entity_id,{hvac_mode:'dry'},'空调除湿');
      else if(text.includes('送风')) push('climate','set_hvac_mode',e.entity_id,{hvac_mode:'fan_only'},'空调送风');
      else if(text.includes('自动')) push('climate','set_hvac_mode',e.entity_id,{hvac_mode:'auto'},'空调自动');
      else { const t=extractNum(text); if(t!=null) push('climate','set_temperature',e.entity_id,{temperature:t},'空调'+t+'度'); else push('climate',on?'turn_on':'turn_off',e.entity_id,null,'空调'+(on?'开':'关')); }
    });
  }
  // 窗帘
  if(text.includes('窗帘')||text.includes('卷帘')){
    findEntities('cover',text).forEach(e=>{
      const svc = wantsOff && !wantsOn ? 'close_cover' : (text.includes('停')?'stop_cover':'open_cover');
      push('cover',svc,e.entity_id,null,(svc==='open_cover'?'打开':svc==='close_cover'?'关闭':'停止')+e.name);
    });
  }
  // 锁
  if(text.includes('锁')){
    findEntities('lock',text).forEach(e=>{
      const svc = (text.includes('开')||text.includes('解'))?'unlock':'lock';
      push('lock',svc,e.entity_id,null,(svc==='unlock'?'开锁':'上锁')+e.name);
    });
  }
  // 扫地机
  if(text.includes('扫地')||text.includes('吸尘')||text.includes('机器人')){
    findEntities('vacuum',text).forEach(e=>{
      let svc='start';
      if(text.includes('暂停')) svc='pause';
      else if(text.includes('回充')||text.includes('回去')||text.includes('基站')) svc='return_to_base';
      else if(text.includes('停止')) svc='stop';
      push('vacuum',svc,e.entity_id,null,svc);
    });
  }
  // 风扇
  if(text.includes('风扇')||text.includes('电扇')){
    findEntities('fan',text).forEach(e=>push('fan',on?'turn_on':'turn_off',e.entity_id,null,(on?'开':'关')+e.name));
  }
  // 电视/音箱
  if(text.includes('电视')||text.includes('音箱')||text.includes('音响')){
    findEntities('media_player',text).forEach(e=>{
      const svc = wantsOff&&!wantsOn?'turn_off':(text.includes('暂停')?'media_pause':text.includes('播放')?'media_play':'turn_on');
      push('media_player',svc,e.entity_id,null,svc);
    });
  }
  // 场景/脚本
  if(text.includes('场景')||text.includes('脚本')){
    ENTITIES.filter(e=>(e.domain==='scene'||e.domain==='script')&&text.includes(e.name)).forEach(e=>push('homeassistant','turn_on',e.entity_id,null,'运行'+e.name));
  }
  // 灯（最后，覆盖"所有灯"）
  if(text.includes('灯')){
    const all = text.includes('所有灯')||text.includes('全部灯')||(text.includes('所有')&&text.includes('灯'));
    if(all){
      ENTITIES.filter(e=>e.domain==='light').forEach(e=>push('light',on?'turn_on':'turn_off',e.entity_id,null,(on?'开':'关')+' '+e.name));
    } else {
      findEntities('light',text).forEach(e=>{
        const data={}; const t=extractNum(text);
        if(/调暗|暗一点|小一点/.test(text)) data.brightness_step_pct=-20;
        else if(/调亮|亮一点|大一点/.test(text)) data.brightness_step_pct=20;
        else if(t!=null) data.brightness_pct=t;
        push('light', on?'turn_on':'turn_off', e.entity_id, Object.keys(data).length?data:null, (on?'开':'关')+' '+e.name);
      });
    }
  }
  return actions;
}
async function voiceSend(){
  const text=$('voiceText').value.trim();
  if(!text){ return; }
  if(!ENTITIES.length){ const r=await apiJson('GET','/api/ha/states'); if(r.ok) ENTITIES=r.json.entities||[]; }
  const actions=parseCommand(text);
  if(!actions.length){ $('voiceResult').textContent='未识别到可执行的指令。'; return; }
  let out='解析：\n'+actions.map(a=>' • '+a.label+'  ['+a.domain+'.'+a.service+' '+a.entity_id+(a.data?(' '+JSON.stringify(a.data)):'')+']').join('\n')+'\n\n执行：\n';
  for(const a of actions){
    const r=await apiJson('POST','/api/ha/service',{domain:a.domain,service:a.service,entity_id:a.entity_id,data:a.data});
    out += (r.ok?'  ✓ ':'  ✗ ')+a.label+'  '+(r.ok?('HTTP '+r.status):r.text)+'\n';
  }
  $('voiceResult').textContent=out;
  setTimeout(loadDevices,600);
}
$('voiceSend').onclick=voiceSend;
$('voiceMic').onclick=()=>{
  if(!('webkitSpeechRecognition' in window) && !('SpeechRecognition' in window)){ alert('当前浏览器不支持语音识别，请直接输入文字。'); return; }
  const SR=window.SpeechRecognition||window.webkitSpeechRecognition;
  const rec=new SR(); rec.lang='zh-CN'; rec.interimResults=false;
  rec.onresult=e=>{ $('voiceText').value=e.results[0][0].transcript; voiceSend(); };
  rec.start();
};

// ---- 回看 ----
async function loadDays(){
  const r=await apiJson('GET','/api/days');
  if(r.ok && r.json){
    const days=r.json.days||[];
    $('daySel').innerHTML='<option value="">选择日期…</option>'+days.map(d=>`<option value="${d}">${d}</option>`).join('');
  }
}
$('dayLoad').onclick=async()=>{
  const day=$('daySel').value; if(!day){ return; }
  const rep=await apiJson('GET','/api/report?day='+day);
  const frame=$('reportFrame');
  if(rep.ok){ frame.src='/api/report?day='+day; frame.hidden=false; }
  else { frame.hidden=true; }
  const ev=await apiJson('GET','/api/events?day='+day);
  const tb=$('eventsTable').querySelector('tbody');
  if(ev.ok && ev.json){ tb.innerHTML=(ev.json.events||[]).map(e=>`<tr><td>${e.start_hms||e.start||''}</td><td>${e.seconds!=null?e.seconds+'s':''}</td><td>${e.zone||e.region||'-'}</td><td>${e.peak!=null?e.peak.toFixed(4):'-'}</td></tr>`).join(''); }
  const idx=await apiJson('GET','/api/index?day='+day);
  const pre=$('indexMd');
  if(idx.ok){ pre.hidden=false; pre.textContent=idx.text; } else pre.hidden=true;
};

// ---- 初始化 ----
(async()=>{
  await loadPreset();   // 先把 config.toml 预置的所有地址填进界面
  await loadStatus();   // 若启动时已自动连接 HA，这里直接显示已连接并加载设备
  loadLive(); setInterval(loadLive,4000);
  loadTimeline();
  setInterval(loadStatus,8000);
  if(HA_OK){ loadDevices(); loadScenes(); }
})();
</script>
</body>
</html>
)XIAOCAM";

}  // namespace xc
