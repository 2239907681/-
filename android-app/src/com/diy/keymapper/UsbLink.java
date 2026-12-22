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

/** 与 S3-B 的 USB 通道，协议见 touch-side/main/applink.h。回呼都在主执行绪。 */
final class UsbLink {
    static final int VID = 0x303A, PID = 0x4010;
    /** S3-B 在 iPhone 模式时的 PID（没有给 APP 的通道）。APP 看到它就送厂商请求把板子切回 Android，板子会重新开机。 */
    static final int PID_IOS = 0x4015, REQ_SET_MODE = 0x4D, REQ_DOWNLOAD = 0x44;
    static final int SET_PROFILE = 1, GET_PROFILE = 2, SET_EDIT = 3, PING = 4, SET_ROTATION = 5, CURSOR_ENABLE = 6, CURSOR_RATE = 7, SET_HAND = 8, GET_HAND = 9,
            SET_PANEL = 10, PROBE = 11, SET_JOY_CFG = 0x10, GET_JOY_CFG = 0x11;
    private static final String PERMISSION = "com.diy.keymapper.USB_PERMISSION";

    interface Listener {
        default void onCursor(int flags, int x, int y) {}
        default void onStatus() {}
        default void onKey(int code, boolean down) {}
        default void onProfileResult(int result) {}
        default void onHandResult(int result) {}
        default void onJoyCfg(byte[] data) {}
        default void onJoyResult(int result) {}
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
    private boolean switchFailed;                        // 这次插著的 iPhone 模式板子不支援切换（旧版韧体），拔掉前不再试
    int flags, diag;                                     // diag：没侦测到键鼠的原因（kmlink.h 的 KMLINK_D_*），旧固件为 0
    int proto = -1;                                      // S3-B 的协议版本（PING 回复），-1 = 还不知道；2 起有轮盘手势，3 起能配合外接显示器
    int fw = -1;                                         // 板子的固件版本（年月日＋当天第几版），-1 = 还不知道，0 = 旧固件，不会回报
    long handId = -1;                                    // S3-B 上的手势模型 id，0 = 没有，-1 = 还不知道
    private boolean handSynced;                          // 这次连线已经自动补送过手势
    private byte[] handPending;
    private int rev = -1, lastWriter;                    // S3-B 的键位版本（每写入一次加一）、最后是谁写的：1 APP、2 网页
    private byte[] board, pending;                       // S3-B 上的键位（null = 还不知道）、正在写入的键位
    private int joyRev = -1;                             // 板上的轮盘曲线参数版本
    private byte[] boardJoy, joyPending;                 // 板上的 10 字节轮盘曲线参数与正在写入的参数
    private boolean joySynced;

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

    /** 装置清单要跨行程问系统，画面每秒会查好几次：记住 0.9 秒，插拔时作废。 */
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
        // 同 VID/PID 可能还有一般触控萤幕。取得权限前先筛名称与介面，连线后再核对 0x4E。
        String name = d.getProductName();
        if (!"Input Bridge".equals(name) && (name == null || !name.matches("HYA[0-9A-F]{4}"))) return -1;
        // 跨列重复的 PID 以介面配置初判，askId 再查 CHYB 回复。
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

    // 只供状态列显示，认板及烧录仍使用原有判断。
    String productLabel() {
        UsbDevice d = find();
        String label = d == null ? null : d.getProductName();
        return label != null && label.matches("HYA[0-9A-F]{4}") ? label : "";
    }

    boolean present() { return find() != null; }
    String name() { return "S3-B"; }

    private UsbDevice findIos() {
        for (UsbDevice d : devices()) if (candidate(d) == 1) return d;
        return null;
    }

    /** 板子在 iPhone 模式：要权限（askPermission 时），有权限就送「切回 Android」。同一次插入 8 秒内只送一次。 */
    private void switchToAndroid(UsbDevice d, boolean askPermission) {
        if (Flash.get(ctx).state == Flash.RUNNING) return;   // 正在烧录这块板，别让它重开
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
        String msg = r >= 0 ? "S3-B 原本是 iPhone 模式，已自动切回 Android 模式，板子重新开机中…"
                            : "S3-B 是 iPhone 模式，但韧体太旧不能自动切换：请在板子的网页「手机系统」选 Android，或更新 S3-B 韧体";
        main.post(() -> android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_LONG).show());
    }

    /** 让 S3-B 重开进 ROM 下载模式（APP 烧录用）。1 = 板子收到了，-1 = 板子拒绝（旧韧体），0 = 打不开。 */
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

