package com.diy.keymapper;

import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.view.View;

/** 燒錄頁的動畫元件：步驟條（下載 → 連接 → … → 重開）和進度條。 */
final class FlashViews {
    private FlashViews() {}

    private static int alpha(int color, float a) { return (Math.round(((color >>> 24) & 0xFF) * a) << 24) | (color & 0xFFFFFF); }

    private static int mix(int a, int b, float t) {
        t = Math.max(0, Math.min(1, t));
        int r = 0;
        for (int s = 0; s < 32; s += 8) r |= Math.round(((a >>> s) & 0xFF) * (1 - t) + ((b >>> s) & 0xFF) * t) << s;
        return r;
    }

    /**
     * 六個圓點連成一條線。主色的線用彈簧追著目前進度；做完的點填滿主色、筆畫畫出勾，彈一下；
     * 進行中的點外面有一圈呼吸的光；失敗的點變紅色驚嘆號。
     */
    static final class Steps extends View {
        private final Ui ui;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG), t = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path mark = new Path();
        private final Spring pos;
        private final float[] pop = new float[Flash.STEPS.length];   // 每個點變成「完成」的時刻（毫秒），0 = 還沒
        private int state = Flash.IDLE, step;
        private float shown;
        private final long born = android.os.SystemClock.uptimeMillis();

