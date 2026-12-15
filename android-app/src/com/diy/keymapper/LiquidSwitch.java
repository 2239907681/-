package com.diy.keymapper;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.MotionEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import java.util.function.Consumer;

/**
 * 液態玻璃開關（liquid-glass 的 controls/Switch.tsx）：白色圓鈕按住或滑過軌道時膨脹成透明玻璃，
 * 折射底下的軌道；可以拖動，快速一甩照甩的方向切換。iOS 26 的比例：64 × 28 dp。
 */
final class LiquidSwitch extends Liquid.Animated {
    private static final float TW = 137, TH = 60, KW = 81, KH = 51, PAD = (TH - KH) / 2, SCALE = 1.55f;
    private static final float FLICK = .11f, FLICK_MS = 80;   // 放手前 80 ms 內每毫秒移動 0.11 dp 以上算甩
    private final Ui ui;
    private final float u, mx, my, travel;
    private boolean on, pressed, moved;
    private Float dragPos;
    private float downX, downY, startPos, trailX;
    private long trailT;
    private final Liquid.S pos, press = new Liquid.S(0);
    private final Liquid.Lens lens = new Liquid.Lens();
    private final Liquid.Painter painter;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int slop;
    Consumer<Boolean> listener;

    LiquidSwitch(Ui ui, boolean on, Consumer<Boolean> listener) {
        super(ui.c);
        this.ui = ui;
        this.on = on;
        this.listener = listener;
        u = 28 * ui.dp / TH;
        mx = 10 * ui.dp;                                 // 膨脹的透鏡會伸出軌道，留邊
        my = 7 * ui.dp;
        travel = TW - KW - PAD * 2;
        pos = new Liquid.S(on ? 1 : 0);
        painter = new Liquid.Painter(ui.dp);
        slop = android.view.ViewConfiguration.get(ui.c).getScaledTouchSlop();
        setClickable(true);
        setFocusable(true);
    }

    boolean isChecked() { return on; }

    void setChecked(boolean v) {
        if (v == on) return;
        on = v;
        Ui.tick(this);
        sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_CLICKED);
        if (listener != null) listener.accept(v);
        kick();
    }

    void toggle() { setChecked(!on); }

    @Override public boolean performClick() { super.performClick(); toggle(); return true; }

    @Override protected void onMeasure(int w, int h) { setMeasuredDimension(Math.round(TW * u + 2 * mx), Math.round(TH * u + 2 * my)); }

    @Override boolean advance(float dt, boolean instant) {
        float target = dragPos != null ? dragPos : on ? 1 : 0;
        if (instant) { pos.x = target; pos.v = 0; press.x = pressed ? 1 : 0; press.v = 0; return false; }
        boolean travelling = dragPos == null && Math.abs(pos.x - target) > .08f;   // 滑過軌道時也膨脹
        boolean a = dragPos != null ? Liquid.step(pos, target, 40, 1, dt) : Liquid.step(pos, target, 15, .7f, dt);
        boolean b = Liquid.step(press, pressed || travelling ? 1 : 0, Liquid.PRESS_W, Liquid.PRESS_Z, dt);
        return a || b;
    }

    private void track(Canvas c) {
        float l = mx, t = my, r = mx + TW * u, b = my + TH * u, rad = TH * u / 2;
        paint.setColor(ui.controlTrack());
        c.drawRoundRect(l, t, r, b, rad, rad, paint);
        paint.setColor(ui.fill);
        paint.setAlpha(Math.round(255 * Liquid.sat(pos.x)));
        c.drawRoundRect(l, t, r, b, rad, rad, paint);
    }

    @Override void paint(Canvas c) {
        track(c);
        float k = KH * SCALE / 120;
        Liquid.press(lens, press.x, KW, KH, KW * SCALE, KH * SCALE, 1, u, k);
        lens.radius = Math.min(lens.hx, lens.hy) - 1;   // 一直是膠囊
        lens.cx = mx + (PAD + KW / 2 + pos.x * travel) * u;
        lens.cy = my + TH * u / 2;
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
                startPos = on ? 1 : 0;
                trailX = x;
                trailT = e.getEventTime();
                kick();
                return true;
            case MotionEvent.ACTION_MOVE: {
                if (e.getEventTime() - trailT > FLICK_MS) { trailX = x; trailT = e.getEventTime(); }
                float dx = x - downX;
                if (!moved) {
                    if (Math.abs(dx) < slop || Math.abs(dx) < Math.abs(e.getY() - downY)) return true;
                    moved = true;
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                dragPos = Liquid.sat(startPos + dx / (travel * u));
                kick();
                return true;
            }
            case MotionEvent.ACTION_UP: {
                pressed = false;
                if (!moved) { dragPos = null; performClick(); return true; }
                long span = e.getEventTime() - trailT;
                float speed = span > 0 && span <= FLICK_MS * 2 ? (x - trailX) / span / ui.dp : 0;
                boolean next = Math.abs(speed) >= FLICK ? speed > 0 : dragPos != null && dragPos > .5f;
                dragPos = null;
                if (next != on) setChecked(next); else kick();
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                pressed = false;
                dragPos = null;
                kick();
                return true;
        }
        return true;
    }

    @Override public CharSequence getAccessibilityClassName() { return android.widget.Switch.class.getName(); }

    @Override public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        info.setCheckable(true);
        info.setChecked(on);
    }
}
