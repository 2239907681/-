package com.diy.keymapper;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.MotionEvent;
import android.widget.Button;
import android.widget.LinearLayout;
import java.util.function.IntConsumer;

/**
 * 液態玻璃分段選擇（liquid-glass 的 glass-tabs.tsx ＋ glass-lens.tsx）：選取的膠囊是一片玻璃，
 * 換選項時離開原位、膨脹成透明玻璃滑過去（寬 +12%、高 +35%），一路折射並放大經過的文字，到了再變回膠囊。
 * 按住目前的選項會在原地打開；左右拖動時跟著手指，放手選最近的。
 * 文字自己畫（透鏡才折射得到）；子元件是看不見的按鈕，留給無障礙服務。
 */
final class LiquidTabs extends LinearLayout {
    private static final float UNITS = 80, OPTICS = UNITS * 1.35f / 120, TRAVEL_W = .12f, TRAVEL_H = .35f;
    private final Ui ui;
    private final String[] names;
    private final Button[] items;
    private final IntConsumer pick;
    private final float m, pad;
    private int selected;
    private boolean pressed, dragging;
    private Float dragX;
    private float downX, downY;
    private final int slop;
    private final Liquid.S mx = new Liquid.S(0), mw = new Liquid.S(0), press = new Liquid.S(0);
    private boolean placed;
    private long last;
    private final Liquid.Lens lens = new Liquid.Lens();
    private final Liquid.Painter painter;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG), text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final android.graphics.Path clip = new android.graphics.Path();

    /** m = 四周留給膨脹透鏡的邊（dp），版面上用負邊距抵掉。 */
    static final int MARGIN = 8;

    LiquidTabs(Ui ui, String[] names, int selected, IntConsumer pick) {
        super(ui.c);
        this.ui = ui;
        this.names = names;
        this.selected = selected;
        this.pick = pick;
        m = MARGIN * ui.dp;
        pad = 3 * ui.dp;
        painter = new Liquid.Painter(ui.dp);
        slop = android.view.ViewConfiguration.get(ui.c).getScaledTouchSlop();
        setWillNotDraw(false);
        setClipChildren(false);
        int p = Math.round(m + pad);
        setPadding(p, p, p, p);
        text.setTextAlign(Paint.Align.CENTER);
        text.setTextSize((ui.flat ? 14 : 15) * ui.c.getResources().getDisplayMetrics().scaledDensity);
        items = new Button[names.length];
        for (int i = 0; i < names.length; i++) {
            int k = i;
            Button b = new Button(ui.c);
            b.setText(names[i]);
            b.setTextColor(0);                           // 文字由 LiquidTabs 畫
            b.setBackground(null);
            b.setMinHeight(0);
            b.setMinWidth(0);
            b.setMinimumHeight(0);
            b.setMinimumWidth(0);
            b.setPadding(0, 0, 0, 0);
            b.setStateListAnimator(null);
            b.setGravity(Gravity.CENTER);
            b.setOnClickListener(v -> select(k));
            items[i] = b;
            addView(b, new LayoutParams(0, -1, 1));
        }
        mark();
    }

    private void mark() {
        for (int i = 0; i < items.length; i++) items[i].setSelected(i == selected);
    }

    private void select(int k) {
        if (k == selected) { kick(); return; }
        selected = k;
        Ui.tick(this);
        mark();
        pick.accept(k);
        kick();
    }

    private void kick() { postInvalidateOnAnimation(); }

    private float center(int i) { Button b = items[i]; return b.getLeft() + b.getWidth() / 2f; }

    private int nearest(float x) {
        int best = 0;
        for (int i = 1; i < items.length; i++) if (Math.abs(center(i) - x) < Math.abs(center(best) - x)) best = i;
        return best;
    }

    private int highlight() { return ui.flat ? (ui.dark ? 0xFF636366 : 0xFFFFFFFF) : ui.dark ? 0xFF404040 : 0xFFFFFFFF; }

    private boolean advance(float dt) {
        if (items[0].getWidth() == 0) return false;
        float goalX = center(selected), goalW = items[selected].getWidth();
        if (dragX != null) goalX = Math.max(center(0), Math.min(center(items.length - 1), dragX));
        if (!placed) { mx.x = goalX; mw.x = goalW; placed = true; }
        boolean instant = Spring.instant || android.animation.ValueAnimator.getDurationScale() == 0;
        if (instant) { mx.x = goalX; mx.v = 0; mw.x = goalW; mw.v = 0; press.x = pressed ? 1 : 0; press.v = 0; return false; }
        float w = dragX != null ? 40 : 14, z = dragX != null ? .999f : .75f;
        boolean a = Liquid.step(mx, goalX, w, z, dt), b = Liquid.step(mw, goalW, w, z, dt);
        boolean traveling = dragX == null && Math.abs(mx.x - goalX) > goalW * .06f;   // 還沒到：保持透明
        boolean c = Liquid.step(press, pressed || traveling ? 1 : 0, Liquid.PRESS_W, Liquid.PRESS_Z, dt);
        return a || b || c;
    }

    private void labels(Canvas c, boolean top) {
        float base = getHeight() / 2f - (text.ascent() + text.descent()) / 2;
        for (int i = 0; i < names.length; i++) {
            boolean on = i == selected;
            text.setTypeface(on ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            text.setColor(top || on ? ui.text : ui.sub);
            c.drawText(names[i], center(i), base, text);
        }
    }

    /** 透鏡底下的東西：軌道和所有文字。 */
    private void under(Canvas c) {
        float h = getHeight() - 2 * m;
        paint.setColor(ui.flat ? ui.controlTrack() : ui.dark ? 0x14FFFFFF : 0x0D000000);
        c.drawRoundRect(m, m, getWidth() - m, getHeight() - m, h / 2, h / 2, paint);
        labels(c, false);
    }

    @Override protected void dispatchDraw(Canvas c) {
        long now = System.nanoTime();
        float dt = last == 0 ? 1 / 60f : Math.min((now - last) / 1e9f, 1 / 24f);
        boolean moving = advance(dt);
        last = moving ? now : 0;
        under(c);
        if (items[0].getWidth() > 0) {
            float p = Math.max(-.12f, Math.min(1.15f, press.x)), pc = Liquid.sat(press.x), mh = items[0].getHeight();
            float unit = mh / UNITS, swell = 1 + TRAVEL_H * p;
            lens.hx = mw.x / 2 * (1 + TRAVEL_W * p);
            lens.hy = mh / 2 * swell;
            lens.cx = mx.x;
            lens.cy = getHeight() / 2f;
            lens.radius = Math.min(lens.hx, lens.hy) - .5f;
            lens.bevel = Liquid.lerp(UNITS * .42f, 62 * OPTICS, pc) * unit;
            lens.refract = Liquid.lerp(6, 37, pc) * OPTICS * Liquid.lerp(.06f, 1, pc) * unit;
            lens.mag = .12f * pc;
            lens.disp = .12f * pc;
            lens.frost = 1 - pc;
            lens.rim = .55f * Liquid.lerp(.04f, 1, pc);
            lens.inner = .1f * pc;
            lens.topRefl = .3f * pc;
            lens.caustic = .08f * pc;
            lens.shadow = .12f * Liquid.lerp(.55f, 1, pc) * pc;
            lens.shadowSoft = 34 * OPTICS * Liquid.lerp(.6f, 1, pc) * unit;
            lens.shadowOff = 22 * OPTICS * Liquid.lerp(.5f, 1, pc) * unit;
            int hl = highlight();
            lens.frostCenter = hl;
            lens.frostEdge = hl == 0xFFFFFFFF ? 0xFFE9EBEF : hl;
            painter.draw(c, lens, this::under);
            if (lens.frost > .02f) {                     // 霧面膠囊上的文字：裁成透鏡的形狀
                clip.reset();
                clip.addRoundRect(lens.cx - lens.hx, lens.cy - lens.hy, lens.cx + lens.hx, lens.cy + lens.hy, lens.radius, lens.radius, android.graphics.Path.Direction.CW);
                c.save();
                c.clipPath(clip);
                c.saveLayerAlpha(null, Math.round(255 * Liquid.sat(lens.frost)));
                labels(c, true);
                c.restore();
                c.restore();
            }
        }
        super.dispatchDraw(c);
        if (moving) postInvalidateOnAnimation();
    }

    @Override public boolean onInterceptTouchEvent(MotionEvent e) { return true; }

    @Override public boolean onTouchEvent(MotionEvent e) {
        float x = e.getX();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = x;
                downY = e.getY();
                dragging = false;
                pressed = nearest(x) == selected;        // 按在目前的選項上：原地打開
                kick();
                return true;
            case MotionEvent.ACTION_MOVE:
                if (!dragging) {
                    float dx = Math.abs(x - downX);
                    if (dx < slop || dx < Math.abs(e.getY() - downY)) return true;
                    dragging = true;
                    pressed = true;
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                dragX = x;
                kick();
                return true;
            case MotionEvent.ACTION_UP: {
                int k = nearest(dragging && dragX != null ? dragX : x);
                pressed = false;
                dragX = null;
                dragging = false;
                select(k);
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                pressed = false;
                dragX = null;
                dragging = false;
                kick();
                return true;
        }
        return true;
    }
}
