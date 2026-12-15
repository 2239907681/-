package com.diy.keymapper;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.*;
import android.os.Handler;
import android.os.Looper;
import java.nio.ByteBuffer;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeoutException;

/** 與 S3-B 的 USB 通道，協議見 touch-side/main/applink.h。回呼都在主執行緒。 */
final class UsbLink {
    static final int VID = 0x303A, PID = 0x4010;
    /** S3-B 在 iPhone 模式時的 PID（沒有給 APP 的通道）。APP 看到它就送廠商請求把板子切回 Android，板子會重新開機。 */
    static final int PID_IOS = 0x4015, REQ_SET_MODE = 0x4D, REQ_DOWNLOAD = 0x44;
    static final int SET_PROFILE = 1, GET_PROFILE = 2, SET_EDIT = 3, PING = 4, SET_ROTATION = 5, CURSOR_ENABLE = 6, CURSOR_RATE = 7, SET_HAND = 8, GET_HAND = 9,
            SET_PANEL = 10, PROBE = 11;
    private static final String PERMISSION = "com.diy.keymapper.USB_PERMISSION";

    interface Listener {
        default void onCursor(int flags, int x, int y) {}
        default void onStatus() {}
        default void onKey(int code, boolean down) {}
        default void onProfileResult(int result) {}
        default void onHandResult(int result) {}
    }

    private static UsbLink instance;
    private final Context ctx;
    private final UsbManager usb;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService writer = Executors.newSingleThreadExecutor();
    private final java.util.concurrent.CopyOnWriteArrayList<Listener> listeners = new java.util.concurrent.CopyOnWriteArrayList<>();
    private volatile Session session;
    private boolean asking;
    private long lastReply, lastSwitch;
    private boolean switchFailed;                        // 這次插著的 iPhone 模式板子不支援切換（舊版韌體），拔掉前不再試
    int flags, diag;                                     // diag：沒偵測到鍵鼠的原因（kmlink.h 的 KMLINK_D_*），舊固件為 0
    int proto = -1;                                      // S3-B 的協議版本（PING 回覆），-1 = 還不知道；2 起有輪盤手勢，3 起能配合外接顯示器
    int fw = -1;                                         // 板子的固件版本（年月日＋當天第幾版），-1 = 還不知道，0 = 舊固件，不會回報
    long handId = -1;                                    // S3-B 上的手勢模型 id，0 = 沒有，-1 = 還不知道
    private boolean handSynced;                          // 這次連線已經自動補送過手勢
    private byte[] handPending;
    private int rev = -1, lastWriter;                    // S3-B 的鍵位版本（每寫入一次加一）、最後是誰寫的：1 APP、2 網頁
    private byte[] board, pending;                       // S3-B 上的鍵位（null = 還不知道）、正在寫入的鍵位

    private static final class Session {
        UsbDevice device;
        UsbDeviceConnection conn;
        UsbInterface itf;
        UsbEndpoint in, out;
        volatile boolean closed;
    }

    static synchronized UsbLink get(Context c) {
        if (instance == null) instance = new UsbLink(c.getApplicationContext());
        return instance;
    }

