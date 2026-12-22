package com.diy.keymapper;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;

/** 把下载好的更新档（只有这一个档案、只能读）交给系统安装程式。不对外开放，靠 Intent 临时授权。 */
public class ApkProvider extends ContentProvider {
    /** AndroidManifest 里的 authorities，跟著包名走。 */
    static String authority(android.content.Context c) { return c.getPackageName() + ".apk"; }
    static final String TYPE = "application/vnd.android.package-archive";

    @Override public boolean onCreate() { return true; }
    @Override public String getType(Uri u) { return TYPE; }

    @Override public ParcelFileDescriptor openFile(Uri u, String mode) throws FileNotFoundException {
        if (!"r".equals(mode) || !"/update.apk".equals(u.getPath())) throw new FileNotFoundException();
        return ParcelFileDescriptor.open(Update.file(getContext()), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public Cursor query(Uri u, String[] want, String s, String[] args, String sort) {
        File f = Update.file(getContext());
        String[] cols = want != null ? want : new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        MatrixCursor c = new MatrixCursor(cols, 1);
        Object[] row = new Object[cols.length];
        for (int i = 0; i < cols.length; i++)
        row[i] = OpenableColumns.DISPLAY_NAME.equals(cols[i]) ? "神映.apk" : OpenableColumns.SIZE.equals(cols[i]) ? f.length() : null;
        c.addRow(row);
        return c;
    }

    @Override public Uri insert(Uri u, ContentValues v) { return null; }
    @Override public int delete(Uri u, String s, String[] a) { return 0; }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { return 0; }
}
