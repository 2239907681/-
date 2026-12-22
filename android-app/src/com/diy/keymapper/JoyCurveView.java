package com.diy.keymapper;

import android.graphics.*;
import android.view.View;

/**
 * 轮盘曲线分页的即时轨迹预览：
 * 静态按需重绘（不开背景计时回圈、零闲置耗电、onDraw 零物件配置），
 * 当使用者切换曲线算法或拖动滑杆时即时呈现不规则贝塞尔／S 摆线／涡旋弧、游走椭圆海、斜跑扇区与动态变速采样点疏密。
 */
final class JoyCurveView extends View {
    private final float dp;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path loopsPath = new Path();
    private final Path slidePath = new Path();
    private final Path conePath = new Path();
    private final RectF oval = new RectF();
    private final float[] sampleDots = new float[240];
    private int dotCount;

    private int style = JoyConfig.JOY_NATURAL, roamPct = 70, angleDeg = 13, arcPct = 72;
    private int speedPct = 58, sprintJitter = 10, holdMs = 0, curveAlgo = JoyConfig.CURVE_MIX, speedVar = 62;
    private int seed = 0x20261219;

    JoyCurveView(Ui ui) {
        super(ui.c);
        dp = ui.dp;
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    void update(JoyConfig c) {
        style = c.style;
        roamPct = c.roamPct;
        angleDeg = c.angleDeg;
        arcPct = c.arcPct;
        speedPct = c.speedPct;
        sprintJitter = c.sprintJitter;
        holdMs = c.holdMs;
        curveAlgo = c.curveAlgo;
        speedVar = c.speedVar;
        rebuild();
        invalidate();
    }

    void nextSeed() {
        seed = seed * 1664525 + 1013904223;
        rebuild();
        invalidate();
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        rebuild();
    }

    private static final class Rng {
        int s;
        Rng(int seed) { s = seed != 0 ? seed : 1; }
        float next() {
            s = s * 1664525 + 1013904223;
            return ((s >>> 8) / 8388608f) - 1f;
        }
        float abs() { return Math.abs(next()); }
    }

    private void rebuild() {
        int w = getWidth(), h = getHeight();
        loopsPath.reset();
        slidePath.reset();
        conePath.reset();
        dotCount = 0;
        if (w <= 0 || h <= 0) return;

        float cx = w * .50f, cy = h * .58f;
        float r = Math.min(w, h) * .28f;
        Rng rng = new Rng(seed);

        // 右前斜跑持续游走扇区（45° ± sprintJitter°）
        if (sprintJitter > 0) {
            float lo = -90f + Math.max(2f, 45f - sprintJitter);
            float hi = -90f + Math.min(84f, 45f + sprintJitter);
            float cr = r * 1.38f;
            oval.set(cx - cr, cy - cr, cx + cr, cy + cr);
            conePath.moveTo(cx, cy);
            conePath.arcTo(oval, lo, hi - lo);
            conePath.close();
        }

        float roam = style == JoyConfig.JOY_CLASSIC ? 0f : roamPct / 100f;
        float irr = (style == JoyConfig.JOY_CLASSIC && curveAlgo == JoyConfig.CURVE_SPRING) ? .10f : Math.max(.04f, arcPct / 100f);
        float sv = speedVar / 100f;
        float ang = style == JoyConfig.JOY_CLASSIC ? 0f : angleDeg * .014f;

        // 1. 画 2.4 圈连续转圈游走椭圆海（展示圈幅与圆心游走、不重叠椭圆、S 摆线花瓣）
        int steps = 135;
        float rxOff = 0f, ryOff = 0f, rot = -.65f + .4f * rng.next(), asp = .32f * roam;
        float vStretch = 1f + .24f * roam;
        for (int i = 0; i <= steps; i++) {
            float t = i / (float) steps;
            float th = -1.57f + t * 6.2831853f * 2.25f + ang * (float) Math.sin(t * 9.4f + rng.s * .001f);
            if (i % 18 == 0 && roam > 0f) {
                rxOff = Math.max(-.38f, Math.min(.38f, rxOff + .22f * roam * rng.next()));
                ryOff = Math.max(-.44f, Math.min(.40f, ryOff + .26f * roam * rng.next()));
                rot += .28f * rng.next();
            }
            float baseR = style == JoyConfig.JOY_CLASSIC ? 1f
                    : (.96f - .28f * roam + (.56f * roam) * (.5f + .5f * (float) Math.sin(t * 7.3f + 1.1f)));
            float ell = 1f + asp * (float) Math.cos(2f * (th - rot));
            if (curveAlgo == JoyConfig.CURVE_SWAVE || curveAlgo == JoyConfig.CURVE_MIX)
                ell += .08f * irr * (float) Math.sin(3f * th + .7f);
            float rr = r * baseR * ell;
            float px = cx + rr * (float) Math.cos(th) + rxOff * r;
            float py = cy + rr * (float) Math.sin(th) * vStretch + ryOff * r;
            if (i == 0) loopsPath.moveTo(px, py);
            else loopsPath.lineTo(px, py);
        }

        // 2. 画 3 笔代表性的跨轮盘滑动／掉头曲线（展示所选贝塞尔／S 摆线／涡旋弧与动态变速白点疏密）
        float[][] chords = holdMs > 0
                ? new float[][]{{-1.02f, .12f, 0f, 0f}, {0f, 0f, .86f, -.72f}, {.86f, -.72f, -.78f, -.68f}}
                : new float[][]{{0f, 0f, -.12f, -1.24f}, {-.98f, .18f, .96f, -.22f}, {.96f, -.22f, -.68f, .82f}};

        for (int c = 0; c < chords.length; c++) {
            float fx = chords[c][0], fy = chords[c][1], gx = chords[c][2], gy = chords[c][3];
            float dx = gx - fx, dy = gy - fy, L = (float) Math.hypot(dx, dy);
            if (L < .05f) continue;
            float nx = -dy / L, ny = dx / L;
            int algo = curveAlgo == JoyConfig.CURVE_MIX ? ((c + Math.abs(seed)) % 4) : curveAlgo;
            float sgn = (c & 1) == 0 ? 1f : -1f;
            float t1 = .26f, t2 = .70f, d1, d2, swAmp = 0f, swFreq = 5.8f, swPh = rng.next();
            if (algo == JoyConfig.CURVE_SPRING) {
                d1 = d2 = sgn * irr * .26f;
            } else if (algo == JoyConfig.CURVE_BEZIER) {
                t1 = .22f + .14f * irr * rng.next();
                t2 = .72f + .15f * irr * rng.next();
                if (c % 2 == 0) { d1 = sgn * irr * .44f; d2 = sgn * irr * .08f; }
                else { d1 = sgn * irr * .08f; d2 = sgn * irr * .48f; }
            } else if (algo == JoyConfig.CURVE_SWAVE) {
                d1 = sgn * irr * .34f;
                d2 = -sgn * irr * .32f;
                swAmp = sgn * irr * .22f;
                swFreq = 6.1f + 2.2f * rng.abs();
            } else {
                t1 = .18f; t2 = .88f;
                d1 = sgn * irr * .50f;
                d2 = sgn * irr * .38f;
                swAmp = irr * .18f;
            }

            float skew = (.6f + .35f * rng.abs()) * (c == 1 ? -1f : 1f);
            float rip = (.55f + .4f * rng.abs()) * (c == 0 ? 1f : -1f);
            float vFreq = 7.4f + 3.0f * rng.abs(), vPh = rng.next() * 3.14f;
            float u = 0f;
            int samples = 26;
            for (int k = 0; k <= samples; k++) {
                float sc = u * (.38f + u * (1.84f - 1.22f * u));
                float omt = 1f - sc, b1 = 3f * omt * omt * sc, b2 = 3f * omt * sc * sc, b3 = sc * sc * sc;
                float along = b1 * t1 + b2 * t2 + b3;
                float span = Math.min(L, 1.55f);
                float side = (b1 * d1 + b2 * d2) * span;
                if (algo == JoyConfig.CURVE_SWAVE)
                    side += swAmp * 4f * sc * omt * (float) Math.sin(swFreq * sc + swPh) * span;
                float bx = fx + dx * along + nx * side;
                float by = fy + dy * along + ny * side;
                if (algo == JoyConfig.CURVE_SPIRAL) {
                    float swS = (float) Math.sqrt(sc) * (.65f + .35f * sc);
                    float swell = 1f + swAmp * (float) Math.sin(3.14159f * swS);
                    bx *= swell; by *= swell;
                }
                float px = cx + bx * r, py = cy + by * r;
                if (k == 0) slidePath.moveTo(px, py);
                else slidePath.lineTo(px, py);
                if (dotCount + 2 <= sampleDots.length) {
                    sampleDots[dotCount++] = px;
                    sampleDots[dotCount++] = py;
                }
                float env = (float) Math.sin(3.14159f * u);
                float logV = sv * (skew * (.5f - u) * 1.4f + rip * (.35f + .65f * env) * (float) Math.sin(vFreq * u + vPh));
                float warp = Math.max(.40f, Math.min(2.30f, (float) Math.exp(logV)));
                u = Math.min(1f, u + (1f / samples) * warp);
            }
        }
    }

    @Override protected void onDraw(Canvas c) {
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        float cx = w * .50f, cy = h * .58f;
        float r = Math.min(w, h) * .28f;

        // 斜跑持续游走扇区
        if (!conePath.isEmpty()) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0x22FFC04D);
            c.drawPath(conePath, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1.1f * dp);
            paint.setColor(0x66FFC04D);
            c.drawPath(conePath, paint);
        }

