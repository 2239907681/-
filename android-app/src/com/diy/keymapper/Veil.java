package com.diy.keymapper;

import android.graphics.*;
import android.os.Build;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;

/**
 * 蒙在整个 APP 上的一层玻璃（更新页的底），和控件同一种清玻璃，只加一点点模糊。open 时先在 (ox, oy) 凝出一颗水滴，
 * 再像液体一样漫过整个画面：前缘是凸起的玻璃，把底下的页面折弯、带一点色散；漫完就是一整片贴著萤幕边的玻璃，四边有斜面和亮边。
 * close 反过来收回水滴。漫完就静止，不再重画。上面的玻璃按钮拿它当取样来源（{@link GlassView.Glass} 认得它的 version）。
 * Android 13+ 用著色器；12 只有模糊和圆形展开；更旧、简化画面或「降低透明度」时是不透明底色的圆形展开。
 */
final class Veil extends View implements ViewTreeObserver.OnPreDrawListener {
    interface Front { void at(float radius); }

    private static final float BLUR = 3;                 // 模糊的标准差（dp），和 CSS blur() 同单位

    static final String GLASS =
        "uniform shader src; uniform float2 size; uniform float2 org; uniform float front; uniform float wob; uniform float phase; uniform float band; uniform float corner; uniform float px; uniform float mist; uniform float4 tint;\n" +
        "float box(float2 q, float2 h, float r) { float2 a = abs(q) - h + r; return length(max(a, 0.)) + min(max(a.x, a.y), 0.) - r; }\n" +
        "half4 main(float2 p) {\n" +
        "  float2 v = p - org; float r = length(v) + .001; float2 n = v / r; float a = atan(v.y, v.x);\n" +
        "  float d = r - front - wob * (.65 * sin(a * 2. + phase) + .35 * sin(a * 3. - phase * 1.3));\n" +      // 玻璃前缘：里面为负
        "  float2 hs = size * .5; float2 q = p - hs; float e = box(q, hs, corner);\n" +                       // 整片玻璃的外框：贴著萤幕边
        "  if (d > 0.) { float s = clamp(1. - d / (22. * px), 0., 1.); return half4(0., 0., 0., .2 * s * s * clamp(front / (40. * px), 0., 1.)); }\n" +   // 外面：投影
        "  float2 m = normalize(float2(box(q + float2(1., 0.), hs, corner) - e, box(q + float2(0., 1.), hs, corner) - e) + float2(1e-5));\n" +
        "  float t = clamp(1. + d / band, 0., 1.), u = clamp(1. + e / (20. * px), 0., 1.);\n" +
        "  float2 off = -n * (1. - sqrt(max(0., 1. - t * t))) * band * .72 - m * (1. - sqrt(max(0., 1. - u * u))) * 26. * px;\n" +   // 凸起的边：越靠边越斜
        "  float2 hi = size - 1.;\n" +
        "  half4 g = src.eval(clamp(p + off, float2(1.), hi));\n" +
        "  float3 c = float3(src.eval(clamp(p + off * 1.07, float2(1.), hi)).r, g.g, src.eval(clamp(p + off * .93, float2(1.), hi)).b);\n" +
        "  float l = dot(c, float3(.213, .715, .072)); c = clamp(mix(float3(l), c, 1.15), 0., 1.);\n" +
        "  c = mix(c, tint.rgb, tint.a * mist * smoothstep(0., 120. * px, -d));\n" +
        "  float lit = dot(n, float2(-.55, -.835)), side = dot(m, float2(-.55, -.835));\n" +
        "  c *= 1. - .16 * smoothstep(.45, 1., t) * (1. - t * .5) - .07 * smoothstep(.2, .9, u);\n" +         // 边缘内侧略暗，厚度感
        "  c += smoothstep(2.4 * px, .4 * px, abs(d + 2. * px)) * (.3 + .6 * lit * lit);\n" +                // 亮边
        "  c += smoothstep(1.8 * px, .3 * px, abs(e + 1.4 * px)) * (.22 + .55 * side * side) * mist;\n" +
        "  float cover = clamp(-d, 0., 1.) * clamp(.5 - e, 0., 1.);\n" +
        "  return half4(half3(clamp(c, 0., 1.) * cover), cover);\n" +
        "}";
    private static boolean broken;                       // 这台手机编译不了著色器：改用模糊＋圆形展开

    private final Ui ui;
    private final ViewGroup page;
    private final View self;                             // 盖在 page 上的那层（里面有这个 View），取样时跳过
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path clip = new Path();
    private RenderNode node;
    private RuntimeShader glass;
    private boolean stale = true, opening;
    private float ox, oy, drop, spread;
    private final Spring dropS, spreadS;
    private Front front;
    int version;                                         // 内容变过几次；玻璃按钮靠它知道要重录

    Veil(Ui ui, ViewGroup page, View self) {
        super(ui.c);
        this.ui = ui;
        this.page = page;
        this.self = self;
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        dropS = new Spring(.42f, .58f, .002f, v -> { drop = v; if (opening && v > .7f) spread(); apply(); });
        spreadS = new Spring(1.75f, 1, .0015f, v -> { spread = v; apply(); });
    }

