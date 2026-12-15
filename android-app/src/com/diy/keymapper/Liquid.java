package com.diy.keymapper;

import android.graphics.*;
import android.os.Build;
import android.view.View;

/**
 * 液態玻璃控件（開關、滑桿、分段選擇）共用的引擎：控件先畫自己的底（軌道、文字），
 * 再用一片玻璃透鏡折射它。透鏡平常是白色膠囊（霧面），按住時膨脹成透明玻璃。
 *
 * 移植自 liquid-glass（github.com/bilalgursen/liquid-glass，MIT 授權，Copyright (c) Bilal Gürsen）的
 * controls/glass：physics.ts 的彈簧和 pressedLens，runtime.ts 的光學模型。長度單位換成像素。
 * Android 13+ 用 AGSL；更舊的手機用 Canvas 畫一個近似版（放大底下的內容、白色霧面、亮邊）。
 */
final class Liquid {
    private Liquid() {}

    // ------------------------------------------------------------ 彈簧（physics.ts 的 stepSpring，解析解）

    static final class S {
        float x, v;
        S(float x) { this.x = x; }
    }

    /** omega = 速度，zeta = 阻尼比（1 = 不回彈）。回傳是否還在動。 */
    static boolean step(S s, float target, float omega, float zeta, float dt) {
        float d = s.x - target;
        if (zeta > .9995f) {
            float b = s.v + omega * d, e = (float) Math.exp(-omega * dt);
            s.x = target + (d + b * dt) * e;
            s.v = (s.v - omega * b * dt) * e;
        } else {
            float wd = omega * (float) Math.sqrt(1 - zeta * zeta), b = (s.v + zeta * omega * d) / wd;
            float e = (float) Math.exp(-zeta * omega * dt), cos = (float) Math.cos(wd * dt), sin = (float) Math.sin(wd * dt);
            float x = (d * cos + b * sin) * e;
            s.x = target + x;
            s.v = e * wd * (b * cos - d * sin) - zeta * omega * x;
        }
        boolean settled = Math.abs(s.x - target) < 5e-4f * Math.max(1, Math.abs(target)) && Math.abs(s.v) < .005f;
        if (settled) { s.x = target; s.v = 0; }
        return !settled;
    }

    static final float PRESS_W = 16, PRESS_Z = .6f;      // 按住膨脹
    static float lerp(float a, float b, float t) { return a + (b - a) * t; }
    static float sat(float v) { return Math.max(0, Math.min(1, v)); }

    // ------------------------------------------------------------ 透鏡

    /** 一片透鏡此刻的樣子（像素）。由 {@link #press} 從膨脹程度算出。 */
    static final class Lens {
        float cx, cy, hx, hy, radius, bevel, refract, mag, disp, frost, rim, inner, topRefl, caustic, shadow, shadowSoft, shadowOff;
        float stretchX = 1, stretchY = 1, shiftX;
        int frostCenter = 0xFFFFFFFF, frostEdge = 0xFFE9EBEF;  // 平常是白色膠囊（深淺色都是）
    }

    /**
     * pressedLens：從平常的小膠囊（rw × rh）變成按住的大透鏡（lw × lh）。press 可以超出 0..1（彈簧回彈）。
     * u = 設計單位換成像素的比例；k = 光學參數的縮放（參考實作是為 120 單位高的透鏡調的）。
     */
    static void press(Lens L, float press, float rw, float rh, float lw, float lh, float frostAtRest, float u, float k) {
        float p = Math.max(-.12f, Math.min(1.15f, press)), pc = sat(press);
        L.hx = lerp(rw / 2, lw / 2, p) * u;
        L.hy = lerp(rh / 2, lh / 2, p) * u;
        L.frost = frostAtRest * (1 - pc);
        float clear = 1 - L.frost;
        L.radius = Math.min(lerp(rh / 2, 126 * k, pc) * u, Math.min(L.hx, L.hy) - 1);
        L.bevel = Math.max(lerp(rh * .42f, 62 * k, pc), 2) * u;
        L.refract = lerp(6 * k, 37 * k, pc) * lerp(.06f, 1, clear) * u;
        L.disp = .12f * clear;
        L.rim = .55f * lerp(.04f, 1, clear);
        L.caustic = .08f * clear;
        L.inner = .1f * clear;
        L.topRefl = .3f * clear;
        L.shadow = .12f * lerp(.55f, 1, pc) * clear;
        L.shadowSoft = 34 * k * lerp(.6f, 1, pc) * u;
        L.shadowOff = 22 * k * lerp(.5f, 1, pc) * u;
        L.mag = 0;
    }