        Steps(Ui ui) {
            super(ui.c);
            this.ui = ui;
            t.setTextAlign(Paint.Align.CENTER);
            t.setTextSize(12 * ui.c.getResources().getDisplayMetrics().scaledDensity);
            pos = new Spring(.55f, .9f, .001f, v -> { shown = v; invalidate(); });
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);   // 文字說明在卡片標題裡
        }

        void set(int state, int step, float fraction) {
            this.state = state;
            this.step = step;
            float goal = state == Flash.DONE ? Flash.STEPS.length - 1 : state == Flash.IDLE ? 0 : step + Math.max(0, Math.min(.98f, fraction));
            if (state == Flash.IDLE) { pos.snap(0); java.util.Arrays.fill(pop, 0); }
            else pos.to(Math.min(goal, Flash.STEPS.length - 1));
            invalidate();
        }

        @Override protected void onMeasure(int w, int h) {
            setMeasuredDimension(MeasureSpec.getSize(w), Math.round(ui.px(26) + ui.px(8) + t.getTextSize() * 1.4f));
        }

        private boolean done(int i) { return state == Flash.DONE || (i < step && state != Flash.IDLE); }

        @Override protected void onDraw(Canvas c) {
            int n = Flash.STEPS.length;
            float r = ui.px(13), y = r, w = getWidth(), gap = (w - 2 * r) / (n - 1);
            long now = android.os.SystemClock.uptimeMillis();
            boolean animating = false;
            // 底線和主色線
            p.setStyle(Paint.Style.FILL);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeWidth(ui.px(3));
            p.setColor(ui.controlTrack());
            c.drawLine(r, y, w - r, y, p);
            p.setColor(state == Flash.FAILED ? ui.danger : state == Flash.DONE ? ui.good : ui.accent);
            if (shown > 0) c.drawLine(r, y, r + gap * Math.min(n - 1, shown), y, p);
            for (int i = 0; i < n; i++) {
                float cx = r + gap * i;
                boolean d = done(i), cur = i == step && state == Flash.RUNNING, bad = i == step && state == Flash.FAILED;
                if (d && pop[i] == 0) pop[i] = now;
                if (!d) pop[i] = 0;
                float k = 1;
                if (d) {                                 // 完成時彈一下：放大 18% 再回來
                    float e = (now - pop[i]) / 320f;
                    if (e < 1) { k = 1 + .18f * (float) Math.sin(Math.PI * e) * (1 - e); animating = true; }
                }
                float rr = r * k;
                if (cur) {                               // 呼吸的光圈
                    float ph = ((now - born) % 1400) / 1400f;
                    p.setStyle(Paint.Style.FILL);
                    p.setColor(alpha(ui.accent, .28f * (1 - ph)));
                    c.drawCircle(cx, y, r + ui.px(7) * ph, p);
                    animating = true;
                }
                p.setStyle(Paint.Style.FILL);
                p.setColor(d ? (state == Flash.DONE ? ui.good : ui.accent) : bad ? ui.danger : cur ? ui.card : ui.cell2);
                c.drawCircle(cx, y, rr, p);
                if (!d && !bad) {                        // 外圈
                    p.setStyle(Paint.Style.STROKE);
                    p.setStrokeWidth(ui.px(cur ? 2.2f : 1.2f));
                    p.setColor(cur ? ui.accent : ui.line);
                    c.drawCircle(cx, y, rr - p.getStrokeWidth() / 2, p);
                }
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeCap(Paint.Cap.ROUND);
                p.setStrokeJoin(Paint.Join.ROUND);
                p.setStrokeWidth(ui.px(2));
                if (d) {                                 // 勾：跟著彈出時一筆畫完
                    float e = Math.min(1, (now - pop[i]) / 260f);
                    mark.reset();
                    float s = rr / 13;
                    float ax = cx - 5 * s, ay = y + .2f * s, bx = cx - 1.5f * s, by = y + 3.6f * s, ex = cx + 5.5f * s, ey = y - 4 * s;
                    mark.moveTo(ax, ay);
                    if (e < .4f) mark.lineTo(ax + (bx - ax) * e / .4f, ay + (by - ay) * e / .4f);
                    else { mark.lineTo(bx, by); float f = (e - .4f) / .6f; mark.lineTo(bx + (ex - bx) * f, by + (ey - by) * f); }
                    p.setColor(0xFFFFFFFF);
                    c.drawPath(mark, p);
                } else if (bad) {
                    p.setColor(0xFFFFFFFF);
                    c.drawLine(cx, y - 5 * k * ui.dp, cx, y + 1.5f * ui.dp, p);
                    p.setStyle(Paint.Style.FILL);
                    c.drawCircle(cx, y + 5 * ui.dp, 1.3f * ui.dp, p);
                } else if (cur) {
                    p.setStyle(Paint.Style.FILL);
                    p.setColor(ui.accent);
                    c.drawCircle(cx, y, ui.px(4), p);
                }
                t.setColor(cur ? ui.accent : bad ? ui.danger : d ? ui.text : ui.sub);
                t.setFakeBoldText(cur || bad);
                c.drawText(Flash.STEPS[i], Math.max(t.measureText(Flash.STEPS[i]) / 2, Math.min(w - t.measureText(Flash.STEPS[i]) / 2, cx)),
                        2 * r + ui.px(8) + t.getTextSize(), t);
            }
            if (animating) postInvalidateOnAnimation();
        }
    }

    /** 進度條：寬度用彈簧追；不知道進度時一道光在軌道上來回掃；完成變綠、失敗變紅（顏色漸變）。 */
    static final class Bar extends View {
        private final Ui ui;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final Spring value, tint;
        private float shown, color;                       // color：0 主色、1 綠、-1 紅
        private boolean sweeping;
        private final long born = android.os.SystemClock.uptimeMillis();

        Bar(Ui ui) {
            super(ui.c);
            this.ui = ui;
            value = new Spring(.6f, 1, .0005f, v -> { shown = v; invalidate(); });
            tint = new Spring(.4f, 1, .002f, v -> { color = v; invalidate(); });
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        void set(float v, boolean indeterminate, int state) {
            if (state == Flash.IDLE) { value.snap(0); tint.snap(0); }
            else value.to(Math.max(0, Math.min(1, v)));
            float c = state == Flash.DONE ? 1 : state == Flash.FAILED ? -1 : 0;
            if (c != tint.target) tint.to(c);
            sweeping = indeterminate && state == Flash.RUNNING;
            invalidate();
        }

        @Override protected void onMeasure(int w, int h) { setMeasuredDimension(MeasureSpec.getSize(w), ui.px(8)); }

        @Override protected void onDraw(Canvas c) {
            float h = getHeight(), w = getWidth(), rad = h / 2;
            rect.set(0, 0, w, h);
            p.setShader(null);
            p.setColor(ui.controlTrack());
            c.drawRoundRect(rect, rad, rad, p);
            int fill = color >= 0 ? mix(ui.accent, ui.good, color) : mix(ui.accent, ui.danger, -color);
            float fw = Math.max(shown > 0 ? h : 0, w * shown);
            if (fw > 0) {
                rect.set(0, 0, fw, h);
                p.setColor(fill);
                c.drawRoundRect(rect, rad, rad, p);
            }
            if (sweeping) {                              // 掃過的光
                float ph = ((android.os.SystemClock.uptimeMillis() - born) % 1300) / 1300f, band = w * .35f;
                float x = -band + (w + band) * ph;
                p.setShader(new LinearGradient(x, 0, x + band, 0, new int[]{alpha(fill, 0), alpha(fill, .75f), alpha(fill, 0)}, null, Shader.TileMode.CLAMP));
                rect.set(0, 0, w, h);
                c.drawRoundRect(rect, rad, rad, p);
                p.setShader(null);
                postInvalidateOnAnimation();
            }
        }
    }
}
