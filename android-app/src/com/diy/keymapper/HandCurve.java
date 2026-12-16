package com.diy.keymapper;

import android.graphics.*;
import android.view.View;
import android.widget.LinearLayout;

import java.util.ArrayList;
import java.util.List;

/**
 * 速度曲线：每条推出的速度（相对自己的最快）细线，平均粗线，最快到最慢的范围淡色带。
 * 还没采样时画内建轮盘的速度（mapper.c 的 u²(3−2u)），虚线。深色底用，静止，只画一次。
 */
final class HandCurve extends View {
    private static final int ACCENT = 0xFF3291FF, CYAN = 0xFF5AD8FF, WHITE = 0xFFFFFFFF, SUB = 0xB3FFFFFF;
    private final Ui ui;
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float[][] v;
    private final float[] mean = new float[Hand.POINTS], lo = new float[Hand.POINTS], hi = new float[Hand.POINTS];
    private final Path path = new Path();

    /** 标题、说明、曲线、两端的标示排成一栏，四周留白由呼叫者给。hand 为 null 时画内建轮盘。 */
    static LinearLayout titled(Ui ui, Hand hand) {
        LinearLayout col = ui.column();
        col.addView(ui.text("速度曲线", 17, WHITE, true));
        col.addView(ui.text(hand == null ? "虚线是内建轮盘的速度，采样后换成你的"
                : "细线是每次推出，粗线是平均 · 最快在行程的 " + Math.round(hand.range(Hand.PUSH, s -> s.peak() * 100)[0]) + "%", 12, SUB, false));
        LinearLayout.LayoutParams p = Ui.lp(-1, 0, 1);
        p.topMargin = p.bottomMargin = ui.px(6);
        col.addView(new HandCurve(ui, hand), p);
        LinearLayout ends = ui.line();
        ends.addView(ui.text("开始", 12, SUB, false), Ui.lp(0, -2, 1));
        ends.addView(ui.text("推到底", 12, SUB, false));
        col.addView(ends);
        return col;
    }

    HandCurve(Ui ui, Hand hand) {
        super(ui.c);
        this.ui = ui;
        setLayerType(LAYER_TYPE_HARDWARE, null);
        setContentDescription(hand == null ? "内建轮盘的速度曲线" : "你推轮盘的速度曲线");
        List<Hand.Stroke> ss = new ArrayList<>();
        if (hand != null) for (Hand.Stroke s : hand.strokes) if (s.type == Hand.PUSH) ss.add(s);
        int n = Hand.POINTS;
        v = new float[ss.size()][n];
        java.util.Arrays.fill(lo, 1);
        for (int i = 0; i < v.length; i++) {
            Hand.Stroke s = ss.get(i);
            float mx = 1e-6f;
            for (int k = 0; k < n; k++) { v[i][k] = Math.max(0, s.along[k] - (k > 0 ? s.along[k - 1] : 0)); mx = Math.max(mx, v[i][k]); }
            for (int k = 0; k < n; k++) { v[i][k] /= mx; mean[k] += v[i][k] / v.length; lo[k] = Math.min(lo[k], v[i][k]); hi[k] = Math.max(hi[k], v[i][k]); }
        }
    }

    private float y(float a) { float b = getHeight() - 4 * ui.dp; return b - a * (b - 6 * ui.dp); }
    private float x(float k) { return getWidth() * k / Hand.POINTS; }

    /** 0、各点、终点 0 连成平滑曲线（中点二次曲线）。 */
    private void smooth(float[] a) {
        int n = a.length;
        path.reset();
        path.moveTo(0, y(0));
        for (int k = 0; k < n; k++) {
            float x1 = x(k + .5f), y1 = y(a[k]), x2 = k + 1 < n ? x(k + 1.5f) : getWidth(), y2 = y(k + 1 < n ? a[k + 1] : 0);
            path.quadTo(x1, y1, (x1 + x2) / 2, (y1 + y2) / 2);
        }
        path.lineTo(getWidth(), y(0));
    }

    @Override protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight();
        p.setStyle(Paint.Style.FILL);
        p.setColor(0x26FFFFFF);
        c.drawRect(0, y(0) - .6f * ui.dp, w, y(0) + .6f * ui.dp, p);
        if (v.length == 0) {
            path.reset();
            for (int k = 0; k <= 48; k++) { float u = k / 48f, a = 4 * u * (1 - u); if (k == 0) path.moveTo(0, y(0)); else path.lineTo(w * u, y(a)); }
            p.setStyle(Paint.Style.STROKE); p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeWidth(2.4f * ui.dp);
            p.setColor(0x99FFFFFF);
            p.setPathEffect(new DashPathEffect(new float[]{7 * ui.dp, 8 * ui.dp}, 0));
            c.drawPath(path, p);
            p.setPathEffect(null);
            return;
        }
        path.reset();
        path.moveTo(0, y(0));
        for (int k = 0; k < Hand.POINTS; k++) path.lineTo(x(k + .5f), y(hi[k]));
        path.lineTo(w, y(0));
        for (int k = Hand.POINTS - 1; k >= 0; k--) path.lineTo(x(k + .5f), y(lo[k]));
        path.close();
        p.setShader(new LinearGradient(0, 0, 0, h, 0x4D3291FF, 0x0A3291FF, Shader.TileMode.CLAMP));
        c.drawPath(path, p);
        p.setShader(null);
        p.setStyle(Paint.Style.STROKE); p.setStrokeCap(Paint.Cap.ROUND); p.setStrokeJoin(Paint.Join.ROUND);
        p.setStrokeWidth(ui.dp);
        p.setColor(0x405AD8FF);
        for (float[] row : v) { smooth(row); c.drawPath(path, p); }
        smooth(mean);
        p.setStrokeWidth(7 * ui.dp); p.setColor(0x2E3291FF); c.drawPath(path, p);
        p.setStrokeWidth(2.6f * ui.dp);
        p.setColor(WHITE);
        p.setShader(new LinearGradient(0, 0, w, 0, CYAN, ACCENT, Shader.TileMode.CLAMP));
        c.drawPath(path, p);
        p.setShader(null);
    }
}
