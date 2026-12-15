package com.diy.keymapper;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * APP 燒錄：從伺服器拿固件，經 USB 寫進板子。整個 APP 只有一份（轉螢幕、重建頁面時工作照跑）。
 *
 *   S3-B：手機平常就接著 S3-B 的 USB 口 → 送廠商請求讓它重開進 ROM 下載模式（USB-Serial-JTAG，303A:1001）→ 同一條線燒
 *   S3-A：手機接 S3-A 的 COM 口（CH343，CDC 串口）→ DTR／RTS 自動進下載模式 → 115200 燒（S3-A 的 USB 口會對外輸出 5V，不能接手機）
 *   已經在下載模式的板子（按住 BOOT 開機）也直接燒
 */
final class Flash {
    static final int IDLE = 0, RUNNING = 1, DONE = 2, FAILED = 3;
    static final String[] STEPS = {"下載", "連接", "擦除", "寫入", "校驗", "重開"};
    static final int S_DOWNLOAD = 0, S_CONNECT = 1, S_ERASE = 2, S_WRITE = 3, S_VERIFY = 4, S_RESET = 5;
    private static final float[] WEIGHT = {.10f, .05f, .12f, .63f, .08f, .02f};
    private static final String PERMISSION = "com.diy.keymapper.FLASH_PERMISSION";
    private static final String PREFS = "flash";

    interface Listener { void changed(); }

    private static Flash instance;
    private final Context ctx;
    private final UsbManager usb;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final java.util.concurrent.CopyOnWriteArrayList<Listener> listeners = new java.util.concurrent.CopyOnWriteArrayList<>();

    // 給畫面讀（主執行緒）
    volatile int state = IDLE, step;
    volatile float fraction;                            // 目前這一步完成多少（0..1）
    volatile boolean indeterminate;                     // 不知道進度（ROM 擦除時）
    volatile String title = "", detail = "";
    volatile boolean targetB = true;
    volatile int mode = EspRom.AUTO;                    // 自動／更新／全量
    List<Firmware> firmwares;
    String listError;
    private boolean loading;
    private long lastPost;

    static synchronized Flash get(Context c) {
        if (instance == null) instance = new Flash(c.getApplicationContext());
        return instance;
    }

    private Flash(Context c) {
        ctx = c;
        usb = (UsbManager) c.getSystemService(Context.USB_SERVICE);
    }

    void add(Listener l) { listeners.add(l); }
    void remove(Listener l) { listeners.remove(l); }

    private void post(boolean force) {
        long now = SystemClock.uptimeMillis();
        if (!force && now - lastPost < 33) return;      // 進度最多每秒 30 次
        lastPost = now;
        main.post(() -> { for (Listener l : listeners) l.changed(); });
    }

    /** 整體進度 0..1（各步驟按預估時間加權）。 */
    float overall() {
        if (state == DONE) return 1;
        float t = 0;
        for (int i = 0; i < step && i < WEIGHT.length; i++) t += WEIGHT[i];
        return t + WEIGHT[Math.min(step, WEIGHT.length - 1)] * Math.max(0, Math.min(1, fraction));
    }

    private Firmware test;                               // 測試版 APK 內建的 S3-B 固件，優先用它
    private boolean testRead;

    Firmware firmware(boolean b) {
        if (!testRead) { testRead = true; test = Firmware.bundled(ctx); }
        if (b && test != null) return test;
        if (firmwares != null) for (Firmware f : firmwares) if (f.forBoard(b)) return f;
        return null;
    }

    /** 讀伺服器的固件清單（已經有就不再讀，除非 force）。 */
    void loadList(boolean force) {
        if (loading || (firmwares != null && !force)) return;
        loading = true;
        listError = null;
        new Thread(() -> {
            try { List<Firmware> l = Firmware.list(); main.post(() -> { firmwares = l; loading = false; post(true); }); }
            catch (IOException e) { String m = e.getMessage(); main.post(() -> { listError = m; loading = false; post(true); }); }
        }, "fw-list").start();
    }

    boolean loading() { return loading; }

