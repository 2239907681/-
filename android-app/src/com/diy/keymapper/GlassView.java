package com.diy.keymapper;

import android.graphics.*;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.view.View;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.widget.FrameLayout;

/**
 * 仿 Liquid Glass 的浮动容器。玻璃本身是 {@link Glass}，也可以直接当按钮、卡片的背景。
 * Android 13+ 用 AGSL 著色器；12 只有模糊；更旧或开了「降低透明度」时用不透明底色。
 * 取不到其他 APP 的画面，所以叠在游戏上时只会折射编辑画布。
 */
final class GlassView extends FrameLayout {
    static boolean opaque;                               // 设定中的「降低透明度」

    final Glass glass;

    GlassView(Ui ui, View source, float radius, int tint) {
        super(ui.c);
        glass = new Glass(ui, source, radius, tint);
        glass.on(this);
    }

    /** 浮在最上层的玻璃（标签列、面板、浮动按钮）：亮边更亮、投影更高。 */
    GlassView floating() { glass.level = 2; glass.blur = Glass.FLOAT_BLUR; return this; }

    /** 全透明玻璃（按钮、图像框）：不加烟熏，只有折射和亮边，见 {@link Glass#clear}。 */
    GlassView clear() { glass.clear = true; return this; }

    /** 标签列的选取镜片：不模糊、不染色，边缘折射较强。 */
    GlassView lens() { glass.lens = true; glass.blur = 0; return this; }

    /** 玻璃按钮的按压回馈：按住时微微放大，放开后弹回。系统关闭动画时自动停用。 */
    static void springy(View v) {
        Spring sp = new Spring(.32f, .55f, .001f, k -> { v.setScaleX(k); v.setScaleY(k); });
        sp.value = 1;
        v.setOnTouchListener((x, e) -> {
            int a = e.getActionMasked();
            if (a == 0) sp.to(1.06f);
            else if (a == 1 || a == 3) sp.to(1);
            return false;
        });
    }

    /**
     * 玻璃材质，当作 View 的背景：把 source 在这个 View 底下的那块画面拿来模糊、在边缘折射，再加染色和高光。
     * 分三层：卡片（1）、浮在最上面的标签列和面板（2）、卡片里的按钮（0，自动判断）。越上层越厚、亮边越亮、投影越深。
     * 卡片里的按钮也取样背景图，所以一样会折射；染色比卡片淡，看起来浮在卡片上。
     * source 不可以包含这个 View 自己；source 为 null（悬浮窗）时只画静态玻璃。
     */
    static final class Glass extends Drawable implements ViewTreeObserver.OnPreDrawListener, View.OnAttachStateChangeListener {
        // 各层参数，来自 design/glass-tuner.html 调出的值（APP 2.0）
        static final float SATURATION = 1.35f, DISPERSION = .4f;
        static final float CARD_BLUR = 2, FLOAT_BLUR = 0, CLEAR_BLUR = 2;      // 模糊的标准差（dp）；清玻璃这项只用在直接放在背景图上时
        static final float CARD_SHADOW = .58f, FLOAT_SHADOW = .5f;              // 投影深浅

