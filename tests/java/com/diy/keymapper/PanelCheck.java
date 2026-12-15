package com.diy.keymapper;

import java.util.Arrays;

/** 外接顯示器換算：照 Android 系統原始碼（LogicalDisplay.configureDisplayLocked）另外寫一份「系統怎麼解讀座標」，校準後要點得準。 */
final class PanelCheck {
    static void check(boolean ok, String m) { if (!ok) throw new AssertionError(m); }

    /** 系統：原始座標 -> 手機畫面像素。整數像素的黑邊，和系統的算法一樣。 */
    static float[] system(int orient, int lw, int lh, int pw, int ph, float shrink, float rx, float ry) {
        int dw = orient % 2 == 0 ? pw : ph, dh = orient % 2 == 0 ? ph : pw;
        int w, h;
        if ((long) dw * lh < (long) dh * lw) { w = dw; h = lh * dw / lw; } else { w = lw * dh / lh; h = dh; }
        w *= shrink; h *= shrink;
        int left = (dw - w) / 2, top = (dh - h) / 2;
        float a, b;                                      // 顯示器轉了 orient 之後的座標
        switch (orient) {
            case 1: a = ry; b = 1 - rx; break;
            case 2: a = 1 - rx; b = 1 - ry; break;
            case 3: a = 1 - ry; b = rx; break;
            default: a = rx; b = ry;
        }
        return new float[]{(a * dw - left) * lw / w, (b * dh - top) * lh / h};
    }

    public static void main(String[] x) {
        int[][] phones = {{1080, 2400}, {1440, 3200}, {1080, 1920}, {1220, 2712}, {1600, 2560}, {2000, 2200}};
        int[][] screens = {{1920, 1080}, {3840, 2160}, {2560, 1440}, {2560, 1080}, {1280, 1024}, {1920, 1200}, {1080, 1920}};
        java.util.Random rnd = new java.util.Random(1);
        int n = 0, measured = 0;
        for (int[] ph : phones) for (int[] sc : screens) for (int rot = 0; rot < 4; rot++) for (int mode = 0; mode < 6; mode++) {
            int lw = rot % 2 == 0 ? ph[0] : ph[1], lh = rot % 2 == 0 ? ph[1] : ph[0];
            // 0：對應手機螢幕（系統沒改對應）；1..4：對應顯示器，方向 0..3；5：顯示器再縮小 5%
            int orient = mode == 0 ? rot : mode == 5 ? 0 : mode - 1, pw = mode == 0 ? ph[0] : sc[0], phh = mode == 0 ? ph[1] : sc[1];
            float shrink = mode == 5 ? .95f : 1;
            float[][] seen = new float[3][];
            for (int i = 0; i < 3; i++) {
                float[] p = system(orient, lw, lh, pw, phh, shrink, Panel.PROBES[i][0], Panel.PROBES[i][1]);
                check(p[0] > 0 && p[0] < lw && p[1] > 0 && p[1] < lh, "校準點落在黑邊 " + Arrays.toString(ph) + Arrays.toString(sc));
                seen[i] = new float[]{(p[0] + rnd.nextFloat() - .5f) / lw, (p[1] + rnd.nextFloat() - .5f) / lh};    // 加上取整誤差
            }
            Panel got = Panel.pick(seen, rot, lw, lh, sc[0], sc[1]);
            check(got != null, "找不到換算方式 " + mode);
            if (got.kind == Panel.MEASURED) measured++;
            for (float[] g : new float[][]{{0, 0}, {1, 0}, {0, 1}, {1, 1}, {.18f, .72f}, {.88f, .62f}}) {
                float[] raw = got.toRaw(g[0], g[1]), at = system(orient, lw, lh, pw, phh, shrink, raw[0], raw[1]);
                float e = Math.max(Math.abs(at[0] - g[0] * lw), Math.abs(at[1] - g[1] * lh)), limit = mode == 5 ? 28 : 18;
                check(e < limit, "偏 " + e + " px：手機 " + Arrays.toString(ph) + " 方向 " + rot + " 顯示器 " + Arrays.toString(sc) + " 情況 " + mode + " " + got);
            }
            n++;
        }
        Panel p = Panel.of(Panel.FIT, 1, 2400, 1080, 1920, 1080);
        check(Arrays.equals(p.toBytes(), new byte[]{0, 0, 0, 0x66, 0x06, 0, 0x40, 0x33, 0x33}), Arrays.toString(p.toBytes()));
        check(Panel.probeBytes().length == 12, "probe");
        check(Panel.pick(new float[][]{{.5f, .5f}, {.5f, .5f}, {.5f, .5f}}, 1, 2400, 1080, 1920, 1080) == null, "三點重疊要拒絕");
        // 真機回報：小米 M098FE、Android 17、1200×2608，接 2560×1440 顯示器
        Panel land = Panel.pick(new float[][]{{.44998187f, .43888915f}, {.5499878f, .43888915f}, {.44998187f, .5611467f}}, 1, 2608, 1200, 2560, 1440);
        Panel port = Panel.pick(new float[][]{{.3078182f, .44998187f}, {.69421226f, .44998187f}, {.3078182f, .5499878f}}, 0, 1200, 2608, 2560, 1440);
        check(land.kind == Panel.FIT && port.kind == Panel.FIT, "真機案例 " + land + " / " + port);
        for (float[] o : new float[][]{{.44998187f, .43888915f, .45f, .45f}, {.5499878f, .43888915f, .55f, .45f}, {.44998187f, .5611467f, .45f, .55f}}) {
            float[] raw = land.toRaw(o[0], o[1]);
            check(Math.abs(raw[0] - o[2]) < .0005f && Math.abs(raw[1] - o[3]) < .0005f, "真機案例換算 " + Arrays.toString(raw));
        }
        check(Panel.pick(new float[][]{{.86120605f, .65146893f}, {.44998187f, .43888915f}, {.5499878f, .43888915f}}, 1, 2608, 1200, 2560, 1440) == null, "混進別的觸點要拒絕");
        // 修正前：照手機方向送，點「開火」鈕會落在哪裡
        float[] old = Panel.of(Panel.PHONE, 1, 2400, 1080, 1920, 1080).toRaw(.88f, .62f), at = system(0, 2400, 1080, 1920, 1080, 1, old[0], old[1]);
        System.out.printf("外接顯示器換算 %d 種情況通過（%d 種照量到的）；修正前點 (2112, 670) 會落在 (%.0f, %.0f)%n", n, measured, at[0], at[1]);
    }
}
