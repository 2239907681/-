package com.diy.keymapper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 轮盘手势模型：采样页录的推出、转向轨迹，分析后送给 S3-B，B 每次推轮盘时挑两条混合播放。
 * 格式和播放方式见 common/mapper/hand.h、mapper.c。这个类别不用 Android 的东西，电脑上可以测试。
 *
 * 座标：轮盘中心为原点、轮盘半径为 1，x 向右、y 向下（和画面相同）。角度 0 = 正上方，顺时针为正。
 */
final class Hand {
    static final int POINTS = 16, MAX = 32, HEADER = 16, STROKE = 35;
    static final int PUSH = 0, TURN = 1;
    /** 采样计划：推出 15 次（8 个方向各一次，再随机挑 7 个方向各一次），再加 15 次转向（从 → 到，度）。 */
    static final int N_PUSH = 15;
    /** 转向：45°、90°、135°，左右都有，起点也不只正前方（WA → W、W → WD、A → W…）。 */
    static final int[][] TURNS = {
            {0, 45}, {0, -45}, {45, 0}, {-45, 0},
            {0, 90}, {0, -90}, {90, 0}, {-90, 0}, {-45, 45}, {45, -45},
            {0, 135}, {0, -135}, {90, 180}, {-90, -180}, {180, 135}};
    static final int TOTAL = N_PUSH + TURNS.length;

    static final class Stroke {
        int type, ms;
        float dist;                                   // 录的时候的行程（轮盘半径为 1）
        final float[] along = new float[POINTS], side = new float[POINTS];
        float dir;                                    // 推的方向（弧度），只用来画图，不送给板子
        int from, to;                                 // 转向的起讫（度），只用来画图；相同 = 不知道

        /** 画图用的起点、终点和侧向正负：{fx, fy, gx, gy, side}，轮盘半径为 1。推出圈外的照实际距离。 */
        float[] ends() {
            if (type == PUSH) {
                float reach = Math.max(1, Math.min(1.6f, dist));
                return new float[]{0, 0, (float) Math.sin(dir) * reach, (float) -Math.cos(dir) * reach, 1};
            }
            float[] f = dirVec(from), g = dirVec(to);
            return new float[]{f[0], f[1], g[0], g[1], (-(g[1] - f[1]) * (f[0] + g[0]) + (g[0] - f[0]) * (f[1] + g[1])) >= 0 ? 1 : -1};
        }

        void copyPath(Stroke o) { dir = o.dir; from = o.from; to = o.to; }

        /** 时间 u（0..1）时的 along／side，和 mapper.c 的 hand_at 相同（线性内插，起点 0）。 */
        float at(float[] v, float u) {
            float f = Math.max(0, Math.min(1, u)) * POINTS;
            int i = Math.min(POINTS - 1, (int) f);
            float a0 = i > 0 ? v[i - 1] : 0;
            return a0 + (v[i] - a0) * (f - i);
        }
        /** 最大侧向偏离（相对行程，有号，取绝对值最大的那个）。 */
        float bow() { float b = 0; for (float s : side) if (Math.abs(s) > Math.abs(b)) b = s; return b; }
        /** 速度最快的时刻（0..1）。 */
        float peak() {
            float best = -1; int at = 0;
            for (int k = 0; k < POINTS; k++) { float v = along[k] - (k > 0 ? along[k - 1] : 0); if (v > best) { best = v; at = k; } }
            return (at + .5f) / POINTS;
        }
    }

    final List<Stroke> strokes = new ArrayList<>();
    float driftR;                                     // 按住时漂移的半径（轮盘半径为 1）
    int driftMs;                                      // 漂移一段的平均时间
    /** 播放时推出、转向的时间（ms）：板子把录到的中位数换成这个，每条之间的快慢差别保留。0 = 照录的速度。 */
    int pushMs = PUSH_MS, turnMs = TURN_MS;
    static final int PUSH_MS = 90, TURN_MS = 70, SPEED_MIN = 50, SPEED_MAX = 250;
    int id;

    /** 一个滑杆调推出时间，转向跟著变（转向约推出的 0.78 倍，和内建轮盘的比例相同）。 */
    void speed(int push) { pushMs = Math.max(SPEED_MIN, Math.min(SPEED_MAX, push)); turnMs = Math.max(20, Math.round(pushMs * .78f)); }