        private static final String LENS =
            "uniform shader src; uniform float2 size; uniform float radius; uniform float depth; uniform float bend; uniform float px; uniform float4 tint; uniform float shine; uniform float rim; uniform float sat; uniform float disp;\n" +
            "float box(float2 q, float2 h, float r) { float2 a = abs(q) - (h - r); return length(max(a, 0.)) + min(max(a.x, a.y), 0.) - r; }\n" +
            "half4 main(float2 p) {\n" +
            "  float2 q = p - size * .5;\n" +
            "  float2 a = abs(q) - (size * .5 - radius);\n" +
            "  float sd = box(q, size * .5, radius);\n" +                                             // 圆角矩形：内部为负
            "  float2 n = (a.x > 0. && a.y > 0.) ? normalize(a) : (a.x > a.y ? float2(1., 0.) : float2(0., 1.));\n" +
            "  n *= float2(q.x < 0. ? -1. : 1., q.y < 0. ? -1. : 1.);\n" +
            "  float t = clamp(1. + sd / depth, 0., 1.);\n" +
            "  float2 o = -n * (1. - sqrt(1. - t * t)) * bend;\n" +                                   // 凸透镜边缘：往中心取样
            "  half4 m = src.eval(p + o);\n" +
            "  float3 c = float3(src.eval(p + o * (1. + disp)).r, m.g, src.eval(p + o * (1. - disp)).b);\n" +   // 边缘色散
            "  float l = dot(c, float3(.213, .715, .072));\n" +
            "  c = max(mix(float3(l), c, sat), 0.);\n" +                                              // ② 增色
            "  c = mix(c, tint.rgb, tint.a);\n" +
            "  float alpha = mix(m.a, 1., tint.a);\n" +
            "  float light;\n" +
            "  if (rim > .5) {\n" +                                                                 // 标签列透镜：整圈亮边，浮起时才看得出轮廓
            "    float dir = dot(n, float2(-.6, -.8));\n" +
            "    light = smoothstep(-1.3 * px, -.2 * px, sd) * (.18 + .82 * pow(abs(dir), 2.) * (dir > 0. ? 1. : .55)) * shine;\n" +
            "  } else {\n" +                                                                          // 整圈 1px 细亮边，左上和右下（光照方向）较亮
            "    float dir = dot(n, float2(-.6, -.8));\n" +
            "    light = smoothstep(-1.2 * px, -.2 * px, sd) * shine * (.4 + .6 * dir * dir);\n" +
            "  }\n" +
            "  c += light; alpha = min(1., alpha + light);\n" +
            "  float cover = clamp(.5 - sd, 0., 1.);\n" +
            "  return half4(half3(min(c, float3(alpha)) * cover), alpha * cover);\n" +
            "}";

        /**
         * 主画面（flat）用的玻璃，光学模型移植自 liquid-glass（github.com/bilalgursen/liquid-glass，MIT 授权，
         * Copyright (c) Bilal Gürsen）的 controls/glass/runtime.ts：斜面高度场决定边缘折射，加色散、顶部反光、
         * 三层内阴影、冷暖色边缘光和底部焦散。单位都换成像素。
         */
        private static final String LIQUID =
            "uniform shader src; uniform float2 size; uniform float radius; uniform float bevel; uniform float bendPx; uniform float disp;\n" +
            "uniform float4 tint; uniform float rim; uniform float inner; uniform float topRefl; uniform float caustic; uniform float px; uniform float sat; uniform float lens;\n" +
            "float box(float2 q, float2 h, float r) { float2 a = abs(q) - h + r; return length(max(a, 0.)) + min(max(a.x, a.y), 0.) - r; }\n" +
            "float ss(float a, float b, float x) { float t = clamp((x - a) / (b - a), 0., 1.); return t * t * (3. - 2. * t); }\n" +
            "float3 gam(float3 v) { return pow(clamp(v, 0., 1.), float3(.4545)); }\n" +
            "half4 main(float2 p) {\n" +
            "  float2 hs = size * .5; float2 q = p - hs;\n" +
            "  float d = box(q, hs, radius);\n" +
            "  float2 dir = normalize(float2(box(q + float2(1., 0.), hs, radius) - d, box(q + float2(0., 1.), hs, radius) - d) + float2(1e-5));\n" +
            "  float t = pow(clamp(-d / bevel, 0., 1.), .7142857);\n" +
            "  float h = sqrt(max(0., 1. - (1. - t) * (1. - t)));\n" +                                    // 斜面高度：边缘 0，平面 1
            "  float depth = clamp(1. - h, 0., 1.);\n" +
            "  float edge = 1. - ss(0., bevel * .35, -d);\n" +
            "  float2 refr = -dir * bendPx * pow(edge, 1.6);\n" +                                         // 边缘把背景往内拉
            "  if (lens > .5) refr = -dir * bendPx * depth;\n" +                                         // 透镜：整片都是弧面
            "  float k = disp * .35;\n" +
            "  half4 g = src.eval(p + refr);\n" +
            "  float3 c = float3(src.eval(p + refr * (1. + k)).r, g.g, src.eval(p + refr * (1. - k)).b);\n" +
            "  float l = dot(c, float3(.213, .715, .072)); c = max(mix(float3(l), c, sat), 0.);\n" +
            "  float nx = q.x / hs.x, ny = q.y / hs.y;\n" +
            "  c *= gam(float3(1.) - float3(1., 1., .72) * ((ss(.75, -.05, ny) * (1. - nx * .12) * topRefl * .6) + .02));\n" +   // 顶部反光
            "  c = mix(c, mix(tint.rgb, tint.rgb * .93, pow(depth, 1.6)), tint.a);\n" +                   // 雾面或染色
            "  float up = clamp(-dir.y, 0., 1.), left = clamp(-dir.x, 0., 1.), right = clamp(dir.x, 0., 1.), down = clamp(dir.y, 0., 1.);\n" +
            "  c *= gam(float3(1. - ss(-bevel * .19, -bevel * .024, d) * (up + left * .6 + right * .3 + down * .15) * inner * 2.2));\n" +
            "  c *= gam(float3(1. - ss(-bevel * .73, -bevel * .13, d) * left * inner * 2.));\n" +
            "  float e = (d + bevel * .45) / (bevel * .26);\n" +
            "  c *= gam(float3(1. - exp(-e * e) * (right * .9 + up * .5 + left * .4 + down * .3) * inner * 1.5));\n" +   // 内阴影
            "  float3 rc = mix(float3(1.), mix(float3(.82, .9, 1.08), float3(1.2, .95, .78), ss(.1, -.5, nx)), down * .6);\n" +
            "  rc = mix(rc, float3(.12, .6, 1.2), left * .85);\n" +                                     // 左侧偏冷、底部偏暖
            "  float rw = max(px * 1.1, 1.);\n" +
            "  float yy = q.y / (30. * px);\n" +
            "  float light = right * right * exp(-yy * yy) * .9 + down * down * .2 + left * left * .55 + up * up * .45;\n" +
            "  c += rc * ss(rw * 1.6, 0., abs(d + rw * 1.8)) * light * rim;\n" +                          // 边缘光
            "  c += float3(1., .92, .86) * ss(.72, .98, depth) * down * caustic;\n" +                      // 底部焦散
            "  float alpha = mix(g.a, 1., tint.a);\n" +
            "  float cover = clamp(.5 - d, 0., 1.);\n" +
            "  return half4(half3(min(c, float3(alpha)) * cover), alpha * cover);\n" +
            "}";

