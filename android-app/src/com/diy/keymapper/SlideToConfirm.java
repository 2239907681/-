package com.diy.keymapper;

import android.graphics.*;
import android.view.MotionEvent;
import android.view.accessibility.AccessibilityNodeInfo;

/**
 * 滑動確認（liquid-glass 的 glass-slide-to-confirm.tsx）：把玻璃圓鈕拖到底才執行，提早放手會彈回去。
 *
 *   平常    ( › )  滑動啟動懸浮球      圓鈕是白色霧面玻璃；文字偏暗，一道光一直從左掃到右
 *   拖動    ███═( › )  啟動懸浮球      圓鈕變成透明玻璃，折射經過的填充和文字、隨速度拉長；
 *                                     填充跟在後面，中間一條越拉越細的橋；軌道在圓鈕周圍像薄膜一樣鼓起
 *   執行中          正在啟動 ((◌))     軌道收成一圈包住圓鈕，箭頭換成轉圈
 *   完成       懸浮球已啟動 ( ✓ )     圓鈕溶成填充的顏色，箭頭的筆畫彎成勾，膨一下
 *
 * 完成後點一下圓鈕執行 stop：軌道先張開，圓鈕再飛回起點，落地時壓扁一點。
 * 數值（彈簧、比例）照原始碼，長度換成 dp。
 */
final class SlideToConfirm extends Liquid.Animated {
    interface Action { void run(SlideToConfirm s); }

    private static final float UNITS = 80, OPTICS = UNITS * 1.35f / 120;
    private static final float[] CHEVRON = {9.5f, 5.5f, 16, 12, 9.5f, 18.5f}, CHECK = {4.5f, 12.75f, 10.5f, 18.75f, 19.5f, 5.25f};