    private boolean started;
    private void spread() { if (!started) { started = true; spreadS.to(1); } }

    /** 从 (x, y) 漫开。now = 直接盖满，不做动画（转屏、边界改变时重建）。f：玻璃前缘到哪了，上面的内容用它决定何时浮现。 */
    void open(float x, float y, boolean now, Front f) {
        ox = x;
        oy = y;
        front = f;
        opening = true;
        if (now) { started = true; spreadS.snap(1); dropS.snap(1); } else dropS.to(1);
    }

    /** 收回水滴，收完呼叫 done。 */
    void close(Runnable done) {
        opening = false;
        front = null;
        spreadS.then(() -> dropS.then(done).to(0)).to(0);
    }

    /** 底下的页面重建过：重新取样。 */
    void refresh() { stale = true; invalidate(); }

    @Override protected void onAttachedToWindow() { super.onAttachedToWindow(); getViewTreeObserver().addOnPreDrawListener(this); }
    @Override protected void onDetachedFromWindow() { getViewTreeObserver().removeOnPreDrawListener(this); dropS.stop(); spreadS.stop(); super.onDetachedFromWindow(); }
    @Override protected void onSizeChanged(int w, int h, int ow, int oh) { stale = true; apply(); }

    private static boolean flat() { return Build.VERSION.SDK_INT < 31 || Ui.safe || GlassView.opaque; }

    /** 把页面录进 node。子 View 的画面是引用的，之后它们自己重画会跟著变，所以只要录一次。 */
    @Override public boolean onPreDraw() {
        if (!stale || flat() || getWidth() == 0) return true;
        stale = false;
        if (node == null) node = new RenderNode("veil");
        node.setPosition(0, 0, getWidth(), getHeight());
        RecordingCanvas c = node.beginRecording();
        try {
            c.drawColor(ui.bg);
            for (int i = 0; i < page.getChildCount(); i++) {
                View v = page.getChildAt(i);
                if (v == self || v.getVisibility() != VISIBLE || v.getAlpha() <= 0) continue;
                int save = c.save();
                c.translate(v.getLeft(), v.getTop());
                c.concat(v.getMatrix());
                if (v.getAlpha() < 1) c.saveLayerAlpha(0, 0, v.getWidth(), v.getHeight(), Math.round(255 * v.getAlpha()));
                v.draw(c);
                c.restoreToCount(save);
            }
        } finally { node.endRecording(); }
        apply();
        return true;
    }

    private float radius() {
        float w = getWidth(), h = getHeight(), far = (float) Math.hypot(Math.max(ox, w - ox), Math.max(oy, h - oy));
        return Math.max(0, drop) * 46 * ui.dp + spread * (far * 1.12f + 70 * ui.dp);
    }

    private static float smooth(float v) { v = Math.max(0, Math.min(1, v)); return v * v * (3 - 2 * v); }

    private void apply() {
        if (getWidth() == 0) return;
        version++;
        invalidate();
        float r = radius(), d = ui.dp, mist = smooth(spread * 1.1f);
        if (front != null) front.at(r);
        if (node == null || flat()) return;
        float sigma = .7f + (BLUR - .7f) * mist, blur = (sigma * d - .5f) / .57735f;   // 换算见 GlassView.Glass.build
        RenderEffect fx = blur > .5f ? RenderEffect.createBlurEffect(blur, blur, Shader.TileMode.CLAMP) : null;
        if (Build.VERSION.SDK_INT >= 33 && !broken) try {
            if (glass == null) glass = new RuntimeShader(GLASS);
            int t = tint();
            glass.setFloatUniform("size", getWidth(), getHeight());
            glass.setFloatUniform("org", ox, oy);
            glass.setFloatUniform("front", r);
            glass.setFloatUniform("wob", Math.min(r * .07f, 18 * d) * (1 - mist));
            glass.setFloatUniform("phase", spread * 7 + drop * 1.5f);
            glass.setFloatUniform("band", Math.max(1, Math.min(r * .85f, 64 * d)));
            glass.setFloatUniform("corner", corner());
            glass.setFloatUniform("px", d);
            glass.setFloatUniform("mist", mist);
            glass.setFloatUniform("tint", Color.red(t) / 255f, Color.green(t) / 255f, Color.blue(t) / 255f, Color.alpha(t) / 255f);
            RenderEffect g = RenderEffect.createRuntimeShaderEffect(glass, "src");
            fx = fx == null ? g : RenderEffect.createChainEffect(g, fx);
        } catch (RuntimeException e) {
            android.util.Log.w("Veil", "玻璃著色器无法使用，改用模糊", e);
            broken = true;
        }
        node.setRenderEffect(fx);
    }

    /** 染色：浅浅一层，和控件一样看得到底下的页面，只是让上面的字读得清楚。 */
    private int tint() { return ui.dark ? 0x80000000 : 0x8CFFFFFF; }

