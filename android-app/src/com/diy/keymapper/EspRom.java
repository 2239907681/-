package com.diy.keymapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.Deflater;

/**
 * ESP32-S3 ROM 下載模式的燒錄協議（esptool 的 ROM 路徑，不上傳 stub）：SLIP 封包、同步、壓縮寫入、MD5 校驗、重新開機。
 * 只依賴 {@link Port}，不碰 Android API，電腦上也能測（tests/java）。
 * 常數照 esptool 5.x 的 loader.py、targets/esp32s3.py。
 */
final class EspRom {
    interface Port {
        void write(byte[] b) throws IOException;
        /** 讀到的 byte 數；逾時回傳 0。 */
        int read(byte[] b, int timeoutMs) throws IOException;
        /** USB 串口的 DTR／RTS（開發板的自動下載電路用）；USB-Serial-JTAG 不要呼叫。 */
        void lines(boolean dtr, boolean rts) throws IOException;
    }

    interface Progress { void set(int stage, long done, long total); }

    static final int STAGE_ERASE = 0, STAGE_WRITE = 1, STAGE_VERIFY = 2;

    static final class Fail extends IOException { Fail(String s) { super(s); } }

    private static final int SYNC = 0x08, WRITE_REG = 0x09, READ_REG = 0x0A, SPI_SET_PARAMS = 0x0B, SPI_ATTACH = 0x0D,
            DEFL_BEGIN = 0x10, DEFL_DATA = 0x11, SPI_FLASH_MD5 = 0x13, SECURITY_INFO = 0x14;
    static final int BLOCK = 0x400;                     // ROM 的 FLASH_WRITE_SIZE
    private static final int RTC = 0x60008000, WDT_CONFIG0 = RTC + 0x98, WDT_CONFIG1 = RTC + 0x9C, WDT_PROTECT = RTC + 0xB0,
            SWD_CONF = RTC + 0xB4, SWD_PROTECT = RTC + 0xB8, OPTION1 = 0x6000812C, MAC_EFUSE = 0x60007044;
    private static final int WDT_KEY = 0x50D83AA1, SWD_KEY = 0x8F1D312A;
    static final int CHIP_S3 = 9;

    private final Port port;
    private final byte[] rx = new byte[4096];
    private int rxLen, rxPos;
    private final ByteArrayOutputStream frame = new ByteArrayOutputStream();
    private boolean inFrame, escape;

    EspRom(Port port) { this.port = port; }

    // ------------------------------------------------------------ SLIP

