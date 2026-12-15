package com.diy.keymapper;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.View;

/** 僅顯示位置，觸控由板端輸出。尖端為 (2, 2)。 */
final class GameCursor extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path arrow = new Path();

    GameCursor(Context context) {
        super(context);
        arrow.moveTo(2, 2);
        arrow.lineTo(22, 15);
        arrow.lineTo(13, 15);
        arrow.lineTo(18, 24);
        arrow.lineTo(14, 26);
        arrow.lineTo(9, 17);
        arrow.lineTo(3, 23);
        arrow.close();
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setStrokeWidth(3);
    }

    @Override protected void onDraw(Canvas canvas) {
        canvas.scale(getWidth() / 28f, getHeight() / 28f);
        paint.setStyle(Paint.Style.STROKE);
        paint.setColor(0xff101820);
        canvas.drawPath(arrow, paint);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(isPressed() ? 0xff35ffb0 : 0xffffffff);
        canvas.drawPath(arrow, paint);
    }
}