    // 优先唯读确认板型和模式。只对原始配对、原始产品名、MAC 序号的旧板保留相容路径。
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
        if (askPermission) seen = null;              // 使用者刚打开 APP 或刚插上：要最新的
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
        joyRev = -1; boardJoy = joyPending = null; joySynced = false;
        board = pending = null;
        if (s != null) s.closed = true;             // 读取执行绪负责释放
        status();
    }

    private void status() { main.post(() -> { for (Listener l : listeners) l.onStatus(); }); }

    /** 每秒呼叫一次：保持连线，还不知道板上键位时再问一次。 */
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
    boolean joySupported() { return fw >= JoyConfig.MIN_FW; }
    boolean joyKnown() { return session != null && boardJoy != null; }
    boolean joyOnBoard(JoyConfig c) { return joyKnown() && java.util.Arrays.equals(boardJoy, c.toBytes()); }
    void sendJoyCfg(JoyConfig c) {
        joyPending = c.toBytes();
        send(SET_JOY_CFG, joyPending);
    }
    /** 每次重新连上都不同的物件，没连线时是 null。 */
    Object sessionId() { return session; }

    /** 写入轮盘手势；null = 清除（板子改回内建的轮盘动作）。 */
    void sendHand(Hand h) {
        handPending = h != null ? h.toBytes() : new byte[]{'H', 'D', 2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0};
        send(SET_HAND, handPending);
    }

    /** S3-B 上的轨迹是在网页录的（或在网页改过推出时间）。 */
    boolean handFromWeb() { return handId > 0 && Hand.fromWeb(handId); }

    /** S3-B 上的手势和这份相同。 */
    boolean handOnBoard(Hand h) { return h != null ? handId == (h.id & 0xFFFFFFFFL) : handId == 0; }

    boolean boardKnown() { return session != null && board != null; }
    boolean onBoard(Profile p) { return boardKnown() && java.util.Arrays.equals(board, p.toBytes()); }
    /** S3-B 上的键位是网页写的，而且和这份不同：可以读回，也可以用手机的盖过去。 */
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
                if (n <= 0) return;                 // 没有回复时由介面提示使用者重试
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
                continue;                            // 请求仍在伫列中，不会丢资料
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
        writer.execute(() -> { s.conn.releaseInterface(s.itf); s.conn.close(); });   // 等正在进行的写入结束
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
            if (d.length >= 4) {                        // 旧韧体只回两个 byte
                lastWriter = d[3] & 0xFF;
                int r = d[2] & 0xFF;
                if (r != rev) { rev = r; if (pending == null) send(GET_PROFILE); }   // 别人（网页）写过，重新读取
            }
            if (joySupported()) {
                int jr = d.length >= 10 ? (d[9] & 0xFF) : 0;
                if (jr != joyRev || boardJoy == null) {
                    joyRev = jr;
                    if (joyPending == null) {
                        if (!joySynced && JoyConfig.isDirty(ctx)) { joySynced = true; sendJoyCfg(JoyConfig.load(ctx)); }
                        else send(GET_JOY_CFG);
                    }
                }
            }
            for (Listener l : listeners) l.onStatus();
        }
        else if (cmd == 0x92 && d.length >= 1) {
            if (d[0] != 0 && joyPending != null) {
                boardJoy = joyPending;
                JoyConfig.clearDirty(ctx);
            }
            joyPending = null;
            for (Listener l : listeners) l.onJoyResult(d[0]);
            for (Listener l : listeners) l.onStatus();
        }
        else if (cmd == 0x93 && d.length >= JoyConfig.WIRE_LEN) {
            boardJoy = java.util.Arrays.copyOf(d, JoyConfig.WIRE_LEN);
            if (!JoyConfig.isDirty(ctx)) {
                JoyConfig c = JoyConfig.load(ctx);
                if (c.applyBytes(boardJoy)) {
                    c.save(ctx, false);
                    for (Listener l : listeners) l.onJoyCfg(boardJoy);
                }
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
            // 板子上不是 APP 存的那份（换了板子、重烧固件）：自动补送一次。网页录的不盖掉，要改用 APP 的由使用者在「轨迹」页点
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

    /** 讯号链从手机端数起通了几段：1 = S3-B，2 = S3-A，3 = 键盘或鼠标。 */
    int links() { return !replying() ? 0 : (flags & 1) == 0 ? 1 : (flags & 6) == 0 ? 2 : 3; }

    // 键盘和鼠标都没侦测到时说什么，顺序同 kmlink.h 的 KMLINK_D_*，和网页 CHY.html 的 WHY 一起改。第一个句号前是标题
    private static final String[] WHY = {
        "两块板正常，没侦测到键盘和鼠标。键盘灯不亮：检查供电和转接头。灯亮：先插好键鼠，再把 S3-A 断电重插。更新 S3-A 固件后，这里会说出具体原因。",
        "S3-A 没有侦测到任何设备。键盘灯不亮就是没有电，检查扩展坞的充电器和 S3-A 的供电。灯亮就换一个转接头或线。",
        "正在识别键鼠。请等几秒。",
        "键鼠识别失败，正在自动重试。一直不行就换一个转接头或线，或先只插一个有线键盘。",
        "只侦测到 Hub，没有认到键鼠。把键鼠插紧，三模键鼠拨到有线，带供电口的扩展坞要插充电器。",
        "插上的设备不是键盘或鼠标。三模键鼠要拨到有线，或换一套键鼠试试。",
        "插的设备太多，S3-A 接不下。换成简单的 USB 2.0 Hub，只接键盘和鼠标。",
        "键鼠耗电太大，S3-A 已限流。拔掉多余的设备，或用带电源的 Hub。",
    };

    /** 现在的状况，以及断线时该做什么。 */
    String describe() {
        if (!present()) return "找不到 S3-B。检查 USB 线，并打开手机的 OTG。";
        if (!connected()) return "找到 S3-B，等待 USB 授权。请在弹出的视窗按允许。";
        if (!replying()) return "S3-B 没有回应。重新插拔 USB 线。";
        if ((flags & 1) == 0) return "S3-B 正常，收不到 S3-A。检查 S3-A 的供电和两板连线。";
        if ((flags & 6) == 0) return WHY[diag < WHY.length ? diag : 0];
        String mode = (flags & 8) != 0 ? "编辑中" : (flags & 16) != 0 ? "游戏模式" : "普通鼠标模式";
        return ((flags & 2) == 0 ? "没侦测到键盘，鼠标正常" : (flags & 4) == 0 ? "没侦测到鼠标，键盘正常" : "全部连线正常") + "・" + mode
                + ((flags & 6) == 6 ? "" : diag == 6 ? "。设备太多，S3-A 接不下。换成简单的 USB 2.0 Hub，只接键盘和鼠标。" : diag == 3 ? "。另一个设备插上了但识别失败，把它拔掉重插，或换一个 Hub。" : "");
    }
}
