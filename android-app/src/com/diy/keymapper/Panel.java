package com.diy.keymapper;

import java.util.ArrayList;
import java.util.List;

/**
 * 游戏画面 (0..1) -> S3-B 触控萤幕原始座标 (0..1) 的换算，对应韧体的 panel_map_t。
 *
 * 平常触控萤幕对应手机萤幕，只需要依手机方向旋转。手机接上外接显示器（HDMI）后，Android 会把外接的 USB 触控萤幕
 * 改成对应那台显示器（TouchInputMapper::findViewport 的 associatedDisplayIsExternal，13 到 16 版都一样），
 * 镜像画面在里面等比例置中、有黑边，而且不跟著手机旋转。各家手机可能改过这一段，所以不直接套公式：
 * 板子在原始座标点几下（PROBE），由实际落点挑出相符的换算方式，都不符就直接用量到的。
 */
final class Panel {
    /** 校准点，都靠近中央：直屏画面在宽萤幕上只占中间约两成宽，点在黑边上系统会丢掉。 */
    static final float[][] PROBES = {{.45f, .45f}, {.55f, .45f}, {.45f, .55f}};
    /** 换算方式：0 = 对应手机萤幕；1..4 = 对应显示器、等比例置中、方向 0..3；5..8 = 对应显示器、拉满；-1 = 照量到的。 */
    static final int PHONE = 0, FIT = 1, FILL = 5, KINDS = 9, MEASURED = -1;
    private static final float CLOSE = .015f;            // 推算到画面四角，和公式差这么多以内算相符（画面宽或高的比例）

    final int kind, rotation;
    final float x, y, w, h;

    private Panel(int kind, int rotation, float x, float y, float w, float h) {
        this.kind = kind; this.rotation = rotation; this.x = x; this.y = y; this.w = w; this.h = h;
    }

    /** @param rot 手机目前的方向 @param lw,lh 手机目前方向的画面大小 @param pw,ph 显示器的解析度 */
    static Panel of(int kind, int rot, int lw, int lh, int pw, int ph) {
        if (kind == PHONE) return new Panel(kind, rot, 0, 0, 1, 1);
        if (kind >= FILL) return new Panel(kind, kind - FILL, 0, 0, 1, 1);
        int r = kind - FIT;
        float dw = r % 2 == 0 ? pw : ph, dh = r % 2 == 0 ? ph : pw, s = Math.min(dw / lw, dh / lh), w = lw * s / dw, h = lh * s / dh;
        return new Panel(kind, r, (1 - w) / 2, (1 - h) / 2, w, h);
    }

    /** 画面位置 -> 原始座标，和韧体的 panel_map_apply 相同。 */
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

    /** 原始座标 -> 画面位置。 */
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

    /** 由 PROBES 各点实际落在画面的位置（0..1）找出换算方式；落点不合理时回传 null。 */
    static Panel pick(float[][] seen, int rot, int lw, int lh, int pw, int ph) {
        Panel m = measure(seen), best = m;
        if (m == null) return null;
        float min = CLOSE;                               // 量到的有取整误差，有相符的公式就用公式的精确值
        for (int k = 0; k < KINDS; k++) {
            Panel p = of(k, rot, lw, lh, pw, ph);
            float e = p.distance(m);
            if (e < min) { min = e; best = p; }
        }
        return best;
    }

    /** 同一个画面角落，两种换算点到的位置最多差多少。 */
    private float distance(Panel o) {
        float e = 0;
        for (int i = 0; i < 4; i++) {
            float gx = i & 1, gy = i >> 1;
            float[] raw = o.toRaw(gx, gy), at = toScreen(raw[0], raw[1]);
            e = Math.max(e, Math.max(Math.abs(at[0] - gx), Math.abs(at[1] - gy)));
        }
        return e;
    }

    /** 由三个落点直接算出方向、缩放和位移。 */
    private static Panel measure(float[][] s) {
        for (int r = 0; r < 4; r++) {
            float[][] q = new float[3][];
            for (int i = 0; i < 3; i++) q[i] = unrotate(r, PROBES[i][0], PROBES[i][1]);
            // 三点里有一对只改变 x、另一对只改变 y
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

    /** SET_PANEL 的内容。 */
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

    /** PROBE 的内容。 */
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
