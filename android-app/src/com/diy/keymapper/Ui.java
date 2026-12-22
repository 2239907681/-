package com.diy.keymapper;

import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ClipDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.StateListDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.*;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/** 主画面和悬浮编辑器共用的颜色与元件。文字都用 sp，跟随系统字级；可点的东西至少 48dp 高。 */
final class Ui {
    final Context c;
    final float dp;
    // 以下颜色在各自的卡片底色上，文字对比都在 4.5:1 以上
    final boolean dark;
    final int bg, card, field, text, sub, accent, fill, good, warn, danger, line, glass, glassTop, solid;
    /** 主画面（iOS 设定 App 样式）：素色背景、分组清单，玻璃只用在浮层和控件上；文字不加阴影。悬浮窗不用。 */
    final boolean flat;
    final int cell2, ter, track, rowPress;               // 只有 flat 用：二层底色、三级文字、控件轨道、列按下
    View wall;                                           // 玻璃取样的背景；null = 只画静态玻璃
    int groupColor;                                      // flat：分组的底色（面板里用半透明）
    boolean overGame;                                    // 叠在游戏上的悬浮窗：玻璃是透明的，系统投影会从玻璃透出来，所以不投影

    /**
     * 简化画面：不用 RenderEffect、著色器（玻璃只画静态的）。上次开 APP 时画面没跑起来（白屏卡住）就自动打开，
     * 有些手机的绘图驱动处理这些特效会卡死。存在 "boot" 偏好设定里，设定页可以关掉。
     */
    static boolean safe;
    private static boolean safeLoaded;
    static void loadSafe(Context c) {
        if (safeLoaded) return;
        safeLoaded = true;
        safe = c.getSharedPreferences("boot", 0).getBoolean("safe", false);
    }

    Ui(Context c, boolean dark) { this(c, dark, false); }

    Ui(Context c, boolean dark, boolean flat) {
        this.c = c;
        this.dark = dark;
        this.flat = flat;
        loadSafe(c);
        dp = c.getResources().getDisplayMetrics().density;
        // flat 的颜色照 iOS 的系统色（systemGroupedBackground、secondaryLabel …），文字对比都在 4.5:1 以上
        bg = dark ? 0xFF000000 : flat ? 0xFFF4F6FA : 0xFFF5F5F7;
        card = dark ? 0xFF1C1C1E : 0xFFFFFFFF;
        cell2 = dark ? 0xFF2C2C2E : 0xFFE9E9EE;
        field = dark ? 0xFF303138 : 0xFFEDEDF0;
        text = dark ? 0xFFFFFFFF : flat ? 0xFF111827 : 0xFF1D1D1F;
        sub = !flat ? (dark ? 0xFFC0C0C8 : 0xFF6E6E73) : dark ? 0xFF98989F : 0xFF64748B;
        ter = dark ? 0xFF5A5A5F : 0xFFC4C4C7;
        track = dark ? 0x3D787880 : 0x29787880;
        rowPress = dark ? 0xFF3A3A3C : 0xFFD1D1D6;
        accent = flat ? (dark ? 0xFF6FDC8C : 0xFF178A4C) : dark ? 0xFF6CB6FF : 0xFF0066D6;   // 文字用
        fill = 0xFF2FBE70;                               // 主色：开关、滑杆、主要按钮底色（上面放粗体白字）
        good = flat ? (dark ? 0xFF30D158 : 0xFF248A3D) : dark ? 0xFF6FDC8C : 0xFF176B35;
        warn = dark ? 0xFFFFB867 : 0xFF8A4200;
        danger = dark ? 0xFFFF9A92 : 0xFFB3261E;
        line = flat ? (dark ? 0x8C545458 : 0x383C3C43) : dark ? 0x33FFFFFF : 0x1F000000;
        groupColor = card;
        glass = dark ? 0x000E0F13 : 0x94FFFFFF;          // 卡片：不染色的清玻璃；浅色只用在悬浮窗
        glassTop = dark ? 0x0A101114 : 0xB3FFFFFF;       // 最上层（标签列、面板）：约 4% 烟熏
        solid = dark ? 0xFF1E2027 : 0xFFF2F3F7;          // 做不出玻璃时（旧系统、降低透明度）的不透明底色
    }

