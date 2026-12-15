package com.diy.keymapper;

import android.graphics.*;
import android.view.View;

/** 控制頁上的鍵位縮圖，只供查看。 */
final class MapView extends View {
    private final Ui ui;
    private final Profile p;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final float PAD = 12;                 // dp，螢幕畫面在框內縮排，邊緣的按鍵才不會被切掉

    MapView(Ui ui, Profile p) { super(ui.c); this.ui = ui; this.p = p; setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO); }

    @Override protected void onMeasure(int ws, int hs) {
        int w = MeasureSpec.getSize(ws), pad = Math.round(2 * PAD * ui.dp);
        float ratio = Math.max(.4f, Math.min(1, (float) p.screenH / Math.max(1, p.screenW)));
        setMeasuredDimension(w, Math.round((w - pad) * ratio) + pad);
    }

    private void ring(Canvas c, float x, float y, float r, int color) {
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(color & 0xFFFFFF | 0x30000000);
        c.drawCircle(x, y, r, paint);
        paint.setStyle(Paint.Style.STROKE);
        paint.setColor(color);
        c.drawCircle(x, y, r, paint);
    }

    @Override protected void onDraw(Canvas c) {
        float d = ui.dp, pad = PAD * d, w = getWidth() - 2 * pad, h = getHeight() - 2 * pad;
        c.save();
        c.translate(pad, pad);                           // 框本身是背景的透明玻璃
        paint.setStrokeWidth(1.5f * d);
        if (p.lookOn) {
            RectF r = new RectF(p.lookX * w, p.lookY * h, (p.lookX + p.lookW) * w, (p.lookY + p.lookH) * h);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(ui.accent & 0xFFFFFF | 0x24000000);
            c.drawRoundRect(r, 8 * d, 8 * d, paint);
        }
        if (p.joyOn) {
            float x = p.joyX * w, y = p.joyY * h, r = p.joyR * h;
            ring(c, x, y, r, ui.good);
            ring(c, x, y, r * .35f, ui.good);
            if (p.sprintOn) {
                c.drawLine(x, y - r, x, p.sprintY() * h + r * .4f, paint);
                ring(c, x, p.sprintY() * h, r * .4f, ui.warn);
            }
        }
        for (Profile.Node n : p.nodes) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(ui.dark ? 0xFFE9EAF0 : 0xFF2A2C35);
            c.drawCircle(n.x * w, n.y * h, 10 * d, paint);
            String s = n.code == 0 ? "?" : Keys.name(n.code);
            paint.setColor(ui.dark ? 0xFF15161C : 0xFFFFFFFF);
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setTextSize(11 * d);
            paint.setTextSize(11 * d * Math.min(1, 17 * d / Math.max(1, paint.measureText(s))));
            c.drawText(s, n.x * w, n.y * h - (paint.ascent() + paint.descent()) / 2, paint);
        }
        c.restore();
    }
}