    private UsbLink(Context c) {
        ctx = c;
        usb = (UsbManager) c.getSystemService(Context.USB_SERVICE);
        IntentFilter f = new IntentFilter(PERMISSION);
        f.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        f.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        ctx.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context x, Intent i) {
                seen = null;
                if (PERMISSION.equals(i.getAction())) {
                    asking = false;
                    if (i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) connect(false);
                } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(i.getAction())) {
                    if (findIos() == null) switchFailed = false;
                    if (session != null && !session.device.equals(find())) close();
                } else connect(false);
            }
        }, f);
    }

    void add(Listener l) { listeners.add(l); }
    void remove(Listener l) { listeners.remove(l); }
    boolean connected() { return session != null; }
    boolean replying() { return session != null && android.os.SystemClock.elapsedRealtime() - lastReply < 3500; }

    /** 裝置清單要跨行程問系統，畫面每秒會查好幾次：記住 0.9 秒，插拔時作廢。 */
    private volatile java.util.Collection<UsbDevice> seen;
    private long seenAt;
    private java.util.Collection<UsbDevice> devices() {
        long now = android.os.SystemClock.elapsedRealtime();
        java.util.Collection<UsbDevice> v = seen;
        if (v == null || now - seenAt > 900) { seen = v = usb.getDeviceList().values(); seenAt = now; }
        return v;
    }

    static int candidate(UsbDevice d) {
        int mode = UsbPairs.mode(d.getVendorId(), d.getProductId());
        if (mode < 0 || (d.getVendorId()==VID && (d.getProductId()==PID || d.getProductId()==PID_IOS))) return mode;
        // 同 VID/PID 可能還有一般觸控螢幕。取得權限前先篩名稱與介面，連線後再核對 0x4E。
        String name = d.getProductName();
        if (!"Input Bridge".equals(name) && (name == null || !name.matches("HYA[0-9A-F]{4}"))) return -1;
        // 跨列重複的 PID 以介面配置初判，askId 再查 CHYB 回覆。
        if (mode == 3) mode = d.getInterfaceCount() == 2 ? 0 : 1;
        if (d.getInterfaceCount() != (mode == 0 ? 2 : 1) ||
                d.getInterface(0).getInterfaceClass() != UsbConstants.USB_CLASS_HID) return -1;
        if (mode == 0 && d.getInterface(1).getInterfaceClass() != UsbConstants.USB_CLASS_VENDOR_SPEC) return -1;
        return mode;
    }

    boolean isLinkedInput(int vid, int pid) {
        Session s = session;
        return s != null && !s.closed && s.device.getVendorId() == vid && s.device.getProductId() == pid;
    }

    private UsbDevice find() {
        for (UsbDevice d : devices()) if (candidate(d) == 0) return d;
        return null;
    }

    // 只供狀態列顯示，認板及燒錄仍使用原有判斷。
    String productLabel() {
        UsbDevice d = find();
        String label = d == null ? null : d.getProductName();
        return label != null && label.matches("HYA[0-9A-F]{4}") ? label : "";
    }

    boolean present() { return find() != null; }

    private UsbDevice findIos() {
        for (UsbDevice d : devices()) if (candidate(d) == 1) return d;
        return null;
    }

    /** 板子在 iPhone 模式：要權限（askPermission 時），有權限就送「切回 Android」。同一次插入 8 秒內只送一次。 */
    private void switchToAndroid(UsbDevice d, boolean askPermission) {
        if (Flash.get(ctx).state == Flash.RUNNING) return;   // 正在燒錄這塊板，別讓它重開
        if (!usb.hasPermission(d)) {
            if (askPermission) ask(d);
            return;
        }
        long now = android.os.SystemClock.elapsedRealtime();
        if (switchFailed || now - lastSwitch < 8000) return;
        lastSwitch = now;
        UsbDeviceConnection c = usb.openDevice(d);
        if (c == null) return;
        if (!isLegacyP4(d) && askId(c, d) == null) { c.close(); switchFailed = true; return; }
        int r = c.controlTransfer(UsbConstants.USB_DIR_OUT | UsbConstants.USB_TYPE_VENDOR, REQ_SET_MODE, 0, 0, null, 0, 1000);
        c.close();
        switchFailed = r < 0;
        String msg = r >= 0 ? "S3-B 原本是 iPhone 模式，已自動切回 Android 模式，板子重新開機中…"
                            : "S3-B 是 iPhone 模式，但韌體太舊不能自動切換：請在板子的網頁「手機系統」選 Android，或更新 S3-B 韌體";
        main.post(() -> android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_LONG).show());
    }

    /** 讓 S3-B 重開進 ROM 下載模式（APP 燒錄用）。1 = 板子收到了，-1 = 板子拒絕（舊韌體），0 = 打不開。 */
    int requestDownload(UsbDevice d, String expected) {
        Session s = session;
        boolean own = s == null || s.closed || !d.equals(s.device);
        UsbDeviceConnection c = own ? usb.openDevice(d) : s.conn;
        if (c == null) return 0;
        if (expected == null || !expected.equals(askId(c,d))) { if (own) c.close(); return 0; }
        int r = c.controlTransfer(UsbConstants.USB_DIR_OUT | UsbConstants.USB_TYPE_VENDOR, REQ_DOWNLOAD, 0, 0, null, 0, 1000);
        if (own) c.close();
        return r >= 0 ? 1 : -1;
    }

    private static String serial(UsbDevice d) {
        try { return d.getSerialNumber(); } catch (SecurityException e) { return null; }
    }

    private static boolean isLegacyP4(UsbDevice d) {
        return false;
    }

    // 優先唯讀確認板型和模式。只對原始配對、原始產品名、MAC 序號的舊板保留相容路徑。
    private static String askId(UsbDeviceConnection c, UsbDevice target) {
        byte[] data = new byte[BoardId.LEN];
        int n = c.controlTransfer(UsbConstants.USB_DIR_IN | UsbConstants.USB_TYPE_VENDOR, BoardId.REQ, 0, 0, data, data.length, 300);
        String macId = BoardId.of(serial(target));
        if (n < 0 && target.getVendorId() == VID && (target.getProductId()==PID || target.getProductId()==PID_IOS)
                && "Input Bridge".equals(target.getProductName())) return macId;
        String id = BoardId.parse(data,n);
        if (id == null || data[7] != candidate(target) || (macId != null && !id.equals(macId))) return null;
        return id;
    }

    String boardId(UsbDevice d) {
        Session s = session;
        boolean own = s == null || s.closed || !d.equals(s.device);
        UsbDeviceConnection c = own ? usb.openDevice(d) : s.conn;
        if (c == null) return null;
        try { return askId(c,d); } finally { if (own) c.close(); }
    }

    private void ask(UsbDevice d) {
        if (asking) return;
        asking = true;
        Intent i = new Intent(PERMISSION).setPackage(ctx.getPackageName());
        int fl = android.os.Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
        usb.requestPermission(d, PendingIntent.getBroadcast(ctx, 0, i, fl));
    }

    void connect(boolean askPermission) {
        if (session != null) return;
        if (askPermission) seen = null;              // 使用者剛打開 APP 或剛插上：要最新的
        UsbDevice d = find();
        if (d == null) {
            UsbDevice ios = findIos();
            if (ios != null) switchToAndroid(ios, askPermission);
            return;
        }
        if (!usb.hasPermission(d)) {
            if (askPermission) ask(d);
            return;
        }
        Session s = new Session();
        for (int i = 0; i < d.getInterfaceCount(); i++)
            if (d.getInterface(i).getInterfaceClass() == UsbConstants.USB_CLASS_VENDOR_SPEC) s.itf = d.getInterface(i);
        if (s.itf == null) return;
        for (int i = 0; i < s.itf.getEndpointCount(); i++) {
            UsbEndpoint e = s.itf.getEndpoint(i);
            if (e.getDirection() == UsbConstants.USB_DIR_IN) s.in = e; else s.out = e;
        }
        if (s.in == null || s.out == null || checking) return;
        s.device = d;
        checking = true;
        writer.execute(() -> {
            String result = null;
            try {
                s.conn = usb.openDevice(d);
                if (s.conn != null) result = isLegacyP4(d) ? "P4" : askId(s.conn,d);
            } catch (SecurityException ignored) { }
            final String id = result;
            main.post(() -> finishConnect(s, id));
        });
    }

    private boolean checking;
    private void finishConnect(Session s, String id) {
        checking = false;
        if (s.conn == null) return;
        if (id == null || session != null || !s.device.equals(find()) ||
                Flash.get(ctx).state == Flash.RUNNING || !s.conn.claimInterface(s.itf, true)) {
            s.conn.close();
            return;
        }
        session = s;
        if (!"P4".equals(id)) Flash.rememberId(ctx, id);
        new Thread(() -> readLoop(s), "usb-read").start();
        send(PING);
        send(GET_PROFILE);
        status();
    }

    private void close() {
        Session s = session;
        session = null;
        flags = diag = 0;
        rev = -1; lastWriter = 0;
        proto = -1; fw = -1; handId = -1; handSynced = false; handPending = null;
        board = pending = null;
        if (s != null) s.closed = true;             // 讀取執行緒負責釋放
        status();
    }

    private void status() { main.post(() -> { for (Listener l : listeners) l.onStatus(); }); }

    /** 每秒呼叫一次：保持連線，還不知道板上鍵位時再問一次。 */
    void poll() {
        connect(false);
        send(PING);
        if (session != null && board == null) send(GET_PROFILE);
    }

    void sendProfile(Profile p) {
        pending = p.toBytes();
        send(SET_PROFILE, pending);
    }

    boolean handSupported() { return proto >= 2; }
    boolean panelSupported() { return proto >= 3; }
    /** 每次重新連上都不同的物件，沒連線時是 null。 */
    Object sessionId() { return session; }

    /** 寫入輪盤手勢；null = 清除（板子改回內建的輪盤動作）。 */
    void sendHand(Hand h) {
        handPending = h != null ? h.toBytes() : new byte[]{'H', 'D', 2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0};
        send(SET_HAND, handPending);
    }

    /** S3-B 上的軌跡是在網頁錄的（或在網頁改過推出時間）。 */
    boolean handFromWeb() { return handId > 0 && Hand.fromWeb(handId); }

    /** S3-B 上的手勢和這份相同。 */
    boolean handOnBoard(Hand h) { return h != null ? handId == (h.id & 0xFFFFFFFFL) : handId == 0; }

    boolean boardKnown() { return session != null && board != null; }
    boolean onBoard(Profile p) { return boardKnown() && java.util.Arrays.equals(board, p.toBytes()); }
    /** S3-B 上的鍵位是網頁寫的，而且和這份不同：可以讀回，也可以用手機的蓋過去。 */
    boolean webChanged(Profile p) { return lastWriter == 2 && boardKnown() && !onBoard(p); }
    byte[] board() { return board; }

    void send(int cmd, byte... data) {
        Session s = session;
        if (s == null) return;
        byte[] f = new byte[5 + data.length];
        f[0] = (byte) 0xAB; f[1] = (byte) 0xCD; f[2] = (byte) cmd;
        f[3] = (byte) data.length; f[4] = (byte) (data.length >> 8);
        System.arraycopy(data, 0, f, 5, data.length);
        writer.execute(() -> {
            for (int off = 0; off < f.length && !s.closed; ) {
                int n = s.conn.bulkTransfer(s.out, f, off, Math.min(64, f.length - off), 500);
                if (n <= 0) return;                 // 沒有回覆時由介面提示使用者重試
                off += n;
            }
        });
    }

    private void readLoop(Session s) {
        UsbRequest req = new UsbRequest();
        boolean ok = req.initialize(s.conn, s.in);
        ByteBuffer buf = ByteBuffer.allocate(64);
        byte[] f = new byte[5 + 1024];
        int n = 0;
        boolean queued = false;
        while (ok && !s.closed) {
            if (!queued) { buf.clear(); if (!req.queue(buf)) break; queued = true; }
            try {
                if (s.conn.requestWait(500) == null) break;
            } catch (TimeoutException e) {
                continue;                            // 請求仍在佇列中，不會丟資料
            }
            queued = false;
            buf.flip();
            while (buf.hasRemaining()) {
                byte b = buf.get();
                if (n == 0 && b != (byte) 0xAB) continue;
                if (n == 1 && b != (byte) 0xCD) { n = 0; continue; }
                f[n++] = b;
                if (n < 5) continue;
                int len = (f[3] & 0xFF) | (f[4] & 0xFF) << 8;
                if (len > 1024) { n = 0; continue; }
                if (n < 5 + len) continue;
                byte[] d = java.util.Arrays.copyOfRange(f, 5, n);
                int cmd = f[2] & 0xFF;
                n = 0;
                main.post(() -> handle(s, cmd, d));
            }
        }
        s.closed = true;
        if (queued) req.cancel();
        req.close();
        writer.execute(() -> { s.conn.releaseInterface(s.itf); s.conn.close(); });   // 等正在進行的寫入結束
        main.post(() -> { if (session == s) close(); });
    }

    private void handle(Session s, int cmd, byte[] d) {
        if (session != s) return;
        lastReply = android.os.SystemClock.elapsedRealtime();
        if (cmd == 0x84 && d.length >= 2) {
            flags = d[1] & 0xFF;
            proto = d[0] & 0xFF;
            diag = d.length >= 9 ? d[8] & 0xFF : 0;
            fw = d.length >= 8 ? (d[4] & 255) | (d[5] & 255) << 8 | (d[6] & 255) << 16 | (d[7] & 255) << 24 : 0;
            if (proto >= 2 && handId < 0) send(GET_HAND);
            if (d.length >= 4) {                        // 舊韌體只回兩個 byte
                lastWriter = d[3] & 0xFF;
                int r = d[2] & 0xFF;
                if (r != rev) { rev = r; if (pending == null) send(GET_PROFILE); }   // 別人（網頁）寫過，重新讀取
            }
            for (Listener l : listeners) l.onStatus();
        }
        else if (cmd == 0x81 && d.length >= 1) {
            if (d[0] != 0 && pending != null) board = pending;
            pending = null;
            for (Listener l : listeners) l.onProfileResult(d[0]);
            for (Listener l : listeners) l.onStatus();
        }
        else if (cmd == 0x82) { board = d; for (Listener l : listeners) l.onStatus(); }
        else if (cmd == 0x89 && d.length >= 5) {
            handId = (d[0] & 255) | (d[1] & 255) << 8 | (d[2] & 255) << 16 | (long) (d[3] & 255) << 24;
            Hand mine = Store.loadHand(ctx);
            // 板子上不是 APP 存的那份（換了板子、重燒固件）：自動補送一次。網頁錄的不蓋掉，要改用 APP 的由使用者在「軌跡」頁點
            if (mine != null && !handOnBoard(mine) && !handSynced && !handFromWeb()) { handSynced = true; sendHand(mine); }
            for (Listener l : listeners) l.onStatus();
        }
        else if (cmd == 0x88 && d.length >= 1) {
            if (d[0] != 0 && handPending != null) {
                Hand h = Hand.fromBytes(handPending);
                handId = h == null ? -1 : h.strokes.isEmpty() ? 0 : h.id & 0xFFFFFFFFL;
            }
            handPending = null;
            for (Listener l : listeners) l.onHandResult(d[0]);
            for (Listener l : listeners) l.onStatus();
        }
        else if (cmd == 0x91 && d.length == 5) {
            int x = (d[1] & 255) | ((d[2] & 255) << 8);
            int y = (d[3] & 255) | ((d[4] & 255) << 8);
            for (Listener l : listeners) l.onCursor(d[0], x, y);
        }
        else if (cmd == 0x90 && d.length >= 2) for (Listener l : listeners) l.onKey(d[0] & 0xFF, d[1] != 0);
    }

    /** 訊號鏈從手機端數起通了幾段：1 = S3-B，2 = S3-A，3 = 鍵盤或鼠標。 */
    int links() { return !replying() ? 0 : (flags & 1) == 0 ? 1 : (flags & 6) == 0 ? 2 : 3; }

    // 鍵盤和鼠標都沒偵測到時說什麼，順序同 kmlink.h 的 KMLINK_D_*，和網頁 CHY.html 的 WHY 一起改。第一個句號前是標題
    private static final String[] WHY = {
        "兩塊板正常，沒偵測到鍵盤和鼠標。鍵盤燈不亮：檢查供電和轉接頭。燈亮：先插好鍵鼠，再把 S3-A 斷電重插。更新 S3-A 固件後，這裡會說出具體原因。",
        "S3-A 沒有偵測到任何設備。鍵盤燈不亮就是沒有電，檢查擴展塢的充電器和 S3-A 的供電。燈亮就換一個轉接頭或線。",
        "正在識別鍵鼠。請等幾秒。",
        "鍵鼠識別失敗，正在自動重試。一直不行就換一個轉接頭或線，或先只插一個有線鍵盤。",
        "只偵測到 Hub，沒有認到鍵鼠。把鍵鼠插緊，三模鍵鼠撥到有線，帶供電口的擴展塢要插充電器。",
        "插上的設備不是鍵盤或鼠標。三模鍵鼠要撥到有線，或換一套鍵鼠試試。",
        "插的設備太多，S3-A 接不下。換成簡單的 USB 2.0 Hub，只接鍵盤和鼠標。",
        "鍵鼠耗電太大，S3-A 已限流。拔掉多餘的設備，或用帶電源的 Hub。",
    };

    /** 現在的狀況，以及斷線時該做什麼。 */
    String describe() {
        if (!present()) return "找不到 S3-B。檢查 USB 線，並打開手機的 OTG。";
        if (!connected()) return "找到 S3-B，等待 USB 授權。請在彈出的視窗按允許。";
        if (!replying()) return "S3-B 沒有回應。重新插拔 USB 線。";
        if ((flags & 1) == 0) return "S3-B 正常，收不到 S3-A。檢查 S3-A 的供電和兩板連線。";
        if ((flags & 6) == 0) return WHY[diag < WHY.length ? diag : 0];
        String mode = (flags & 8) != 0 ? "編輯中" : (flags & 16) != 0 ? "遊戲模式" : "普通鼠標模式";
        return ((flags & 2) == 0 ? "沒偵測到鍵盤，鼠標正常" : (flags & 4) == 0 ? "沒偵測到鼠標，鍵盤正常" : "全部連線正常") + "・" + mode
                + ((flags & 6) == 6 ? "" : diag == 6 ? "。設備太多，S3-A 接不下。換成簡單的 USB 2.0 Hub，只接鍵盤和鼠標。" : diag == 3 ? "。另一個設備插上了但識別失敗，把它拔掉重插，或換一個 Hub。" : "");
    }
}
