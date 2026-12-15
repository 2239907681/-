package com.diy.keymapper;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.view.View;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;

/**
 * 摺疊說明（liquid-glass 的 glass-accordion.tsx，variant="tiles"）：一疊相連的卡片，點一張就往下展開，
 * 同時和上下的卡片分開 10 dp、相鄰的角變圓。高度、間距、圓角都跟同一個彈簧（剛度 300、阻尼 20，
 * 會超出一點再回來）；內容從 2 px 模糊、全透明，在 0.3 秒內清楚起來；箭頭翻轉 180°。一次只開一張，再點一次收起。
 * 顏色、圖示方塊和字級沿用 APP 的分組清單。
 */
final class Accordion extends LinearLayout {
    private static final float GAP = 10;
    private static final PathInterpolator CLEAR = new PathInterpolator(.22f, 1, .36f, 1);
    private final Ui ui;
    private final List<Tile> tiles = new ArrayList<>();
    private final Paint line = new Paint();
    private final float radius;

    Accordion(Ui ui) {
        super(ui.c);
        this.ui = ui;
        setOrientation(VERTICAL);
        setClipChildren(false);
        setWillNotDraw(false);
        radius = 26 * ui.dp;
        line.setColor(ui.line);
        line.setStrokeWidth(Math.max(1, ui.dp / 3));
    }

    void add(int icon, int color, String name, String body) {
        Tile t = new Tile(icon, color, name, body);
        tiles.add(t);
        addView(t, new LayoutParams(-1, -2));
        layoutTiles();
    }

    private final class Tile extends LinearLayout {
        final GradientDrawable bg = new GradientDrawable(), press = new GradientDrawable();
        final FrameLayout clip = new FrameLayout(ui.c);
        final TextView body;
        final ImageView arrow;
        final LinearLayout head;
        final String name;
        float o;                                         // 展開程度，可能超出 0..1（回彈）
        boolean open;
        final Spring spring = new Spring((float) (2 * Math.PI / Math.sqrt(300)), (float) (20 / (2 * Math.sqrt(300))), .001f, v -> { o = v; layoutTiles(); });
        android.animation.ValueAnimator fade;

        Tile(int icon, int color, String name, String text) {
            super(ui.c);
            this.name = name;
            setOrientation(VERTICAL);
            bg.setColor(ui.card);
            setBackground(bg);
            head = ui.row(this, icon, color, name);
            arrow = ui.chevron();
            arrow.setRotation(90);                       // 向下
            head.addView(arrow, Ui.lp(ui.px(14), ui.px(14), 0));
            press.setColor(ui.rowPress);
            StateListDrawable s = new StateListDrawable();
            s.addState(new int[]{android.R.attr.state_pressed}, press);
            s.addState(new int[]{}, new android.graphics.drawable.ColorDrawable(0));
            s.setExitFadeDuration(300);
            head.setBackground(s);
            head.setClickable(true);
            head.setFocusable(true);
            head.setOnClickListener(v -> toggle(this));
            head.setOnTouchListener((v, e) -> { Accordion.this.invalidate(); return false; });
            body = ui.text(text, 15, ui.sub, false);
            body.setLineSpacing(0, 1.35f);
            body.setPadding(ui.px(58), ui.px(2), ui.px(18), ui.px(16));
            body.setAlpha(0);
            clip.setClipChildren(true);
            clip.addView(body, new FrameLayout.LayoutParams(-1, -2));
            addView(clip, new LayoutParams(-1, 0));
            describe();
        }

        void describe() {
            head.setContentDescription(name);
            if (Build.VERSION.SDK_INT >= 30) head.setStateDescription(open ? "已展開" : "已收合");
        }

        void clear(boolean in) {                         // 內容從模糊變清楚，收起時反過來
            if (fade != null) fade.cancel();
            float from = body.getAlpha();
            fade = android.animation.ValueAnimator.ofFloat(from, in ? 1 : 0);
            fade.setDuration(in ? 300 : 150);
            fade.setInterpolator(CLEAR);
            fade.addUpdateListener(a -> {
                float k = (float) a.getAnimatedValue();
                body.setAlpha(k);
                if (Build.VERSION.SDK_INT >= 31 && !Ui.safe) {
                    float r = (1 - k) * 2 * ui.dp;
                    body.setRenderEffect(r > .3f ? android.graphics.RenderEffect.createBlurEffect(r, r, android.graphics.Shader.TileMode.DECAL) : null);
                }
            });
            fade.start();
        }
    }

    private void toggle(Tile t) {
        boolean open = !t.open;
        for (Tile x : tiles) if (x != t && x.open) set(x, false);   // 一次只開一張
        set(t, open);
        Ui.tick(t.head);
    }

    private void set(Tile t, boolean open) {
        t.open = open;
        t.spring.to(open ? 1 : 0);
        t.arrow.animate().rotation(open ? -90 : 90).setDuration(200).setInterpolator(CLEAR).start();
        t.clear(open);
        t.describe();
    }

    private static float sat(float v) { return Math.max(0, Math.min(1, v)); }

    /** 依每張卡片的展開程度寫入高度、間距和圓角。 */
    private void layoutTiles() {
        int w = getWidth();
        if (w == 0) { post(this::layoutTiles); return; }
        int n = tiles.size();
        for (int i = 0; i < n; i++) {
            Tile t = tiles.get(i);
            float prev = i > 0 ? tiles.get(i - 1).o : 0, next = i < n - 1 ? tiles.get(i + 1).o : 0;
            float top = i == 0 ? radius : radius * sat(Math.max(t.o, prev));
            float bottom = i == n - 1 ? radius : radius * sat(Math.max(t.o, next));
            t.bg.setCornerRadii(new float[]{top, top, top, top, bottom, bottom, bottom, bottom});
            float headBottom = t.o > .02f ? 0 : bottom;  // 按下的灰底只在收起時用到下面的圓角
            t.press.setCornerRadii(new float[]{top, top, top, top, headBottom, headBottom, headBottom, headBottom});
            LayoutParams lp = (LayoutParams) t.getLayoutParams();
            lp.topMargin = i == 0 ? 0 : Math.round(GAP * ui.dp * Math.max(0, Math.min(1.15f, Math.max(t.o, prev))));
            t.body.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            int h = Math.max(0, Math.round(t.o * t.body.getMeasuredHeight()));
            t.clip.setVisibility(t.o > .001f ? VISIBLE : GONE);
            if (t.clip.getLayoutParams().height != h) {
                t.clip.getLayoutParams().height = h;
                t.clip.requestLayout();                  // 從內容區往上通知：只叫外層的話，卡片會沿用上次量的高度
            }
        }
        requestLayout();
        invalidate();
    }

    /** 收起的相鄰卡片之間畫分隔線（從文字開始），分開時淡掉。 */
    @Override protected void dispatchDraw(Canvas c) {
        super.dispatchDraw(c);
        for (int i = 1; i < tiles.size(); i++) {
            Tile t = tiles.get(i), p = tiles.get(i - 1);
            float k = 1 - sat(Math.max(t.o, p.o) * 4);
            if (k <= 0 || t.head.isPressed() || p.head.isPressed()) continue;
            line.setAlpha(Math.round(255 * k * android.graphics.Color.alpha(ui.line) / 255f));
            float y = t.getTop() + line.getStrokeWidth() / 2;
            c.drawLine(t.getLeft() + ui.px(58), y, t.getRight(), y, line);
        }
    }
}