    // ------------------------------------------------------------ 手機上接著什麼

    static final int NONE = 0, BOARD_B = 1, BOARD_B_IOS = 2, ROM = 3, SERIAL = 4;

    /** 目前接著的裝置（燒錄頁的狀態卡片用）。 */
    int attached() {
        int best = NONE;
        for (UsbDevice d : usb.getDeviceList().values()) {
            if (UsbSerial.isEspRom(d)) return ROM;
            if (UsbLink.candidate(d) == 0) best = BOARD_B;
            else if (UsbLink.candidate(d) == 1 && best != BOARD_B) best = BOARD_B_IOS;
            else if (best == NONE && UsbSerial.isSerial(d)) best = SERIAL;
        }
        return best;
    }

    private UsbDevice find(int kind) {
        for (UsbDevice d : usb.getDeviceList().values()) {
            boolean rom = UsbSerial.isEspRom(d);
            if (kind == ROM && rom) return d;
            if (kind == SERIAL && !rom && UsbLink.candidate(d) < 0 && d.getVendorId() != UsbLink.VID && UsbSerial.isSerial(d)) return d;
            if (kind == BOARD_B && UsbLink.candidate(d) >= 0) return d;
        }
        return null;
    }

    /** 記住的 S3-B（APP 連過的 S3-B 的 MAC），用來認出接在 COM 口上的是哪塊板。 */
    static void rememberB(Context c, String mac) {
        if (BoardId.of(mac) == null) return;               // 不是 MAC：序號設成每次更換的板子，見 rememberId
        android.content.SharedPreferences p = c.getSharedPreferences(PREFS, 0);
        java.util.Set<String> s = new java.util.HashSet<>(p.getStringSet("b", java.util.Collections.emptySet()));
        if (s.add(mac.toUpperCase())) p.edit().putStringSet("b", s).apply();
    }

    /** 序號每次插電都換的 S3-B：記板號（{@link BoardId}）。同一塊只有一筆，不會越積越多。 */
    static void rememberId(Context c, String id) {
        if (id == null) return;
        android.content.SharedPreferences p = c.getSharedPreferences(PREFS, 0);
        java.util.Set<String> s = new java.util.HashSet<>(p.getStringSet("bid", java.util.Collections.emptySet()));
        if (s.add(id)) p.edit().putStringSet("bid", s).apply();
    }

    private boolean knownB(String mac) {
        android.content.SharedPreferences p = ctx.getSharedPreferences(PREFS, 0);
        return p.getStringSet("b", java.util.Collections.emptySet()).contains(mac) || p.getStringSet("bid", java.util.Collections.emptySet()).contains(String.valueOf(BoardId.of(mac)));
    }

    // ------------------------------------------------------------ 燒錄

    void reset() {
        if (state == RUNNING) return;
        state = IDLE;
        post(true);
    }

    void start(Firmware fw, boolean b, int how) {
        if (state == RUNNING) return;
        targetB = b;
        mode = how;
        state = RUNNING;
        set(S_DOWNLOAD, 0, "正在下載韌體", fw.name + " · " + fw.version);
        new Thread(() -> run(fw), "flash").start();
    }

    private void set(int s, float f, String t, String d) {
        step = s;
        fraction = f;
        indeterminate = false;
        if (t != null) title = t;
        if (d != null) detail = d;
        post(true);
    }

    private void progress(float f, String d) {
        fraction = f;
        if (d != null) detail = d;
        post(false);
    }

    private static String kb(long n) { return n >= 1 << 20 ? String.format("%.1f MB", n / 1048576f) : (n / 1024) + " KB"; }

