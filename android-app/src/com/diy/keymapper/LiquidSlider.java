package com.diy.keymapper;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.Bundle;
import android.view.MotionEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import java.util.function.IntConsumer;

/**
 * 液態玻璃滑桿（liquid-glass 的 controls/RangeSlider.tsx）：平常是白色膠囊，按住時膨脹成透明玻璃透鏡，
 * 折射底下的軌道，並往左挪一點讓手指不擋住；拖得越快越被拉長。點軌道直接跳過去。
 * 值是 0..steps 的整數，由 {@link Ui#slider} 換算成實際數值。
 */
final class LiquidSlider extends Liquid.Animated {
    private static final float TRACK = 32, LW = 245, LH = 120, RW = 132, RH = 68, LEAD = 22;
    private final Ui ui;
    private final float u, mx;
    private final int steps, slop;
    private int value;
    private boolean pressed, moved;
    private float downX, downY, start, stretch;
    private final Liquid.S shown, press = new Liquid.S(0);
    private final Liquid.Lens lens = new Liquid.Lens();
    private final Liquid.Painter painter;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final IntConsumer live;
    private final Runnable done;

    LiquidSlider(Ui ui, int steps, int value, IntConsumer live, Runnable done) {
        super(ui.c);
        this.ui = ui;
        this.steps = steps;
        this.value = value;
        this.live = live;
        this.done = done;
        u = 10 * ui.dp / TRACK;                          // 軌道 10 dp 高
        mx = 20 * ui.dp;                                 // 按住時透鏡伸出軌道兩端，留邊
        shown = new Liquid.S(value / (float) steps);
        painter = new Liquid.Painter(ui.dp);
        slop = android.view.ViewConfiguration.get(ui.c).getScaledTouchSlop();
        setFocusable(true);
    }

    int value() { return value; }

    /** 外面的 −／＋ 按鈕和無障礙服務用：移動 k 格。 */
    void nudge(int k) { set(value + k); done.run(); }

    private void set(int v) {
        v = Math.max(0, Math.min(steps, v));
        if (v == value) return;
        value = v;
        live.accept(v);
        kick();
    }

    private float length() { return Math.max(1, getWidth() - 2 * mx); }

    @Override protected void onMeasure(int w, int h) {
        setMeasuredDimension(MeasureSpec.getSize(w), Math.round(LH * u + 10 * ui.dp));
    }

    @Override boolean advance(float dt, boolean instant) {
        float f = value / (float) steps;
        if (instant) { shown.x = f; shown.v = 0; press.x = pressed ? 1 : 0; press.v = 0; stretch = 0; return false; }
        boolean moving = Liquid.step(shown, f, 30, 1, dt);
        float speed = shown.v * length() / u;            // 設計單位／秒
        float s = Math.max(-.04f, Math.min(.04f, speed * 3e-5f * 3));
        stretch += (s - stretch) * Math.min(1, dt * 18);
        boolean pressing = Liquid.step(press, pressed ? 1 : 0, Liquid.PRESS_W, Liquid.PRESS_Z, dt);
        return moving || pressing || Math.abs(stretch) > 1e-4f;
    }

    private void track(Canvas c) {
        float cy = getHeight() / 2f, th = TRACK * u, l = mx, r = getWidth() - mx;
        paint.setColor(ui.controlTrack());
        c.drawRoundRect(l, cy - th / 2, r, cy + th / 2, th / 2, th / 2, paint);
        float end = Math.max(l + th, l + shown.x * length());
        paint.setColor(ui.fill);
        c.drawRoundRect(l, cy - th / 2, end, cy + th / 2, th / 2, th / 2, paint);
    }

    @Override void paint(Canvas c) {
        track(c);
        Liquid.press(lens, press.x, RW, RH, LW, LH, 1, u, 1);
        float pc = Liquid.sat(press.x), len = length(), inset = lens.hx * (1 - .44f * pc);
        float x = Math.min(len - inset, Math.max(inset, shown.x * len - LEAD * u * pc));
        lens.cx = mx + x;
        lens.cy = getHeight() / 2f;
        lens.stretchX = 1 + Math.abs(stretch);
        lens.stretchY = 1 - Math.abs(stretch) * .45f;
        lens.shiftX = stretch * -60 * u;
        painter.draw(c, lens, this::track);
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        if (!isEnabled()) return false;
        float x = e.getX();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                pressed = true;
                moved = false;
                downX = x;
                downY = e.getY();
                start = value / (float) steps;
                kick();
                return true;
            case MotionEvent.ACTION_MOVE: {
                float dx = x - downX;
                if (!moved) {                            // 直向的拖動留給捲動
                    if (Math.abs(dx) < slop || Math.abs(dx) < Math.abs(e.getY() - downY)) return true;
                    moved = true;
                    downX = x;
                    getParent().requestDisallowInterceptTouchEvent(true);
                    dx = 0;
                }
                set(Math.round((start + dx / length()) * steps));
                return true;
            }
            case MotionEvent.ACTION_UP:
                pressed = false;
                if (!moved) {                            // 點在軌道上（不是圓鈕）：跳過去
                    float glass = mx + shown.x * length();
                    if (Math.abs(x - glass) > RW * u / 2 + 8 * ui.dp) set(Math.round((x - mx) / length() * steps));
                    performClick();
                }
                done.run();
                kick();
                return true;
            case MotionEvent.ACTION_CANCEL:
                pressed = false;
                kick();
                return true;
        }
        return true;
    }

    @Override public boolean performClick() { return super.performClick(); }

    @Override public CharSequence getAccessibilityClassName() { return android.widget.SeekBar.class.getName(); }

    @Override public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        info.setRangeInfo(AccessibilityNodeInfo.RangeInfo.obtain(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT, 0, steps, value));
        if (value > 0) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD);
        if (value < steps) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
    }

    @Override public boolean performAccessibilityAction(int action, Bundle args) {
        int k = Math.max(1, steps / 20);
        if (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) { nudge(k); return true; }
        if (action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) { nudge(-k); return true; }
        return super.performAccessibilityAction(action, args);
    }
}
