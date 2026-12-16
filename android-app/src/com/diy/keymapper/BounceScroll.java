package com.diy.keymapper;

import android.content.Context;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.ScrollView;

/** iOS 式卷动：到顶或到底还能拉一段（越拉越紧），放手弹回；快速滑到边缘会冲出去再回来。内容不够长也能拉。 */
final class BounceScroll extends ScrollView {
    private float raw, fling;                            // raw = 手指多拉的距离；fling = 惯性冲出的距离
    private boolean touching, called;
    private float downX, downY;
    private final int slop;
    private final Spring back = new Spring(.42f, 1, .5f, v -> { raw = v; apply(); });

    BounceScroll(Context c) {
        super(c);
        slop = ViewConfiguration.get(c).getScaledTouchSlop();
        setOverScrollMode(OVER_SCROLL_NEVER);
        setVerticalScrollBarEnabled(false);
    }

    /** 拉过头最多到这里（越拉越紧，永远到不了）：原本以整个画面高为上限，用力拉会弹到很下面。 */
    private float limit() { return Math.min(getHeight() * .18f, 110 * getResources().getDisplayMetrics().density); }
    private float offset() {
        if (raw != 0) return Spring.rubber(raw, limit());
        float m = limit() * .6f;                         // 惯性冲出也限位
        return Math.max(-m, Math.min(m, fling));
    }

    private void apply() {
        View ch = getChildAt(0);
        if (ch != null) ch.setTranslationY(offset());
    }

    @Override protected boolean overScrollBy(int dx, int dy, int sx, int sy, int rx, int ry, int mx, int my, boolean touch) {
        called = true;
        if (touch) {
            back.stop();
            fling = 0;
            if (raw != 0) {                              // 先把拉出去的部分收回来
                float n = raw - dy;
                if (Math.signum(n) != Math.signum(raw)) { dy = (int) -n; raw = 0; } else { raw = n; dy = 0; }
            }
            int y = sy + dy;
            if (y < 0) { raw += -y; dy = -sy; } else if (y > ry) { raw -= y - ry; dy = ry - sy; }
            apply();
            return super.overScrollBy(dx, dy, sx, sy, rx, ry, 0, 0, true);
        }
        int y = sy + dy;
        fling = y < 0 ? -y : y > ry ? -(y - ry) : 0;      // 惯性冲出边缘：OverScroller 自己会弹回来
        apply();
        return super.overScrollBy(dx, Math.max(-sy, Math.min(ry - sy, dy)), sx, sy, rx, ry, 0, 0, false);
    }

    @Override public void computeScroll() {
        called = false;
        super.computeScroll();
        if (!called && fling != 0 && !touching) { fling = 0; apply(); }
    }

    @Override public boolean onInterceptTouchEvent(MotionEvent e) {
        boolean r = super.onInterceptTouchEvent(e);
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN) { downX = e.getX(); downY = e.getY(); }
        else if (!r && e.getActionMasked() == MotionEvent.ACTION_MOVE) {
            float dx = Math.abs(e.getX() - downX), dy = Math.abs(e.getY() - downY);
            if (dy > slop && dy > dx) {                  // 内容不够长时 ScrollView 不拦截，也没记下按下的位置，这里补上
                MotionEvent down = MotionEvent.obtain(e.getDownTime(), e.getEventTime(), MotionEvent.ACTION_DOWN, downX, downY, 0);
                onTouchEvent(down);
                down.recycle();
                r = true;
            }
        }
        return r;
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        int a = e.getActionMasked();
        if (a == MotionEvent.ACTION_DOWN) touching = true;
        boolean r = super.onTouchEvent(e);
        if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
            touching = false;
            if (raw != 0) { back.value = raw; back.to(0, 0); }
        }
        return r;
    }

    @Override public boolean performClick() { return super.performClick(); }
}
