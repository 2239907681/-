package com.diy.keymapper;

import android.content.Context;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;

/** 接管拖動手勢的容器：側滑返回、下拉關閉面板、拖動標籤列的選取鏡片。 */
final class DragFrame extends FrameLayout {
    interface Drag {
        /** 一按下就接管，子元件收不到這次觸控。 */
        default boolean grab(float x, float y) { return false; }
        /** 移動超過門檻後決定要不要接管。x、y 是按下的位置。 */
        default boolean start(float x, float y, float dx, float dy) { return false; }
        void move(float x, float y, float dx, float dy);
        /** 速度單位：像素／秒。 */
        void end(float vx, float vy);
    }

    Drag drag;
    private float sx, sy, rx, ry;
    private boolean active;
    private VelocityTracker vt;
    private final int slop;

    DragFrame(Context c) { super(c); slop = ViewConfiguration.get(c).getScaledTouchSlop(); }

    private void track(MotionEvent e) {
        if (vt == null) vt = VelocityTracker.obtain();
        MotionEvent m = MotionEvent.obtain(e);
        m.setLocation(e.getRawX(), e.getRawY());          // 自己也會被拖動，用螢幕座標算速度
        vt.addMovement(m);
        m.recycle();
    }

    private boolean check(MotionEvent e) {
        float dx = e.getRawX() - rx, dy = e.getRawY() - ry;
        if (Math.hypot(dx, dy) > slop && drag.start(sx, sy, dx, dy)) {
            active = true;
            getParent().requestDisallowInterceptTouchEvent(true);
            return true;
        }
        return false;
    }

    @Override public boolean onInterceptTouchEvent(MotionEvent e) {
        if (drag == null) return false;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                sx = e.getX(); sy = e.getY(); rx = e.getRawX(); ry = e.getRawY();
                active = false;
                if (vt != null) vt.clear();
                track(e);
                if (drag.grab(sx, sy)) active = true;
                return active;
            case MotionEvent.ACTION_MOVE:
                track(e);
                return active || check(e);
            default:
                return active;
        }
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        if (drag == null) return super.onTouchEvent(e);
        int a = e.getActionMasked();
        if (a == MotionEvent.ACTION_DOWN) {            // 子元件沒接，留著等拖動
            sx = e.getX(); sy = e.getY(); rx = e.getRawX(); ry = e.getRawY();
            active = drag.grab(sx, sy);
            if (vt != null) vt.clear();
            track(e);
            return true;
        }
        track(e);
        if (!active && a == MotionEvent.ACTION_MOVE && !check(e)) return true;
        if (!active) return a != MotionEvent.ACTION_UP || performClick();
        if (a == MotionEvent.ACTION_MOVE) drag.move(e.getX(), e.getY(), e.getRawX() - rx, e.getRawY() - ry);
        else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
            vt.computeCurrentVelocity(1000);
            float vx = a == MotionEvent.ACTION_UP ? vt.getXVelocity() : 0, vy = a == MotionEvent.ACTION_UP ? vt.getYVelocity() : 0;
            active = false;
            drag.end(vx, vy);
        }
        return true;
    }

    @Override public boolean performClick() { return super.performClick(); }
}
