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

/** 把下載好的更新檔（只有這一個檔案、只能讀）交給系統安裝程式。不對外開放，靠 Intent 臨時授權。 */
public class ApkProvider extends ContentProvider {
    static final String AUTHORITY = "com.diy.keymapper.apk", TYPE = "application/vnd.android.package-archive";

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
        row[i] = OpenableColumns.DISPLAY_NAME.equals(cols[i]) ? "延迟键鼠映射.apk" : OpenableColumns.SIZE.equals(cols[i]) ? f.length() : null;
        c.addRow(row);
        return c;
    }

    @Override public Uri insert(Uri u, ContentValues v) { return null; }
    @Override public int delete(Uri u, String s, String[] a) { return 0; }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { return 0; }
}
