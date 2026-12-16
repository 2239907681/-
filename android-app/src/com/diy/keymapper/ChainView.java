package com.diy.keymapper;

import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.drawable.Drawable;
import android.view.View;

/** 讯号链：键鼠 → S3-A → S3-B → 手机，每个节点是圆角方块里的图示，下面写名称。从手机往回看，第一个断点画叉，更上游还不知道的画虚线。 */
final class ChainView extends View {
    private static final String[] NAMES = {"键鼠", "S3-A", "S3-B", "手机"};
    private static final int[] ICONS = {R.drawable.ic_keyboard, R.drawable.ic_chip, R.drawable.ic_chip, R.drawable.ic_phone};
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Drawable[] icons = new Drawable[4];
    private final Ui ui;
    private int live = -1;                               // 从手机端数起通了几段，0..3

    ChainView(Ui ui) {
        super(ui.c);
        this.ui = ui;
        for (int i = 0; i < 4; i++) icons[i] = ui.c.getDrawable(ICONS[i]).mutate();
    }

    void set(int links, String description) {
        setContentDescription(description);
        if (links == live) return;
        live = links;
        invalidate();
    }

    private float box() { return 46 * ui.dp; }
    private float textSize() { return 13 * getResources().getDisplayMetrics().scaledDensity; }

    @Override protected void onMeasure(int w, int h) {
        setMeasuredDimension(MeasureSpec.getSize(w), Math.round(box() + 8 * ui.dp + textSize() * 1.35f));
    }

    @Override protected void onDraw(Canvas c) {
        float d = ui.dp, b = box(), step = (getWidth() - b) / 3, mid = b / 2, ic = 22 * d;
        paint.setTextAlign(Paint.Align.CENTER);
        paint.setTextSize(textSize());
        for (int i = 0; i < 4; i++) {
            float x = i * step, cx = x + b / 2;
            boolean on = i >= 3 - live;
            paint.setPathEffect(null);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(ui.cell2);
            c.drawRoundRect(x, 0, x + b, b, 14 * d, 14 * d, paint);
            Drawable icon = icons[i];
            icon.setTint(on ? ui.text : ui.sub);
            icon.setBounds(Math.round(cx - ic / 2), Math.round(mid - ic / 2), Math.round(cx + ic / 2), Math.round(mid + ic / 2));
            icon.draw(c);
            paint.setColor(ui.sub);
            c.drawText(NAMES[i], cx, b + 8 * d - paint.ascent(), paint);
            if (i == 3) break;
            int fromPhone = 2 - i;                       // 这一段是从手机数起第几段
            boolean linked = fromPhone < live, broken = fromPhone == live;
            float a = x + b + 7 * d, e = x + step - 7 * d, m = (a + e) / 2, k = 4.5f * d;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeWidth(2 * d);
            paint.setColor(linked ? ui.good : broken ? ui.warn : ui.ter);
            if (broken) {
                c.drawLine(m - k, mid - k, m + k, mid + k, paint);
                c.drawLine(m - k, mid + k, m + k, mid - k, paint);
            } else {
                if (!linked) paint.setPathEffect(new DashPathEffect(new float[]{3 * d, 5 * d}, 0));
                c.drawLine(a, mid, e, mid, paint);
            }
        }
    }
}