    /** 透鏡著色器：runtime.ts 的折射、色散、霧面、頂部反光、三層內陰影、冷暖邊緣光、焦散。 */
    private static final String SHADER =
        "uniform shader src; uniform float2 size; uniform float radius; uniform float bevel; uniform float bendPx; uniform float disp; uniform float mag;\n" +
        "uniform float frost; uniform float3 fc; uniform float3 fe; uniform float rim; uniform float inner; uniform float topRefl; uniform float caustic; uniform float px;\n" +
        "float box(float2 q, float2 h, float r) { float2 a = abs(q) - h + r; return length(max(a, 0.)) + min(max(a.x, a.y), 0.) - r; }\n" +
        "float ss(float a, float b, float x) { float t = clamp((x - a) / (b - a), 0., 1.); return t * t * (3. - 2. * t); }\n" +
        "float3 gam(float3 v) { return pow(clamp(v, 0., 1.), float3(.4545)); }\n" +
        "half4 main(float2 p) {\n" +
        "  float2 hs = size * .5; float2 q = p - hs;\n" +
        "  float d = box(q, hs, radius);\n" +
        "  float2 dir = normalize(float2(box(q + float2(1., 0.), hs, radius) - d, box(q + float2(0., 1.), hs, radius) - d) + float2(1e-5));\n" +
        "  float bv = max(bevel, 1.);\n" +
        "  float t = pow(clamp(-d / bv, 0., 1.), .7142857);\n" +
        "  float depth = clamp(1. - sqrt(max(0., 1. - (1. - t) * (1. - t))), 0., 1.);\n" +
        "  float edge = 1. - ss(0., bv * .35, -d);\n" +
        "  float2 base = hs + q * (1. - mag);\n" +
        "  float2 refr = -dir * bendPx * pow(edge, 1.6);\n" +
        "  float k = disp * .35;\n" +
        "  half4 g = src.eval(base + refr);\n" +
        "  float3 c = float3(src.eval(base + refr * (1. + k)).r, g.g, src.eval(base + refr * (1. - k)).b);\n" +
        "  float a = g.a;\n" +
        "  c = mix(c, mix(fc, fe, pow(depth, 1.6)), frost); a = mix(a, 1., frost);\n" +
        "  float nx = q.x / hs.x, ny = q.y / hs.y;\n" +
        "  c *= gam(float3(1.) - float3(1., 1., .72) * (ss(.75, -.05, ny) * (1. - nx * .12) * topRefl * .6 + topRefl * .066));\n" +
        "  float up = clamp(-dir.y, 0., 1.), left = clamp(-dir.x, 0., 1.), right = clamp(dir.x, 0., 1.), down = clamp(dir.y, 0., 1.);\n" +
        "  c *= gam(float3(1. - ss(-bv * .19, -bv * .024, d) * (up + left * .6 + right * .3 + down * .15) * inner * 2.2));\n" +
        "  c *= gam(float3(1. - ss(-bv * .73, -bv * .13, d) * left * inner * 2.));\n" +
        "  float e = (d + bv * .45) / (bv * .26);\n" +
        "  c *= gam(float3(1. - exp(-e * e) * (right * .9 + up * .5 + left * .4 + down * .3) * inner * 1.5));\n" +
        "  float3 rc = mix(float3(1.), mix(float3(.82, .9, 1.08), float3(1.2, .95, .78), ss(.1, -.5, nx)), down * .6);\n" +
        "  rc = mix(rc, float3(.12, .6, 1.2), left * .85);\n" +
        "  float rw = max(px * 1.1, 1.); float yy = q.y / (30. * px);\n" +
        "  float light = right * right * exp(-yy * yy) * .9 + down * down * .2 + left * left * .55 + up * up * .45;\n" +
        "  float3 add = rc * ss(rw * 1.6, 0., abs(d + rw * 1.8)) * light * rim + float3(1., .92, .86) * ss(.72, .98, depth) * down * caustic;\n" +
        "  c += add; a = clamp(a + max(add.r, max(add.g, add.b)), 0., 1.);\n" +   // 透明玻璃底下沒東西時只剩亮邊
        "  float cover = clamp(.5 - d, 0., 1.);\n" +
        "  return half4(half3(min(c, float3(a)) * cover), a * cover);\n" +
        "}";

    private static boolean broken;                       // 這台手機編譯不了著色器：之後都用 Canvas 版

    /** 畫底和透鏡的工具，每個控件一份。 */
    static final class Painter {
        private final float dp;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG), shadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private Object node, shader;                     // RenderNode、RuntimeShader（API 29、33 以上才有）

        Painter(float dp) { this.dp = dp; }

        interface Under { void draw(Canvas c); }