        private static boolean liquidBroken;             // 这台手机编译不了新著色器：改用旧的

        private final Ui ui;
        private final View source;
        private final float radius;                      // dp，负值 = 胶囊
        private final int tint;                          // 染色，alpha 越高越不透明
        float blur = CARD_BLUR;                          // 模糊的标准差（dp），和 CSS blur() 同单位
        int level = 1;                                   // 0 = 卡片里的按钮，1 = 卡片，2 = 浮在最上层
        boolean lens;
        boolean keep;                                    // 放在别的玻璃里也维持自己的层级
        /**
         * 全透明：像一片清玻璃放在底下的东西上。直接放在背景图上时不模糊、只淡淡提亮；
         * 放在卡片里时沿用卡片的模糊和染色（看起来就是透过它看到卡片），只多一点提亮、自己的折射和亮边。不投影。
         */
        boolean clear;
        private View host;
        private boolean nested;
        private Glass outer;                             // 外层的玻璃（nested 时）
        private RenderNode node;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int[] here = new int[2], there = new int[2];
        private final Path clip = new Path();
        private float press;
        private final Spring pressSpring;

        Glass(Ui ui, View source, float radius, int tint) {
            this.ui = ui;
            this.source = source;
            this.radius = radius;
            this.tint = tint;
            pressSpring = new Spring(.3f, 1, .002f, v -> { press = v; invalidateSelf(); });
        }

        /** 设成 v 的背景，回传 v。 */
        <T extends View> T on(T v) {
            host = v;
            v.setBackground(this);
            v.addOnAttachStateChangeListener(this);
            if (v.isAttachedToWindow()) onViewAttachedToWindow(v);
            return v;
        }