    private void send(int op, byte[] data, int chk) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream(data.length + 20);
        o.write(0xC0);
        byte[] head = {0, (byte) op, (byte) data.length, (byte) (data.length >> 8), (byte) chk, (byte) (chk >> 8), (byte) (chk >> 16), (byte) (chk >> 24)};
        slip(o, head);
        slip(o, data);
        o.write(0xC0);
        port.write(o.toByteArray());
    }

    private static void slip(ByteArrayOutputStream o, byte[] d) {
        for (byte x : d) {
            if (x == (byte) 0xC0) { o.write(0xDB); o.write(0xDC); }
            else if (x == (byte) 0xDB) { o.write(0xDB); o.write(0xDD); }
            else o.write(x);
        }
    }

    /** 下一個完整的 SLIP 封包；逾時回傳 null。 */
    private byte[] readFrame(long deadline) throws IOException {
        while (true) {
            while (rxPos < rxLen) {
                int b = rx[rxPos++] & 0xFF;
                if (!inFrame) {
                    if (b == 0xC0) { inFrame = true; frame.reset(); }
                    continue;
                }
                if (escape) {
                    escape = false;
                    frame.write(b == 0xDC ? 0xC0 : b == 0xDD ? 0xDB : b);
                } else if (b == 0xDB) {
                    escape = true;
                } else if (b == 0xC0) {
                    if (frame.size() == 0) continue;     // 兩個封包之間的 C0 C0
                    inFrame = false;
                    return frame.toByteArray();
                } else frame.write(b);
            }
            long left = deadline - System.currentTimeMillis();
            if (left <= 0) return null;
            rxLen = port.read(rx, (int) Math.min(left, 100));
            rxPos = 0;
        }
    }

    private void flushInput() throws IOException {
        rxLen = rxPos = 0;
        inFrame = escape = false;
        while (port.read(rx, 20) > 0) { }
    }

    /** 送出並等同一個命令的回覆；回傳 [val(4) + data]。 */
    private byte[] command(int op, byte[] data, int chk, int timeoutMs) throws IOException {
        send(op, data, chk);
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (true) {
            byte[] p = readFrame(deadline);
            if (p == null) throw new Fail(String.format("板子沒有回應（命令 0x%02X）", op));
            if (p.length < 8 || p[0] != 1 || (p[1] & 0xFF) != op) continue;
            byte[] r = new byte[p.length - 4];            // 去掉方向、命令、長度，留下 val 和資料
            System.arraycopy(p, 4, r, 0, r.length);
            return r;
        }
    }

    /** 檢查狀態位元組（資料的 respLen 之後兩個 byte），回傳 val 和前 respLen 個資料。 */
    private byte[] check(int op, byte[] data, int chk, int respLen, int timeoutMs) throws IOException {
        byte[] r = command(op, data, chk, timeoutMs);
        int s = 4 + respLen;
        if (r.length < s + 2) throw new Fail(String.format("回覆太短（命令 0x%02X）", op));
        if (r[s] != 0) throw new Fail(String.format("板子回報錯誤 0x%02X（命令 0x%02X）", r[s + 1] & 0xFF, op));
        return r;
    }

    private static int u32(byte[] b, int at) { return (b[at] & 0xFF) | (b[at + 1] & 0xFF) << 8 | (b[at + 2] & 0xFF) << 16 | (b[at + 3] & 0xFF) << 24; }

    private static byte[] pack(int... v) {
        byte[] b = new byte[v.length * 4];
        for (int i = 0; i < v.length; i++) { b[4 * i] = (byte) v[i]; b[4 * i + 1] = (byte) (v[i] >> 8); b[4 * i + 2] = (byte) (v[i] >> 16); b[4 * i + 3] = (byte) (v[i] >> 24); }
        return b;
    }

    // ------------------------------------------------------------ 連線

    /** 開發板的自動下載電路：EN 拉低，再在 IO0 拉低時放開 EN（esptool 的 ClassicReset）。 */
    void resetIntoBootloader() throws IOException {
        port.lines(false, true);
        sleep(100);
        port.lines(true, false);
        sleep(50);
        port.lines(false, false);
    }

    /** 同步：ROM 每次回 8 個回覆，多的丟掉。 */
    boolean sync(int tries) throws IOException {
        byte[] d = new byte[36];
        d[0] = 7; d[1] = 7; d[2] = 0x12; d[3] = 0x20;
        for (int i = 4; i < 36; i++) d[i] = 0x55;
        flushInput();
        for (int i = 0; i < tries; i++) {
            try {
                command(SYNC, d, 0, 120);
                long end = System.currentTimeMillis() + 120;
                while (readFrame(end) != null) { }
                return true;
            } catch (Fail e) {
                // 再試一次
            }
        }
        return false;
    }

    int readReg(int addr) throws IOException { return u32(check(READ_REG, pack(addr), 0, 0, 3000), 0); }

    void writeReg(int addr, int value, int mask) throws IOException { check(WRITE_REG, pack(addr, value, mask, 0), 0, 0, 3000); }

    /** 晶片型號（ESP32-S3 = 9）；ROM 不支援時回傳 -1。 */
    int chipId() {
        try {
            byte[] r = check(SECURITY_INFO, new byte[0], 0, 20, 3000);
            return u32(r, 4 + 12);
        } catch (IOException e) {
            return -1;
        }
    }

    /** 出廠 MAC，十二位大寫十六進位（和 S3-B USB 序號同一個格式）。 */
    String mac() throws IOException {
        int m0 = readReg(MAC_EFUSE), m1 = readReg(MAC_EFUSE + 4);
        return String.format("%02X%02X%02X%02X%02X%02X", (m1 >> 8) & 0xFF, m1 & 0xFF, (m0 >> 24) & 0xFF, (m0 >> 16) & 0xFF, (m0 >> 8) & 0xFF, m0 & 0xFF);
    }

    /** USB-Serial-JTAG 下載時 RTC 看門狗不會被 ROM 餵，燒到一半會重開：關掉 RTC WDT，超級看門狗改自動餵。 */
    void disableWatchdogs() throws IOException {
        writeReg(WDT_PROTECT, WDT_KEY, 0xFFFFFFFF);
        writeReg(WDT_CONFIG0, 0, 0xFFFFFFFF);
        writeReg(WDT_PROTECT, 0, 0xFFFFFFFF);
        writeReg(SWD_PROTECT, SWD_KEY, 0xFFFFFFFF);
        writeReg(SWD_CONF, readReg(SWD_CONF) | 0x80000000, 0xFFFFFFFF);
        writeReg(SWD_PROTECT, 0, 0xFFFFFFFF);
    }

    void attachFlash(int totalSize) throws IOException {
        check(SPI_ATTACH, new byte[8], 0, 0, 3000);
        check(SPI_SET_PARAMS, pack(0, totalSize, 64 * 1024, 4096, 256, 0xFFFF), 0, 0, 3000);
    }

    // ------------------------------------------------------------ 寫入

    static final class Region {
        final int offset;
        final byte[] data;
        Region(int offset, byte[] data) { this.offset = offset; this.data = data; }
    }

    /**
     * 要寫的區段。keepData = true 時跳過映像裡分區表標成資料分區（NVS、phy_init 等）的範圍，板上的鍵位和設定會留著。
     * 映像要從 0x0 開始（含分區表）才看得懂；看不懂就整片寫。
     */
    static List<Region> regions(byte[] image, int offset, boolean keepData) {
        List<Region> out = new ArrayList<>();
        List<int[]> skip = new ArrayList<>();
        if (keepData && offset == 0 && image.length > 0x9000) {
            for (int at = 0x8000; at + 32 <= 0x8C00; at += 32) {
                if ((image[at] & 0xFF) != 0xAA || (image[at + 1] & 0xFF) != 0x50) break;
                if (image[at + 2] == 1) skip.add(new int[]{u32(image, at + 4), u32(image, at + 4) + u32(image, at + 8)});
            }
        }
        skip.sort((a, b) -> Integer.compare(a[0], b[0]));
        int pos = 0;
        for (int[] s : skip) {
            int a = Math.max(pos, Math.min(s[0], image.length)), b = Math.min(s[1], image.length);
            if (a > pos) out.add(new Region(offset + pos, java.util.Arrays.copyOfRange(image, pos, a)));
            pos = Math.max(pos, b);
        }
        if (pos < image.length) out.add(new Region(offset + pos, java.util.Arrays.copyOfRange(image, pos, image.length)));
        return out;
    }

    static byte[] deflate(byte[] d) {
        Deflater z = new Deflater(9);
        z.setInput(d);
        z.finish();
        ByteArrayOutputStream o = new ByteArrayOutputStream(d.length / 2);
        byte[] buf = new byte[16384];
        while (!z.finished()) o.write(buf, 0, z.deflate(buf));
        z.end();
        return o.toByteArray();
    }

    /** 寫一段（壓縮傳送，ROM 開始時先擦除）。 */
    void write(Region r, long before, long all, Progress p) throws IOException {
        byte[] z = deflate(r.data);
        int blocks = (z.length + BLOCK - 1) / BLOCK;
        int erase = (r.data.length + BLOCK - 1) / BLOCK * BLOCK;
        p.set(STAGE_ERASE, before, all);
        int eraseMs = Math.max(5000, (int) (40000L * erase / (1 << 20)) + 3000);   // esptool：每 MB 40 秒
        check(DEFL_BEGIN, pack(erase, blocks, BLOCK, r.offset, 0), 0, 0, eraseMs);
        for (int i = 0; i < blocks; i++) {
            int n = Math.min(BLOCK, z.length - i * BLOCK);
            byte[] d = new byte[16 + n];
            System.arraycopy(pack(n, i, 0, 0), 0, d, 0, 16);
            System.arraycopy(z, i * BLOCK, d, 16, n);
            int chk = 0xEF;
            for (int k = 16; k < d.length; k++) chk ^= d[k] & 0xFF;
            for (int attempt = 0; ; attempt++) {
                try { check(DEFL_DATA, d, chk, 0, 8000); break; }
                catch (Fail e) { if (attempt >= 2) throw e; }
            }
            p.set(STAGE_WRITE, before + (long) r.data.length * (i + 1) / blocks, all);
        }
    }

    /** 板上 flash 一段的 MD5（ROM 算，十六進位小寫）。ROM 沒有讀 flash 的命令，比對板上內容都靠這個。 */
    String md5(int offset, int size) throws IOException {
        int ms = Math.max(5000, (int) (8000L * size / (1 << 20)) + 3000);
        byte[] res = check(SPI_FLASH_MD5, pack(offset, size, 0, 0), 0, 32, ms);
        return new String(res, 4, 32, java.nio.charset.StandardCharsets.US_ASCII).toLowerCase();
    }

    static String md5(byte[] d, int from, int len) {
        try {
            MessageDigest m = MessageDigest.getInstance("MD5");
            m.update(d, from, len);
            StringBuilder s = new StringBuilder();
            for (byte b : m.digest()) s.append(String.format("%02x", b & 0xFF));
            return s.toString();
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    /** 板上這一段的 MD5 要和檔案一樣。 */
    void verify(Region r) throws IOException {
        if (!md5(r.data, 0, r.data.length).equals(md5(r.offset, r.data.length)))
            throw new Fail(String.format("校驗不符：0x%X 開始的 %d KB 寫入後內容不對", r.offset, r.data.length / 1024));
    }

    // ------------------------------------------------------------ 第一次燒還是更新

    static final int AUTO = 0, UPDATE = 1, FULL = 2;

    /** 燒錄計畫：要寫哪些段、是不是全量、為什麼。 */
    static final class Plan {
        List<Region> regions;
        boolean full;                                   // 全量：整片重寫，板上的鍵位和設定清空
        boolean fresh;                                  // 板上沒有這套韌體（空板、別的韌體、分區表不同）
        boolean same;                                   // 更新時沒有任何一段需要寫（板上已經是這個版本）
        String why = "";
    }

    /** 板上 app 分區的程式描述裡，專案名稱是不是 project（touch_side = S3-B、input_side = S3-A）。 */
    boolean boardIs(int app, String project) throws IOException {
        byte[] want = new byte[32];
        byte[] p = project.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        System.arraycopy(p, 0, want, 0, Math.min(31, p.length));
        return md5(app + 0x50, 32).equals(md5(want, 0, 32));
    }

    /** 映像裡第一個程式分區（type 0）的位置；看不懂分區表回傳 -1。 */
    static int appOffset(byte[] img) {
        for (int at = 0x8000; at + 32 <= 0x8C00 && at + 32 <= img.length; at += 32) {
            if ((img[at] & 0xFF) != 0xAA || (img[at + 1] & 0xFF) != 0x50) break;
            if (img[at + 2] == 0) return u32(img, at + 4);
        }
        return -1;
    }

    /**
     * 比對板上的內容決定怎麼燒（要先 attachFlash）：
     *   分區表（0x8000 那一格）一樣、程式描述裡的專案名稱一樣 → 板上已經有這套韌體，可以更新：
     *   只寫 MD5 不同的段（通常只有程式），跳過資料分區（鍵位、設定）；
     *   否則是第一次燒（空板、別的韌體、版面不同）→ 全量。
     * mode = UPDATE 但板上不是這套韌體時也改成全量（版面不同時留著舊資料反而危險）。
     */
    Plan plan(byte[] img, int offset, int mode) throws IOException {
        Plan p = new Plan();
        int app = offset == 0 ? appOffset(img) : -1;
        int desc = app + 0x20, name = desc + 0x30;      // esp_app_desc_t：magic、安全版本、保留、版本號 32 byte，再來是專案名稱 32 byte
        boolean layout = app > 0 && img.length >= name + 32 && u32(img, desc) == 0xABCD5432;
        boolean ours = false;
        if (layout) {
            boolean table = md5(0x8000, 0x1000).equals(md5(img, 0x8000, 0x1000));
            ours = table && md5(name, 32).equals(md5(img, name, 32));
        }
        p.fresh = !ours;
        if (mode == FULL || !ours) {
            p.full = true;
            p.regions = regions(img, offset, false);
            p.why = mode == FULL ? "全量寫入，鍵位和設定會清空"
                    : !layout ? "看不懂這個固件的分區，全量寫入"
                    : mode == UPDATE ? "板上不是這套韌體（或分區不同），改用全量寫入"
                    : "第一次燒這套韌體，全量寫入";
            return p;
        }
        p.regions = new ArrayList<>();
        for (Region r : regions(img, offset, true))
            if (!md5(r.data, 0, r.data.length).equals(md5(r.offset, r.data.length))) p.regions.add(r);
        p.same = p.regions.isEmpty();
        p.why = p.same ? "板上已經是這個版本" : "板上已有這套韌體，只更新有變動的部分，鍵位和設定保留";
        return p;
    }

    /** 燒完重新開機：清掉「強制下載開機」，再用 RTC 看門狗重置（USB-Serial-JTAG 不能靠 RTS）。最後幾個命令可能收不到回覆。 */
    void watchdogReset() {
        try {
            writeReg(OPTION1, 0, 1);
            writeReg(WDT_PROTECT, WDT_KEY, 0xFFFFFFFF);
            writeReg(WDT_CONFIG1, 2000, 0xFFFFFFFF);
            writeReg(WDT_CONFIG0, (1 << 31) | (5 << 28) | (1 << 8) | 2, 0xFFFFFFFF);
            writeReg(WDT_PROTECT, 0, 0xFFFFFFFF);
        } catch (IOException ignored) {
        }
    }

    /** USB 串口（COM 口）的硬重置：RTS 拉低 EN。 */
    void rtsReset() throws IOException {
        port.lines(false, true);
        sleep(120);
        port.lines(false, false);
    }

    static void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); } }
}
