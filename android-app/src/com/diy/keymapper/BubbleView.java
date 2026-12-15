package com.diy.keymapper;

import android.graphics.*;
import android.view.View;

/**
 * 懸浮球：一滴液態玻璃。
 * 光學照 liquid-glass 的玻璃：透明的本體、邊緣往內的暗帶（內陰影）、左上偏冷、右下偏暖的邊緣光、
 * 左上的高光、右下的焦散；字在玻璃裡，邊緣附近像被透鏡壓扁一樣淡掉。
 * 動態像水滴：按住時寬高用兩個不同步的彈簧膨脹（liquid-glass 的 hover 彈簧，會晃），
 * 拖動時沿速度方向拉長、橫向變細，停下來像果凍一樣晃回圓形；編輯畫面流進來時濺一下。
 * 懸浮窗看不到遊戲畫面（Android 不讓 APP 讀別的 APP 的畫面），所以折射的只有玻璃自己畫的內容。
 */
final class BubbleView extends View {
    private final float dp;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG), text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Liquid.S wx = new Liquid.S(1), wy = new Liquid.S(1), st = new Liquid.S(0);
    private float angle, stretchTarget;
    private boolean pressed;
    private long last;
    static final float BODY = .42f;                      // 水滴半徑佔視窗寬度：留空間給拉長和膨脹

    BubbleView(android.content.Context c, float dp) {
        super(c);
        this.dp = dp;
        text.setTextAlign(Paint.Align.CENTER);
        text.setTypeface(Typeface.DEFAULT_BOLD);
        text.setColor(Color.WHITE);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
    }

    void press(boolean down) { pressed = down; postInvalidateOnAnimation(); }

    /** 拖動的速度（px／秒）；0 = 停下。 */
    void drag(float vx, float vy) {
        float v = (float) Math.hypot(vx, vy);
        stretchTarget = Math.min(.24f, v / (2600 * dp) * .24f);
        if (v > 60 * dp) angle = (float) Math.toDegrees(Math.atan2(vy, vx));
        postInvalidateOnAnimation();
    }

    /** 液體流進來：先被壓扁再彈開。 */
    void splash() {
        wx.v += 4;
        wy.v -= 4;
        postInvalidateOnAnimation();
    }

    private boolean advance(float dt) {
        if (Spring.instant || android.animation.ValueAnimator.getDurationScale() == 0) {
            wx.x = wy.x = pressed ? 1.12f : 1;
            st.x = 0;
            return false;
        }
        float g = pressed ? 1.12f : 1;
        boolean a = Liquid.step(wx, g, 17, .42f, dt), b = Liquid.step(wy, g, 12, .34f, dt);
        boolean c = Liquid.step(st, stretchTarget, 10, .35f, dt);
        return a || b || c;
    }

    @Override protected void onDraw(Canvas c) {
        long now = System.nanoTime();
        float dt = last == 0 ? 1 / 60f : Math.min((now - last) / 1e9f, 1 / 24f);
        boolean moving = advance(dt);
        last = moving ? now : 0;
        float w = getWidth(), r = w * BODY, cx = w / 2, cy = getHeight() / 2f;
        c.save();
        c.translate(cx, cy);
        c.rotate(angle);                                 // 只在速度方向上拉長，光影不跟著轉
        c.scale(1 + st.x, 1 - st.x * .45f);
        c.rotate(-angle);
        c.scale(wx.x, wy.x);
        drop(c, r);
        c.restore();
        if (moving) postInvalidateOnAnimation();
    }

    private void drop(Canvas c, float r) {
        paint.setStyle(Paint.Style.FILL);
        // 投影：玻璃下方一圈很淡的影子
        paint.setShader(new RadialGradient(0, r * .16f, r * 1.12f, new int[]{0x38000000, 0x1A000000, 0}, new float[]{.55f, .8f, 1}, Shader.TileMode.CLAMP));
        c.drawCircle(0, r * .16f, r * 1.12f, paint);
        // 本體：幾乎透明，中心淡淡提亮，帶一點主色
        paint.setShader(new RadialGradient(-r * .25f, -r * .3f, r * 1.4f, new int[]{0x40FFFFFF, 0x263291FF, 0x33102446}, new float[]{0, .55f, 1}, Shader.TileMode.CLAMP));
        c.drawCircle(0, 0, r, paint);
        // 內陰影：邊緣往內一圈暗帶
        paint.setShader(new RadialGradient(0, 0, r, new int[]{0, 0, 0x4D000000}, new float[]{0, .72f, 1}, Shader.TileMode.CLAMP));
        c.drawCircle(0, 0, r, paint);
        // 字：在玻璃裡，邊緣附近淡掉
        text.setTextSize(r * .95f);
        text.setShadowLayer(2 * dp, 0, dp * .6f, 0x80000000);
        c.drawText("鍵", 0, -(text.ascent() + text.descent()) / 2, text);
        // 焦散：右下的亮弧
        c.save();
        Path clip = new Path();
        clip.addCircle(0, 0, r, Path.Direction.CW);
        c.clipPath(clip);
        paint.setShader(new RadialGradient(r * .35f, r * .62f, r * .45f, new int[]{0x59FFF4E8, 0}, null, Shader.TileMode.CLAMP));
        c.drawCircle(r * .35f, r * .62f, r * .45f, paint);
        // 高光：左上一片斜的橢圓
        c.save();
        c.rotate(-35, -r * .38f, -r * .46f);
        paint.setShader(new RadialGradient(-r * .38f, -r * .46f, r * .42f, new int[]{0xB3FFFFFF, 0x00FFFFFF}, null, Shader.TileMode.CLAMP));
        c.scale(1, .5f, -r * .38f, -r * .46f);
        c.drawCircle(-r * .38f, -r * .46f, r * .42f, paint);
        c.restore();
        c.restore();
        // 邊緣光：上方白、左邊偏冷藍、下方偏暖
        paint.setShader(new SweepGradient(0, 0,
                new int[]{0x8CFFFFFF, 0xB3FFE2C4, 0x40FFFFFF, 0xCC8CC8FF, 0xF2FFFFFF, 0xE6FFFFFF, 0x8CFFFFFF},
                new float[]{0, .22f, .4f, .55f, .72f, .82f, 1}));
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(Math.max(1, 1.3f * dp));
        c.drawCircle(0, 0, r - .65f * dp, paint);
        paint.setShader(null);
    }
}