    int count(int type) { int n = 0; for (Stroke s : strokes) if (s.type == type) n++; return n; }

    // ------------------------------------------------------------ 格式

    byte[] toBytes() {
        int n = Math.min(MAX, strokes.size());
        byte[] b = new byte[HEADER + n * STROKE];
        b[0] = 'H'; b[1] = 'D'; b[2] = 2; b[3] = (byte) n;
        for (int i = 0; i < 4; i++) b[4 + i] = (byte) (id >> (8 * i));
        int dr = clamp(Math.round(driftR * 10000), 0, 1000), dm = driftMs == 0 ? 0 : clamp(driftMs, 40, 5000);
        b[8] = (byte) dr; b[9] = (byte) (dr >> 8); b[10] = (byte) dm; b[11] = (byte) (dm >> 8);
        int pm = pushMs == 0 ? 0 : clamp(pushMs, 30, 1000), tm = turnMs == 0 ? 0 : clamp(turnMs, 20, 1000);
        b[12] = (byte) pm; b[13] = (byte) (pm >> 8); b[14] = (byte) tm; b[15] = (byte) (tm >> 8);
        List<Stroke> sorted = new ArrayList<>(strokes.subList(0, n));
        sorted.sort((x, y) -> x.type - y.type);       // 推出在前
        for (int i = 0; i < n; i++) {
            Stroke s = sorted.get(i);
            int o = HEADER + i * STROKE;
            b[o] = (byte) s.type;
            b[o + 1] = (byte) clamp(Math.round(s.ms / 4f), 5, 255);
            b[o + 2] = (byte) clamp(Math.round(s.dist * 100), 10, 255);
            for (int k = 0; k < POINTS; k++) {
                b[o + 3 + k] = (byte) clamp(Math.round(s.along[k] * 200), 0, 255);
                b[o + 3 + POINTS + k] = (byte) clamp(Math.round(s.side[k] * 400), -127, 127);
            }
        }
        return b;
    }

    /** 读回 toBytes 的内容（APP 的存档）。不合法时回传 null。 */
    static Hand fromBytes(byte[] b) {
        if (b == null || b.length < HEADER || b[0] != 'H' || b[1] != 'D' || b[2] != 2) return null;
        int n = b[3] & 255;
        if (n > MAX || b.length != HEADER + n * STROKE) return null;
        Hand h = new Hand();
        h.id = (b[4] & 255) | (b[5] & 255) << 8 | (b[6] & 255) << 16 | (b[7] & 255) << 24;
        h.driftR = ((b[8] & 255) | (b[9] & 255) << 8) / 10000f;
        h.driftMs = (b[10] & 255) | (b[11] & 255) << 8;
        h.pushMs = (b[12] & 255) | (b[13] & 255) << 8;
        h.turnMs = (b[14] & 255) | (b[15] & 255) << 8;
        for (int i = 0; i < n; i++) {
            int o = HEADER + i * STROKE;
            Stroke s = new Stroke();
            s.type = b[o] & 255;
            if (s.type > TURN) return null;
            s.ms = (b[o + 1] & 255) * 4;
            s.dist = (b[o + 2] & 255) / 100f;
            for (int k = 0; k < POINTS; k++) { s.along[k] = (b[o + 3 + k] & 255) / 200f; s.side[k] = b[o + 3 + POINTS + k] / 400f; }
            s.dir = Float.NaN;
            h.strokes.add(s);
        }
        return h;
    }

    /** 送给板子前把数值量化成板子收到的样子，画面上看到的就是板子会播的。 */
    Hand quantized() {
        Hand q = fromBytes(toBytes());
        List<Stroke> mine = new ArrayList<>(strokes);
        mine.sort((x, y) -> x.type - y.type);
        for (int i = 0; i < q.strokes.size(); i++) q.strokes.get(i).copyPath(mine.get(i));
        return q;
    }

    // ------------------------------------------------------------ 录制

    /** 一次采样：手指从按下到放开的每个点。switchMs：转向时目标换到第二个方向的时间（推出为 -1）。 */
    static final class Take {
        int type;
        float from = Float.NaN, to;                   // 方向（度）
        long switchMs = -1;
        float[] t = new float[256], x = new float[256], y = new float[256];
        int n;