        @Override public void onViewAttachedToWindow(View v) {
            if (v.getBackground() != this) { v.removeOnAttachStateChangeListener(this); return; }   // 背景已被换掉
            outer = lens ? null : inside(v);
            nested = outer != null;
            if (nested && !keep) level = 0;
            if (!lens && source != null && !ui.overGame) {   // 投影：用系统的高度阴影，越上层越高、阴影越大越深；透明玻璃不投影
                v.setElevation(clear ? 0 : (source instanceof Veil ? 6 : ui.flat ? 8 : level == 2 ? 14 : level == 1 ? 4 : 3) * ui.dp);
                if (Build.VERSION.SDK_INT >= 28) {           // 主题的 spotShadowAlpha 是 1，深浅由颜色的透明度决定
                    float k = source instanceof Veil ? (ui.dark ? .3f : .15f) : ui.flat ? (ui.dark ? .5f : .2f) : level == 2 ? FLOAT_SHADOW : CARD_SHADOW;   // 素色页面上投影要淡
                    v.setOutlineSpotShadowColor(Color.argb(Math.round(255 * k), 0, 0, 0));
                    v.setOutlineAmbientShadowColor(Color.argb(Math.round(255 * Math.min(1, k * 2)), 0, 0, 0));
                }
                v.invalidateOutline();
                ViewParent p = v.getParent();            // 阴影伸到自己外面，上两层容器不能裁切（卷动容器除外）
                for (int i = 0; i < 2 && p instanceof android.view.ViewGroup && !(p instanceof android.widget.ScrollView); i++, p = p.getParent())
                    ((android.view.ViewGroup) p).setClipChildren(false);
            }
            v.getViewTreeObserver().addOnPreDrawListener(this);
            build();
        }

        @Override public void onViewDetachedFromWindow(View v) { v.getViewTreeObserver().removeOnPreDrawListener(this); }

        private static Glass inside(View v) {
            for (ViewParent p = v.getParent(); p instanceof View; p = p.getParent())
                if (((View) p).getBackground() instanceof Glass) return (Glass) ((View) p).getBackground();
            return null;
        }

        private float r() {
            Rect b = getBounds();
            float max = Math.min(b.width(), b.height()) / 2f;
            return radius < 0 ? max : Math.min(max, radius * ui.dp);
        }

        @Override protected void onBoundsChange(Rect b) { build(); }

        /** 亮边强度：越上层越亮。 */
        private float shine() { return lens ? .75f : clear ? .32f : level == 2 ? .53f : .47f; }

        /** 边缘折射的宽度和强度（dp）。 */
        private float depth() { return lens ? 16 : clear ? 8 : level == 2 ? 22 : 14; }
        private float bend() { return lens ? 12 : clear ? 60 : level == 2 ? 30 : 21; }

        /** 实际使用的染色：卡片里的按钮比卡片淡，看起来浮在卡片上。 */
        private int fill() {
            if (!clear) return nested ? inner() : tint;
            int lift = 0x00FFFFFF;                       // 清玻璃不提亮
            return nested ? over(outer.fill(), lift) : lift;
        }

        /** 实际使用的模糊：清玻璃在背景图上不模糊，在卡片里跟卡片一样。 */
        private float spread() { return !clear ? blur : nested ? outer.spread() : CLEAR_BLUR; }

        /** 先染 under 再叠 top，合成一层染色。 */
        private static int over(int under, int top) {
            float a = Color.alpha(under) / 255f, w = Color.alpha(top) / 255f, A = 1 - (1 - a) * (1 - w);
            if (A <= 0) return 0;
            int[] o = new int[3];
            int[] u = {Color.red(under), Color.green(under), Color.blue(under)}, t = {Color.red(top), Color.green(top), Color.blue(top)};
            for (int i = 0; i < 3; i++) o[i] = Math.round((u[i] * a * (1 - w) + t[i] * w) / A);
            return Color.argb(Math.round(A * 255), o[0], o[1], o[2]);
        }

