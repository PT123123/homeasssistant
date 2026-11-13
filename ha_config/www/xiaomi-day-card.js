/* xiaomi-day-card —— 「今日分析」自定义卡片（v1.0）
 *
 * 数据源：xiaomi_camera 集成的「今日时间线」传感器 attributes
 * （hourly_counts / hourly_active / sessions / zones / longest / peak_hour …），
 * 可选 week_entity 读「近7天趋势」画 7 天迷你柱。
 * 纯原生 JS、无依赖、按 MiHome Dark 主题配色；改完刷新浏览器即可。
 *
 * 用法：
 *   type: custom:xiaomi-day-card
 *   entity: sensor.<今日时间线>
 *   week_entity: sensor.<近7天趋势>     # 可选
 *   title: 今日活动分析                  # 可选
 */
class XiaomiDayCard extends HTMLElement {
  setConfig(config) {
    if (!config || !config.entity) {
      throw new Error('需要配置 entity（今日时间线传感器）');
    }
    this._config = config;
    this._hass = null;
  }

  set hass(hass) {
    this._hass = hass;
    this._render();
  }

  getCardSize() {
    return 6;
  }

  getGridSize() {
    return { columns: 12, rows: 8 };
  }

  static getStubConfig() {
    return { entity: '', week_entity: '' };
  }