    static boolean night(Context c) {
        return (c.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    }

    int px(float v) { return Math.round(v * dp); }

    GradientDrawable round(int color, float radius) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radius * dp);
        return g;
    }

    /** iOS 式按压：按下立刻变暗（或变亮），放开后慢慢淡回。Android 的水波纹不用。 */
    Drawable ripple(int color, float radius) {
        StateListDrawable d = new StateListDrawable();
        int over = dark || color == fill ? 0x2EFFFFFF : 0x17000000;
        Drawable pressed = color == 0 ? round(over, radius) : new LayerDrawable(new Drawable[]{round(color, radius), round(over, radius)});
        d.addState(new int[]{android.R.attr.state_pressed}, pressed);
        d.addState(new int[]{}, color == 0 ? new android.graphics.drawable.ColorDrawable(0) : round(color, radius));
        d.setExitFadeDuration(260);
        return d;
    }

    /** 把 v 的背景换成玻璃。radius 为 dp，负值 = 胶囊。 */
    <T extends View> T glass(T v, float radius, int tint) { return new GlassView.Glass(this, wall, radius, tint).on(v); }

    /** 全透明玻璃（按钮、图像框），见 {@link GlassView.Glass#clear}。 */
    <T extends View> T clear(T v, float radius) {
        GlassView.Glass g = new GlassView.Glass(this, wall, radius, glass);
        g.clear = true;
        return g.on(v);
    }

    /** 直接放在背景照片上的字：白色加柔和阴影。 */
    TextView onWall(String s, float sp, boolean bold) {
        TextView t = text(s, sp, Color.WHITE, bold);
        t.setShadowLayer(6 * dp, 0, dp, 0x73000000);
        return t;
    }

    /** 触觉回馈，像 iOS 选择切换时的轻敲。 */
    static void tick(View v) { v.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK); }

    LinearLayout column() { LinearLayout l = new LinearLayout(c); l.setOrientation(LinearLayout.VERTICAL); return l; }
    LinearLayout line() { LinearLayout l = new LinearLayout(c); l.setGravity(Gravity.CENTER_VERTICAL); return l; }

    static LinearLayout.LayoutParams lp(int w, int h, float weight) { return new LinearLayout.LayoutParams(w, h, weight); }

    TextView text(String s, float sp, int color, boolean bold) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        if (dark && !flat) t.setShadowLayer(3 * dp, 0, dp / 2, 0x99000000);   // 透明玻璃上的字靠阴影和背景分开
        return t;
    }

    TextView note(LinearLayout to, String s, int color) {
        TextView t = text(s, 14, color, false);
        t.setPadding(0, px(4), 0, px(8));
        to.addView(t);
        return t;
    }

    void section(LinearLayout to, String s) {
        TextView t = text(s, 15, sub, true);
        t.setPadding(px(16), px(22), 0, px(8));
        if (android.os.Build.VERSION.SDK_INT >= 28) t.setAccessibilityHeading(true);
        to.addView(t);
    }

    LinearLayout card(LinearLayout to) {
        LinearLayout l = column();
        if (flat) l.setBackground(round(card, 22)); else glass(l, 25, glass);
        l.setPadding(px(16), px(8), px(16), px(8));
        to.addView(l, lp(-1, -2, 0));
        return l;
    }

    void divider(LinearLayout to) {
        View v = new View(c);
        v.setBackgroundColor(line);
        to.addView(v, lp(-1, Math.max(1, px(.75f)), 0));
    }

    /** 全透明的玻璃胶囊按钮。filled = 这个画面最主要的动作，一处只放一个，白色粗体字。 */
    Button button(String s, boolean filled, Runnable r) {
        Button b = new Button(c, null, 0);
        b.setText(s);
        b.setAllCaps(false);
        b.setTextSize(16);
        b.setGravity(Gravity.CENTER);
        b.setClickable(true);
        b.setFocusable(true);
        b.setMinHeight(px(48));
        b.setMinWidth(px(48));
        b.setPadding(px(14), px(6), px(14), px(6));
        b.setTextColor(filled ? (dark ? Color.WHITE : text) : accent);
        b.setTypeface(filled ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        if (dark && !flat) b.setShadowLayer(3 * dp, 0, dp / 2, 0x99000000);
        if (flat && filled) {                            // 主要动作：染成主色的玻璃
            b.setTextColor(Color.WHITE);
            b.setTextSize(17);
            glass(b, -1, fill);
        } else clear(b, -1);
        GlassView.springy(b);
        if (r != null) b.setOnClickListener(v -> r.run());
        return b;
    }

    /** 浮在 {@link HandSky} 上的玻璃按钮（采样页、轨迹页）：和底栏同一种玻璃，底下的光和纹路透得过来。main = 最主要的动作，淡淡染成主色。 */
    Button pane(String s, boolean main, Runnable r) {
        Button b = button(s, false, r);
        b.setTextColor(text);
        b.setTypeface(main ? Typeface.DEFAULT_BOLD : Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setMinHeight(px(46));
        b.setPadding(px(20), px(6), px(20), px(6));
        return pane(b, -1, main ? 0x663291FF : glassTop);
    }

    /** 和底栏（{@link GlassView#floating}）同一种玻璃：最上层的厚度、不模糊，底图的纹路在边缘弯折看得最清楚。 */
    <T extends View> T pane(T v, float radius, int tint) {
        GlassView.Glass g = new GlassView.Glass(this, wall, radius, tint);
        g.level = 2;
        g.keep = true;
        g.blur = GlassView.Glass.FLOAT_BLUR;
        return g.on(v);
    }

    /** 没有底色的按钮，用在清单列和工具列。 */
    Button plain(String s, int color, Runnable r) {
        Button b = button(s, false, r);
        b.setTextColor(color);
        b.setBackground(ripple(0, 999));
        b.setOnTouchListener(null);
        return b;
    }

    ImageView icon(int res, int color) {
        ImageView v = new ImageView(c);
        v.setImageResource(res);
        v.setImageTintList(ColorStateList.valueOf(color));
        v.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        return v;
    }

    /** 图示在上、文字在下，用在标签列和编辑工具列。 */
    LinearLayout iconButton(int res, String name, int color, Runnable r) {
        LinearLayout b = column();
        b.setGravity(Gravity.CENTER);
        b.addView(icon(res, color), lp(px(24), px(24), 0));
        TextView t = text(name, 11, color, true);
        t.setGravity(Gravity.CENTER);
        t.setSingleLine();
        b.addView(t);
        b.setMinimumWidth(px(52));
        b.setMinimumHeight(px(50));
        b.setPadding(px(6), px(4), px(6), px(4));
        b.setContentDescription(name);
        b.setBackground(ripple(0, 999));
        b.setClickable(true);
        b.setFocusable(true);
        b.setOnClickListener(v -> r.run());
        return b;
    }

    static void recolor(LinearLayout iconButton, int color) {
        ((ImageView) iconButton.getChildAt(0)).setImageTintList(ColorStateList.valueOf(color));
        ((TextView) iconButton.getChildAt(1)).setTextColor(color);
    }

    /** iOS 分段控制：选取的白色胶囊用弹簧滑过去。flat 时放进分组清单的一列（标题在上、控件在下）。 */
    void segments(LinearLayout to, String name, String[] names, int selected, IntConsumer pick) {
        if (flat) {
            LinearLayout col = stackRow(to, 0, 0, name, null);
            col.addView(segmentControl(names, selected, pick), tabsLp(-1, px(32)));
            return;
        }
        TextView label = text(name, 16, text, false);
        label.setPadding(0, px(8), 0, px(6));
        to.addView(label);
        LinearLayout.LayoutParams p = tabsLp(-1, px(38));
        p.bottomMargin += px(8);
        to.addView(segmentControl(names, selected, pick), p);
    }

    /** flat：一列，左边图示和名称，右边是分段控制。 */
    void choice(LinearLayout to, int icon, int color, String name, String[] names, int selected, IntConsumer pick) {
        LinearLayout r = row(to, icon, color, name);
        // 每格至少 54dp，字长的（如「按一下切换」）照最长的字加留白，不然字会叠在一起
        android.graphics.Paint tp = new android.graphics.Paint();
        tp.setTextSize((flat ? 14 : 15) * c.getResources().getDisplayMetrics().scaledDensity);
        float widest = 0;
        for (String s : names) widest = Math.max(widest, tp.measureText(s));
        int seg = Math.max(px(54), Math.round(widest) + px(22));
        r.addView(segmentControl(names, selected, pick), tabsLp(seg * names.length, px(34)));
    }

    /** 分段控制本体：液态玻璃分段选择。四周有 {@link LiquidTabs#MARGIN} 的留白给膨胀的透镜，版面用负边距抵掉。 */
    LiquidTabs segmentControl(String[] names, int selected, IntConsumer pick) { return new LiquidTabs(this, names, selected, pick); }

    /** 放分段控制用的版面参数：内容高 h（px），四周负边距。 */
    LinearLayout.LayoutParams tabsLp(int w, int h) {
        int m = px(LiquidTabs.MARGIN);
        LinearLayout.LayoutParams p = lp(w < 0 ? w : w + 2 * m, h + 2 * m, 0);
        p.setMargins(-m, -m, -m, -m);
        return p;
    }

    /** 选取胶囊，画在容器背景上，pos = 第几格（可以是小数，动画中）。 */
    static final class Pill extends Drawable {
        private final android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final int count, color;
        private final float inset, shadow;
        private float rimWidth, corner = -1;
        private boolean rimDark;
        private final android.graphics.RectF r = new android.graphics.RectF();
        float pos, alpha = 1, lift;                      // lift：0 = 平放，1 = 被按住浮起，变成透明的透镜

        Pill(int count, int color, float inset, float shadow) { this.count = count; this.color = color; this.inset = inset; this.shadow = shadow; }

        /** 加上玻璃边缘高光。 */
        Pill rim(float width, boolean dark) { rimWidth = width; rimDark = dark; return this; }

        /** 圆角（px）；预设是胶囊。 */
        Pill corner(float r) { corner = r; return this; }

        void set(float pos, float alpha) { this.pos = pos; this.alpha = alpha; invalidateSelf(); }

        @Override public void draw(android.graphics.Canvas c) {
            android.graphics.Rect b = getBounds();
            float w = (b.width() - 2 * inset) / count, l = b.left + inset + pos * w;
            r.set(l, b.top + inset, l + w, b.bottom - inset);
            float up = Math.max(0, lift), gx = r.width() * .08f * up, gy = r.height() * .14f * up;
            r.inset(-gx, -gy);                           // 浮起时放大
            float rad = corner < 0 ? r.height() / 2 : corner * (1 + .3f * up), a = Math.max(0, Math.min(1, alpha));
            paint.setStyle(android.graphics.Paint.Style.FILL);
            if (shadow > 0) {
                paint.setColor(Color.argb(Math.round((28 + 30 * up) * a), 0, 0, 0));
                r.offset(0, shadow * (1 + 2 * up));
                c.drawRoundRect(r, rad, rad, paint);
                r.offset(0, -shadow * (1 + 2 * up));
            }
            paint.setColor(color);
            paint.setAlpha(Math.round(Color.alpha(color) * a * (1 - .72f * Math.min(1, up))));
            c.drawRoundRect(r, rad, rad, paint);
            if (rimWidth > 0) {
                paint.setStyle(android.graphics.Paint.Style.STROKE);
                paint.setStrokeWidth(rimWidth * (1 + .4f * up));
                paint.setColor(Color.argb(Math.round(255 * a * (rimDark ? .41f + .4f * up : .9f * up)), 255, 255, 255));
                float i = rimWidth / 2;
                c.drawRoundRect(r.left + i, r.top + i, r.right - i, r.bottom - i, rad - i, rad - i, paint);
                if (!rimDark && up > 0) {
                    paint.setColor(Color.argb(Math.round(40 * a * up), 0, 0, 0));
                    c.drawRoundRect(r.left - i, r.top - i, r.right + i, r.bottom + i, rad + i, rad + i, paint);
                }
            }
        }
        @Override public void setAlpha(int a) {}
        @Override public void setColorFilter(android.graphics.ColorFilter f) {}
        @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
    }

    interface FloatSet { void set(float v); }

    /** 滑杆加 −／＋ 微调。log = 对数刻度。live 在拖动中呼叫，done 在放手后呼叫。 */
    void slider(LinearLayout to, String name, String format, float value, float lo, float hi, boolean log, FloatSet live, Runnable done) {
        slider(to, 0, 0, name, format, value, lo, hi, log, live, done);
    }

    /** icon：flat 时名称左边的图示方块；-1 = 不画方块但和有图示的列对齐。 */
    void slider(LinearLayout to, int icon, int iconColor, String name, String format, float value, float lo, float hi, boolean log, FloatSet live, Runnable done) {
        int steps = log ? 500 : 100;
        TextView label = text("", 16, text, false), shown = null;
        if (flat) {                                      // iOS：名称和数值在同一行，滑杆在下面
            TextView[] v = new TextView[1];
            LinearLayout col = stackRow(to, icon, iconColor, name, v);
            shown = v[0];
            label = null;
            to = col;
        } else {
            label.setPadding(0, px(8), 0, 0);
            to.addView(label);
        }
        TextView title = label, num = shown;
        double a = log ? Math.log(lo) : lo, span = (log ? Math.log(hi) : hi) - a;
        int at = (int) Math.round(((log ? Math.log(value) : value) - a) / span * steps);
        if (flat) num.setText(String.format(format, value)); else title.setText(name + "　" + String.format(format, value));
        IntConsumer apply = v -> {
            double x = a + span * v / steps;
            float f = (float) (log ? Math.exp(x) : x);
            live.set(f);
            if (flat) num.setText(String.format(format, f)); else title.setText(name + "　" + String.format(format, f));
        };
        LiquidSlider s = new LiquidSlider(this, steps, at, apply, done);
        s.setContentDescription(name);
        if (flat) {
            LinearLayout.LayoutParams sp = lp(-1, -2, 0);
            sp.topMargin = -px(4);
            sp.bottomMargin = -px(6);
            sp.leftMargin = sp.rightMargin = -px(20);    // 透镜伸进列的内距，轨道两端和文字对齐
            to.addView(s, sp);
            return;
        }
        LinearLayout row = line();
        int step = log ? 2 : 5;                          // 灵敏度每按一次约 2%
        for (int d = -1; d <= 1; d++) {
            if (d == 0) {
                LinearLayout.LayoutParams sp = lp(0, -2, 1);
                sp.leftMargin = sp.rightMargin = -px(14);
                row.addView(s, sp);
                continue;
            }
            int k = d * step;
            Button b = plain(d < 0 ? "−" : "＋", accent, () -> s.nudge(k));
            b.setTextSize(20);
            b.setPadding(0, 0, 0, 0);
            b.setContentDescription(name + (d < 0 ? " 减少" : " 增加"));
            clear(b, -1);
            GlassView.springy(b);
            LinearLayout.LayoutParams bp = lp(px(40), px(40), 0);
            bp.setMargins(px(4), 0, px(4), 0);
            row.addView(b, bp);
        }
        to.addView(row);
    }

    void toggle(LinearLayout to, String name, String detail, boolean on, Consumer<Boolean> set) { toggle(to, 0, 0, name, detail, on, set); }

    /** icon 不为 0 时左边加图示方块（flat）。整列都能点。 */
    void toggle(LinearLayout to, int icon, int iconColor, String name, String detail, boolean on, Consumer<Boolean> set) {
        LiquidSwitch s = new LiquidSwitch(this, on, set);
        s.setContentDescription(name);
        LinearLayout.LayoutParams sp = lp(-2, -2, 0);
        sp.setMargins(0, -px(7), -px(10), -px(7));       // 透镜的留白伸进列的内距
        if (flat) {
            LinearLayout r = row(to, icon, iconColor, name);
            if (detail != null) subtitle(r, detail);
            r.addView(s, sp);
            r.setOnClickListener(v -> s.toggle());
            r.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            return;
        }
        LinearLayout r = line();
        r.setMinimumHeight(px(48));
        r.addView(text(name, 16, text, false), lp(0, -2, 1));
        r.addView(s, sp);
        r.setOnClickListener(v -> s.toggle());
        to.addView(r, lp(-1, -2, 0));
        if (detail != null) note(to, detail, sub);
    }

    /** 液态玻璃控件的轨道色。 */
    int controlTrack() { return flat ? (dark ? 0xFF3A3A3C : 0xFFE3E3E8) : dark ? 0x40FFFFFF : 0x26000000; }

    private int track() { return track; }

    // ------------------------------------------------------------ iOS 分组清单（flat）

    /** 分组清单：圆角底，列之间的分隔线从文字开始画（列的 tag 是左侧缩排 px）。按下的列整列变灰，圆角跟著裁切。 */
    static final class Group extends LinearLayout {
        private final android.graphics.Paint line = new android.graphics.Paint();
        private final Ui ui;
        Group(Ui ui, int color) {
            super(ui.c);
            this.ui = ui;
            setOrientation(VERTICAL);
            setBackground(ui.round(color, 26));
            setClipToOutline(true);
            line.setColor(ui.line);
            line.setStrokeWidth(Math.max(1, ui.dp / 3));
        }
        @Override protected void dispatchDraw(android.graphics.Canvas c) {
            super.dispatchDraw(c);
            View prev = null;
            for (int i = 0; i < getChildCount(); i++) {
                View v = getChildAt(i);
                if (v.getVisibility() != VISIBLE) continue;
                if (prev != null && !prev.isPressed() && !v.isPressed()) {
                    int inset = v.getTag() instanceof Integer ? (Integer) v.getTag() : ui.px(16);
                    float y = v.getTop() + line.getStrokeWidth() / 2;
                    c.drawLine(v.getLeft() + inset, y, getWidth(), y, line);
                }
                prev = v;
            }
        }
    }

    /** 分组上方的小标题。 */
    void header(LinearLayout to, String s) {
        TextView t = text(s, 13, sub, false);
        t.setPadding(px(20), px(22), px(20), px(7));
        if (android.os.Build.VERSION.SDK_INT >= 28) t.setAccessibilityHeading(true);
        to.addView(t);
    }

    /** 分组下方的说明。 */
    TextView footer(LinearLayout to, String s) {
        TextView t = text(s, 13, sub, false);
        t.setPadding(px(20), px(7), px(20), 0);
        t.setLineSpacing(0, 1.25f);
        to.addView(t);
        return t;
    }

    /** 新的一组；header 为 null 时不加标题。 */
    Group group(LinearLayout to, String header) { return group(to, header, card); }

    Group group(LinearLayout to, String header, int color) {
        if (header != null) header(to, header);
        Group g = new Group(this, color);
        to.addView(g, lp(-1, -2, 0));
        return g;
    }

    /** 彩色圆角方块里放白色图示，像 iOS 设定 App。 */
    View tile(int res, int color) {
        FrameLayout f = new FrameLayout(c);
        f.setBackground(round(color, 8));
        f.addView(icon(res, Color.WHITE), new FrameLayout.LayoutParams(px(19), px(19), Gravity.CENTER));
        return f;
    }

    /** 一列：图示（可省略）、名称，右边由呼叫者加。点击时整列变灰。 */
    LinearLayout row(LinearLayout to, int icon, int color, String name) {
        LinearLayout r = line();
        r.setMinimumHeight(px(52));
        r.setPadding(px(icon < 0 ? 58 : 16), 0, px(16), 0);
        if (icon > 0) {
            LinearLayout.LayoutParams tp = lp(px(30), px(30), 0);
            tp.rightMargin = px(12);
            r.addView(tile(icon, color), tp);
        }
        r.setTag(px(icon != 0 ? 58 : 16));
        LinearLayout labels = column();
        labels.addView(text(name, 17, text, false));
        LinearLayout.LayoutParams p = lp(0, -2, 1);
        p.topMargin = p.bottomMargin = px(8);
        r.addView(labels, p);
        to.addView(r, lp(-1, -2, 0));
        return r;
    }

    /** 名称下面的小字。 */
    void subtitle(LinearLayout row, String s) {
        LinearLayout labels = (LinearLayout) row.getChildAt(row.getChildCount() - 1);
        TextView t = text(s, 13, sub, false);
        t.setPadding(0, px(2), px(8), 0);
        labels.addView(t);
    }

    /** 可点的列：按下变灰，右边加数值（可为 null）和箭头。 */
    LinearLayout link(LinearLayout to, int icon, int color, String name, View value, Runnable r) {
        LinearLayout row = row(to, icon, color, name);
        if (value != null) {
            LinearLayout.LayoutParams vp = lp(-2, -2, 0);
            vp.rightMargin = px(8);
            row.addView(value, vp);
        }
        row.addView(chevron(), lp(px(14), px(14), 0));
        pressable(row, r);
        return row;
    }

    /** iOS 列的按下效果：立刻变灰，放开慢慢淡回。 */
    void pressable(View v, Runnable r) {
        StateListDrawable d = new StateListDrawable();
        d.addState(new int[]{android.R.attr.state_pressed}, new android.graphics.drawable.ColorDrawable(rowPress));
        d.addState(new int[]{}, new android.graphics.drawable.ColorDrawable(0));
        d.setExitFadeDuration(300);
        v.setBackground(d);
        v.setClickable(true);
        v.setFocusable(true);
        v.setOnClickListener(x -> { if (v.getParent() instanceof View) ((View) v.getParent()).invalidate(); r.run(); });
        v.setOnTouchListener((x, e) -> { if (v.getParent() instanceof View) ((View) v.getParent()).invalidate(); return false; });   // 按下时藏起相邻的分隔线
    }

    ImageView chevron() {
        ImageView v = icon(R.drawable.ic_chevron, ter);
        v.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return v;
    }

    /** 名称在上、内容在下的一列（滑杆、分段控制）。value 不为 null 时右上角放数值，回传给呼叫者更新。回传放内容的栏。 */
    LinearLayout stackRow(LinearLayout to, int icon, int iconColor, String name, TextView[] value) {
        LinearLayout col = column();
        int in = px(icon != 0 ? 58 : 16);                // 有图示时名称和内容都从图示右边开始
        col.setPadding(in, px(11), px(16), px(12));
        col.setClipChildren(false);
        col.setClipToPadding(false);
        LinearLayout top = line();
        if (icon > 0) {
            LinearLayout.LayoutParams tp = lp(px(30), px(30), 0);
            tp.leftMargin = -px(42);
            tp.rightMargin = px(12);
            top.addView(tile(icon, iconColor), tp);
        }
        top.addView(text(name, 17, text, false), lp(0, -2, 1));
        if (value != null) {
            value[0] = text("", 17, sub, false);
            top.addView(value[0]);
        }
        LinearLayout.LayoutParams tp = lp(-1, -2, 0);
        tp.bottomMargin = px(8);
        col.addView(top, tp);
        col.setTag(in);
        to.addView(col, lp(-1, -2, 0));
        return col;
    }

    /** 键帽：显示一个键盘按键。 */
    TextView keycap(String s) {
        TextView t = text(s, 15, text, true);
        t.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        t.setGravity(Gravity.CENTER);
        t.setMinWidth(px(30));
        t.setMinHeight(px(28));
        t.setPadding(px(8), 0, px(8), px(1));
        LayerDrawable cap = new LayerDrawable(new Drawable[]{round(dark ? 0xFF141416 : 0xFFC7C7CC, 7), round(dark ? 0xFF3A3A3C : 0xFFF2F2F5, 7)});
        cap.setLayerInset(1, 0, 0, 0, px(1.5f));
        t.setBackground(cap);
        return t;
    }

    /** 主画面和编辑器都能调的视角设定。 */
    void lookSettings(LinearLayout to, Profile p, Runnable changed) {
        if (flat) {                                      // 分成三组，说明放在每组下面
            Group g = group(to, "视角", groupColor);
            slider(g, "水平灵敏度", "%.2f", p.sensX, .05f, 10, true, v -> p.sensX = v, changed);
            slider(g, "垂直灵敏度", "%.2f", p.sensY, .05f, 10, true, v -> p.sensY = v, changed);
            footer(to, "快速转向会卡时，先调高游戏内的视角灵敏度，再调低这里。手指滑的距离变短，换手就少。");
            g = group(to, null, groupColor);
            ((LinearLayout.LayoutParams) g.getLayoutParams()).topMargin = px(20);
            segments(g, "手指滑到视角区边缘时", new String[]{"单指", "双指接力", "单指稳定"}, p.lookMode, k -> { p.lookMode = k; changed.run(); });
            footer(to, "Android 默认单指，转视角时少用一根手指。双指接力可减少换手停顿，视角偶尔不动时可试单指稳定。");
            int[] ms = {0, 2, 4, 8};
            int at = 0;
            for (int i = 0; i < ms.length; i++) if (ms[i] == p.touchMs) at = i;
            g = group(to, null, groupColor);
            ((LinearLayout.LayoutParams) g.getLayoutParams()).topMargin = px(20);
            segments(g, "触控回报率（次／秒）", new String[]{"1000", "500", "250", "125"}, at, k -> { p.touchMs = ms[k]; changed.run(); });
            footer(to, "转视角会卡、换手方式都试过时，调低试试。按下和放开不受影响。");
            return;
        }
        slider(to, "水平灵敏度", "%.2f", p.sensX, .05f, 10, true, v -> p.sensX = v, changed);
        slider(to, "垂直灵敏度", "%.2f", p.sensY, .05f, 10, true, v -> p.sensY = v, changed);
        note(to, "快速转向会卡时，先调高游戏内的视角灵敏度，再调低这里。手指滑的距离变短，换手就少。", sub);
        segments(to, "手指滑到视角区边缘时", new String[]{"单指", "双指接力", "单指稳定"}, p.lookMode, k -> { p.lookMode = k; changed.run(); });
        note(to, "Android 默认单指，转视角时少用一根手指。双指接力可减少换手停顿，视角偶尔不动时可试单指稳定。", sub);
        int[] ms = {0, 2, 4, 8};
        int at = 0;
        for (int i = 0; i < ms.length; i++) if (ms[i] == p.touchMs) at = i;
        segments(to, "触控回报率（次／秒）", new String[]{"1000", "500", "250", "125"}, at, k -> { p.touchMs = ms[k]; changed.run(); });
        note(to, "转视角会卡、换手方式都试过时，调低试试。按下和放开不受影响。", sub);
    }
}
