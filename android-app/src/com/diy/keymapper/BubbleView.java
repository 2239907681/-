package com.diy.keymapper;

import android.graphics.*;
import android.view.View;

/**
 * 悬浮球：一滴液态玻璃。
 * 光学照 liquid-glass 的玻璃：透明的本体、边缘往内的暗带（内阴影）、左上偏冷、右下偏暖的边缘光、
 * 左上的高光、右下的焦散；字在玻璃里，边缘附近像被透镜压扁一样淡掉。
 * 动态像水滴：按住时宽高用两个不同步的弹簧膨胀（liquid-glass 的 hover 弹簧，会晃），
 * 拖动时沿速度方向拉长、横向变细，停下来像果冻一样晃回圆形；编辑画面流进来时溅一下。
 * 悬浮窗看不到游戏画面（Android 不让 APP 读别的 APP 的画面），所以折射的只有玻璃自己画的内容。
 */
final class BubbleView extends View {
    private final float dp;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG), text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Liquid.S wx = new Liquid.S(1), wy = new Liquid.S(1), st = new Liquid.S(0);
    private float angle, stretchTarget;
    private boolean pressed;
    private long last;
    static final float BODY = .42f;                      // 水滴半径占视窗宽度：留空间给拉长和膨胀

    BubbleView(android.content.Context c, float dp) {
        super(c);
        this.dp = dp;
        text.setTextAlign(Paint.Align.CENTER);
        text.setTypeface(Typeface.DEFAULT_BOLD);
        text.setColor(Color.WHITE);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
    }

    void press(boolean down) { pressed = down; postInvalidateOnAnimation(); }

    /** 拖动的速度（px／秒）；0 = 停下。 */
    void drag(float vx, float vy) {
        float v = (float) Math.hypot(vx, vy);
        stretchTarget = Math.min(.24f, v / (2600 * dp) * .24f);
        if (v > 60 * dp) angle = (float) Math.toDegrees(Math.atan2(vy, vx));
        postInvalidateOnAnimation();
    }

    /** 液体流进来：先被压扁再弹开。 */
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
        c.rotate(angle);                                 // 只在速度方向上拉长，光影不跟著转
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
        // 本体：几乎透明，中心淡淡提亮，带一点主色
        paint.setShader(new RadialGradient(-r * .25f, -r * .3f, r * 1.4f, new int[]{0x40FFFFFF, 0x263291FF, 0x33102446}, new float[]{0, .55f, 1}, Shader.TileMode.CLAMP));
        c.drawCircle(0, 0, r, paint);
        // 内阴影：边缘往内一圈暗带
        paint.setShader(new RadialGradient(0, 0, r, new int[]{0, 0, 0x4D000000}, new float[]{0, .72f, 1}, Shader.TileMode.CLAMP));
        c.drawCircle(0, 0, r, paint);
        // 字：在玻璃里，边缘附近淡掉
        text.setTextSize(r * .95f);
        text.setShadowLayer(2 * dp, 0, dp * .6f, 0x80000000);
        c.drawText("键", 0, -(text.ascent() + text.descent()) / 2, text);
        // 焦散：右下的亮弧
        c.save();
        Path clip = new Path();
        clip.addCircle(0, 0, r, Path.Direction.CW);
        c.clipPath(clip);
        paint.setShader(new RadialGradient(r * .35f, r * .62f, r * .45f, new int[]{0x59FFF4E8, 0}, null, Shader.TileMode.CLAMP));
        c.drawCircle(r * .35f, r * .62f, r * .45f, paint);
        // 高光：左上一片斜的椭圆
        c.save();
        c.rotate(-35, -r * .38f, -r * .46f);
        paint.setShader(new RadialGradient(-r * .38f, -r * .46f, r * .42f, new int[]{0xB3FFFFFF, 0x00FFFFFF}, null, Shader.TileMode.CLAMP));
        c.scale(1, .5f, -r * .38f, -r * .46f);
        c.drawCircle(-r * .38f, -r * .46f, r * .42f, paint);
        c.restore();
        c.restore();
        // 边缘光：上方白、左边偏冷蓝、下方偏暖
        paint.setShader(new SweepGradient(0, 0,
                new int[]{0x8CFFFFFF, 0xB3FFE2C4, 0x40FFFFFF, 0xCC8CC8FF, 0xF2FFFFFF, 0xE6FFFFFF, 0x8CFFFFFF},
                new float[]{0, .22f, .4f, .55f, .72f, .82f, 1}));
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(Math.max(1, 1.3f * dp));
        c.drawCircle(0, 0, r - .65f * dp, paint);
        paint.setShader(null);
    }
}
