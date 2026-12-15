package com.diy.keymapper;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.List;

/**
 * 在電腦上用 APP 的燒錄核心（EspRom）燒板子，驗證協議：
 *   selftest                         只測區段切分（不用板子）
 *   <tty> <固件> <usb|uart> [auto|update|full]    板子要已經在下載模式（uart：先用 esptool --after no_reset 讓它停在 ROM）
 * tty 要先 stty -f <tty> 115200 raw。DTR／RTS 在這裡不能控制，最後用看門狗重開。
 */
public class FlashTty {
    static final class Tty implements EspRom.Port {
        final RandomAccessFile f;
        final FileInputStream in;
        Tty(String path) throws IOException { f = new RandomAccessFile(path, "rw"); in = new FileInputStream(f.getFD()); }
        @Override public void write(byte[] b) throws IOException { f.write(b); }
        @Override public int read(byte[] b, int timeoutMs) throws IOException {
            long end = System.currentTimeMillis() + timeoutMs;
            while (in.available() == 0) {
                if (System.currentTimeMillis() >= end) return 0;
                try { Thread.sleep(1); } catch (InterruptedException e) { return 0; }
            }
            return in.read(b, 0, Math.min(b.length, in.available()));
        }
        @Override public void lines(boolean dtr, boolean rts) { throw new UnsupportedOperationException(); }
    }

    static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what); System.out.println("  ✓ " + what); }

    public static void main(String[] a) throws Exception {
        if (a[0].equals("selftest")) {
            byte[] img = Files.readAllBytes(Paths.get(a[1]));
            List<EspRom.Region> keep = EspRom.regions(img, 0, true), full = EspRom.regions(img, 0, false);
            check(full.size() == 1 && full.get(0).data.length == img.length, "完整燒錄是一整段");
            check(keep.size() == 2 && keep.get(0).offset == 0 && keep.get(0).data.length == 0x9000
                    && keep.get(1).offset == 0x10000 && keep.get(1).data.length == img.length - 0x10000, "保留鍵位：跳過 NVS 和 phy_init（0x9000–0x10000）");
            check(EspRom.regions(img, 0x10000, true).size() == 1, "不是從 0x0 開始的映像不切");
            byte[] z = EspRom.deflate(img);
            java.util.zip.Inflater inf = new java.util.zip.Inflater();
            inf.setInput(z);
            byte[] back = new byte[img.length];
            int n = inf.inflate(back);
            check(n == img.length && java.util.Arrays.equals(back, img), "zlib 壓縮可還原（" + z.length / 1024 + " KB）");
            System.out.println("燒錄核心自測通過");
            return;
        }
        byte[] img = Files.readAllBytes(Paths.get(a[1]));
        boolean usb = a[2].equals("usb");
        int mode = a.length < 4 ? EspRom.AUTO : a[3].equals("full") ? EspRom.FULL : a[3].equals("update") ? EspRom.UPDATE : EspRom.AUTO;
        EspRom rom = new EspRom(new Tty(a[0]));
        long t0 = System.currentTimeMillis();
        check(rom.sync(20), "同步");
        int chip = rom.chipId();
        check(chip == EspRom.CHIP_S3, "晶片是 ESP32-S3（" + chip + "）");
        System.out.println("  MAC " + rom.mac());
        if (usb) rom.disableWatchdogs();
        rom.attachFlash(16 << 20);
        int app = EspRom.appOffset(img);
        System.out.println("  板上是 touch_side：" + rom.boardIs(app, "touch_side") + "，input_side：" + rom.boardIs(app, "input_side"));
        EspRom.Plan plan = rom.plan(img, 0, mode);
        System.out.println("  計畫：" + plan.why + "（" + (plan.full ? "全量" : "更新") + "，" + plan.regions.size() + " 段）");
        List<EspRom.Region> regions = plan.regions;
        long total = 0, done = 0;
        for (EspRom.Region r : regions) total += r.data.length;
        int[] last = {-1};
        for (EspRom.Region r : regions) {
            rom.write(r, done, total, (s, d, t) -> {
                int pct = (int) (100 * d / t);
                if (pct / 10 != last[0]) { last[0] = pct / 10; System.out.println("  " + (s == 0 ? "擦除" : "寫入") + " " + pct + "%"); }
            });
            done += r.data.length;
        }
        for (EspRom.Region r : regions) rom.verify(r);
        check(true, "MD5 校驗 " + regions.size() + " 段");
        System.out.printf("  用時 %.1f 秒%n", (System.currentTimeMillis() - t0) / 1000.0);
        rom.watchdogReset();
        System.out.println("已重新開機");
    }
}