        // 轮盘基准外圈与中心死区圈
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0x10FFFFFF);
        c.drawCircle(cx, cy, r, paint);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(1.4f * dp);
        paint.setColor(0x48FFFFFF);
        c.drawCircle(cx, cy, r, paint);
        paint.setStrokeWidth(1f * dp);
        paint.setColor(holdMs > 0 ? 0x6630D158 : 0x26FFFFFF);
        c.drawCircle(cx, cy, r * .16f, paint);

        // 8 向刻度小点
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0x55FFFFFF);
        for (int d = 0; d < 8; d++) {
            double a = d * Math.PI / 4.0;
            c.drawCircle(cx + (float) Math.cos(a) * r, cy + (float) Math.sin(a) * r, 1.8f * dp, paint);
        }

        // 连续转圈游走椭圆海（柔蓝底线）
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setStrokeWidth(1.6f * dp);
        paint.setColor(0x783291FF);
        c.drawPath(loopsPath, paint);

        // 主滑动不规则曲线（亮蓝主色 #3291FF 高光笔锋）
        paint.setStrokeWidth(4.5f * dp);
        paint.setColor(0x363291FF);
        c.drawPath(slidePath, paint);
        paint.setStrokeWidth(2.1f * dp);
        paint.setColor(0xFF5AC8FA);
        c.drawPath(slidePath, paint);

        // 采样白点（直观呈现滑动过程中的忽快忽慢疏密变化）
        paint.setStrokeWidth(3.1f * dp);
        paint.setColor(0xD8FFFFFF);
        c.drawPoints(sampleDots, 0, dotCount, paint);
    }
}