        void add(float ms, float px, float py) {
            if (n > 0 && ms <= t[n - 1]) ms = t[n - 1] + .01f;
            if (n == t.length) { t = Arrays.copyOf(t, n * 2); x = Arrays.copyOf(x, n * 2); y = Arrays.copyOf(y, n * 2); }
            t[n] = ms; x[n] = px; y[n] = py; n++;
        }
        float end() { return n > 0 ? t[n - 1] : 0; }
        /** 时间 ms 的位置（线性内插）。 */
        float[] at(float ms) {
            if (ms <= t[0]) return new float[]{x[0], y[0]};
            for (int i = 1; i < n; i++) if (t[i] >= ms) {
                float k = (ms - t[i - 1]) / (t[i] - t[i - 1]);
                return new float[]{x[i - 1] + (x[i] - x[i - 1]) * k, y[i - 1] + (y[i] - y[i - 1]) * k};
            }
            return new float[]{x[n - 1], y[n - 1]};
        }
        /** [from, to] 这段时间的平均位置。 */
        float[] mean(float from, float to) {
            float sx = 0, sy = 0; int c = 0;
            for (int i = 0; i < n; i++) if (t[i] >= from && t[i] <= to) { sx += x[i]; sy += y[i]; c++; }
            if (c == 0) return at((from + to) / 2);
            return new float[]{sx / c, sy / c};
        }
    }

    /** 分析一次采样的结果。stroke == null 时 problem 是要告诉使用者的原因。 */
    static final class Result {
        Stroke stroke;
        String problem;
        float driftR = -1, driftMs = -1;              // 按住那段的漂移（推出才有）
        float holdFrom, holdTo;                       // 按住那段的时间，画图用
    }

    static float[] dirVec(float deg) { double a = Math.toRadians(deg); return new float[]{(float) Math.sin(a), (float) -Math.cos(a)}; }

    static final float HOLD_MIN_MS = 250, MIN_MS = 40, MAX_MS = 1000;

    static Result analyze(Take k) {
        Result r = new Result();
        if (k.n < 4) { r.problem = "太快了，从中心推出去，按住一下再放开"; return r; }
        float release = k.end();
        float[] pEnd = k.mean(release - 150, release);
        float[] pStart;
        float t0;
        if (k.type == PUSH) {
            pStart = new float[]{k.x[0], k.y[0]};
            t0 = k.t[0];
            if (Math.hypot(pStart[0], pStart[1]) > .6f) { r.problem = "从轮盘中心附近开始推"; return r; }
        } else {
            if (k.switchMs < 0 || k.switchMs > release) { r.problem = "先推到第一个圆点，等它移动后再滑过去"; return r; }
            pStart = k.mean(k.switchMs - 150, k.switchMs);
            t0 = k.switchMs;
            float[] want = dirVec(k.from);
            if (Math.hypot(pStart[0], pStart[1]) < .6f || angle(pStart, want) > 30) { r.problem = "第一个方向要推到底再等圆点移动"; return r; }
        }
        float ex = pEnd[0] - pStart[0], ey = pEnd[1] - pStart[1], d = (float) Math.hypot(ex, ey);
        float[] want = dirVec(k.to);
        if (k.type == PUSH && d < .6f) { r.problem = "要推到轮盘边缘"; return r; }
        if (k.type == TURN && d < .3f) { r.problem = "要滑到新的圆点"; return r; }
        if (angle(pEnd, want) > 30) { r.problem = "方向偏了，朝发光的圆点推"; return r; }
        // 用速度找开始和结束：每 4 ms 取一点（内插，速度再取 3 点平均去杂讯），从最快处往前、往后找速度掉到最快 3% 以下的时刻。
        // 结束还要已经停在终点 6% 内，推过头再拉回来的那段也算在轨迹里
        int m = (int) ((release - t0) / 4) + 1;
        if (m < 6) { r.problem = "太快了，从中心推出去，按住一下再放开"; return r; }
        float[] gx = new float[m], gy = new float[m], v = new float[m];
        for (int i = 0; i < m; i++) { float[] q = k.at(t0 + i * 4); gx[i] = q[0]; gy[i] = q[1]; }
        float[] raw = new float[m];
        for (int i = 1; i < m; i++) raw[i] = (float) Math.hypot(gx[i] - gx[i - 1], gy[i] - gy[i - 1]);
        int top = 0;
        for (int i = 1; i < m; i++) { v[i] = (raw[i - 1] + raw[i] + raw[Math.min(m - 1, i + 1)]) / 3; if (v[i] > v[top]) top = i; }
        if (v[top] <= 0) { r.problem = "没有推动，再来一次"; return r; }
        float slow = v[top] * .03f;
        int a0 = top;
        while (a0 > 0 && v[a0] > slow) a0--;
        int settled = top;
        while (settled < m - 1 && Math.hypot(gx[settled] - pEnd[0], gy[settled] - pEnd[1]) > .06f * d) settled++;
        int a1 = Math.max(top, settled);
        while (a1 < m - 1 && v[a1] > slow) a1++;
        float tStart = t0 + a0 * 4, tEnd = t0 + a1 * 4, ms = tEnd - tStart;
        if (release - tEnd < HOLD_MIN_MS) { r.problem = "推到底后按住一下再放开"; return r; }
        if (ms < MIN_MS) { r.problem = "太快了，照平常玩游戏的速度推"; return r; }
        if (ms > MAX_MS) { r.problem = "推得太慢，照平常玩游戏的速度推"; return r; }

        Stroke s = new Stroke();
        s.type = k.type;
        s.ms = Math.round(ms);
        s.dist = d;
        s.dir = (float) Math.atan2(ex, -ey);
        if (k.type == TURN) { s.from = Math.round(k.from); s.to = Math.round(k.to); }
        float sign = 1;
        if (k.type == TURN && (-ey * (pStart[0] + pEnd[0]) + ex * (pStart[1] + pEnd[1])) < 0) sign = -1;   // 转向：远离中心为正
        for (int q = 0; q < POINTS; q++) {
            float[] p = k.at(tStart + ms * (q + 1) / POINTS);
            float px = p[0] - pStart[0], py = p[1] - pStart[1];
            s.along[q] = (px * ex + py * ey) / (d * d);
            s.side[q] = sign * (px * -ey + py * ex) / (d * d);
        }
        s.along[POINTS - 1] = 1; s.side[POINTS - 1] = 0;
        r.stroke = s;
        r.holdFrom = tEnd; r.holdTo = release;
        if (k.type == PUSH) drift(k, tEnd + 80, release - 40, r);
        return r;
    }