    /** 萤幕的圆角，玻璃的外框贴著它走。 */
    private float corner() {
        android.view.WindowInsets i = Build.VERSION.SDK_INT >= 31 ? getRootWindowInsets() : null;
        android.view.RoundedCorner c = i == null ? null : i.getRoundedCorner(android.view.RoundedCorner.POSITION_TOP_LEFT);
        return c == null ? 0 : c.getRadius();
    }

    @Override protected void onDraw(Canvas c) {
        float r = radius(), w = getWidth(), h = getHeight();
        if (r <= 0) return;
        boolean live = node != null && !flat() && c.isHardwareAccelerated();
        if (live && Build.VERSION.SDK_INT >= 33 && !broken) { c.drawRenderNode(node); return; }
        c.save();
        clip.reset();
        clip.addCircle(ox, oy, r, Path.Direction.CW);
        c.clipPath(clip);
        if (live) { c.drawRenderNode(node); c.drawColor(Color.argb(Math.round(Color.alpha(tint()) * smooth(spread * 1.1f)), Color.red(tint()), Color.green(tint()), Color.blue(tint()))); }
        else c.drawColor(ui.bg);
        c.restore();
    }

    /**
     * 圆圈玻璃的下载进度：玻璃自己的边缘亮起来。主色的光从正上方顺时针贴著边走，往里淡淡晕开，像光在玻璃边缘里传；
     * 还没走到的地方只有很淡的一圈。放在圆圈里、和圆圈一样大。
     */
    static final class Rim extends View {
        private static final int[] EDGE = {0x80FFFFFF, 0x1FFFFFFF, 0x0DFFFFFF, 0x4DFFFFFF, 0x14FFFFFF, 0x33FFFFFF, 0x99FFFFFF, 0x80FFFFFF};
        private static final float[] EDGE_AT = {0, .12f, .25f, .4f, .55f, .75f, .9f, 1};

        private final Ui ui;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Spring level, grow;
        private float shown, size;

        Rim(Ui ui) {
            super(ui.c);
            this.ui = ui;
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            level = new Spring(.6f, 1, .0005f, v -> { shown = v; invalidate(); });
            grow = new Spring(.4f, 1, .002f, v -> { size = v; invalidate(); });
        }

        /** show：亮起来或熄掉；v：进度 0..1。 */
        void set(boolean show, float v) {
            if (show && grow.target == 0) level.snap(0);
            if (show != (grow.target == 1)) grow.to(show ? 1 : 0);
            if (show && v != level.target) level.to(v);
        }

        @Override protected void onDetachedFromWindow() { level.stop(); grow.stop(); super.onDetachedFromWindow(); }

        private int blue(float a) { return Color.argb(Math.round(255 * a * Math.min(1, size)), 50, 145, 255); }

        @Override protected void onDraw(Canvas c) {
            float r = Math.min(getWidth(), getHeight()) / 2f, w = 4 * ui.dp * size, m = r - w / 2, p = Math.max(0, Math.min(1, shown));
            if (size <= .01f || r <= w) return;
            c.save();
            c.translate(getWidth() / 2f, getHeight() / 2f);
            c.rotate(-90);                               // 从正上方开始
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.BUTT);
            paint.setStrokeWidth(w);
            paint.setColor(blue(ui.dark ? .2f : .14f));
            c.drawCircle(0, 0, m, paint);

            if (p > .001f) {
                // 往玻璃里晕开的光：越靠边越亮；沿著进度由淡到亮，前端柔柔地收掉，走满时整圈一样亮
                Shader in = new RadialGradient(0, 0, r, new int[]{blue(0), blue(0), blue(.1f), blue(ui.dark ? .55f : .42f)}, new float[]{0, .6f, .82f, 1}, Shader.TileMode.CLAMP);
                float k = smooth((p - .85f) / .15f), from = Math.max(.001f, p - .02f), to = Math.min(.998f, p + .05f), rest = Math.max(to + .001f, .95f);
                int tail = Math.round(255 * (.25f + .75f * k)) << 24, off = Math.round(255 * k) << 24;
                Shader along = new SweepGradient(0, 0, new int[]{tail, 0xFF000000, off, off, tail}, new float[]{0, Math.min(from, to - .001f), to, rest, 1});
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(0xFF000000);
                paint.setShader(new ComposeShader(in, along, PorterDuff.Mode.DST_IN));
                c.drawCircle(0, 0, r, paint);
                paint.setShader(null);

                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeCap(Paint.Cap.ROUND);
                paint.setColor(blue(.92f));
                c.drawArc(-m, -m, m, m, 0, 360 * p, false, paint);
            }

            paint.setStrokeCap(Paint.Cap.BUTT);          // 和控件一样的细亮边，盖在最上面
            paint.setStrokeWidth(.8f * ui.dp);
            paint.setColor(Color.argb(Math.round(255 * Math.min(1, size)), 255, 255, 255));
            paint.setShader(new SweepGradient(0, 0, EDGE, EDGE_AT));
            c.drawCircle(0, 0, r - .6f * ui.dp, paint);
            paint.setShader(null);
            c.restore();
        }
    }
}