        private void build() {
            Rect b = getBounds();
            int w = b.width(), h = b.height();
            node = null;
            if (w == 0 || h == 0) return;
            float r = r();
            clip.reset();
            clip.addRoundRect(0, 0, w, h, r, r, Path.Direction.CW);
            if (Build.VERSION.SDK_INT < 31 || Ui.safe || source == null || host == null || !host.isAttachedToWindow()) return;
            node = new RenderNode("glass");
            node.setPosition(0, 0, w, h);
            float blur = spread();
            float radius = Math.max(.5f, (blur * ui.dp - .5f) / .57735f);   // Android 的模糊半径换算成标准差是 0.577r + 0.5
            RenderEffect fx = blur > 0 ? RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP) : null;
            RuntimeShader liquid = Build.VERSION.SDK_INT >= 33 && ui.flat && !liquidBroken ? liquid(w, h, r) : null;
            if (liquid != null) {
                RenderEffect l = RenderEffect.createRuntimeShaderEffect(liquid, "src");
                fx = fx == null ? l : RenderEffect.createChainEffect(l, fx);
            } else if (Build.VERSION.SDK_INT >= 33) {
                RuntimeShader s = new RuntimeShader(LENS);
                s.setFloatUniform("size", w, h);
                s.setFloatUniform("radius", r);
                s.setFloatUniform("depth", Math.min(r, depth() * ui.dp));
                s.setFloatUniform("bend", lens ? bend() * ui.dp : Math.min(Math.min(w, h) * .45f, bend() * ui.dp));
                s.setFloatUniform("rim", lens ? 1 : 0);
                s.setFloatUniform("sat", SATURATION);
                s.setFloatUniform("disp", DISPERSION);
                s.setFloatUniform("px", ui.dp);
                int t = fill();
                s.setFloatUniform("tint", Color.red(t) / 255f, Color.green(t) / 255f, Color.blue(t) / 255f, Color.alpha(t) / 255f);
                s.setFloatUniform("shine", shine());
                RenderEffect l = RenderEffect.createRuntimeShaderEffect(s, "src");
                fx = fx == null ? l : RenderEffect.createChainEffect(l, fx);
            }
            node.setRenderEffect(fx);
            record();
        }

        /** flat 的玻璃参数：越上层越厚。编译失败时记下来，之后都用旧著色器。 */
        private RuntimeShader liquid(int w, int h, float r) {
            try {
                RuntimeShader s = new RuntimeShader(LIQUID);
                float d = ui.dp, small = Math.min(w, h);
                s.setFloatUniform("size", w, h);
                s.setFloatUniform("radius", r);
                s.setFloatUniform("bevel", lens ? Math.max(2, small / 2f) : Math.max(2, Math.min(r, (level == 2 ? 22 : 16) * d)));
                s.setFloatUniform("bendPx", (lens ? 9 : tinted() ? 6 : level == 2 ? 16 : 12) * d);
                s.setFloatUniform("disp", .12f);
                int t = fill();
                s.setFloatUniform("tint", Color.red(t) / 255f, Color.green(t) / 255f, Color.blue(t) / 255f, Color.alpha(t) / 255f);
                s.setFloatUniform("rim", lens ? .8f : .55f);
                s.setFloatUniform("inner", tinted() ? .05f : .1f);
                s.setFloatUniform("topRefl", tinted() ? .15f : .3f);
                s.setFloatUniform("caustic", .08f);
                s.setFloatUniform("px", d);
                s.setFloatUniform("sat", 1.15f);
                s.setFloatUniform("lens", lens ? 1 : 0);
                return s;
            } catch (RuntimeException e) {
                android.util.Log.w("GlassView", "新玻璃著色器无法使用，改用旧的", e);
                liquidBroken = true;
                return null;
            }
        }

        /** 染成主色的玻璃（主要按钮）。 */
        private boolean tinted() { return Color.alpha(tint) > 0xC0 && colored(); }
        private boolean colored() { return Color.alpha(tint) > 0x30 && !(Color.red(tint) == Color.green(tint) && Color.green(tint) == Color.blue(tint)); }

        /** 每一帧画之前重录底下的内容（卷动时位置会变）。只更新 RenderNode、不 invalidate，画面静止时不耗电。 */
        // 每一帧都要把底下的内容重画进玻璃：页面上每个玻璃控件都画一次整页，是卷动卡的主因。
        // 卷出画面外的不用画（回到画面时下一帧就会补上）
        private final Rect seen = new Rect();
        @Override public boolean onPreDraw() { if (node != null && host.isShown() && host.getGlobalVisibleRect(seen)) record(); return true; }

