// 網頁版輪盤軌跡（touch-side/web/hand.js）：格式要和 APP 的 Hand.java 逐位元組相同；用模擬的手推輪盤，檢查瀏覽器每秒 60 個觸點時
// 還原得準不準、時間抖動修不修得掉、不合格的會不會擋下。
// 用法：node tests/web_hand.js <Dump.java 寫出的 h1> <要寫出給 C 端檢查的檔案>
'use strict';
const fs = require('fs'), assert = require('assert');
const H = require('../touch-side/web/hand.js');
const h1 = new Uint8Array(fs.readFileSync(process.argv[2]));

// ---- 格式
const a = H.fromBytes(h1);
assert(a && a.strokes.length === h1[3], '讀不懂 APP 寫的軌跡');
assert.deepStrictEqual(Array.from(H.toBytes(a)), Array.from(h1), '讀回後寫出和 APP 不同');
for (const f of [b => b[2] = 1, b => b[3]++, b => b[16] = 2]) { const b = h1.slice(); f(b); assert.strictEqual(H.fromBytes(b), null); }
assert.deepStrictEqual(Array.from(H.toBytes(null)), [0x48, 0x44, 2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0]);

// ---- 模擬手推（亂數固定，每次結果一樣）
let seed = 12345;
const rnd = () => { seed = (seed * 1103515245 + 12345) % 2147483648; return seed / 2147483648; };
const uni = (lo, hi) => lo + rnd() * (hi - lo), gauss = () => Math.sqrt(-2 * Math.log(1 - rnd())) * Math.cos(2 * Math.PI * rnd());
// 對數常態的速度（前快後慢）＋推過頭再拉回＋弧度，回傳 t（動作開始算起）→ [走了多少, 側向]
function motion(T) {
  const sg = uni(.22, .42), over = uni(0, .04), arc = uni(-.12, .12), mu = Math.log(T * .45);
  const cdf = z => { const t = 1 / (1 + .3275911 * Math.abs(z) / Math.SQRT2), e = 1 - (((((1.061405429 * t - 1.453152027) * t) + 1.421413741) * t - .284496736) * t + .254829592) * t * Math.exp(-z * z / 2); return z >= 0 ? (1 + e) / 2 : (1 - e) / 2; };
  return t => {
    if (t <= 0) return [0, 0];
    const k = cdf((Math.log(t) - mu) / sg) + over * Math.exp(-(((t - T * .95) / (T * .16)) ** 2));
    return [k, arc * Math.sin(Math.PI * Math.min(1, Math.max(0, k)))];
  };
}
// o：hz 取樣率、jit 時間抖動（±ms）、quiet 手指不動時不送觸點、drop 中途漏幾個觸點
function record(type, from, to, T, o) {
  const f = motion(T), s = H.dirVec(from), g = type === H.PUSH ? H.dirVec(to).map(v => v * 1.2) : H.dirVec(to), c = type === H.PUSH ? [.05, -.04] : s;
  const start = type === H.PUSH ? uni(20, 60) : uni(700, 760), sw = type === H.PUSH ? -1 : start - 180, end = start + T * 1.5 + 420;
  const pos = t => {
    if (type === H.TURN && t < 200) { const u = Math.min(1, t / 180), k = u * u * (3 - 2 * u); return [s[0] * k, s[1] * k]; }
    const [k, q] = f(t - start), ex = g[0] - c[0], ey = g[1] - c[1];
    return [c[0] + k * ex - q * ey, c[1] + k * ey + q * ex];
  };
  const dt = 1000 / o.hz, pts = [[0, ...pos(0)]];
  let last = pts[0], i = 0;
  for (let t = rnd() * dt + 1; t < end; t += dt) {
    const q = pos(t), n = [t + uni(-o.jit, o.jit), q[0] + gauss() * .002, q[1] + gauss() * .002];
    if (o.drop && t > start + T * .3 && t < start + T * .3 + o.drop) continue;
    if (o.quiet && Math.hypot(n[1] - last[1], n[2] - last[2]) < .006) continue;
    if (n[0] > last[0]) { pts.push(n); last = n; }
  }
  pts.push([end, last[1], last[2]]);
  return { type, from, to, switchMs: sw, pts, f, start, T };
}
// 還原的軌跡和真實動作差多少（輪盤行程的比例，RMS）：時間起點用最小誤差對齊，因為模型只存動作本身
function error(k, s) {
  let best = 9;
  for (let off = -20; off <= T2(k); off += 1) {
    let e = 0;
    for (let q = 1; q <= 16; q++) { const [al, sd] = k.f(off + s.ms * q / 16); e += (al - s.along[q - 1]) ** 2 + (sd - s.side[q - 1] * (k.type === H.TURN ? sideSign(k) : 1)) ** 2; }
    best = Math.min(best, Math.sqrt(e / 16));
  }
  return best;
}
const T2 = k => k.T * .6;
const sideSign = k => H.ends({ type: H.TURN, from: k.from, to: k.to })[4];
function run(T, o, n = 200) {
  let sum = 0, ok = 0, jit = 0; const why = {};
  for (let i = 0; i < n; i++) {
    const turn = i % 2, t = turn ? [[0, 90], [-45, 45], [90, 180]][i % 3] : [0, [0, 45, 90, 180, -90][i % 5]];
    const k = record(turn ? H.TURN : H.PUSH, t[0], t[1], T, o), r = H.analyze(k);
    if (!r.stroke) { why[r.problem] = (why[r.problem] || 0) + 1; continue; }
    sum += error(k, r.stroke); jit += Math.max(0, r.jitter); ok++;
  }
  return { ok: ok / n, err: sum / Math.max(1, ok), jit: jit / Math.max(1, ok), why };
}
const show = (name, r) => console.log(`網頁軌跡 ${name}：收下 ${Math.round(r.ok * 100)}%，誤差 ${(r.err * 100).toFixed(2)}%，量到的抖動 ${r.jit.toFixed(1)} ms`, Object.keys(r.why).length ? r.why : '');
const base = { hz: 60, jit: 0, quiet: true }, R = {};
for (const [name, T, o] of [
  ['60 次/秒 140 ms', 140, base], ['60 次/秒 100 ms', 100, base], ['60 次/秒 200 ms', 200, base],
  ['60 次/秒 140 ms 抖動 ±4 ms', 140, { ...base, jit: 4 }], ['120 次/秒 100 ms', 100, { ...base, hz: 120 }], ['240 次/秒 100 ms', 100, { ...base, hz: 240 }]]) {
  R[name] = run(T, o); show(name, R[name]);
}
assert(R['60 次/秒 140 ms'].ok > .97 && R['60 次/秒 140 ms'].err < .012);
assert(R['60 次/秒 200 ms'].ok > .97 && R['60 次/秒 200 ms'].err < .012);
assert(R['60 次/秒 100 ms'].ok > .6 && R['60 次/秒 100 ms'].err < .02);
assert(R['120 次/秒 100 ms'].ok > .97 && R['120 次/秒 100 ms'].err < .012);
const j = R['60 次/秒 140 ms 抖動 ±4 ms'];
assert(j.ok > .95 && j.err < .015 && j.jit > 1.5 && j.jit < 3.5, '時間抖動沒有修掉');