    private HandSky sky;                                 // 不為 null：軌道是一片真玻璃，見 onGlass
    private final int[] here = new int[2], there = new int[2];
    private final Ui ui;
    private final float dp, h, d, pad, mx, my;
    private final String label, pendingLabel, doneLabel;
    private final Action confirm;
    private final Runnable stop;
    Runnable changed;                                    // 狀態改變時（給外面更新說明文字）
    private int state;                                   // 0 = 平常，1 = 執行中，2 = 完成
    private final Liquid.S x = new Liquid.S(0), tail = new Liquid.S(0), swell = new Liquid.S(0), press = new Liquid.S(0),
            collapse = new Liquid.S(0), spin = new Liquid.S(0), dissolve = new Liquid.S(0), morph = new Liquid.S(0),
            popX = new Liquid.S(0), popY = new Liquid.S(0);
    private boolean dragging, locked, arrived, reopening, homing, greeted, nudged, thumbDown, placed;
    private float dragGoal, grab, trailX, spinAngle, travel = 1;
    private long trailT, shimmer = System.nanoTime(), lastNudge = System.nanoTime();
    private final Liquid.Lens lens = new Liquid.Lens();
    private final Liquid.Painter painter;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG), text = new Paint(Paint.ANTI_ALIAS_FLAG), mark = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path bed = new Path(), fillPath = new Path(), markPath = new Path();
    private final RectF oval = new RectF();
    // 這一幀的幾何（write 算出來，畫的時候用）
    private float squash, shown, stretchX = 1, stretchY = 1, speed, fade, shift, show, off, lead, over;

    SlideToConfirm(Ui ui, String label, String pendingLabel, String doneLabel, boolean done, Action confirm, Runnable stop) {
        super(ui.c);
        this.ui = ui;
        this.label = label;
        this.pendingLabel = pendingLabel;
        this.doneLabel = doneLabel;
        this.confirm = confirm;
        this.stop = stop;
        dp = ui.dp;
        h = 56 * dp;                                     // 軌道高；圓鈕內縮 4
        pad = 4 * dp;
        d = h - 2 * pad;
        mx = 16 * dp;                                    // 透鏡、軌道伸縮和投影的留白，版面用負邊距抵掉
        my = 14 * dp;
        painter = new Liquid.Painter(dp);
        text.setTextAlign(Paint.Align.CENTER);
        text.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        text.setTextSize(16 * ui.c.getResources().getDisplayMetrics().scaledDensity);
        mark.setStyle(Paint.Style.STROKE);
        mark.setStrokeCap(Paint.Cap.ROUND);
        mark.setStrokeJoin(Paint.Join.ROUND);
        if (done) {
            state = 2;
            locked = arrived = greeted = nudged = true;
            collapse.x = dissolve.x = morph.x = 1;
        }
        setClickable(true);
        setFocusable(true);
        describe();
    }

    /**
     * 放在 {@link HandSky} 上用：軌道換成和底欄相同的玻璃膠囊（墊在這個 View 下面），圓鈕折射底圖。
     * 回傳包好的容器；四周仍有 16／14 dp 的留白，版面用負邊距抵掉。
     */
    android.widget.FrameLayout onGlass(HandSky sky) {
        this.sky = sky;
        ui.wall = sky;
        android.widget.FrameLayout f = new android.widget.FrameLayout(ui.c);
        f.setClipChildren(false);
        android.widget.FrameLayout.LayoutParams p = new android.widget.FrameLayout.LayoutParams(-1, Math.round(h));
        p.setMargins(Math.round(mx), Math.round(my), Math.round(mx), Math.round(my));
        f.addView(ui.pane(new android.view.View(ui.c), -1, ui.glassTop), p);
        setTranslationZ(12 * dp);                        // 玻璃有高度（投影），滑條要蓋在它上面
        f.addView(this, new android.widget.FrameLayout.LayoutParams(-1, -2));
        return f;
    }

    /** 圓鈕透鏡底下的東西：玻璃軌道不是自己畫的，這裡補上底圖和玻璃的淡染色。 */
    private void behind(Canvas c) {
        if (press.x > .01f) {
            getLocationInWindow(here);
            sky.getLocationInWindow(there);
            c.save();
            c.translate(there[0] - here[0], there[1] - here[1]);
            sky.draw(c);
            c.restore();
            paint.setShader(null);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(ui.glassTop);
            c.drawRoundRect(mx, my, getWidth() - mx, my + h, h / 2, h / 2, paint);
        }
        under(c);
    }

    /** 外面的動作完成了：圓鈕變成勾。 */
    void success() { state = 2; describe(); if (changed != null) changed.run(); kick(); }

    /** 回到平常：軌道張開，圓鈕飛回起點。 */
    void unlock() {
        state = 0;
        dragging = false;
        if (locked) { arrived = false; reopening = true; }
        describe();
        if (changed != null) changed.run();
        kick();
    }

    boolean done() { return state == 2; }

    /** 建立時外面的工作已經在跑（畫面重建）：直接停在「執行中」，不再執行 confirm。 */
    SlideToConfirm busy() {
        state = 1;
        locked = arrived = greeted = nudged = true;
        collapse.x = 1;
        describe();
        return this;
    }

    boolean busyNow() { return state == 1; }

    private void describe() { setContentDescription(state == 2 ? doneLabel + "，點兩下停止" : state == 1 ? pendingLabel : label); }

    @Override protected void onMeasure(int w, int hs) { setMeasuredDimension(MeasureSpec.getSize(w), Math.round(h + 2 * my)); }

    @Override protected void onSizeChanged(int w, int hh, int ow, int oh) {
        travel = Math.max(1, w - 2 * mx - h);
        if (arrived && !dragging) { x.x = tail.x = travel; x.v = tail.v = 0; }
        placed = true;
    }

    private static float smooth(float a, float b, float v) { float t = Liquid.sat((v - a) / (b - a)); return t * t * (3 - 2 * t); }

    // ------------------------------------------------------------ 每一幀

    @Override boolean advance(float dt, boolean instant) {
        float goal = locked ? travel : 0;
        if (dragging) goal = dragGoal < 0 ? pad * dragGoal / (d / 2 - dragGoal) : Math.min(dragGoal, travel);   // 往起點外拉：越拉越緊
        boolean moving;
        if (instant) {
            x.x = tail.x = goal;
            x.v = tail.v = swell.x = swell.v = press.x = press.v = 0;
            moving = false;
        } else {
            if (dragging) homing = false;
            boolean a = dragging ? Liquid.step(x, goal, 40, .999f, dt) : homing ? Liquid.step(x, goal, 22, .75f, dt) : Liquid.step(x, goal, 14, .75f, dt);
            if (!a) homing = false;
            boolean open = dragging || Math.abs(x.x - goal) > d * .06f;   // 還沒到：保持透明
            boolean b = Liquid.step(press, open ? 1 : 0, Liquid.PRESS_W, Liquid.PRESS_Z, dt);
            boolean c = Liquid.step(tail, x.x, 17, .8f, dt);
            boolean e = Liquid.step(swell, dragging ? 1 : 0, 24, .32f, dt);
            moving = a || b || c || e;
        }
        if (locked && !arrived && !reopening && Math.abs(x.x - travel) <= d * .06f) {   // 到底：執行
            arrived = nudged = true;
            state = 1;
            describe();
            if (changed != null) changed.run();
            confirm.run(this);
        }
        boolean closing;
        if (instant) { collapse.x = arrived ? 1 : 0; collapse.v = 0; closing = false; }
        else closing = Liquid.step(collapse, arrived ? 1 : 0, 13.4f, 1, dt);
        boolean freed = false;
        if (reopening && collapse.x <= .09f) { reopening = locked = false; freed = homing = true; }
        boolean confirmed = state == 2 && !dragging && collapse.x > .99f;
        if (confirmed && !greeted && !instant) { popX.v += 29; popY.v += 18.7f; }
        greeted = confirmed;
        float spinGoal = state == 1 && collapse.x > .6f ? 1 : 0;
        float dissolveGoal = confirmed || state != 2 && dissolve.x > .5f && collapse.x > .75f ? 1 : 0;
        boolean marking;
        if (instant) {
            spin.x = spinGoal; dissolve.x = dissolveGoal; morph.x = confirmed ? 1 : 0; popX.x = popY.x = 0;
            marking = false;
        } else {
            boolean a = Liquid.step(spin, spinGoal, spinGoal > 0 ? 18 : 40, 1, dt);
            boolean b = Liquid.step(dissolve, dissolveGoal, 40, 1, dt);
            boolean c = Liquid.step(morph, confirmed ? 1 : 0, 20, 1, dt);
            boolean f = Liquid.step(popX, 0, 17, .42f, dt), g = Liquid.step(popY, 0, 12, .34f, dt);
            marking = a || b || c || f || g;
        }
        if (spin.x > .01f) spinAngle = (spinAngle + dt * 360) % 360;
        // 平常時每 4.2 秒推圓鈕一下，提示它可以滑，直到第一次碰它
        long now = System.nanoTime();
        if (!nudged && state == 0 && !dragging && !instant && now - lastNudge > 4_200_000_000L) { lastNudge = now; x.v = 8 * d; moving = true; }
        boolean shimmering = !instant && state == 0 && collapse.x < .3f;   // 文字上的光一直在跑
        return moving || closing || marking || freed || spin.x > .01f || shimmering || !nudged && state == 0;
    }

    /** 算出這一幀的位置和形變（原始碼的 write）。 */
    private void write() {
        float p = Liquid.sat(x.x / travel), c = Liquid.sat(collapse.x), r = d / 2;
        off = c * travel;
        float push = dragging ? 0 : Math.max(0, -x.x);  // 落回起點時撞牆壓扁，手指推只會靠過去
        squash = Math.min(.2f, 1.15f * push / d);
        shown = Math.max(x.x, -(pad + r * squash));
        speed = Liquid.sat(Math.abs(x.v) / (22 * d));
        lead = Math.min(16 * dp, .75f * Math.min(pad, Math.max(0, -shown)));
        over = Math.min(16 * dp, .78f * Math.max(0, shown - travel));
        stretchX = (1 + .2f * speed) * (1 - squash) * (1 + .12f * popX.x);
        stretchY = (1 - .12f * speed) * (1 + .6f * squash) * (1 + .12f * popY.x);
        fade = (1 - .7f * p) * (1 - smooth(0, 1 / 3f, c));
        shift = 12 * dp * p;
    }

    private float rise(float at, float amp, float centre, float reach) { float k = (at - centre) / reach; return amp * (float) Math.exp(-k * k); }

    /** 膠囊形，上下兩條長邊照 rise 鼓起（薄膜）。 */
    private void pill(Path path, float x0, float x1, float top, float bottom, float amp, float centre, float reach) {
        path.reset();
        float R = (bottom - top) / 2;
        if (x1 - x0 < 2 * R) x1 = x0 + 2 * R;
        int steps = Math.max(2, Math.round((x1 - x0 - 2 * R) / (6 * dp)));
        float a = x0 + R, b = x1 - R, s = rise(a, amp, centre, reach), e = rise(b, amp, centre, reach);
        path.moveTo(a, top - s);
        for (int i = 1; i <= steps; i++) { float at = a + (b - a) * i / steps; path.lineTo(at, top - rise(at, amp, centre, reach)); }
        oval.set(b - R, top - e, b + R, bottom + e);
        path.arcTo(oval, -90, 180);
        for (int i = steps - 1; i >= 0; i--) { float at = a + (b - a) * i / steps; path.lineTo(at, bottom + rise(at, amp, centre, reach)); }
        oval.set(a - R, top - s, a + R, bottom + s);
        path.arcTo(oval, 90, 180);
        path.close();
    }

    private float left() { return mx; }

    /** 透鏡底下的一切：軌道、文字（加掃光）、填充和填充上的白字。 */
    private void under(Canvas c) {
        float top = my, bottom = my + h, r = d / 2, centre = left() + pad + shown + r;
        float amp = Math.max(0, swell.x) * .043f * h * (1 + .8f * speed), reach = 1.35f * d / 2;
        // 軌道
        pill(bed, left() + off - lead, left() + travel + h + over, top, bottom, amp, centre, reach);
        paint.setShader(null);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(ui.controlTrack());
        if (sky == null) c.drawPath(bed, paint);
        // 文字：偏暗，一道光每 2 秒從左掃到右
        float tx = left() + h + (travel) / 2 + shift, ty = my + h / 2 - (text.ascent() + text.descent()) / 2;
        if (fade > .01f) {
            float wide = text.measureText(label), t = ((System.nanoTime() - shimmer) / 1e9f % 2) / 2;
            float band = 2 * 2 * label.length() * dp, at = tx - wide * .75f + wide * 1.5f * t;
            text.setShader(new LinearGradient(at - band, 0, at + band, 0, new int[]{ui.sub, ui.text, ui.sub}, null, Shader.TileMode.CLAMP));
            text.setAlpha(Math.round(255 * fade));
            c.drawText(label, tx, ty, text);
            text.setShader(null);
        }
        // 狀態文字：在收起的軌道左邊
        float c1 = Liquid.sat(collapse.x);
        String status = state == 1 ? pendingLabel : state == 2 ? doneLabel : reopening ? doneLabel : "";
        if (!status.isEmpty() && c1 > .4f) {
            text.setColor(ui.text);
            text.setAlpha(Math.round(255 * smooth(.4f, 1, c1)));
            text.setTextAlign(Paint.Align.RIGHT);
            c.drawText(status, left() + off - lead - 12 * dp, ty, text);
            text.setTextAlign(Paint.Align.CENTER);
        }
        // 填充：從起點到尾巴，再一條橋接到圓鈕
        float back = Math.min(0, shown + r * squash);   // 填充從壓扁的圓鈕邊緣開始
        float tailAt = Math.max(0, tail.x - off - back), headAt = Math.max(0, shown - off - back), gap = headAt - tailAt;
        float out = Math.max(tailAt, headAt) - .5f;
        show = Liquid.lerp(Liquid.sat(press.x), 1, Liquid.sat(out / (6 * dp)));
        if (show < .01f) return;
        float fx = left() + pad + off + back, ft = my + pad, fb = ft + d, lift = amp * .8f;
        fillPath.reset();
        if (gap > .5f) {
            float a = fx + tailAt + r, b = fx + headAt + r, waist = Math.min(.2f * gap, .74f * r), mid = (a + b) / 2;
            fillPath.moveTo(fx + r, ft - rise(fx + r, lift, centre, reach));
            int steps = Math.max(1, Math.round((a - fx - r) / (6 * dp)));
            for (int i = 1; i <= steps; i++) { float at = fx + r + (a - fx - r) * i / steps; fillPath.lineTo(at, ft - rise(at, lift, centre, reach)); }
            fillPath.cubicTo(mid, ft + waist, mid, ft + waist, b, ft - rise(b, lift, centre, reach));
            float e = rise(b, lift, centre, reach);
            oval.set(b - r, ft - e, b + r, fb + e);
            fillPath.arcTo(oval, -90, 180);
            fillPath.cubicTo(mid, fb - waist, mid, fb - waist, a, fb + rise(a, lift, centre, reach));
            for (int i = steps - 1; i >= 0; i--) { float at = fx + r + (a - fx - r) * i / steps; fillPath.lineTo(at, fb + rise(at, lift, centre, reach)); }
            float s = rise(fx + r, lift, centre, reach);
            oval.set(fx, ft - s, fx + 2 * r, fb + s);
            fillPath.arcTo(oval, 90, 180);
            fillPath.close();
        } else pill(fillPath, fx, fx + Math.max(tailAt, headAt) + d, ft, fb, lift, centre, reach);
        paint.setColor(ui.fill);
        paint.setAlpha(Math.round(255 * Liquid.sat(show)));
        c.drawPath(fillPath, paint);
        if (fade > .01f) {                               // 填充蓋住的文字是白色
            c.save();
            c.clipPath(fillPath);
            text.setColor(Color.WHITE);
            text.setAlpha(Math.round(255 * fade * Liquid.sat(show)));
            c.drawText(label, tx, ty, text);
            c.restore();
        }
    }

    private static int mix(int a, int b, float t) {
        t = Liquid.sat(t);
        return Color.argb(Math.round(Liquid.lerp(Color.alpha(a), Color.alpha(b), t)), Math.round(Liquid.lerp(Color.red(a), Color.red(b), t)),
                Math.round(Liquid.lerp(Color.green(a), Color.green(b), t)), Math.round(Liquid.lerp(Color.blue(a), Color.blue(b), t)));
    }

    @Override void paint(Canvas c) {
        if (!placed) return;
        write();
        under(c);
        float pc = Liquid.sat(press.x), p = Math.max(-.12f, Math.min(1.15f, press.x)), unit = d / UNITS, r = d / 2;
        float cx = left() + pad + shown + r, cy = my + h / 2;
        lens.cx = cx;
        lens.cy = cy;
        lens.hx = r * (1 + .12f * p) * stretchX;
        lens.hy = r * (1 + .12f * p) * stretchY;
        lens.stretchX = lens.stretchY = 1;
        lens.shiftX = 0;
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
        lens.shadow = .12f * Liquid.lerp(.55f, 1, pc);  // 白色圓鈕平常也有一點投影
        lens.shadowSoft = 34 * OPTICS * Liquid.lerp(.6f, 1, pc) * unit;
        lens.shadowOff = 22 * OPTICS * Liquid.lerp(.5f, 1, pc) * unit;
        lens.frostCenter = mix(0xFFFFFFFF, ui.fill, dissolve.x);
        lens.frostEdge = mix(0xFFE9EBEF, ui.fill, dissolve.x);
        painter.draw(c, lens, sky == null ? this::under : this::behind);
        // 圓鈕上的記號：箭頭彎成勾；執行中換成轉圈
        int ink = mix(0xFF1D1D1F, 0xFFFFFFFF, Math.max(pc * Liquid.sat(show), dissolve.x));
        float size = 22 * dp, k = morph.x;
        c.save();
        c.translate(cx - size / 2, cy - size / 2);
        c.scale(size / 24, size / 24);
        mark.setStrokeWidth(2.4f);
        mark.setColor(ink);
        if (spin.x < .99f) {
            mark.setAlpha(Math.round(255 * (1 - Liquid.sat(spin.x))));
            markPath.reset();
            markPath.moveTo(Liquid.lerp(CHEVRON[0], CHECK[0], k), Liquid.lerp(CHEVRON[1], CHECK[1], k));
            markPath.lineTo(Liquid.lerp(CHEVRON[2], CHECK[2], k), Liquid.lerp(CHEVRON[3], CHECK[3], k));
            markPath.lineTo(Liquid.lerp(CHEVRON[4], CHECK[4], k), Liquid.lerp(CHEVRON[5], CHECK[5], k));
            c.drawPath(markPath, mark);
        }
        if (spin.x > .01f) {
            mark.setColor(ink);
            mark.setAlpha(Math.round(255 * Liquid.sat(spin.x)));
            oval.set(3, 3, 21, 21);
            c.drawArc(oval, spinAngle, 290, false, mark);
        }
        c.restore();
    }

    // ------------------------------------------------------------ 手勢

    private boolean onThumb(float at) { float l = left() + pad + x.x; return at >= l - 10 * dp && at <= l + d + 10 * dp; }

    private void commit() { locked = true; dragging = false; }

    @Override public boolean onTouchEvent(MotionEvent e) {
        float at = e.getX();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                thumbDown = false;
                if (state == 2 && collapse.x > .9f) {   // 完成後點圓鈕停止
                    thumbDown = Math.abs(at - (left() + pad + x.x + d / 2)) < d;
                    return thumbDown;
                }
                if (locked || state != 0 || !onThumb(at)) return false;   // 只有圓鈕能開始滑
                nudged = true;
                dragging = true;
                grab = at - x.x;
                dragGoal = x.x;
                trailX = x.x;
                trailT = e.getEventTime();
                getParent().requestDisallowInterceptTouchEvent(true);
                kick();
                return true;
            case MotionEvent.ACTION_MOVE:
                if (!dragging) return true;
                dragGoal = at - grab;
                if (e.getEventTime() - trailT > 80) { trailX = dragGoal; trailT = e.getEventTime(); }
                if (dragGoal >= travel) commit();        // 到底就算，不必等放手
                kick();
                return true;
            case MotionEvent.ACTION_UP:
                if (thumbDown) { thumbDown = false; performClick(); return true; }
                if (!dragging) return true;
                float way = Math.max(0, Math.min(travel, dragGoal)) / travel;
                long span = e.getEventTime() - trailT;
                float speed = span > 0 && span <= 160 ? (dragGoal - trailX) / span / dp : 0;   // dp／毫秒
                if (way >= .9f || way >= .5f && speed >= .6f) commit(); else dragging = false;
                kick();
                return true;
            case MotionEvent.ACTION_CANCEL:
                thumbDown = false;
                dragging = false;
                kick();
                return true;
        }
        return true;
    }

    @Override public boolean performClick() {
        super.performClick();
        if (state == 2) { Ui.tick(this); stop.run(); unlock(); }
        else if (state == 0 && !locked) { nudged = true; locked = true; kick(); }   // 無障礙服務點兩下：直接滑到底
        return true;
    }

    @Override public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        info.setClassName(android.widget.Button.class.getName());
    }

    @Override protected void onVisibilityChanged(android.view.View v, int visibility) { super.onVisibilityChanged(v, visibility); kick(); }
}