  _esc(text) {
    return String(text).replace(/[&<>"']/g, (c) => ({
      '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;',
    }[c]));
  }

  _fmtDur(sec) {
    sec = Math.max(0, Math.round(Number(sec) || 0));
    if (sec < 60) return `${sec} 秒`;
    return `${Math.floor(sec / 60)} 分 ${String(sec % 60).padStart(2, '0')} 秒`;
  }

  _state(entityId) {
    if (!this._hass || !entityId) return null;
    return this._hass.states[entityId] || null;
  }

  _render() {
    if (!this._hass || !this._config) return;
    const st = this._state(this._config.entity);
    if (!st) {
      this.innerHTML = `
        <ha-card>
          <div class="xd-empty">
            <div class="xd-empty-icon">📷</div>
            <div>找不到「今日时间线」传感器<br>
            <span class="xd-dim">${this._esc(this._config.entity)}</span></div>
          </div>
        </ha-card>`;
      return;
    }
    const a = st.attributes || {};
    const day = a.day || '';
    const count = Number(a.count) || 0;
    const active = Number(a.active_sec) || 0;
    const peak = Number(a.peak) || 0;
    const peakHour = a.peak_hour;
    const hours = Array.isArray(a.hourly_counts) ? a.hourly_counts : [];
    const hourAct = Array.isArray(a.hourly_active) ? a.hourly_active : [];
    const sessions = Array.isArray(a.sessions) ? a.sessions : [];
    const zones = Array.isArray(a.zones) ? a.zones : [];
    const longest = a.longest || null;
    const motion = this._state('binary_sensor.xiao_mi_she_xiang_tou_livingroom_yun_dong_jian_ce');
    const moving = motion && motion.state === 'on';

    const nowHour = new Date().getHours();
    const title = this._config.title || '今日活动分析';

    // 摘要句
    let summary;
    if (!count) {
      summary = '今天还没有记录到活动，摄像头前很安静。';
    } else {
      const busy = peakHour != null
        ? `最活跃的是 <b>${String(peakHour).padStart(2, '0')}:00</b> 前后`
        : '';
      const seg = sessions.length
        ? `分 <b>${sessions.length}</b> 段`
        : '';
      summary = `今天共 <b>${count}</b> 次活动，累计 <b>${this._fmtDur(active)}</b>`
        + (seg ? `，${seg}` : '')
        + (busy ? `，${busy}` : '') + '。';
    }

    this.innerHTML = `
      <ha-card>
        <div class="xd-head">
          <div>
            <div class="xd-title">${this._esc(title)}</div>
            <div class="xd-sub">${this._esc(day)} · 24 小时活动分布</div>
          </div>
          <div class="xd-badge ${moving ? 'on' : ''}">${moving ? '● 运动中' : '○ 静止'}</div>
        </div>

        <div class="xd-summary">${summary}</div>

        <div class="xd-stats">
          <div class="xd-stat"><div class="k">事件</div><div class="v">${count}<small> 次</small></div></div>
          <div class="xd-stat"><div class="k">累计活跃</div><div class="v">${this._fmtDur(active)}</div></div>
          <div class="xd-stat"><div class="k">峰值强度</div><div class="v">${peak.toFixed(4)}</div></div>
          <div class="xd-stat"><div class="k">最长一次</div><div class="v">${longest ? this._esc(String(longest.start)) : '—'}<small>${longest ? ` · ${Number(longest.seconds) || 0}s` : ''}</small></div></div>
        </div>

        ${this._hourChart(hours, hourAct, peakHour, nowHour)}
        ${this._sessionTrack(sessions, count)}
        ${zones.length ? this._zones(zones) : ''}
        ${this._config.week_entity ? this._week(this._state(this._config.week_entity)) : ''}
      </ha-card>`;

    this._applyStyles();
  }

  _hourChart(hours, hourAct, peakHour, nowHour) {
    if (!hours.length || !hours.some((v) => v > 0)) {
      return `<div class="xd-chart-wrap xd-dim">24 小时内暂无活动</div>`;
    }
    const maxC = Math.max(...hours, 1);
    const W = 24 * 30 + 36, H = 148, base = H - 30;
    let svg = `<svg viewBox="0 0 ${W} ${H}" preserveAspectRatio="xMidYMid meet">`;
    svg += `<line x1="34" y1="${base}" x2="${W - 6}" y2="${base}" stroke="#233629"/>`;
    for (let h = 0; h < 24; h++) {
      const c = hours[h] || 0;
      const act = hourAct[h] || 0;
      const barW = 20;
      const x = 34 + h * 30;
      const bh = c ? Math.max(6, Math.round(c / maxC * (base - 40))) : 0;
      const y = base - bh;
      let fill = '#1c2b22';
      if (c) fill = h === peakHour ? '#4ade80' : '#22c55e';
      if (c && h === nowHour) fill = '#38bdf8';
      svg += `<rect x="${x}" y="${y}" width="${barW}" height="${bh}" rx="5" fill="${fill}" opacity="${c ? (h === peakHour ? 1 : 0.85) : 1}"><title>${String(h).padStart(2, '0')}:00 · ${c} 次 · ${Math.round(act)} 秒</title></rect>`;
      if (c) {
        svg += `<text x="${x + barW / 2}" y="${y - 5}" fill="${h === peakHour ? '#4ade80' : '#8ba79a'}" font-size="9" text-anchor="middle">${c}</text>`;
      }
      if (h % 6 === 0 || h === 23) {
        svg += `<text x="${x + barW / 2}" y="${base + 14}" fill="#8ba79a" font-size="10" text-anchor="middle">${String(h).padStart(2, '0')}</text>`;
      }
      if (h === nowHour) {
        svg += `<line x1="${x + 2}" y1="14" x2="${x + 2}" y2="${base}" stroke="#38bdf8" stroke-width="1" stroke-dasharray="3 3" opacity="0.7"/>`;
      }
    }
    svg += '</svg>';
    return `<div class="xd-chart-wrap">${svg}<div class="xd-legend"><span class="lg lg-g">■ 事件</span><span class="lg lg-b">■ 当前小时</span><span class="lg">悬停看每小时的次数与秒数</span></div></div>`;
  }

  _sessionTrack(sessions, count) {
    const head = `<div class="xd-sec-title">活跃段 <span class="xd-dim">间隔 &gt; 25 分钟算新段</span></div>`;
    if (!sessions.length) {
      return `${head}<div class="xd-track-empty xd-dim">今天还没有活跃段</div>`;
    }
    const toPct = (hms) => {
      const p = String(hms).split(':').map(Number);
      const sec = (p[0] * 3600 + p[1] * 60 + p[2]);
      return Math.min(100, Math.max(0, sec / 864));  // 86400 秒 / 100 = 864
    };
    let track = `<div class="xd-track">`;
    for (const s of sessions) {
      const l = toPct(s.start), w = Math.max(0.8, toPct(s.end) - l);
      track += `<div class="xd-seg" style="left:${l}%;width:${w}%"><span>${this._esc(s.start.slice(0, 5))}</span></div>`;
    }
    track += '</div>';
    const ticks = [0, 6, 12, 18, 24].map((h) =>
      `<span style="left:${h / 24 * 100}%">${String(h % 24).padStart(2, '0')}:00</span>`).join('');
    const chips = sessions.map((s) =>
      `<span class="xd-chip"><b>${this._esc(s.start.slice(0, 5))}–${this._esc(s.end.slice(0, 5))}</b> ${s.events} 次 · ${this._fmtDur(s.active_sec)}</span>`).join('');
    return `${head}${track}<div class="xd-track-ticks">${ticks}</div><div class="xd-chips">${chips}</div>`;
  }

  _zones(zones) {
    const maxA = Math.max(...zones.map((z) => z.active_sec || 0), 1);
    const rows = zones.slice(0, 6).map((z) => {
      const pct = Math.max(6, Math.round((z.active_sec || 0) / maxA * 100));
      return `<div class="xd-zone"><div class="xd-zone-name">${this._esc(z.zone)}</div>
        <div class="xd-zone-bar"><div style="width:${pct}%"></div></div>
        <div class="xd-zone-num">${z.events} 次 · ${this._fmtDur(z.active_sec)}</div></div>`;
    }).join('');
    return `<div class="xd-sec-title">区域分布</div><div class="xd-zones">${rows}</div>`;
  }

  _week(wst) {
    if (!wst) return '';
    const days = Array.isArray(wst.attributes && wst.attributes.days)
      ? wst.attributes.days : [];
    if (!days.length) return '';
    const maxC = Math.max(...days.map((d) => d.count || 0), 1);
    const names = ['一', '二', '三', '四', '五', '六', '日'];
    const bars = days.map((d) => {
      const dt = new Date(`${d.date}T12:00:00`);
      const nm = names[(dt.getDay() + 6) % 7];
      const bh = d.count ? Math.max(8, Math.round(d.count / maxC * 56)) : 4;
      const tip = `${d.date} · ${d.count} 次 · ${this._fmtDur(d.active_sec)}`;
      return `<div class="xd-wbar"><div class="bar-box"><div class="bar ${d.count ? '' : 'off'}" style="height:${bh}px" title="${this._esc(tip)}"></div></div><div class="lab">${d.count || ''}</div><div class="lab dim">${nm}</div></div>`;
    }).join('');
    const total = days.reduce((s, d) => s + (d.count || 0), 0);
    const act = days.reduce((s, d) => s + (d.active_sec || 0), 0);
    return `<div class="xd-sec-title">近 7 天 <span class="xd-dim">共 ${total} 次 · ${this._fmtDur(act)}</span></div><div class="xd-week">${bars}</div>`;
  }

  _applyStyles() {
    const style = this.querySelector('style') || document.createElement('style');
    style.textContent = `
      ha-card { background:#161f1b; border:1px solid #233629; border-radius:16px; padding:18px 20px; color:#e8f2ec; }
      .xd-head { display:flex; justify-content:space-between; align-items:flex-start; }
      .xd-title { font-size:17px; font-weight:600; letter-spacing:.2px; }
      .xd-sub { font-size:12px; color:#8ba79a; margin-top:2px; }
      .xd-badge { font-size:12px; color:#8ba79a; background:#111915; border:1px solid #233629; padding:4px 10px; border-radius:999px; white-space:nowrap; }
      .xd-badge.on { color:#4ade80; border-color:#22c55e55; background:#22c55e14; }
      .xd-summary { font-size:13.5px; color:#cfe0d7; background:#111915; border:1px solid #23362933; border-radius:10px; padding:10px 12px; margin:12px 0 14px; line-height:1.6; }
      .xd-summary b { color:#4ade80; }
      .xd-stats { display:flex; gap:10px; flex-wrap:wrap; margin-bottom:14px; }
      .xd-stat { flex:1; min-width:110px; background:#111915; border-radius:10px; padding:9px 12px; }
      .xd-stat .k { font-size:11px; color:#8ba79a; }
      .xd-stat .v { font-size:16px; margin-top:2px; color:#e8f2ec; }
      .xd-stat .v small { font-size:11px; color:#8ba79a; }
      .xd-chart-wrap { background:#111915; border:1px solid #23362955; border-radius:12px; padding:10px 8px 6px; }
      .xd-chart-wrap svg { width:100%; height:auto; display:block; }
      .xd-legend { display:flex; gap:14px; font-size:10.5px; color:#8ba79a; padding:2px 6px 6px; }
      .lg-g { color:#22c55e; } .lg-b { color:#38bdf8; }
      .xd-sec-title { font-size:13px; color:#cfe0d7; margin:16px 2px 8px; font-weight:600; }
      .xd-sec-title .xd-dim { font-weight:400; font-size:11px; }
      .xd-dim { color:#8ba79a; font-size:12px; }
      .xd-track { position:relative; height:26px; background:#111915; border:1px solid #23362955; border-radius:8px; overflow:hidden; }
      .xd-seg { position:absolute; top:4px; bottom:4px; background:linear-gradient(90deg,#22c55ecc,#38bdf8aa); border-radius:5px; min-width:14px; display:flex; align-items:center; justify-content:center; }
      .xd-seg span { font-size:9.5px; color:#06220f; font-weight:700; white-space:nowrap; overflow:hidden; }
      .xd-track-ticks { position:relative; height:16px; font-size:9.5px; color:#8ba79a66; margin-top:2px; }
      .xd-track-ticks span { position:absolute; transform:translateX(-50%); }
      .xd-track-ticks span:first-child { transform:none; }
      .xd-track-ticks span:last-child { transform:translateX(-100%); }
      .xd-chips { display:flex; flex-wrap:wrap; gap:8px; margin-top:10px; }
      .xd-chip { font-size:11.5px; color:#cfe0d7; background:#111915; border:1px solid #233629; border-radius:999px; padding:4px 10px; }
      .xd-chip b { color:#4ade80; font-weight:600; }
      .xd-track-empty { padding:14px; background:#111915; border-radius:10px; text-align:center; }
      .xd-zones { display:flex; flex-direction:column; gap:8px; }
      .xd-zone { display:flex; align-items:center; gap:10px; }
      .xd-zone-name { width:64px; font-size:12px; color:#cfe0d7; text-align:right; flex:none; }
      .xd-zone-bar { flex:1; height:12px; background:#111915; border-radius:6px; overflow:hidden; }
      .xd-zone-bar > div { height:100%; background:linear-gradient(90deg,#22c55e,#38bdf8); border-radius:6px; }
      .xd-zone-num { width:130px; font-size:11px; color:#8ba79a; text-align:left; flex:none; font-variant-numeric:tabular-nums; }
      .xd-week { display:flex; gap:10px; justify-content:space-between; background:#111915; border-radius:12px; padding:12px 10px 8px; }
      .xd-wbar { flex:1; text-align:center; }
      .bar-box { height:60px; display:flex; align-items:flex-end; justify-content:center; }
      .bar { width:55%; max-width:34px; background:linear-gradient(180deg,#4ade80,#22c55e); border-radius:5px 5px 2px 2px; min-height:4px; }
      .bar.off { background:#1c2b22; }
      .xd-wbar .lab { font-size:10.5px; color:#4ade80; margin-top:4px; min-height:12px; }
      .xd-wbar .lab.dim { color:#8ba79a; margin-top:0; }
      .xd-empty { text-align:center; padding:28px 16px; color:#8ba79a; font-size:13px; line-height:1.8; }
      .xd-empty-icon { font-size:26px; margin-bottom:6px; }
    `;
    if (!style.parentNode) this.appendChild(style);
  }
}

customElements.define('xiaomi-day-card', XiaomiDayCard);