// ---- 不合格的要擋下
const prob = (T, o, type = H.PUSH, change) => { const k = record(type, 0, 90, T, o); if (change) change(k); return H.analyze(k).problem || ''; };
assert(/觸點|太快/.test(prob(35, base)), '太快要擋下');
for (const T of [140, 200]) for (const drop of [40, 60, 75, 100]) {   // 中途卡住：幾乎都要擋下，漏掉的誤差也不能大
  let pass = 0, worst = 0, said = 0;
  for (let i = 0; i < 400; i++) {
    const k = record(H.PUSH, 0, [0, 45, 90, 180][i % 4], T, { ...base, drop }), r = H.analyze(k);
    if (r.stroke) { pass++; worst = Math.max(worst, error(k, r.stroke)); } else if (/卡/.test(r.problem)) said++;
  }
  assert(pass <= 8 && worst < .08 && said > 0, `中途卡住 ${drop} ms 要擋下：${T} ms 的推出收下 ${pass}/400，最差誤差 ${(worst * 100).toFixed(1)}%`);
}
assert(/方向/.test(prob(140, base, H.PUSH, k => k.to = 0)));
assert(/中心/.test(prob(140, base, H.PUSH, k => k.pts.forEach(q => q[1] += .8))));
assert(/按住/.test(prob(140, base, H.PUSH, k => { k.pts = k.pts.filter(q => q[0] < k.start + 230); })));
assert(/第一個/.test(prob(140, base, H.TURN, k => k.switchMs = -1)));
assert(H.analyze({ type: 0, from: 0, to: 0, switchMs: -1, pts: [[0, 0, 0], [5, 0, 0]] }).problem);

// ---- 完整錄一輪，組成模型，寫出去給 C 端讀
for (let i = 0; i < 200; i++) {
  const p = H.plan();
  assert(p.length === 30 && p.filter(t => t[0] === H.PUSH).length === 15 && p.every((t, i) => !i || t[0] === H.TURN || t[2] !== p[i - 1][2]));
  assert(new Set(p.slice(0, 15).map(t => t[2])).size === 8 && p.slice(15).every(t => t[0] === H.TURN));
}
const results = H.plan().map(t => { let r; do r = H.analyze(record(t[0], t[1], t[2], uni(120, 180), base)); while (!r.stroke); return r; });
const m = H.build(results, 110);
assert(m.strokes.length === 30 && m.pushMs === 110 && m.turnMs === 86 && m.id >>> 16 === H.WEB_TAG);
assert(m.strokes.slice(0, 15).every(s => s.type === H.PUSH && Math.abs(s.dist - 1.2) < .12) && m.strokes.slice(15).every(s => s.type === H.TURN));
assert.deepStrictEqual(Array.from(H.toBytes(m)), Array.from(H.toBytes(H.fromBytes(H.toBytes(m)))));
const back = H.setPaths(H.fromBytes(H.toBytes(m)), H.paths(m));
assert.deepStrictEqual(back.strokes.map(s => [s.from, s.to]), m.strokes.map(s => [s.from, s.to]));
assert(back.strokes.every((s, i) => s.type === H.TURN || Math.abs(s.dir - m.strokes[i].dir) < .01));
H.setPaths(back, '亂寫'); assert(back.strokes.every(s => s.type === H.TURN ? s.from !== s.to : s.dir >= 0));
for (const s of m.strokes) { const e = H.ends(s), q = H.play(s, s, 0, e, 1); assert(Math.hypot(q[0] - e[2], q[1] - e[3]) < 1e-6); }
assert(H.newId(m.id) !== m.id);
fs.writeFileSync(process.argv[3], H.toBytes(m));
console.log('網頁輪盤軌跡格式與 APP 一致，60 次/秒的觸點還原合格');