    /** 按住那段的漂移：先用 30 ms 平均去掉触控座标的量化杂讯，再算散开的半径和走一段要多久。 */
    private static void drift(Take k, float from, float to, Result r) {
        if (to - from < 120) return;
        List<float[]> pts = new ArrayList<>();
        for (float ms = from; ms <= to; ms += 10) pts.add(k.mean(ms - 15, ms + 15));
        float mx = 0, my = 0;
        for (float[] p : pts) { mx += p[0]; my += p[1]; }
        mx /= pts.size(); my /= pts.size();
        float var = 0, path = 0;
        for (int i = 0; i < pts.size(); i++) {
            float[] p = pts.get(i);
            var += (p[0] - mx) * (p[0] - mx) + (p[1] - my) * (p[1] - my);
            if (i > 0) path += Math.hypot(p[0] - pts.get(i - 1)[0], p[1] - pts.get(i - 1)[1]);
        }
        float rad = (float) Math.sqrt(var / pts.size()) * 1.41f;   // 圆盘内均匀分布时 RMS = 半径 / √2
        r.driftR = rad;
        float segs = rad > 1e-4f ? path / (.9f * rad) : 0;          // 板子在圆盘内两点间走，一段约 0.9 个半径
        r.driftMs = segs >= .5f ? (to - from) / segs : 3000;
    }

    private static float angle(float[] v, float[] w) {
        double a = Math.atan2(v[0] * w[1] - v[1] * w[0], v[0] * w[0] + v[1] * w[1]);
        return (float) Math.abs(Math.toDegrees(a));
    }

    /** 全部采样完成：组成模型。漂移取中位数（偶尔一次手滑不影响）。 */
    /** 每条的方向（度），和模型一起存在手机上：推出「45」、转向「0:90」。模型里没有方向，不存的话重开后图会画错。 */
    String paths() {
        StringBuilder b = new StringBuilder();
        for (Stroke s : strokes) b.append(b.length() > 0 ? "," : "").append(s.type == PUSH ? "" + Math.round(Math.toDegrees(s.dir)) : s.from + ":" + s.to);
        return b.toString();
    }

