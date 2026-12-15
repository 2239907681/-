package com.diy.keymapper;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/** 網頁燒錄器的固件庫（chenhaoyue.top/flasher/firmware/manifest.json）：讀清單、下載並核對 SHA-256，存在快取。 */
final class Firmware {
    static final String BASE = Repo.BASE;

    final String id, name, version, description, path, sha256;
    final int size, offset;

    private Firmware(JSONObject f, JSONObject part) {
        id = f.optString("id");
        name = f.optString("name");
        version = f.optString("version");
        description = f.optString("description");
        path = part.optString("path");
        sha256 = part.optString("sha256").toLowerCase();
        size = part.optInt("size");
        offset = Integer.decode(part.optString("offset", "0x0"));
    }

    /** 測試版 APK 內建的 S3-B 完整固件（build.sh 的 TEST_FW_B 放進去的），不用先傳到伺服器就能給別人試。正式版沒有，回傳 null。 */
    static Firmware bundled(Context c) {
        byte[] d;
        try { d = asset(c); } catch (IOException e) { return null; }
        if (d.length < 0x10100) return null;
        int n = 0;
        while (n < 32 && d[0x10030 + n] != 0) n++;         // esp_app_desc_t 在映像的 0x20，版本字串在它的第 16 byte
        return new Firmware(new String(d, 0x10030, n) + "（內建測試版）", d.length, sha(d));
    }

    private static byte[] asset(Context c) throws IOException {
        try (InputStream in = c.getAssets().open(ASSET)) {   // InputStream.readAllBytes 要 Android 13 以上
            ByteArrayOutputStream o = new ByteArrayOutputStream(1 << 20);
            byte[] buf = new byte[16384];
            for (int n; (n = in.read(buf)) > 0; ) o.write(buf, 0, n);
            return o.toByteArray();
        }
    }

    private static final String ASSET = "test_b.bin";

    private Firmware(String version, int size, String sha256) {
        id = "esp32-b-test"; name = "S3-B 測試固件"; description = ""; path = null;
        this.version = version; this.size = size; this.sha256 = sha256;
        offset = 0;
    }

    /** S3-B（esp32-b…）或 S3-A（esp32-a…）。 */
    boolean forBoard(boolean b) { return id.startsWith(b ? "esp32-b" : "esp32-a"); }

    /** 清單裡給 ESP32-S3、只有一個檔案的固件，同一個檔案只留第一個（單板、雙板分頁的 B 是同一個）。 */
    static List<Firmware> list() throws IOException {
        JSONObject m;
        try { m = new JSONObject(new String(get(BASE + "manifest.json", null, 0), "UTF-8")); }
        catch (org.json.JSONException e) { throw new IOException("固件清單格式不對"); }
        List<Firmware> out = new ArrayList<>();
        JSONArray fw = m.optJSONArray("firmwares");
        for (int i = 0; fw != null && i < fw.length(); i++) {
            JSONObject f = fw.optJSONObject(i);
            JSONArray builds = f == null ? null : f.optJSONArray("builds");
            for (int k = 0; builds != null && k < builds.length(); k++) {
                JSONObject b = builds.optJSONObject(k);
                JSONArray parts = b == null ? null : b.optJSONArray("parts");
                if (!"ESP32-S3".equals(b == null ? null : b.optString("chipFamily")) || parts == null || parts.length() != 1) continue;
                JSONObject part = parts.optJSONObject(0);
                if (part == null) continue;
                Firmware x = new Firmware(f, part);
                boolean dup = false;
                for (Firmware y : out) dup |= y.sha256.equals(x.sha256);
                if (!dup && !x.path.isEmpty()) out.add(x);
            }
        }
        return out;
    }

    interface Progress { void set(long done, long total); }

    /** 下載（或從快取拿）並核對大小和 SHA-256。 */
    byte[] fetch(Context c, Progress p) throws IOException {
        if (path == null) {
            byte[] d = asset(c);
            if (!sha(d).equals(sha256)) throw new IOException("內建的固件損壞，請重新安裝 APP");
            p.set(d.length, d.length);
            return d;
        }
        File cache = new File(c.getCacheDir(), "fw-" + sha256 + ".bin");
        if (cache.isFile()) {
            byte[] d = Files.readAllBytes(cache.toPath());
            if (sha(d).equals(sha256)) { p.set(d.length, d.length); return d; }
            cache.delete();
        }
        byte[] d = get(BASE + path, p, size);
        if (size > 0 && d.length != size) throw new IOException("下載的檔案大小不對，請再試一次");
        if (!sha(d).equals(sha256)) throw new IOException("下載的檔案校驗不符，請再試一次");
        for (File old : c.getCacheDir().listFiles((dir, n) -> n.startsWith("fw-"))) old.delete();
        try (FileOutputStream o = new FileOutputStream(cache)) { o.write(d); }
        return d;
    }

    /** expect = 應該有多大，0 = 不知道（讀清單，最多 4 MB）。伺服器給得太多就中止。 */
    static byte[] get(String url, Progress p, int expect) throws IOException {
        HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
        h.setConnectTimeout(10000);
        h.setReadTimeout(15000);
        h.setUseCaches(false);
        h.setRequestProperty("User-Agent", "CHY-keymapper");   // 預設會帶手機型號
        try {
            int code = h.getResponseCode();
            if (code != 200) throw new IOException("伺服器回應 " + code);
            long total = h.getContentLengthLong() > 0 ? h.getContentLengthLong() : expect;
            ByteArrayOutputStream o = new ByteArrayOutputStream(total > 0 ? (int) total : 1 << 16);
            byte[] buf = new byte[16384];
            try (InputStream in = h.getInputStream()) {
                for (int n; (n = in.read(buf)) > 0; ) {
                    o.write(buf, 0, n);
                    if (o.size() > (expect > 0 ? expect : 4 << 20)) throw new IOException("下載的檔案大小不對，請再試一次");
                    if (p != null) p.set(o.size(), total);
                }
            }
            return o.toByteArray();
        } finally {
            h.disconnect();
        }
    }

    static String sha(byte[] d) {
        try {
            StringBuilder s = new StringBuilder();
            for (byte b : MessageDigest.getInstance("SHA-256").digest(d)) s.append(String.format("%02x", b & 0xFF));
            return s.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