    private void run(Firmware fw) {
        UsbSerial port = null;
        boolean native_ = false;
        try {
            byte[] img = fw.fetch(ctx, (d, t) -> progress(t > 0 ? (float) d / t : 0, kb(d) + (t > 0 ? " / " + kb(t) : "")));
            if (fw.offset == 0 && (img.length < 16 || (img[0] & 0xFF) != 0xE9 || img[12] != EspRom.CHIP_S3))
                throw new IOException("這個固件不是給 ESP32-S3 的");

            set(S_CONNECT, 0, "正在連接板子", "");
            int targets = 0;
            for (UsbDevice d : usb.getDeviceList().values())
                if (UsbSerial.isEspRom(d) || UsbLink.candidate(d) >= 0) targets++;
            if (targetB && targets > 1) throw new IOException("偵測到多個目標，請只接要更新的 B 板");
            UsbDevice dev = find(ROM);
            boolean viaRequest = false;
            String want = null;                              // 送進下載模式的那塊板的板號，等下核對連到的是不是它
            if (dev == null && targetB && find(BOARD_B) != null) {
                UsbDevice b = find(BOARD_B);
                progress(.2f, "讓 S3-B 重新開機進入下載模式");
                if (!permit(b)) throw new IOException("沒有得到 USB 權限");
                want = UsbLink.get(ctx).boardId(b);
                if (want == null) throw new IOException("無法核對 B 板，請檢查連線或使用 COM 口");
                int r = UsbLink.get(ctx).requestDownload(b, want);
                if (r == 0) throw new IOException("未能確認原來的 B 板，已停止更新");
                if (r < 0) throw new IOException("這塊 S3-B 的韌體太舊，還不能從 APP 進入燒錄。這次請改用 COM 口：手機接 S3-B 的 COM 口再燒一次，之後就能直接用 USB 口燒。");
                dev = waitFor(ROM, 8000);
                if (dev == null) throw new IOException("S3-B 沒有進入下載模式。拔掉重插後再試一次");
                viaRequest = true;
            }
            if (dev == null) dev = find(SERIAL);
            if (dev == null) throw new IOException(targetB
                    ? "沒有找到 S3-B。手機接 S3-B 平常接手機的 USB 口，或接 S3-B 的 COM 口"
                    : "沒有找到 S3-A。手機要接 S3-A 的 COM 口（不要接 S3-A 的 USB 口）");
            native_ = UsbSerial.isEspRom(dev);
            progress(.4f, native_ ? "USB 下載模式" : "COM 口，正在進入下載模式");
            if (!permit(dev)) throw new IOException("沒有得到 USB 權限");
            port = UsbSerial.open(usb, dev);
            EspRom rom = new EspRom(port);
            boolean synced;
            if (native_) {
                synced = rom.sync(20);
            } else {
                port.baud(115200);
                synced = false;
                for (int i = 0; i < 4 && !synced; i++) {
                    rom.resetIntoBootloader();
                    EspRom.sleep(150);
                    synced = rom.sync(6);
                }
            }
            if (!synced) throw new IOException(native_ ? "板子沒有回應。拔掉重插後再試一次"
                    : "板子沒有進入下載模式。按住板子的 BOOT 鍵，再按一下 RST（或 EN），放開 BOOT 後再試一次");
            progress(.7f, "已連上");
            int chip = rom.chipId();
            if (chip >= 0 && chip != EspRom.CHIP_S3) throw new IOException("這塊板子不是 ESP32-S3");
            String mac = rom.mac();
            if (want != null && !want.equals(BoardId.of(mac))) {
                reboot(rom, native_);
                throw new IOException("連到的不是剛才那塊 S3-B，板子沒有被改動。只接一塊板子再試一次");
            }
            boolean isB = viaRequest || knownB(mac);
            if (viaRequest) rememberB(ctx, mac);
            if (isB && !targetB) {
                reboot(rom, native_);
                throw new IOException("接著的是 S3-B（" + pretty(mac) + "），不能燒 S3-A 的韌體。板子沒有被改動");
            }
            if (native_) rom.disableWatchdogs();
            rom.attachFlash(16 << 20);
            progress(1, (isB ? "S3-B · " : "") + pretty(mac));

            progress(.85f, "檢查板上的韌體");
            int app = EspRom.appOffset(img);
            if (mode != EspRom.FULL && app > 0 && fw.offset == 0 && rom.boardIs(app, targetB ? "input_side" : "touch_side")) {   // 板上是另一塊板的韌體
                reboot(rom, native_);
                throw new IOException("接著的板子上是 " + (targetB ? "S3-A" : "S3-B") + " 的韌體，和選的「" + (targetB ? "S3-B" : "S3-A")
                        + "」不同，板子沒有被改動。選錯板子的話請改選；確定要把這塊改成" + (targetB ? "S3-B" : "S3-A") + "，方式選「全量」再燒一次。");
            }
            EspRom.Plan plan = rom.plan(img, fw.offset, mode);
            if (plan.same) {
                set(S_RESET, 0, "正在重新開機", plan.why);
                reboot(rom, native_);
                finish(DONE, "已經是最新版本", "板上已經是 " + fw.version + "，沒有改動");
                return;
            }
            String how = plan.full ? "（全量）" : "（更新）";
            progress(1, plan.why);
            List<EspRom.Region> regions = plan.regions;
            long total = 0, done = 0;
            for (EspRom.Region r : regions) total += r.data.length;
            final long all = total;
            for (EspRom.Region r : regions) {
                long before = done;
                rom.write(r, before, all, (stage, d, t) -> {
                    if (stage == EspRom.STAGE_ERASE) {
                        if (step != S_ERASE) set(S_ERASE, 0, "正在擦除" + how, plan.why);
                        indeterminate = true;
                        post(true);
                    } else {
                        if (step != S_WRITE) set(S_WRITE, 0, "正在寫入" + how, null);
                        progress((float) d / t, kb(d) + " / " + kb(t));
                    }
                });
                done += r.data.length;
            }
            set(S_VERIFY, 0, "正在校驗", "核對板上內容和固件一致");
            for (int i = 0; i < regions.size(); i++) {
                rom.verify(regions.get(i));
                progress((i + 1f) / regions.size(), null);
            }
            set(S_RESET, 0, "正在重新開機", "");
            reboot(rom, native_);
            String note = plan.full ? (plan.fresh && mode != EspRom.FULL ? "第一次燒錄，全量寫入" : "全量寫入，鍵位和設定已清空")
                    : "只更新了程式（" + kb(total) + "），鍵位和設定保留";
            finish(DONE, "燒錄完成", fw.version + " · " + note);
        } catch (IOException | RuntimeException e) {
            String m = e.getMessage();
            finish(FAILED, "燒錄沒有完成", m == null ? e.toString() : m);
        } finally {
            if (port != null) port.close();
        }
    }

