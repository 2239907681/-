// 网页版的轮盘轨迹：触点校正、分析、存档格式。判定规则和格式与 android-app 的 Hand.java 一致，格式见 common/mapper/hand.h；
// 改格式时三处一起改，再跑 tests/run.sh。
//
// 和 APP 的差别：浏览器通常每帧只给一个触点（约每秒 60 个），快推时一次只有 5–6 个，所以这里多做两件事
//   1. clean()：萤幕是等间隔取样的，把触点时间的抖动修掉（时间不准比触点少更伤，模拟见 tests/web_hand.js）
//   2. spline()：触点之间用三次样条补（加速度连续），不用直线
//
// 座标：轮盘中心为原点、轮盘半径为 1，x 向右、y 向下。角度 0 = 正上方，顺时针为正。时间是从按下算起的 ms。
(function (root) {
  'use strict';
  const POINTS = 16, MAX = 32, HEADER = 16, STROKE = 35, PUSH = 0, TURN = 1;
  const N_PUSH = 15;
  const TURNS = [[0, 45], [0, -45], [45, 0], [-45, 0], [0, 90], [0, -90], [90, 0], [-90, 0], [-45, 45], [45, -45],
    [0, 135], [0, -135], [90, 180], [-90, -180], [180, 135]];
  const PUSH_MS = 90, TURN_MS = 70, SPEED_MIN = 50, SPEED_MAX = 250;
  const HOLD_MIN_MS = 250, MIN_MS = 40, MAX_MS = 1000;
  const MIN_SAMPLES = 5;                               // 推的过程至少要有几个触点
  const GAP_MS = 45;                                   // 推的过程中触点中断超过这么久、又走了一大段 = 手机卡了一下，这次不算
  // 网页录的轨迹，编号高 16 位固定是 'WE'：APP 看到就知道不是自己旧的那份，不会自动盖掉（UsbLink.java）
  const WEB_TAG = 0x5745;

  const clamp = (v, lo, hi) => Math.max(lo, Math.min(hi, v));
  const dirVec = deg => [Math.sin(deg * Math.PI / 180), -Math.cos(deg * Math.PI / 180)];
  const angle = (v, w) => Math.abs(Math.atan2(v[0] * w[1] - v[1] * w[0], v[0] * w[0] + v[1] * w[1])) * 180 / Math.PI;
  function median(v) {
    if (!v.length) return 0;
    const s = [...v].sort((a, b) => a - b), n = s.length;
    return n % 2 ? s[n >> 1] : (s[(n >> 1) - 1] + s[n >> 1]) / 2;
  }

  // ------------------------------------------------------------ 触点校正

  // pts：[[t, x, y], …]，第一个是按下、最后一个是放开。回传 { pts, real, period, jitter }：
  // pts 补好、校正好的触点；real 真正收到的触点时间；period 取样间隔 ms；jitter 时间抖动（校正掉的量，RMS ms，-1 = 看不出规律）
  function clean(raw) {
    const p = [];
    for (const q of raw) if (!p.length || q[0] > p[p.length - 1][0]) p.push(q.slice()); else if (q === raw[raw.length - 1]) p[p.length - 1] = [p[p.length - 1][0], q[1], q[2]];
    const n = p.length, step = i => Math.hypot(p[i][1] - p[i - 1][1], p[i][2] - p[i - 1][2]);
    // 取样间隔：手指停著（浏览器不送触点）或手机卡住只会让间隔变长，所以从偏短的那端找，再取附近的平均
    const dts = [];
    for (let i = 2; i < n - 1; i++) dts.push(p[i][0] - p[i - 1][0]);
    dts.sort((a, b) => a - b);
    let period = 1000 / 60, jitter = -1;
    if (dts.length >= 3) {
      period = dts[Math.floor(dts.length * .3)];
      for (let i = 0; i < 2; i++) { const near = dts.filter(d => d > period * .6 && d < period * 1.5); period = near.reduce((a, b) => a + b, 0) / near.length; }
      // 按下和放开是当下就送来的，不在取样格子上，所以只校正中间的
      let sum = 0, cnt = 0;
      for (let a = 1; a < n - 1;) {
        const k = [0];
        let b = a;
        while (b + 1 < n - 1 && p[b + 1][0] - p[b][0] < period * 10) { k.push(k[k.length - 1] + Math.max(1, Math.round((p[b + 1][0] - p[b][0]) / period))); b++; }
        const c = k.length;
        if (c >= 5) {                                  // 最小平方找等间隔的格子
          let sk = 0, st = 0, skk = 0, skt = 0;
          for (let i = 0; i < c; i++) { const t = p[a + i][0]; sk += k[i]; st += t; skk += k[i] * k[i]; skt += k[i] * t; }
          const s = (c * skt - sk * st) / (c * skk - sk * sk), o = (st - s * sk) / c;
          let e = 0;
          for (let i = 0; i < c; i++) e += (o + s * k[i] - p[a + i][0]) ** 2;
          const rms = Math.sqrt(e / c);
          sum += e; cnt += c;
          if (rms < period * .35) for (let i = 0; i < c; i++) p[a + i][0] = o + s * k[i];   // 差太多表示不是等间隔，照原样
        }
        a = b + 1;
      }
      if (cnt) jitter = Math.sqrt(sum / cnt);
      for (let i = 1; i < n; i++) if (p[i][0] <= p[i - 1][0]) p[i][0] = p[i - 1][0] + .5;
    }
    // 手指停著时浏览器不送触点：补上停住的点，否则样条会在空白处晃。
    // 例外是手机卡住：空档里走了一大段，而且空档前还在快速移动、或空档后的第一步大得不像起步，留给 analyze 挡下
    const pace = i => i < 1 ? 0 : step(i) / Math.max(1, (p[i][0] - p[i - 1][0]) / period);
    const out = [p[0]], real = [p[0][0]];
    for (let i = 1; i < n; i++) {
      const a = p[i - 1], b = p[i], d = step(i);
      const stuck = d > .1 && (pace(i - 1) > .08 || i + 1 >= n || d > step(i + 1) * 1.6 + .03);
      if (b[0] - a[0] > period * 1.6 && !stuck)
        for (let t = a[0] + period; t < b[0] - period * .6; t += period) out.push([t, a[1], a[2]]);
      out.push(b); real.push(b[0]);
    }
    return { pts: out, real, period, jitter };
  }

  // 起点静止、终点自然的三次样条，穿过每个触点。回传 t → [x, y]
  function spline(p) {
    const n = p.length;
    if (n < 3) return t => { const i = n > 1 && t >= p[1][0] ? 1 : 0; return [p[i][1], p[i][2]]; };
    const h = [], M = [null, new Float64Array(n), new Float64Array(n)];
    for (let i = 0; i < n - 1; i++) h.push(p[i + 1][0] - p[i][0]);
    for (const c of [1, 2]) {
      const diag = new Float64Array(n), d = new Float64Array(n), up = new Float64Array(n), low = new Float64Array(n);
      diag[0] = 2 * h[0]; up[0] = h[0]; d[0] = 6 * (p[1][c] - p[0][c]) / h[0]; diag[n - 1] = 1;
      for (let i = 1; i < n - 1; i++) {
        low[i] = h[i - 1]; diag[i] = 2 * (h[i - 1] + h[i]); up[i] = h[i];
        d[i] = 6 * ((p[i + 1][c] - p[i][c]) / h[i] - (p[i][c] - p[i - 1][c]) / h[i - 1]);
      }
      for (let i = 1; i < n; i++) { const w = low[i] / diag[i - 1]; diag[i] -= w * up[i - 1]; d[i] -= w * d[i - 1]; }
      M[c][n - 1] = d[n - 1] / diag[n - 1];
      for (let i = n - 2; i >= 0; i--) M[c][i] = (d[i] - up[i] * M[c][i + 1]) / diag[i];
    }
    return t => {
      if (t <= p[0][0]) return [p[0][1], p[0][2]];
      if (t >= p[n - 1][0]) return [p[n - 1][1], p[n - 1][2]];
      let lo = 0, hi = n - 1;
      while (hi - lo > 1) { const m = (lo + hi) >> 1; if (p[m][0] <= t) lo = m; else hi = m; }
      const a = (p[hi][0] - t) / h[lo], b = 1 - a, q = h[lo] * h[lo] / 6;
      const f = c => a * p[lo][c] + b * p[hi][c] + ((a ** 3 - a) * M[c][lo] + (b ** 3 - b) * M[c][hi]) * q;
      return [f(1), f(2)];
    };
  }

  // ------------------------------------------------------------ 分析一次采样

  // take：{ type, from, to, switchMs（转向时圆点移动的时间，推出 -1）, pts }
  // 回传 { stroke, driftR, driftMs, period, jitter, samples }，不合格时 { problem }
  function analyze(k) {
    const bad = problem => ({ problem });
    if (k.pts.length < 4) return bad('太快了，从中心推出去，按住一下再放开');
    const c = clean(k.pts), pts = c.pts, at = spline(pts), release = pts[pts.length - 1][0];
    const mean = (a, b) => {
      let x = 0, y = 0, n = 0;
      for (const q of pts) if (q[0] >= a && q[0] <= b) { x += q[1]; y += q[2]; n++; }
      return n ? [x / n, y / n] : at((a + b) / 2);
    };
    const pEnd = mean(release - 150, release);
    let pStart, t0;
    if (k.type === PUSH) {
      pStart = [pts[0][1], pts[0][2]]; t0 = pts[0][0];
      if (Math.hypot(...pStart) > .6) return bad('从轮盘中心附近开始推');
    } else {
      if (k.switchMs < 0 || k.switchMs > release) return bad('先推到第一个圆点，等它移动后再滑过去');
      pStart = mean(k.switchMs - 150, k.switchMs); t0 = k.switchMs;
      if (Math.hypot(...pStart) < .6 || angle(pStart, dirVec(k.from)) > 30) return bad('第一个方向要推到底再等圆点移动');
    }
    const ex = pEnd[0] - pStart[0], ey = pEnd[1] - pStart[1], d = Math.hypot(ex, ey);
    if (k.type === PUSH && d < .6) return bad('要推到轮盘边缘');
    if (k.type === TURN && d < .3) return bad('要滑到新的圆点');
    if (angle(pEnd, dirVec(k.to)) > 30) return bad('方向偏了，朝发光的圆点推');
    // 找开始和结束：和 Hand.java 相同（每 4 ms 一格，从最快处往两边找速度掉到 3% 的地方）
    const m = Math.floor((release - t0) / 4) + 1;
    if (m < 6) return bad('太快了，从中心推出去，按住一下再放开');
    const g = [], raw = [0], v = [0];
    for (let i = 0; i < m; i++) g.push(at(t0 + i * 4));
    for (let i = 1; i < m; i++) raw.push(Math.hypot(g[i][0] - g[i - 1][0], g[i][1] - g[i - 1][1]));
    let top = 0;
    for (let i = 1; i < m; i++) { v.push((raw[i - 1] + raw[i] + raw[Math.min(m - 1, i + 1)]) / 3); if (v[i] > v[top]) top = i; }
    if (v[top] <= 0) return bad('没有推动，再来一次');
    const slow = v[top] * .03;
    let a0 = top, settled = top;
    while (a0 > 0 && v[a0] > slow) a0--;
    while (settled < m - 1 && Math.hypot(g[settled][0] - pEnd[0], g[settled][1] - pEnd[1]) > .06 * d) settled++;
    let a1 = settled;
    while (a1 < m - 1 && v[a1] > slow) a1++;
    const tStart = t0 + a0 * 4, tEnd = t0 + a1 * 4, ms = tEnd - tStart;
    if (release - tEnd < HOLD_MIN_MS) return bad('推到底后按住一下再放开');
    if (ms < MIN_MS) return bad('太快了，照平常玩游戏的速度推');
    if (ms > MAX_MS) return bad('推得太慢，照平常玩游戏的速度推');
    const inside = c.real.filter(t => t > tStart - c.period * .5 && t < tEnd + c.period * .5);
    if (inside.length < MIN_SAMPLES) return bad(`太快了，只抓到 ${inside.length} 个触点，稍微慢一点再推一次`);
    for (let i = 1; i < pts.length; i++) {
      if (pts[i][0] <= tStart || pts[i - 1][0] >= tEnd) continue;
      const gap = pts[i][0] - pts[i - 1][0], far = Math.hypot(pts[i][1] - pts[i - 1][1], pts[i][2] - pts[i - 1][2]) / d;
      // 触点太少时 period 会被空档本身拉大，所以一个空档走掉四成以上的路，不管 period 多少都不算
      if (gap > GAP_MS && (far > .4 || far > .1 && gap > c.period * 2.6)) return bad('手机刚才卡了一下，再推一次');
    }

    const s = { type: k.type, ms: Math.round(ms), dist: d, dir: Math.atan2(ex, -ey), from: 0, to: 0, along: [], side: [] };
    if (k.type === TURN) { s.from = k.from; s.to = k.to; }
    const sign = k.type === TURN && -ey * (pStart[0] + pEnd[0]) + ex * (pStart[1] + pEnd[1]) < 0 ? -1 : 1;   // 转向：远离中心为正
    for (let q = 1; q <= POINTS; q++) {
      const a = at(tStart + ms * q / POINTS), px = a[0] - pStart[0], py = a[1] - pStart[1];
      s.along.push((px * ex + py * ey) / (d * d));
      s.side.push(sign * (px * -ey + py * ex) / (d * d));
    }
    s.along[POINTS - 1] = 1; s.side[POINTS - 1] = 0;
    const r = { stroke: s, driftR: -1, driftMs: -1, period: c.period, jitter: c.jitter, samples: inside.length };
    if (k.type === PUSH) drift(mean, tEnd + 80, release - 40, r);
    return r;
  }

  // 按住那段的漂移：和 Hand.java 的 drift 相同
  function drift(mean, from, to, r) {
    if (to - from < 120) return;
    const q = [];
    for (let t = from; t <= to; t += 10) q.push(mean(t - 15, t + 15));
    const mx = q.reduce((a, b) => a + b[0], 0) / q.length, my = q.reduce((a, b) => a + b[1], 0) / q.length;
    let v = 0, path = 0;
    q.forEach((a, i) => { v += (a[0] - mx) ** 2 + (a[1] - my) ** 2; if (i) path += Math.hypot(a[0] - q[i - 1][0], a[1] - q[i - 1][1]); });
    r.driftR = Math.sqrt(v / q.length) * 1.41;
    const segs = r.driftR > 1e-4 ? path / (.9 * r.driftR) : 0;
    r.driftMs = segs >= .5 ? (to - from) / segs : 3000;
  }

  // ------------------------------------------------------------ 模型和格式

  function newId(old) { let id; do id = (WEB_TAG << 16 | Math.random() * 65536) >>> 0; while (id === old); return id; }
  function speed(h, push) { h.pushMs = clamp(Math.round(push), SPEED_MIN, SPEED_MAX); h.turnMs = Math.max(20, Math.round(h.pushMs * .78)); }

  function build(results, pushMs) {
    const ok = results.filter(r => r.stroke), dr = ok.filter(r => r.driftR >= 0);
    const h = { id: newId(0), driftR: Math.min(.04, median(dr.map(r => r.driftR))), driftMs: dr.length ? clamp(Math.round(median(dr.map(r => r.driftMs))), 80, 3000) : 0,
      pushMs: PUSH_MS, turnMs: TURN_MS, strokes: ok.map(r => r.stroke) };
    if (h.driftR < .002) h.driftR = 0;                 // 小于约 0.3 px：当作不动
    if (pushMs) speed(h, pushMs);
    h.strokes.sort((a, b) => a.type - b.type);
    const q = fromBytes(toBytes(h));                   // 量化成板子收到的样子，画面看到的就是板子会播的
    h.strokes.forEach((s, i) => { const o = q.strokes[i]; o.dir = s.dir; o.from = s.from; o.to = s.to; });
    return q;
  }

  function toBytes(h) {
    const list = h ? [...h.strokes].sort((a, b) => a.type - b.type).slice(0, MAX) : [], b = new Uint8Array(HEADER + list.length * STROKE);
    const u16 = (o, v) => { b[o] = v; b[o + 1] = v >> 8; };
    b[0] = 0x48; b[1] = 0x44; b[2] = 2; b[3] = list.length;
    if (!h) return b;                                  // 清除：n = 0
    for (let i = 0; i < 4; i++) b[4 + i] = h.id >>> 8 * i;
    u16(8, clamp(Math.round(h.driftR * 10000), 0, 1000)); u16(10, h.driftMs ? clamp(h.driftMs, 40, 5000) : 0);
    u16(12, h.pushMs ? clamp(h.pushMs, 30, 1000) : 0); u16(14, h.turnMs ? clamp(h.turnMs, 20, 1000) : 0);
    list.forEach((s, i) => {
      const o = HEADER + i * STROKE;
      b[o] = s.type; b[o + 1] = clamp(Math.round(s.ms / 4), 5, 255); b[o + 2] = clamp(Math.round(s.dist * 100), 10, 255);
      for (let k = 0; k < POINTS; k++) { b[o + 3 + k] = clamp(Math.round(s.along[k] * 200), 0, 255); b[o + 3 + POINTS + k] = clamp(Math.round(s.side[k] * 400), -127, 127); }
    });
    return b;
  }

  function fromBytes(b) {                              // 不合法或没有轨迹时回传 null
    if (!b || b.length < HEADER || b[0] !== 0x48 || b[1] !== 0x44 || b[2] !== 2) return null;
    const n = b[3], u16 = o => b[o] | b[o + 1] << 8;
    if (!n || n > MAX || b.length !== HEADER + n * STROKE) return null;
    const h = { id: (b[4] | b[5] << 8 | b[6] << 16 | b[7] << 24) >>> 0, driftR: u16(8) / 10000, driftMs: u16(10), pushMs: u16(12), turnMs: u16(14), strokes: [] };
    for (let i = 0; i < n; i++) {
      const o = HEADER + i * STROKE, s = { type: b[o], ms: b[o + 1] * 4, dist: b[o + 2] / 100, dir: NaN, from: 0, to: 0, along: [], side: [] };
      if (s.type > TURN) return null;
      for (let k = 0; k < POINTS; k++) { s.along.push(b[o + 3 + k] / 200); s.side.push((b[o + 3 + POINTS + k] << 24 >> 24) / 400); }
      h.strokes.push(s);
    }
    return h;
  }

  // 每条的方向只用来画图，不在板子的格式里，另存在浏览器：推出「45」、转向「0:90」。对不上时用猜的（和 Hand.java 相同）
  const paths = h => h.strokes.map(s => s.type === PUSH ? '' + Math.round(s.dir * 180 / Math.PI) : s.from + ':' + s.to).join(',');
  function setPaths(h, v) {
    const a = v ? v.split(',') : [];
    const fit = a.length === h.strokes.length && a.every((x, i) => (h.strokes[i].type === PUSH ? /^-?\d+$/ : /^-?\d+:-?\d+$/).test(x));
    if (fit) { h.strokes.forEach((s, i) => { if (s.type === PUSH) s.dir = +a[i] * Math.PI / 180; else [s.from, s.to] = a[i].split(':').map(Number); }); return h; }
    const used = new Set();
    let n = 0;
    for (const s of h.strokes) {
      if (s.type === PUSH) { s.dir = n++ % 8 * 45 * Math.PI / 180; continue; }
      let best = -1, bd = 0;
      TURNS.forEach(([f, t], i) => { const d = Math.abs(2 * Math.sin(Math.abs(t - f) / 2 * Math.PI / 180) - s.dist) + (used.has(i) ? 1 : 0); if (best < 0 || d < bd) { best = i; bd = d; } });
      used.add(best); [s.from, s.to] = TURNS[best];
    }
    return h;
  }

  // ------------------------------------------------------------ 画图和试播

  // 起点、终点、侧向正负（轮盘半径为 1）
  function ends(s) {
    if (s.type === PUSH) { const r = clamp(s.dist, 1, 1.6); return [0, 0, Math.sin(s.dir) * r, -Math.cos(s.dir) * r, 1]; }
    const f = dirVec(s.from), g = dirVec(s.to);
    return [...f, ...g, -(g[1] - f[1]) * (f[0] + g[0]) + (g[0] - f[0]) * (f[1] + g[1]) >= 0 ? 1 : -1];
  }
  const lerp = (v, u) => { const f = clamp(u, 0, 1) * POINTS, i = Math.min(POINTS - 1, Math.floor(f)), a = i ? v[i - 1] : 0; return a + (v[i] - a) * (f - i); };
  // 和 B 一样：两条 a、b 按比例 w 混合，从 e 的起点走到终点，时间 u（0..1）的位置
  function play(a, b, w, e, u) {
    const al = lerp(a.along, u) * (1 - w) + lerp(b.along, u) * w, sd = (lerp(a.side, u) * (1 - w) + lerp(b.side, u) * w) * e[4];
    const ex = e[2] - e[0], ey = e[3] - e[1];
    return [e[0] + al * ex - sd * ey, e[1] + al * ey + sd * ex];
  }
  const bow = s => s.side.reduce((a, b) => Math.abs(b) > Math.abs(a) ? b : a, 0);

  // 采样顺序：推出 15 次（8 个方向各一次，再随机 7 个，同方向不连续），再 15 次转向，都打乱
  function plan() {
    const mix = a => { for (let i = a.length - 1; i > 0; i--) { const j = Math.floor(Math.random() * (i + 1)); [a[i], a[j]] = [a[j], a[i]]; } return a; };
    const all = [0, 45, 90, 135, 180, 225, 270, 315], dirs = all.concat(mix([...all]).slice(0, N_PUSH - 8));
    do mix(dirs); while (dirs.some((d, i) => i && d === dirs[i - 1]));
    return dirs.map(d => [PUSH, 0, d > 180 ? d - 360 : d]).concat(mix(TURNS.map(t => [TURN, ...t])));
  }

  const api = { PUSH, TURN, N_PUSH, TOTAL: N_PUSH + TURNS.length, SPEED_MIN, SPEED_MAX, PUSH_MS, WEB_TAG, dirVec, clean, spline, analyze, build, speed, newId, toBytes, fromBytes, paths, setPaths, ends, play, bow, plan };
  if (typeof module !== 'undefined') module.exports = api; else root.Hand = api;
})(this);
