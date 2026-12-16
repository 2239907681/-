package com.diy.keymapper;

import android.Manifest;
import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.WindowManager;
import android.view.WindowMetrics;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;

/** 读取手机里最新的一张系统截图，同时带上当前显示分辨率和方向。 */
final class ShotSource {
    static final class Shot {
        byte[] data;
        String mime = "image/png";
        String name = "";
        int width, height;
        int screenW, screenH, rotationDeg, densityDpi;
    }

    private ShotSource() {}

    static String readPermission() {
        return Build.VERSION.SDK_INT >= 33 ? Manifest.permission.READ_MEDIA_IMAGES : Manifest.permission.READ_EXTERNAL_STORAGE;
    }

    static boolean permitted(Context c) {
        return c.checkSelfPermission(readPermission()) == PackageManager.PERMISSION_GRANTED;
    }

    /** 按添加时间从新到旧扫描，优先找截图目录/文件名中的截图；找不到截图时退回最新一张图片。 */
    static Shot latest(Context c) throws IOException {
        ContentResolver cr = c.getContentResolver();
        Uri base = Build.VERSION.SDK_INT >= 29
                ? MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
                : MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
        String[] cols = Build.VERSION.SDK_INT >= 29
                ? new String[]{MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME,
                MediaStore.Images.Media.RELATIVE_PATH, MediaStore.Images.Media.MIME_TYPE}
                : new String[]{MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME,
                MediaStore.Images.Media.DATA, MediaStore.Images.Media.MIME_TYPE};
        String chosenUri = null, chosenName = null;
        int chosenW = 0, chosenH = 0;
        String fallbackUri = null, fallbackName = null;
        int fallbackW = 0, fallbackH = 0;
        try (Cursor cur = cr.query(base, cols, null, null, MediaStore.Images.Media.DATE_ADDED + " DESC")) {
            if (cur == null) throw new IOException("相册读取失败");
            int idCol = cur.getColumnIndexOrThrow(MediaStore.Images.Media._ID);
            int nameCol = cur.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME);
            int pathCol = Build.VERSION.SDK_INT >= 29
                    ? cur.getColumnIndexOrThrow(MediaStore.Images.Media.RELATIVE_PATH)
                    : cur.getColumnIndexOrThrow(MediaStore.Images.Media.DATA);
            int mimeCol = cur.getColumnIndexOrThrow(MediaStore.Images.Media.MIME_TYPE);
            int scanned = 0;
            while (cur.moveToNext() && scanned++ < 500) {
                long id = cur.getLong(idCol);
                String name = cur.getString(nameCol);
                String path = cur.getString(pathCol);
                String mime = cur.getString(mimeCol);
                if (mime == null || !mime.toLowerCase(Locale.ROOT).startsWith("image/")) continue;
                Uri uri = Uri.withAppendedPath(base, Long.toString(id));
                if (fallbackUri == null) {
                    fallbackUri = uri.toString(); fallbackName = name;
                }
                if (looksLikeScreenshot(name, path, mime)) {
                    chosenUri = uri.toString(); chosenName = name;
                    break;
                }
            }
        }
        if (chosenUri == null && fallbackUri != null) {
            chosenUri = fallbackUri; chosenName = fallbackName;
        }
        if (chosenUri == null) throw new IOException("相册里没有图片");
        Uri uri = Uri.parse(chosenUri);
        byte[] raw;
        try (InputStream in = cr.openInputStream(uri)) {
            if (in == null) throw new IOException("打不开最新截图");
            raw = readAll(in);
        }
        return finish(c, raw, chosenName);
    }

    /** 从相册/系统文件选择器选中的图片读取；不需要相册权限。 */
    static Shot fromUri(Context c, Uri uri) throws IOException {
        ContentResolver cr = c.getContentResolver();
        byte[] raw;
        try (InputStream in = cr.openInputStream(uri)) {
            if (in == null) throw new IOException("打不开选择的图片");
            raw = readAll(in);
        }
        String name = "";
        try (Cursor cur = cr.query(uri, new String[]{android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cur != null && cur.moveToFirst()) name = cur.getString(0);
        } catch (RuntimeException ignored) { }
        return finish(c, raw, name);
    }

    private static Shot finish(Context c, byte[] raw, String name) throws IOException {
        if (raw.length == 0) throw new IOException("截图是空的");
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(raw, 0, raw.length, bounds);
        int w = bounds.outWidth, h = bounds.outHeight;
        String mime = bounds.outMimeType == null ? "image/png" : bounds.outMimeType.toLowerCase(Locale.ROOT);
        if (w <= 0 || h <= 0) throw new IOException("读不出截图大小");
        // 手机截图通常是 PNG；不是 PNG/JPEG 时转成 PNG，电脑端可以少依赖一种解码器。
        if (!"image/png".equals(mime) && !"image/jpeg".equals(mime)) {
            try {
                Bitmap b = BitmapFactory.decodeByteArray(raw, 0, raw.length);
                if (b == null) throw new IOException("截图的格式不支持");
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                b.compress(Bitmap.CompressFormat.PNG, 100, out);
                b.recycle();
                raw = out.toByteArray(); mime = "image/png";
            } catch (OutOfMemoryError e) {
                throw new IOException("截图太大，内存不够");
            }
        }
        Shot s = new Shot();
        s.data = raw; s.mime = mime; s.name = name == null ? "" : name;
        s.width = w; s.height = h;
        int[] info = display(c);
        s.screenW = info[0]; s.screenH = info[1]; s.rotationDeg = info[2]; s.densityDpi = info[3];
        return s;
    }

    private static boolean looksLikeScreenshot(String name, String path, String mime) {
        String s = ((name == null ? "" : name) + " " + (path == null ? "" : path)).toLowerCase(Locale.ROOT);
        return s.contains("screenshot") || s.contains("screen_shot") || s.contains("screen-shot")
                || s.contains("截屏") || s.contains("截图") || s.contains("截图") || s.contains("萤幕截") || s.contains("屏幕截");
    }

    /** 返回 { 当前显示宽, 当前显示高, 旋转角度(度), 屏幕密度 dpi }。 */
    static int[] display(Context c) {
        int w = 0, h = 0, rot = 0, dpi = 0;
        try {
            WindowManager wm = (WindowManager) c.getSystemService(Context.WINDOW_SERVICE);
            DisplayManager dm = (DisplayManager) c.getSystemService(Context.DISPLAY_SERVICE);
            Display d = dm == null ? null : dm.getDisplay(Display.DEFAULT_DISPLAY);
            if (d != null) {
                rot = d.getRotation() * 90;
                if (Build.VERSION.SDK_INT >= 30) {
                    WindowMetrics m = wm.getMaximumWindowMetrics();
                    Rect r = m.getBounds();
                    w = r.width(); h = r.height();
                } else {
                    DisplayMetrics m = new DisplayMetrics();
                    d.getRealMetrics(m);
                    w = m.widthPixels; h = m.heightPixels;
                }
            }
            dpi = c.getResources().getDisplayMetrics().densityDpi;
        } catch (RuntimeException ignored) { }
        return new int[]{w, h, rot, dpi};
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[64 * 1024];
        int n;
        long total = 0;
        while ((n = in.read(buf)) > 0) {
            total += n;
            if (total > 64L * 1024 * 1024) throw new IOException("截图超过 64 MB");
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }
}