    private void reboot(EspRom rom, boolean native_) {
        if (native_) rom.watchdogReset();
        else try { rom.rtsReset(); } catch (IOException ignored) { }
    }

    private void finish(int s, String t, String d) {
        main.post(() -> {
            state = s;
            if (s == DONE) { step = S_RESET; fraction = 1; }
            indeterminate = false;
            title = t;
            detail = d;
            post(true);
        });
    }

    private static String pretty(String mac) { return mac.replaceAll("(..)(?!$)", "$1:").toLowerCase(); }

    private UsbDevice waitFor(int kind, long ms) {
        long end = SystemClock.uptimeMillis() + ms;
        while (SystemClock.uptimeMillis() < end) {
            UsbDevice d = find(kind);
            if (d != null) return d;
            EspRom.sleep(150);
        }
        return null;
    }

    /** 要 USB 權限並等使用者回應（最多一分鐘）。 */
    private boolean permit(UsbDevice d) {
        if (usb.hasPermission(d)) return true;
        String old = detail;
        progress(fraction, "請在彈出的視窗按「允許」");
        CountDownLatch done = new CountDownLatch(1);
        boolean[] ok = {false};
        BroadcastReceiver r = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                ok[0] = i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                done.countDown();
            }
        };
        ctx.registerReceiver(r, new IntentFilter(PERMISSION));
        try {
            int fl = android.os.Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
            usb.requestPermission(d, PendingIntent.getBroadcast(ctx, 1, new Intent(PERMISSION).setPackage(ctx.getPackageName()), fl));
            done.await(60, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        } finally {
            ctx.unregisterReceiver(r);
        }
        progress(fraction, old);
        return ok[0] || usb.hasPermission(d);
    }
}