        private float lastX = Float.NaN, lastY, lastK;       // 上次录制时的相对位置、缩放和底图版本
        private int lastV;
        private void record() {
            if (node == null || opaque || source.getWidth() == 0) return;
            host.getLocationInWindow(here);
            source.getLocationInWindow(there);
            // 自己被放大时以中心对齐，底下的内容跟著放大，像透镜一样
            float ox = there[0] - here[0] + host.getWidth() * (1 - host.getScaleX()) / 2, oy = there[1] - here[1] + host.getHeight() * (1 - host.getScaleY()) / 2;
            float k = source.getScaleX();
            int v = source instanceof HandSky ? ((HandSky) source).version : source instanceof Veil ? ((Veil) source).version : -1;
            if (v >= 0 && node.hasDisplayList() && v == lastV && ox == lastX && oy == lastY && k == lastK) return;   // 底图静止、自己也没动：沿用上次的
            lastX = ox; lastY = oy; lastK = k; lastV = v;
            RecordingCanvas c = node.beginRecording();
            try {
                c.translate(ox, oy);
                c.scale(source.getScaleX(), source.getScaleY());   // 来源被缩放时（面板后面的页面），位置已经算进 getLocationInWindow
                source.draw(c);
            } finally { node.endRecording(); }
        }

        /** 叠在别的玻璃上时的底色：比外层亮一点，看得出是一颗按钮。 */
        private int inner() { return tint == ui.glass ? (ui.dark ? 0x14FFFFFF : 0xA6FFFFFF) : tint; }

        @Override public void draw(Canvas c) {
            Rect b = getBounds();
            float w = b.width(), h = b.height(), r = r(), d = ui.dp;
            if (w == 0 || h == 0) return;
            boolean live = node != null && !opaque && c.isHardwareAccelerated();
            if (live && Build.VERSION.SDK_INT >= 33) c.drawRenderNode(node);   // 折射、染色、高光都在著色器里
            else if (ui.flat && (source == null || !live)) flatStatic(c, w, h, r);
            else {
                if (live) { c.save(); c.clipPath(clip); c.drawRenderNode(node); c.restore(); }
                paint.setShader(null);
                paint.setStyle(Paint.Style.FILL);
                // 取不到背景（悬浮窗）或在玻璃里：半透明；做得出模糊：照原染色；做不出来的外层：不透明底色
                paint.setColor(source == null ? inner() : live || lens || nested ? fill() : tint == ui.glass || tint == ui.glassTop || clear ? ui.solid : tint | 0xFF000000);
                c.drawRoundRect(0, 0, w, h, r, r, paint);
                if (!ui.dark) {                          // 浅色模式（只剩悬浮窗）白边看不出来，外面再加一圈很淡的暗边
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(d);
                    paint.setColor(0x1F000000);
                    c.drawRoundRect(d / 2, d / 2, w - d / 2, h - d / 2, r, r, paint);
                    paint.setStyle(Paint.Style.FILL);
                }
                paint.setStyle(Paint.Style.STROKE);      // 整圈细亮边
                paint.setStrokeWidth(d);
                paint.setColor(Color.argb(Math.round(255 * Math.min(1, shine() * .9f)), 255, 255, 255));
                c.drawRoundRect(d / 2, d / 2, w - d / 2, h - d / 2, r - d / 2, r - d / 2, paint);
            }
            if (press > .004f) {                         // 按住时整块亮起来
                paint.setStyle(Paint.Style.FILL);
                int glow = ui.flat && !ui.dark && source == null ? 0 : 255;   // 白卡片上提亮看不出来，改成压暗
                paint.setColor(Color.argb(Math.round(255 * (ui.dark ? .16f : glow == 0 ? .08f : .22f) * Math.min(1, press)), glow, glow, glow));
                c.drawRoundRect(0, 0, w, h, r, r, paint);
            }
        }

