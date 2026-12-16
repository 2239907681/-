package com.diy.keymapper;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** 把最新截图和当前游戏的键位发给电脑，并保持连接接收电脑端改好的键位。 */
public class PcLinkService extends Service {
    private static final String CHANNEL = "pc-link";
    private static final int NOTIFICATION = 7;
    static volatile boolean running;

    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile boolean stop;
    private Thread worker;
    private Socket sock;
    private Uri chosenUri;
    /** 电脑端改完键位后，等 S3-B 真正回覆写入结果再给电脑回 RESULT。 */
    private volatile CountDownLatch boardLatch;
    private volatile int boardResult = -1;
    private final UsbLink.Listener boardListener = new UsbLink.Listener() {
        @Override public void onProfileResult(int result) {
            CountDownLatch l = boardLatch;
            if (l != null) { boardResult = result; l.countDown(); }
        }
    };

    private String session;
    private int gameIndex;
    private String gameName;
    private JSONObject profileJson;
    private JSONArray labels;
    private volatile String hash;

    private final Runnable usbTick = new Runnable() {
        @Override public void run() {
            if (stop) return;
            try { UsbLink.get(getApplicationContext()).poll(); } catch (Throwable ignored) { }
            main.postDelayed(this, 1000);
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        running = true;
        try { UsbLink.get(this).add(boardListener); } catch (Throwable ignored) { }
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "电脑键位编辑", NotificationManager.IMPORTANCE_LOW));
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (worker != null && worker.isAlive()) {
            toast("正在发送截图或等待电脑");
            return START_NOT_STICKY;
        }
        String uriText = intent == null ? null : intent.getStringExtra("imageUri");
        chosenUri = uriText == null ? null : Uri.parse(uriText);
        startForegroundNow(chosenUri == null ? "正在准备截图…" : "正在准备图片…");
        if (chosenUri == null && !ShotSource.permitted(this)) {
            toast("请先在 APP 里允许读取照片/截图");
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            Store store = Store.get(this);
            Profile p = store.current();
            session = UUID.randomUUID().toString();
            gameIndex = store.selected;
            gameName = p.name;
            profileJson = Store.toJson(p);
            hash = PcLink.sha256(profileJson.toString());
            labels = new JSONArray();
            for (Profile.Node n : p.nodes) labels.put(Keys.name(n.code));
        } catch (Throwable e) {
            toast("读取当前游戏键位失败：" + message(e));
            stopSelf();
            return START_NOT_STICKY;
        }
        worker = new Thread(this::runSession, "pc-link");
        worker.start();
        return START_NOT_STICKY;
    }

    @Override public void onDestroy() {
        running = false;
        stop = true;
        try { UsbLink.get(this).remove(boardListener); } catch (Throwable ignored) { }
        main.removeCallbacks(usbTick);
        closeSocket();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    private void startForegroundNow(String text) {
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION, notification(text), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        else startForeground(NOTIFICATION, notification(text));
    }

    private Notification notification(String text) {
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.icon)
                .setContentTitle("延迟键鼠映射")
                .setContentText(text)
                .setOngoing(true)
                .build();
    }

    private void updateNotification(String text) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            nm.notify(NOTIFICATION, notification(text));
        } catch (Throwable ignored) { }
    }

    private void toast(String s) {
        main.post(() -> Toast.makeText(getApplicationContext(), s, Toast.LENGTH_LONG).show());
    }

    private void closeSocket() {
        Socket s = sock;
        sock = null;
        if (s != null) try { s.close(); } catch (IOException ignored) { }
    }

    private void runSession() {
        OutputStream out = null;
        InputStream in = null;
        try {
            updateNotification(chosenUri == null ? "正在读取最新截图…" : "正在读取选择的图片…");
            ShotSource.Shot shot = chosenUri == null ? ShotSource.latest(this) : ShotSource.fromUri(this, chosenUri);

            updateNotification("正在寻找电脑…");
            PcLink.Peer peer = PcLink.discover();
            if (peer == null) {
                toast("没找到电脑：请先在电脑端打开「手机键位编辑」页，并确认手机和电脑连同一个 Wi-Fi");
                return;
            }

            updateNotification("正在连接电脑…");
            Socket s = new Socket();
            sock = s;
            s.connect(new InetSocketAddress(peer.address, peer.port), 5000);
            s.setTcpNoDelay(true);
            out = s.getOutputStream();
            in = s.getInputStream();

            JSONObject hello = new JSONObject();
            hello.put("proto", PcLink.DISCOVERY_PROTO);
            hello.put("app", PcLink.appVersion(this));
            hello.put("device", (Build.MANUFACTURER + " " + Build.MODEL).trim());
            hello.put("android", Build.VERSION.RELEASE);
            hello.put("session", session);
            PcLink.writeFrame(out, PcLink.HELLO, PcLink.utf8(hello.toString()));

            updateNotification("等待电脑允许连接…");
            s.setSoTimeout(120000);
            boolean accepted = false;
            while (!stop) {
                PcLink.Frame f = PcLink.readFrame(in);
                if (f == null) throw new IOException("电脑关闭了连接");
                if (f.type == PcLink.ACCEPT) { accepted = true; break; }
                if (f.type == PcLink.REJECT) {
                    String why = "电脑拒绝了连接";
                    try { why = PcLink.json(f.data).optString("error", why); } catch (Exception ignored) { }
                    throw new IOException(why);
                }
                if (f.type == PcLink.PING) PcLink.writeFrame(out, PcLink.PONG, PcLink.utf8(session));
            }
            if (!accepted) return;

            updateNotification("正在发送截图和键位…");
            JSONObject meta = new JSONObject();
            meta.put("session", session);
            meta.put("hash", hash);
            meta.put("game", gameIndex);
            meta.put("name", gameName);
            meta.put("rotation", shot.rotationDeg);
            meta.put("screenW", shot.screenW);
            meta.put("screenH", shot.screenH);
            meta.put("imageW", shot.width);
            meta.put("imageH", shot.height);
            meta.put("density", shot.densityDpi);
            meta.put("mime", shot.mime);
            meta.put("shotName", shot.name);
            meta.put("profile", profileJson);
            meta.put("labels", labels);
            PcLink.writeFrame(out, PcLink.PROFILE, PcLink.utf8(meta.toString()));
            PcLink.writeFrame(out, PcLink.SHOT, shot.data);

            updateNotification("已发送截图，等待电脑修改键位…");
            main.post(usbTick);
            s.setSoTimeout(9000);
            long lastRecv = android.os.SystemClock.elapsedRealtime();
            while (!stop) {
                PcLink.Frame f;
                try {
                    f = PcLink.readFrame(in);
                } catch (SocketTimeoutException e) {
                    PcLink.writeFrame(out, PcLink.PING, PcLink.utf8(session));
                    if (android.os.SystemClock.elapsedRealtime() - lastRecv > 60000) throw new IOException("电脑长时间没有回应");
                    continue;
                }
                if (f == null) break;
                lastRecv = android.os.SystemClock.elapsedRealtime();
                if (f.type == PcLink.PONG) continue;
                if (f.type == PcLink.PING) { PcLink.writeFrame(out, PcLink.PONG, PcLink.utf8(session)); continue; }
                if (f.type == PcLink.BYE) break;
                if (f.type != PcLink.UPDATE) continue;
                final JSONObject update = PcLink.json(f.data);
                final CountDownLatch latch = new CountDownLatch(1);
                final AtomicReference<JSONObject> result = new AtomicReference<>();
                main.post(() -> {
                    try { result.set(applyUpdate(update)); }
                    catch (Throwable t) {
                        try {
                            JSONObject r = new JSONObject();
                            r.put("ok", false); r.put("error", "应用失败：" + message(t));
                            result.set(r);
                        } catch (Exception ignored) { }
                    } finally { latch.countDown(); }
                });
                if (!latch.await(12, TimeUnit.SECONDS)) throw new IOException("手机处理电脑修改超时");
                JSONObject r = result.get();
                if (r == null) { r = new JSONObject(); r.put("ok", false); r.put("error", "应用失败"); }
                if (r.optBoolean("boardPending", false)) {
                    CountDownLatch bl = boardLatch;
                    boolean got = false;
                    if (bl != null) {
                        try { got = bl.await(4, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
                    }
                    int br = boardResult;
                    if (got && br == 1) {
                        r.put("board", true);
                    } else if (got && br == 2) {
                        r.put("board", true);
                        r.put("note", "键位已写入板子，但板子存档失败，断电后会丢失");
                    } else if (got) {
                        r.put("board", false);
                        r.put("note", "板子拒绝了这份键位");
                    } else {
                        r.put("board", false);
                        r.put("note", "板子没有回应");
                    }
                    r.remove("boardPending");
                    boardLatch = null;
                }
                PcLink.writeFrame(out, PcLink.RESULT, PcLink.utf8(r.toString()));
                if (r.optBoolean("ok", false)) {
                    String note = r.optString("note", "");
                    toast("电脑端已更新键位" + (!note.isEmpty() ? "：" + note : (r.optBoolean("board", false) ? "，已写入板子" : "")));
                }
            }
            if (!stop) toast("电脑已断开连接");
        } catch (Throwable e) {
            if (!stop) toast(message(e));
        } finally {
            main.removeCallbacks(usbTick);
            closeSocket();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }
    }

    /** 在主线程应用电脑端发回来的位置/灵敏度。 */
    private JSONObject applyUpdate(JSONObject up) throws Exception {
        JSONObject r = new JSONObject();
        try {
            Store store = Store.get(this);
            Profile p = store.current();
            String sid = up.optString("session", "");
            String want = up.optString("hash", "");
            int game = up.optInt("game", -1);
            String name = up.optString("name", "");
            if (!session.equals(sid)) throw new IllegalArgumentException("会话不匹配");
            if (store.selected != gameIndex || game != gameIndex || !gameName.equals(name) || !p.name.equals(gameName))
                throw new IllegalArgumentException("手机当前游戏已切换");
            String now = PcLink.sha256(Store.toJson(p).toString());
            if (!now.equals(hash) || !now.equals(want))
                throw new IllegalArgumentException("手机上的键位已变化，请在手机上重新发送截图");
            JSONObject full = up.optJSONObject("profile");
            if (full != null) {
                Profile q = Store.fromJson(full);
                if (!gameName.equals(q.name)) throw new IllegalArgumentException("游戏名称不一致");
                if (q.nodes.size() > Profile.MAX_NODES) throw new IllegalArgumentException("按键太多");
                p.copyFrom(q);
                store.toggleCode = q.toggleCode;
                store.cursorHold = q.cursorHold;
            } else {
                JSONArray nodes = up.optJSONArray("nodes");
                if (nodes == null || nodes.length() != p.nodes.size())
                    throw new IllegalArgumentException("键位数量不一致");
                for (int i = 0; i < p.nodes.size(); i++) {
                    Profile.Node n = p.nodes.get(i);
                    JSONObject o = nodes.getJSONObject(i);
                    if (o.has("x")) n.x = (float) clamp(o.getDouble("x"), 0, 1);
                    if (o.has("y")) n.y = (float) clamp(o.getDouble("y"), 0, 1);
                    if (o.has("x2")) n.x2 = (float) clamp(o.getDouble("x2"), 0, 1);
                    if (o.has("y2")) n.y2 = (float) clamp(o.getDouble("y2"), 0, 1);
                    if (n.type == Profile.MENU && o.has("menuSens")) n.menuSens = (float) clamp(o.getDouble("menuSens"), .2, 5);
                }
                if (up.has("sensX")) p.sensX = (float) clamp(up.getDouble("sensX"), .05, 10);
                if (up.has("sensY")) p.sensY = (float) clamp(up.getDouble("sensY"), .05, 10);
                if (up.has("cursorSens")) p.cursorSens = Profile.snapCursorSens((float) clamp(up.getDouble("cursorSens"), .3, 3.5));
            }
            store.save();
            UsbLink usb = UsbLink.get(this);
            hash = PcLink.sha256(Store.toJson(p).toString());
            r.put("ok", true);
            r.put("hash", hash);
            r.put("board", false);
            if (usb.connected()) {
                boardResult = -1;
                boardLatch = new CountDownLatch(1);
                usb.sendProfile(p);
                r.put("boardPending", true);
            } else {
                boardLatch = null;
                r.put("note", "手机未连接板子");
            }
        } catch (Throwable e) {
            r.put("ok", false);
            r.put("error", message(e));
        }
        return r;
    }

    private static double clamp(double v, double lo, double hi) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return lo;
        return v < lo ? lo : Math.min(v, hi);
    }

    private static String message(Throwable e) {
        String s = e.getMessage();
        return s == null || s.trim().isEmpty() ? e.getClass().getSimpleName() : s;
    }
}