        void draw(Canvas c, Lens L, Under under) {
            if (L.hx < 1 || L.hy < 1) return;
            float w = L.hx * 2, h = L.hy * 2, cx = L.cx + L.shiftX;
            if (L.shadow > .003f && Build.VERSION.SDK_INT >= 28) {   // 只有透明玻璃投影
                shadowPaint.setColor(Color.argb(Math.round(255 * Math.min(1, L.shadow)), 0, 0, 0));
                shadowPaint.setMaskFilter(new BlurMaskFilter(Math.max(1, L.shadowSoft * .5f), BlurMaskFilter.Blur.NORMAL));
                float sx = L.hx * L.stretchX, sy = L.hy * L.stretchY;
                c.drawRoundRect(cx - sx, L.cy - sy + L.shadowOff * .4f, cx + sx, L.cy + sy + L.shadowOff * .4f, L.radius, L.radius, shadowPaint);
            }
            c.save();
            c.translate(cx, L.cy);
            c.scale(L.stretchX, L.stretchY);
            c.translate(-L.hx, -L.hy);
            if (!broken && !Ui.safe && Build.VERSION.SDK_INT >= 33 && c.isHardwareAccelerated() && shaded(c, L, under, w, h)) { c.restore(); return; }
            path.reset();                                // 後備：裁成透鏡的形狀，放大底下的內容
            path.addRoundRect(0, 0, w, h, L.radius, L.radius, Path.Direction.CW);
            c.save();
            c.clipPath(path);
            float m = 1 + .08f * (1 - L.frost);
            c.scale(m, m, L.hx, L.hy);
            c.translate(L.hx - L.cx, L.hy - L.cy);
            under.draw(c);
            c.restore();
            paint.setStyle(Paint.Style.FILL);
            paint.setShader(new RadialGradient(L.hx, L.hy, Math.max(L.hx, L.hy), L.frostCenter, L.frostEdge, Shader.TileMode.CLAMP));
            paint.setAlpha(Math.round(255 * sat(L.frost)));
            c.drawPath(path, paint);
            paint.setShader(null);
            paint.setStyle(Paint.Style.STROKE);          // 亮邊：上緣最亮
            paint.setStrokeWidth(dp);
            paint.setShader(new LinearGradient(0, 0, 0, h, 0xCCFFFFFF, 0x33FFFFFF, Shader.TileMode.CLAMP));
            paint.setAlpha(Math.round(255 * sat(L.rim / .55f)));
            c.drawRoundRect(dp / 2, dp / 2, w - dp / 2, h - dp / 2, L.radius, L.radius, paint);
            paint.setShader(null);
            c.restore();
        }

        @android.annotation.TargetApi(33)
        private boolean shaded(Canvas c, Lens L, Under under, float w, float h) {
            try {
                if (shader == null) shader = new RuntimeShader(SHADER);
            } catch (RuntimeException e) {
                android.util.Log.w("Liquid", "液態玻璃著色器無法使用，改用後備畫法", e);
                broken = true;
                return false;
            }
            RuntimeShader s = (RuntimeShader) shader;
            if (node == null) node = new RenderNode("liquid");
            RenderNode n = (RenderNode) node;
            int iw = (int) Math.ceil(w), ih = (int) Math.ceil(h);
            n.setPosition(0, 0, iw, ih);
            RecordingCanvas r = n.beginRecording(iw, ih);
            try {
                r.translate(L.hx - L.cx, L.hy - L.cy);
                under.draw(r);
            } finally { n.endRecording(); }
            s.setFloatUniform("size", w, h);
            s.setFloatUniform("radius", L.radius);
            s.setFloatUniform("bevel", L.bevel);
            s.setFloatUniform("bendPx", L.refract);
            s.setFloatUniform("disp", L.disp);
            s.setFloatUniform("mag", L.mag);
            s.setFloatUniform("frost", sat(L.frost));
            s.setFloatUniform("fc", Color.red(L.frostCenter) / 255f, Color.green(L.frostCenter) / 255f, Color.blue(L.frostCenter) / 255f);
            s.setFloatUniform("fe", Color.red(L.frostEdge) / 255f, Color.green(L.frostEdge) / 255f, Color.blue(L.frostEdge) / 255f);
            s.setFloatUniform("rim", L.rim);
            s.setFloatUniform("inner", L.inner);
            s.setFloatUniform("topRefl", L.topRefl);
            s.setFloatUniform("caustic", L.caustic);
            s.setFloatUniform("px", dp);
            n.setRenderEffect(RenderEffect.createRuntimeShaderEffect(s, "src"));
            c.drawRenderNode(n);
            return true;
        }
    }

    // ------------------------------------------------------------ 動畫的 View

    /** 每一幀先推進彈簧再畫；有東西在動就排下一幀。系統關閉動畫時直接到終點。 */
    abstract static class Animated extends View {
        private long last;
        Animated(android.content.Context c) { super(c); }

        /** dt 秒；instant = 不做動畫。回傳是否還在動。 */
        abstract boolean advance(float dt, boolean instant);

        void kick() { postInvalidateOnAnimation(); }

        @Override protected void onDraw(Canvas c) {
            long now = System.nanoTime();
            float dt = last == 0 ? 1 / 60f : Math.min((now - last) / 1e9f, 1 / 24f);
            boolean instant = Spring.instant || android.animation.ValueAnimator.getDurationScale() == 0;
            boolean moving = advance(dt, instant);
            last = moving ? now : 0;
            paint(c);
            if (moving) postInvalidateOnAnimation();
        }

        abstract void paint(Canvas c);
    }
}