        /**
         * 取不到背景时的玻璃（卡片里的按钮、Android 12 以下）：底下是素色卡片，没东西可折射，
         * 用渐层的面、顶部的亮边和一圈细边画出玻璃的立体感；染色的玻璃画成上亮下深的主色。
         */
        private void flatStatic(Canvas c, float w, float h, float r) {
            float d = ui.dp;
            paint.setStyle(Paint.Style.FILL);
            if (colored()) paint.setShader(new LinearGradient(0, 0, 0, h, lighten(tint, .18f), tint, Shader.TileMode.CLAMP));
            else if (Color.alpha(tint) > 0x80 && !clear && !nested) { paint.setShader(null); paint.setColor(ui.dark ? 0xFF2C2C2E : 0xFFF7F7F9); }
            else paint.setShader(new LinearGradient(0, 0, 0, h, ui.dark ? 0x26FFFFFF : 0x0F000000, ui.dark ? 0x0DFFFFFF : 0x08000000, Shader.TileMode.CLAMP));
            c.drawRoundRect(0, 0, w, h, r, r, paint);
            paint.setStyle(Paint.Style.STROKE);          // 顶部亮边：上缘最亮，往下淡掉
            paint.setStrokeWidth(d);
            paint.setShader(new LinearGradient(0, 0, 0, Math.min(h, r * 1.4f + d), tinted() ? 0x8CFFFFFF : ui.dark ? 0x80FFFFFF : 0xE6FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP));
            c.drawRoundRect(d / 2, d / 2, w - d / 2, h - d / 2, r - d / 2, r - d / 2, paint);
            paint.setShader(null);
            if (tinted()) return;                        // 主色按钮本身就看得清楚，不加外框
            paint.setStrokeWidth(Math.max(1, d / 2));     // 一圈细边
            paint.setColor(ui.dark ? 0x29FFFFFF : 0x14000000);
            c.drawRoundRect(d / 4, d / 4, w - d / 4, h - d / 4, r, r, paint);
        }

        private static int lighten(int c, float k) {
            return Color.argb(Color.alpha(c), Math.round(Color.red(c) + (255 - Color.red(c)) * k), Math.round(Color.green(c) + (255 - Color.green(c)) * k), Math.round(Color.blue(c) + (255 - Color.blue(c)) * k));
        }

        @Override public boolean isStateful() { return true; }

        @Override protected boolean onStateChange(int[] state) {
            boolean down = false;
            for (int a : state) if (a == android.R.attr.state_pressed) down = true;
            if (host == null || !host.hasOnClickListeners()) down = false;
            if (down || pressSpring.target != 0) pressSpring.to(down ? 1 : 0);
            return false;
        }

        // 透明度 1 才有阴影。取得到背景时玻璃本身不透明（里面是模糊过的背景图），阴影不会透出来；悬浮窗不投影
        @Override public void getOutline(Outline o) { o.setRoundRect(getBounds(), r()); o.setAlpha(source != null && !lens && !clear && !ui.overGame ? 1 : 0); }
        @Override public void setAlpha(int a) {}
        @Override public void setColorFilter(ColorFilter f) {}
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    /** 背景图，置中裁切。深色模式稍微压暗。 */
    static final class Backdrop extends View {
        private static java.lang.ref.WeakReference<Bitmap> cache = new java.lang.ref.WeakReference<>(null);
        private final Ui ui;
        private final Paint p = new Paint(Paint.FILTER_BITMAP_FLAG);
        private final Bitmap photo;
        private final Rect from = new Rect();
        private final RectF to = new RectF();

        Backdrop(Ui ui) {
            super(ui.c);
            this.ui = ui;
            Bitmap b = cache.get();
            if (b == null) {
                BitmapFactory.Options o = new BitmapFactory.Options();
                int screen = Math.max(ui.c.getResources().getDisplayMetrics().widthPixels, ui.c.getResources().getDisplayMetrics().heightPixels);
                o.inSampleSize = screen < 1300 ? 2 : 1;
                o.inScaled = false;
                b = BitmapFactory.decodeResource(ui.c.getResources(), R.drawable.wallpaper, o);
                cache = new java.lang.ref.WeakReference<>(b);
            }
            photo = b;
        }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight(), bw = photo.getWidth(), bh = photo.getHeight();
            float scale = Math.max(w / bw, h / bh), cw = w / scale, ch = h / scale;
            float left = (bw - cw) / 2, top = Math.max(0, Math.min(bh - ch, bh * .34f - ch * .34f));   // 横屏时保留画面上方的主体
            from.set(Math.round(left), Math.round(top), Math.round(left + cw), Math.round(top + ch));
            to.set(0, 0, w, h);
            c.drawBitmap(photo, from, to, p);
            // 背景不压暗（APP 2.0 调出的参数），文字靠阴影
        }
    }
}