    /** 读回方向；没有或不符时（旧资料）推出照 8 个方向轮流、转向挑弦长最接近的那种。 */
    void setPaths(String v) {
        String[] a = v == null ? new String[0] : v.split(",");
        boolean ok = a.length == strokes.size();
        try {
            for (int i = 0; ok && i < a.length; i++) {
                Stroke s = strokes.get(i);
                int c = a[i].indexOf(':');
                if (c < 0 != (s.type == PUSH)) ok = false;
                else if (c < 0) s.dir = (float) Math.toRadians(Integer.parseInt(a[i]));
                else { s.from = Integer.parseInt(a[i].substring(0, c)); s.to = Integer.parseInt(a[i].substring(c + 1)); }
            }
        } catch (NumberFormatException e) { ok = false; }
        if (ok) return;
        boolean[] used = new boolean[TURNS.length];
        int n = 0;
        for (Stroke s : strokes) {
            if (s.type == PUSH) { s.dir = (float) Math.toRadians(n++ % 8 * 45); continue; }
            int best = -1; float bd = 0;
            for (int i = 0; i < TURNS.length; i++) {
                float d = (float) Math.abs(2 * Math.sin(Math.toRadians(Math.abs(TURNS[i][1] - TURNS[i][0]) / 2.0)) - s.dist) + (used[i] ? 1 : 0);
                if (best < 0 || d < bd) { best = i; bd = d; }
            }
            used[best] = true;
            s.from = TURNS[best][0]; s.to = TURNS[best][1];
        }
    }

    /** 内容改了（例如播放速度）就换编号：没连线时改的，下次接上 S3-B 才会发现不同并补送。 */
    void touch() { int old = id; do id = new java.util.Random().nextInt(); while (id == 0 || id == old || fromWeb(id)); }

    /** 网页（touch-side/web/hand.js）录的轨迹，编号高 16 位固定是 'WE'。 */
    static boolean fromWeb(long id) { return (id >>> 16 & 0xFFFF) == 0x5745; }

    static Hand build(List<Result> results, int id) {
        Hand h = new Hand();
        List<Float> dr = new ArrayList<>(), dm = new ArrayList<>();
        for (Result r : results) {
            if (r.stroke == null) continue;
            h.strokes.add(r.stroke);
            if (r.driftR >= 0) { dr.add(r.driftR); dm.add(r.driftMs); }
        }
        h.driftR = Math.min(.04f, median(dr));
        h.driftMs = dr.isEmpty() ? 0 : clamp(Math.round(median(dm)), 80, 3000);
        if (h.driftR < .002f) h.driftR = 0;             // 小于约 0.3 px：当作不动
        h.id = id == 0 || fromWeb(id) ? 1 : id;
        return h.quantized();
    }

    private static float median(List<Float> v) {
        if (v.isEmpty()) return 0;
        List<Float> s = new ArrayList<>(v);
        java.util.Collections.sort(s);
        return s.size() % 2 == 1 ? s.get(s.size() / 2) : (s.get(s.size() / 2 - 1) + s.get(s.size() / 2)) / 2;
    }

    // ------------------------------------------------------------ 统计（总结页）

    float[] range(int type, java.util.function.ToDoubleFunction<Stroke> f) {
        float lo = Float.MAX_VALUE, hi = -Float.MAX_VALUE, sum = 0; int n = 0;
        for (Stroke s : strokes) if (s.type == type) { float v = (float) f.applyAsDouble(s); lo = Math.min(lo, v); hi = Math.max(hi, v); sum += v; n++; }
        return n == 0 ? new float[]{0, 0, 0} : new float[]{sum / n, lo, hi};
    }

    /** 模拟板子播一次：从 (fx,fy) 到 (gx,gy)，挑 a、b 两条、比例 w，回传时间 u 的位置。 */
    static float[] play(Stroke a, Stroke b, float w, float side, float fx, float fy, float gx, float gy, float u) {
        float al = a.at(a.along, u) * (1 - w) + b.at(b.along, u) * w;
        float sd = (a.at(a.side, u) * (1 - w) + b.at(b.side, u) * w) * side;
        float ex = gx - fx, ey = gy - fy;
        return new float[]{fx + al * ex - sd * ey, fy + al * ey + sd * ex};
    }

    private static int clamp(int v, int lo, int hi) { return Math.max(lo, Math.min(hi, v)); }
}
