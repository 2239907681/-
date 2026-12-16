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
 * 下载更新档：断了从断掉的地方接著下，自动重试；下到一半关掉 APP，下次也接著下。内容对不对由呼叫的人核对 SHA-256。
 * 不用 Android 的类别，tests/update_test.py 在电脑上测它。
 */
final class Fetch {
    interface Progress { void set(long done, long total); }

    static int pause = 1000;                             // 第一次重试前等多久，之后加倍
    private static final int TRIES = 4;                  // 连续几次一点都没下到就放弃

    private Fetch() {}

    /** 下载到 part，下满 size 才算完成。伺服器给的比 size 多就中止，不会一直写。 */
    static void file(String url, File part, long size, Progress p) throws IOException {
        for (int fails = 0; ; ) {
            long had = part.length();
            if (had > size) { part.delete(); had = 0; }
            if (had == size) return;
            IOException why;
            try {
                once(url, part, had, size, p);
                if (part.length() == size) return;
                why = new IOException("下载中断");
            } catch (Refused e) { throw e; }
            catch (IOException e) { why = e; }
            fails = part.length() > had ? 0 : fails + 1;
            if (fails >= TRIES) throw why;
            try { Thread.sleep((long) pause << Math.max(0, fails - 1)); } catch (InterruptedException e) { throw why; }
        }
    }

    /** 再试也没用的错误。 */
    private static final class Refused extends IOException { Refused(String s) { super(s); } }

    private static void once(String url, File part, long had, long size, Progress p) throws IOException {
        HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
        h.setConnectTimeout(10000);
        h.setReadTimeout(15000);
        h.setUseCaches(false);
        h.setRequestProperty("User-Agent", "CHY-keymapper");   // 预设会带手机型号
        h.setRequestProperty("Accept-Encoding", "identity");
        if (had > 0) h.setRequestProperty("Range", "bytes=" + had + "-");
        try {
            int code = h.getResponseCode();
            String range = h.getHeaderField("Content-Range");
            if (code == 206 && (range == null || !range.startsWith("bytes " + had + "-")) || code == 416) { part.delete(); throw new IOException("下载中断"); }
            if (code >= 400 && code < 500 && code != 408 && code != 429) throw new Refused("伺服器上找不到更新档（" + code + "）");
            if (code != 200 && code != 206) throw new IOException("伺服器回应 " + code);
            long n = code == 206 ? had : 0;                // 不支援续传的伺服器会从头给
            try (InputStream in = h.getInputStream(); FileOutputStream o = new FileOutputStream(part, code == 206)) {
                byte[] buf = new byte[16384];
                for (int k; (k = in.read(buf)) > 0; ) {
                    if ((n += k) > size) { o.close(); part.delete(); throw new Refused("更新档的大小不对，请稍后再试"); }
                    o.write(buf, 0, k);
                    if (p != null) p.set(n, size);
                }
            }
        } catch (FileNotFoundException e) {              // 开不了档案（空间不足、资料夹被清掉）
            throw new Refused("手机存不下更新档，请清出一点空间再试");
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
