package com.diy.keymapper;

import android.graphics.*;
import android.os.SystemClock;
import android.view.View;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * 轮盘和录到的全部轨迹，叠在 {@link HandSky} 上。平常是静止的，放在硬体图层里只画一次
 * （底栏的玻璃每一帧都会把整页重画进去，30 条曲线重画很多次就会卡）；试播时才每帧画。
 */
final class HandPreview extends View {
    static final int PUSH = 0xFF3291FF, TURN = 0xFF5AD8FF;
    private final float dp, scale, lift;
    private final Hand hand;                              // null = 还没采样，只画轮盘
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final List<Path> paths = new ArrayList<>();
    private final Path path = new Path();
    private final List<Hand.Stroke> pushes = new ArrayList<>();
    private final List<float[]> plays = new ArrayList<>();   // 试播：{开始时间, 长度 ms, a, b, 混合比例, 方向弧度}
    private final Random rnd = new Random();
    private float median = 1;
    private boolean demo;
    private long base;                                    // 试播的时间起点：开机时间放进 float 会失去毫秒精度

    /** scale = 半径占短边的比例；lift = 中心往上移多少 dp（让出下面的按钮）。 */
    HandPreview(Ui ui, Hand hand, float scale, float lift) {
        super(ui.c);
        dp = ui.dp;
        this.hand = hand;
        this.scale = scale;
        this.lift = lift * dp;
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeJoin(Paint.Join.ROUND);
        setLayerType(LAYER_TYPE_HARDWARE, null);
        setContentDescription(hand == null ? "还没有轨迹" : "录到的轨迹：" + hand.count(Hand.PUSH) + " 次推出、" + hand.count(Hand.TURN) + " 次转向");
        if (hand == null) return;
        List<Integer> ms = new ArrayList<>();
        for (Hand.Stroke s : hand.strokes) if (s.type == Hand.PUSH) { pushes.add(s); ms.add(s.ms); }
        java.util.Collections.sort(ms);
        int n = ms.size();
        if (n > 0) median = Math.max(1, n % 2 == 1 ? ms.get(n / 2) : (ms.get(n / 2 - 1) + ms.get(n / 2)) / 2f);
    }

    float centerX() { return getWidth() / 2f; }
    float centerY() { return getHeight() / 2f - lift; }
    private float radius() { return Math.min(getWidth(), getHeight() - 2 * lift) * scale; }   // 推出圈外最多 1.6 倍，留得下

    boolean playing() { return demo; }

    void demo(boolean on) {
        if (on == demo || pushes.isEmpty()) return;
        demo = on;
        plays.clear();
        setLayerType(on ? LAYER_TYPE_NONE : LAYER_TYPE_HARDWARE, null);
        invalidate();
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        paths.clear();
        if (hand == null) return;
        float cx = centerX(), cy = centerY(), r = radius();
        for (Hand.Stroke s : hand.strokes) {
            float[] e = s.ends();
            Path path = new Path();
            for (int q = 0; q <= 32; q++) {
                float[] pt = Hand.play(s, s, 0, e[4], e[0], e[1], e[2], e[3], q / 32f);
                if (q == 0) path.moveTo(cx + pt[0] * r, cy + pt[1] * r); else path.lineTo(cx + pt[0] * r, cy + pt[1] * r);
            }
            paths.add(path);
        }
    }

    /** 轮盘的底：圆、半径一半的圆、八个方向的点。 */
    static void ring(Canvas c, Paint p, float dp, float cx, float cy, float r) {
        p.setShader(null);
        p.setStyle(Paint.Style.FILL);
        p.setColor(0x12FFFFFF);
        c.drawCircle(cx, cy, r, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1.5f * dp);
        p.setColor(0x66FFFFFF);
        c.drawCircle(cx, cy, r, p);
        p.setStrokeWidth(dp);
        p.setColor(0x26FFFFFF);
        c.drawCircle(cx, cy, r * .5f, p);
        p.setStyle(Paint.Style.FILL);
        p.setColor(0x99FFFFFF);
        for (int d = 0; d < 360; d += 45) { float[] v = Hand.dirVec(d); c.drawCircle(cx + v[0] * r, cy + v[1] * r, 2 * dp, p); }
        c.drawCircle(cx, cy, 3 * dp, p);
    }

    @Override protected void onDraw(Canvas c) {
        float cx = centerX(), cy = centerY(), r = radius();
        ring(c, p, dp, cx, cy, r);
        p.setStyle(Paint.Style.STROKE);
        if (!demo) {
            for (int i = 0; i < paths.size(); i++) {
                int col = hand.strokes.get(i).type == Hand.PUSH ? PUSH : TURN;
                p.setColor(col); p.setAlpha(30); p.setStrokeWidth(5 * dp); c.drawPath(paths.get(i), p);
                p.setAlpha(215); p.setStrokeWidth(1.7f * dp); c.drawPath(paths.get(i), p);
            }
            return;
        }
        // 试播：和板子一样挑两条推出随机混合，方向也随机，光点带著拖尾
        long now = SystemClock.uptimeMillis();
        if (plays.isEmpty() || now - base - plays.get(plays.size() - 1)[0] > 520) {
            int a = rnd.nextInt(pushes.size()), b = rnd.nextInt(pushes.size());
            float w = rnd.nextFloat(), k = hand.pushMs == 0 ? 1 : hand.pushMs / median;
            float len = (pushes.get(a).ms * (1 - w) + pushes.get(b).ms * w) * k * (1 + .08f * (rnd.nextFloat() * 2 - 1));
            if (plays.isEmpty()) base = now;
            plays.add(new float[]{now - base, len, a, b, w, (float) (rnd.nextFloat() * Math.PI * 2)});
        }
        for (int i = plays.size() - 1; i >= 0; i--) {
            float[] s = plays.get(i);
            float age = now - base - s[0], u = Math.min(1, age / s[1]), fade = Math.max(0, Math.min(1, 1 - (age - s[1]) / 1600f));
            if (fade <= 0) { plays.remove(i); continue; }
            Hand.Stroke a = pushes.get((int) s[2]), b = pushes.get((int) s[3]);
            float reach = Math.max(1, Math.min(1.6f, a.dist * (1 - s[4]) + b.dist * s[4]));
            float gx = (float) Math.sin(s[5]) * reach, gy = (float) -Math.cos(s[5]) * reach;
            path.reset();
            float[] pt = null;
            for (int q = 0; q <= 24; q++) {
                pt = Hand.play(a, b, s[4], 1, 0, 0, gx, gy, u * q / 24f);
                if (q == 0) path.moveTo(cx + pt[0] * r, cy + pt[1] * r); else path.lineTo(cx + pt[0] * r, cy + pt[1] * r);
            }
            p.setColor(TURN);
            p.setAlpha(Math.round(38 * fade)); p.setStrokeWidth(6 * dp); c.drawPath(path, p);
            p.setAlpha(Math.round(230 * fade)); p.setStrokeWidth(2 * dp); c.drawPath(path, p);
            if (u < 1 || age - s[1] < 300) {
                p.setStyle(Paint.Style.FILL);
                p.setColor(0xFFFFFFFF);
                c.drawCircle(cx + pt[0] * r, cy + pt[1] * r, 4.5f * dp, p);
                p.setStyle(Paint.Style.STROKE);
            }
        }
        postInvalidateOnAnimation();
    }
}
