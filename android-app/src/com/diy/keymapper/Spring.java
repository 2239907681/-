package com.diy.keymapper;

import android.animation.ValueAnimator;
import android.view.Choreographer;

/**
 * iOS 式弹簧动画：用 response（约略周期，秒）和 dampingRatio（1 = 不回弹）描述，和 SwiftUI 的 .spring 同一组参数。
 * 可以随时改目标，速度会延续，所以手势放开时能接上手指的速度。系统关闭动画时直接跳到终点。
 */
final class Spring implements Choreographer.FrameCallback {
    interface Out { void set(float v); }

    static boolean instant;                              // 测试用：不做动画

    private final float k, c, precision;
    private final Out out;
    private Runnable done;
    float value, velocity, target;
    private long last;
    private boolean running;

    Spring(float response, float dampingRatio, float precision, Out out) {
        double w = 2 * Math.PI / response;
        k = (float) (w * w);
        c = (float) (2 * dampingRatio * w);
        this.precision = precision;
        this.out = out;
    }

    /** 每次到达目标后呼叫一次，只用一次。 */
    Spring then(Runnable r) { done = r; return this; }

    void to(float t) { to(t, velocity); }

    void to(float t, float v) {
        target = t;
        velocity = v;
        if (instant || !ValueAnimator.areAnimatorsEnabled()) { snap(t); return; }
        if (!running) {
            running = true;
            last = 0;
            Choreographer.getInstance().postFrameCallback(this);
        }
    }

    void snap(float v) {
        stop();
        value = target = v;
        velocity = 0;
        out.set(v);
        finish();
    }

    void stop() {
        if (running) Choreographer.getInstance().removeFrameCallback(this);
        running = false;
    }

    boolean running() { return running; }

    /** 纯计算，方便在电脑上测试。回传 true = 已经停下。 */
    boolean step(float dt) {
        int n = Math.max(1, (int) Math.ceil(dt * 480));
        float h = dt / n;
        for (int i = 0; i < n; i++) {
            float a = -k * (value - target) - c * velocity;
            velocity += a * h;
            value += velocity * h;
        }
        return Math.abs(value - target) < precision && Math.abs(velocity) < precision * 10;
    }

    @Override public void doFrame(long now) {
        float dt = last == 0 ? 1 / 60f : Math.min((now - last) / 1e9f, 1 / 24f);
        last = now;
        if (step(dt)) { running = false; value = target; velocity = 0; out.set(value); finish(); return; }
        out.set(value);
        Choreographer.getInstance().postFrameCallback(this);
    }

    private void finish() {
        Runnable r = done;
        done = null;
        if (r != null) r.run();
    }

    /** iOS 橡皮筋：拉得越远越难拉。d = 视窗尺寸。 */
    static float rubber(float x, float d) {
        float s = Math.signum(x), a = Math.abs(x);
        return s * (1 - 1 / (a * .55f / d + 1)) * d;
    }
}
