package com.diy.keymapper;

import java.util.ArrayList;
import java.util.List;

/**
 * 遊戲畫面 (0..1) -> S3-B 觸控螢幕原始座標 (0..1) 的換算，對應韌體的 panel_map_t。
 *
 * 平常觸控螢幕對應手機螢幕，只需要依手機方向旋轉。手機接上外接顯示器（HDMI）後，Android 會把外接的 USB 觸控螢幕
 * 改成對應那台顯示器（TouchInputMapper::findViewport 的 associatedDisplayIsExternal，13 到 16 版都一樣），
 * 鏡像畫面在裡面等比例置中、有黑邊，而且不跟著手機旋轉。各家手機可能改過這一段，所以不直接套公式：
 * 板子在原始座標點幾下（PROBE），由實際落點挑出相符的換算方式，都不符就直接用量到的。
 */
final class Panel {
    /** 校準點，都靠近中央：直屏畫面在寬螢幕上只佔中間約兩成寬，點在黑邊上系統會丟掉。 */
    static final float[][] PROBES = {{.45f, .45f}, {.55f, .45f}, {.45f, .55f}};
    /** 換算方式：0 = 對應手機螢幕；1..4 = 對應顯示器、等比例置中、方向 0..3；5..8 = 對應顯示器、拉滿；-1 = 照量到的。 */
    static final int PHONE = 0, FIT = 1, FILL = 5, KINDS = 9, MEASURED = -1;
    private static final float CLOSE = .015f;            // 推算到畫面四角，和公式差這麼多以內算相符（畫面寬或高的比例）

    final int kind, rotation;
    final float x, y, w, h;

    private Panel(int kind, int rotation, float x, float y, float w, float h) {
        this.kind = kind; this.rotation = rotation; this.x = x; this.y = y; this.w = w; this.h = h;
    }

    /** @param rot 手機目前的方向 @param lw,lh 手機目前方向的畫面大小 @param pw,ph 顯示器的解析度 */
    static Panel of(int kind, int rot, int lw, int lh, int pw, int ph) {
        if (kind == PHONE) return new Panel(kind, rot, 0, 0, 1, 1);
        if (kind >= FILL) return new Panel(kind, kind - FILL, 0, 0, 1, 1);
        int r = kind - FIT;
        float dw = r % 2 == 0 ? pw : ph, dh = r % 2 == 0 ? ph : pw, s = Math.min(dw / lw, dh / lh), w = lw * s / dw, h = lh * s / dh;
        return new Panel(kind, r, (1 - w) / 2, (1 - h) / 2, w, h);
    }

    /** 畫面位置 -> 原始座標，和韌體的 panel_map_apply 相同。 */
    float[] toRaw(float gx, float gy) {
        float a = x + gx * w, b = y + gy * h;
        switch (rotation) {
            case 1: return new float[]{1 - b, a};
            case 2: return new float[]{1 - a, 1 - b};
            case 3: return new float[]{b, 1 - a};
            default: return new float[]{a, b};
        }
    }

    private static float[] unrotate(int r, float px, float py) {
        switch (r) {
            case 1: return new float[]{py, 1 - px};
            case 2: return new float[]{1 - px, 1 - py};
            case 3: return new float[]{1 - py, px};
            default: return new float[]{px, py};
        }
    }

    /** 原始座標 -> 畫面位置。 */
    float[] toScreen(float px, float py) {
        float[] q = unrotate(rotation, px, py);
        return new float[]{(q[0] - x) / w, (q[1] - y) / h};
    }

    private float error(float[][] seen) {
        float e = 0;
        for (int i = 0; i < PROBES.length; i++) {
            float[] s = toScreen(PROBES[i][0], PROBES[i][1]);
            e = Math.max(e, Math.max(Math.abs(s[0] - seen[i][0]), Math.abs(s[1] - seen[i][1])));
        }
        return e;
    }

    /** 由 PROBES 各點實際落在畫面的位置（0..1）找出換算方式；落點不合理時回傳 null。 */
    static Panel pick(float[][] seen, int rot, int lw, int lh, int pw, int ph) {
        Panel m = measure(seen), best = m;
        if (m == null) return null;
        float min = CLOSE;                               // 量到的有取整誤差，有相符的公式就用公式的精確值
        for (int k = 0; k < KINDS; k++) {
            Panel p = of(k, rot, lw, lh, pw, ph);
            float e = p.distance(m);
            if (e < min) { min = e; best = p; }
        }
        return best;
    }

    /** 同一個畫面角落，兩種換算點到的位置最多差多少。 */
    private float distance(Panel o) {
        float e = 0;
        for (int i = 0; i < 4; i++) {
            float gx = i & 1, gy = i >> 1;
            float[] raw = o.toRaw(gx, gy), at = toScreen(raw[0], raw[1]);
            e = Math.max(e, Math.max(Math.abs(at[0] - gx), Math.abs(at[1] - gy)));
        }
        return e;
    }

    /** 由三個落點直接算出方向、縮放和位移。 */
    private static Panel measure(float[][] s) {
        for (int r = 0; r < 4; r++) {
            float[][] q = new float[3][];
            for (int i = 0; i < 3; i++) q[i] = unrotate(r, PROBES[i][0], PROBES[i][1]);
            // 三點裡有一對只改變 x、另一對只改變 y
            int a = Math.abs(q[1][0] - q[0][0]) > .01f ? 1 : 2, b = 3 - a;
            float dx = s[a][0] - s[0][0], dy = s[b][1] - s[0][1];
            if (Math.abs(dx) < .02f || Math.abs(dy) < .02f) continue;
            float w = (q[a][0] - q[0][0]) / dx, h = (q[b][1] - q[0][1]) / dy;
            if (w < .05f || h < .05f || w > 1.9f || h > 1.9f) continue;
            Panel p = new Panel(MEASURED, r, q[0][0] - s[0][0] * w, q[0][1] - s[0][1] * h, w, h);
            if (Math.abs(p.x) < 1.9f && Math.abs(p.y) < 1.9f && p.error(s) < .02f) return p;
        }
        return null;
    }

    /** SET_PANEL 的內容。 */
    byte[] toBytes() {
        byte[] o = new byte[9];
        o[0] = (byte) rotation;
        float[] v = {x, y, w, h};
        for (int i = 0; i < 4; i++) {
            int n = Math.round(v[i] * 16384);
            o[1 + 2 * i] = (byte) n; o[2 + 2 * i] = (byte) (n >> 8);
        }
        return o;
    }

    /** PROBE 的內容。 */
    static byte[] probeBytes() {
        byte[] o = new byte[PROBES.length * 4];
        for (int i = 0; i < o.length / 2; i++) {
            int n = Math.round(PROBES[i / 2][i % 2] * 65535);
            o[2 * i] = (byte) n; o[2 * i + 1] = (byte) (n >> 8);
        }
        return o;
    }

    @Override public String toString() {
        return String.format(java.util.Locale.US, "kind=%d rot=%d rect=%.4f,%.4f,%.4f,%.4f", kind, rotation, x, y, w, h);
    }
}
