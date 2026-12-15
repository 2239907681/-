package com.diy.keymapper;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;

/**
 * 下載更新檔：斷了從斷掉的地方接著下，自動重試；下到一半關掉 APP，下次也接著下。內容對不對由呼叫的人核對 SHA-256。
 * 不用 Android 的類別，tests/update_test.py 在電腦上測它。
 */
final class Fetch {
    interface Progress { void set(long done, long total); }

    static int pause = 1000;                             // 第一次重試前等多久，之後加倍
    private static final int TRIES = 4;                  // 連續幾次一點都沒下到就放棄

    private Fetch() {}

    /** 下載到 part，下滿 size 才算完成。伺服器給的比 size 多就中止，不會一直寫。 */
    static void file(String url, File part, long size, Progress p) throws IOException {
        for (int fails = 0; ; ) {
            long had = part.length();
            if (had > size) { part.delete(); had = 0; }
            if (had == size) return;
            IOException why;
            try {
                once(url, part, had, size, p);
                if (part.length() == size) return;
                why = new IOException("下載中斷");
            } catch (Refused e) { throw e; }
            catch (IOException e) { why = e; }
            fails = part.length() > had ? 0 : fails + 1;
            if (fails >= TRIES) throw why;
            try { Thread.sleep((long) pause << Math.max(0, fails - 1)); } catch (InterruptedException e) { throw why; }
        }
    }

    /** 再試也沒用的錯誤。 */
    private static final class Refused extends IOException { Refused(String s) { super(s); } }

    private static void once(String url, File part, long had, long size, Progress p) throws IOException {
        HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
        h.setConnectTimeout(10000);
        h.setReadTimeout(15000);
        h.setUseCaches(false);
        h.setRequestProperty("User-Agent", "CHY-keymapper");   // 預設會帶手機型號
        h.setRequestProperty("Accept-Encoding", "identity");
        if (had > 0) h.setRequestProperty("Range", "bytes=" + had + "-");
        try {
            int code = h.getResponseCode();
            String range = h.getHeaderField("Content-Range");
            if (code == 206 && (range == null || !range.startsWith("bytes " + had + "-")) || code == 416) { part.delete(); throw new IOException("下載中斷"); }
            if (code >= 400 && code < 500 && code != 408 && code != 429) throw new Refused("伺服器上找不到更新檔（" + code + "）");
            if (code != 200 && code != 206) throw new IOException("伺服器回應 " + code);
            long n = code == 206 ? had : 0;                // 不支援續傳的伺服器會從頭給
            try (InputStream in = h.getInputStream(); FileOutputStream o = new FileOutputStream(part, code == 206)) {
                byte[] buf = new byte[16384];
                for (int k; (k = in.read(buf)) > 0; ) {
                    if ((n += k) > size) { o.close(); part.delete(); throw new Refused("更新檔的大小不對，請稍後再試"); }
                    o.write(buf, 0, k);
                    if (p != null) p.set(n, size);
                }
            }
        } catch (FileNotFoundException e) {              // 開不了檔案（空間不足、資料夾被清掉）
            throw new Refused("手機存不下更新檔，請清出一點空間再試");
        } finally {
            h.disconnect();
        }
    }

    static String sha(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f)) {
            MessageDigest m = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[16384];
            for (int k; (k = in.read(buf)) > 0; ) m.update(buf, 0, k);
            StringBuilder s = new StringBuilder();
            for (byte b : m.digest()) s.append(String.format("%02x", b & 0xFF));
            return s.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
