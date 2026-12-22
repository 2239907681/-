package com.diy.keymapper;

import android.app.*;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.view.*;
import android.widget.*;
import java.util.Map;
import java.util.function.IntConsumer;

/** 悬浮球和全萤幕编辑器。视窗不抢焦点，游戏不会因此暂停。 */
public class OverlayService extends Service implements UsbLink.Listener {
    static final String EDIT = "edit", STOP = "stop", APPEARANCE = "appearance";
    static boolean running;

    private final Handler h = new Handler(Looper.getMainLooper());
    private WindowManager wm;
    private DisplayManager dm;
    private Display display;
    private UsbLink usb;
    private Store store;
    private BubbleView bubble;
    // 游戏游标：铺满萤幕、不接收触控的透明视窗，箭头用平移移动并跟著萤幕刷新画，不必每次重新排版视窗（那样只有二三十帧）
    private FrameLayout cursorLayer;
    private GameCursor cursor;
    private int cursorX, cursorY, cursorFlags;
    private boolean cursorFrame;
    private final Runnable expireCursor = this::hideCursor;
    private final android.view.Choreographer.FrameCallback drawCursor = t -> { cursorFrame = false; placeCursor(); };

    private void hideCursor() {
        h.removeCallbacks(expireCursor);
        if (cursorLayer == null) return;
        wm.removeView(cursorLayer);
        cursorLayer = null;
        cursor = null;
        if (editor == null) bubble.setVisibility(View.VISIBLE);
    }

    @Override public void onCursor(int flags, int x, int y) {
        if ((flags & 1) == 0 || editor != null) { hideCursor(); return; }
        cursorX = x; cursorY = y; cursorFlags = flags;
        if (cursorLayer == null) {
            cursorLayer = new FrameLayout(this);
            cursor = new GameCursor(this);
            int size = Math.round(store.cursorSize * dp);
            cursorLayer.addView(cursor, new FrameLayout.LayoutParams(size, size));
            WindowManager.LayoutParams lp = params(-1, -1);
            lp.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            lp.alpha = .75f;                              // 不超过 0.8，Android 12 以上触控才能穿过去到游戏
            lp.preferredRefreshRate = store.cursorFps;
            placeCursor();
            wm.addView(cursorLayer, lp);
            bubble.setVisibility(View.GONE);
        }
        if (!cursorFrame) { cursorFrame = true; android.view.Choreographer.getInstance().postFrameCallback(drawCursor); }
        h.removeCallbacks(expireCursor);
        h.postDelayed(expireCursor, 1000);
    }

    /** 箭头尖端对准触点，靠近右下边缘时翻转，保持整支箭头可见。 */
    private void placeCursor() {
        if (cursor == null) return;
        Point screen = new Point();
        display.getRealSize(screen);
        int size = cursor.getLayoutParams().width;
        float px = cursorX / 65535f * (screen.x - 1), py = cursorY / 65535f * (screen.y - 1);
        boolean flipX = px + size >= screen.x, flipY = py + size >= screen.y;
        float tip = size * 2f / 28;
        cursor.setTranslationX(px - (flipX ? size - tip : tip));
        cursor.setTranslationY(py - (flipY ? size - tip : tip));
        cursor.setScaleX(flipX ? -1 : 1);
        cursor.setScaleY(flipY ? -1 : 1);
        boolean pressed = (cursorFlags & 2) != 0;
        if (cursor.isPressed() != pressed) { cursor.setPressed(pressed); cursor.invalidate(); }
    }
    private FrameLayout editor;
    private EditorView canvas;
    private LinearLayout panel;
    private ScrollView panelScroll;
    private GlassView panelBox;
    private final Point editSize = new Point();
    private long confirmUntil;
    private TextView status;
    private IntConsumer capture;                 // 正在等待绑定的栏位
    private Button captureButton;
    private LinearLayout undo;
    private View picker;
    private TextView panelTitle;
    private LinearLayout bar;
    private Spring barShow, panelShow;                   // 工具列和面板的出现／收起
    private int panelSide = Gravity.LEFT;
    private final Map<Button, Runnable> fields = new java.util.LinkedHashMap<>();   // 面板上的按键栏位 -> 重画
    private final java.util.ArrayDeque<String> history = new java.util.ArrayDeque<>();
    private String last;
    private Ui ui;
    private boolean waitingResult;
    private float dp;

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            usb.poll();
            sendRotation();
            usb.send(UsbLink.CURSOR_ENABLE, (byte) (editor == null || closing != null ? 1 : 0));
            usb.send(UsbLink.CURSOR_RATE, (byte) store.cursorFps);
            // 收起动画期间 editor 还在，但已经送过「结束编辑」，不能再续命，否则 S3-B 会一直停在编辑模式不映射
            if (editor != null && closing == null) usb.send(UsbLink.SET_EDIT, (byte) 1);
            h.postDelayed(this, 500);                    // S3-B 3 秒没收到心跳会先藏起游标，间隔短一点才不会因为偶尔延迟就消失
        }
    };

    private final DisplayManager.DisplayListener rotation = new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int id) { sendRotation(); }
        @Override public void onDisplayRemoved(int id) { sendRotation(); }
        @Override public void onDisplayChanged(int id) {
            sendRotation();
            if (id != Display.DEFAULT_DISPLAY) return;
            refreshBubble();
            Point now = new Point();
            display.getRealSize(now);
            if (editor != null && !now.equals(editSize)) { closeEditor(); openEditor(); }   // 编辑中转屏：重新排版
        }
    };

    // ------------------------------------------------------------ 外接显示器（原因见 Panel.java）

    private String screenKey;                            // 目前的手机方向＋显示器＋USB 连线；变了就要重新校准。null = 没接显示器
    private Panel screenMap;                                 // 目前的换算方式
    private boolean uncalibrated, toldOld, toldNoMirror;
    private long screenSince;
    private int lastKind = -2;                           // 上次校准出来的种类，换方向时先照它猜
    private final Map<String, Panel> panels = new java.util.HashMap<>();   // 校准过的，转回来不用再点
    private View probeView;
    private float[][] seen;
    private int seenCount, probeTries;
    private boolean turnChecked;                         // 这次开悬浮球已经量过手机本身的触控方向
    private int turnRaw = -1;
    private long turnSince;

    /** 手机以外的显示器，HDMI 的优先。录影、无线投屏也可能出现在这里，是不是真的影响触控由校准决定。 */
    private Display otherDisplay() {
        Display other = null;
        for (Display d : dm.getDisplays()) {
            if (d.getDisplayId() == Display.DEFAULT_DISPLAY) continue;
            if (wired(d)) return d;
            if (other == null) other = d;
        }
        return other;
    }

    static boolean wired(Display d) {
        try { return (Integer) Display.class.getMethod("getType").invoke(d) == 2; }       // TYPE_EXTERNAL
        catch (ReflectiveOperationException | RuntimeException e) { return d.toString().contains("EXTERNAL"); }
    }

    /** 每 0.5 秒和画面改变时：告诉 S3-B 触控座标怎么换算。 */
    private void sendRotation() {
        Display ext = otherDisplay();
        int raw = display.getRotation(), rot = store.turn(raw);
        if (ext == null) {
            if (screenKey != null) { screenKey = null; screenMap = null; uncalibrated = toldNoMirror = false; panels.clear(); endProbe(); }
            usb.send(UsbLink.SET_ROTATION, (byte) rot);
            long now = android.os.SystemClock.elapsedRealtime();
            if (raw != turnRaw) { turnRaw = raw; turnSince = now; }
            // 自动时，每次开悬浮球量一次手机本身的触控方向（平板常见差 90°）。要等画面稳定、不在编辑中
            if (store.touchTurn < 0 && !turnChecked && probeView == null && editor == null && usb.replying() && usb.panelSupported()
                    && now - turnSince > 900) {
                Point s = new Point();
                display.getRealSize(s);
                startProbe(rot, s, s.x, s.y);
            }
            return;
        }
        Point s = new Point();
        display.getRealSize(s);
        Display.Mode m = ext.getMode();
        int pw = m.getPhysicalWidth(), ph = m.getPhysicalHeight();
        String key = rot + "|" + s.x + "x" + s.y + "|" + ext.getDisplayId() + "|" + pw + "x" + ph + "|" + System.identityHashCode(usb.sessionId());
        if (!key.equals(screenKey)) {
            endProbe();
            screenKey = key;
            screenSince = android.os.SystemClock.elapsedRealtime();
            screenMap = panels.get(key);
            uncalibrated = screenMap == null;
            probeTries = 0;
            if (uncalibrated) screenMap = Panel.of(lastKind >= 0 ? lastKind : wired(ext) ? Panel.FIT : Panel.PHONE, rot, s.x, s.y, pw, ph);
        }
        if (!usb.panelSupported()) {                      // 旧固件只懂方向，维持原本的做法
            usb.send(UsbLink.SET_ROTATION, (byte) rot);
            if (usb.proto > 0 && wired(ext) && !toldOld) { toldOld = true; toast("接了外接显示器，触控位置会错开。请到 APP「烧录」更新 S3-B 固件"); }
            return;
        }
        if (screenMap.kind == Panel.PHONE) usb.send(UsbLink.SET_ROTATION, (byte) rot);
        else usb.send(UsbLink.SET_PANEL, screenMap.toBytes());
        // 等画面转完、稳定下来再校准；编辑中不打扰，关掉编辑器后再做
        if (uncalibrated && probeView == null && editor == null && usb.replying()
                && android.os.SystemClock.elapsedRealtime() - screenSince > 900) startProbe(rot, s, pw, ph);
    }

    /** 盖一层透明视窗接住板子点的几下，约 0.6 秒，游戏不会收到。 */
    private void startProbe(int rot, Point s, int pw, int ph) {
        probeTries++;
        seen = new float[Panel.PROBES.length][];
        seenCount = 0;
        View v = probeView = new View(this);
        v.setOnTouchListener((view, e) -> {
            InputDevice dev = e.getDevice();
            boolean ours = dev != null && usb.isLinkedInput(dev.getVendorId(), dev.getProductId());   // 手指刚好碰到萤幕不算
            if (ours && e.getActionMasked() == MotionEvent.ACTION_DOWN && seenCount < seen.length) {
                int[] at = new int[2];
                view.getLocationOnScreen(at);
                seen[seenCount++] = new float[]{(e.getX() + at[0]) / s.x, (e.getY() + at[1]) / s.y};
            }
            return true;
        });
        wm.addView(v, params(-1, -1));
        h.postDelayed(() -> {
            if (probeView != v) return;
            seenCount = 0;                                // 之前收到的是玩家自己按的键，不是校准点（2026-12-14 小米真机碰过）
            usb.send(UsbLink.PROBE, Panel.probeBytes());
        }, 200);
        h.postDelayed(() -> { if (probeView == v) finishProbe(rot, s, pw, ph); }, 900);
    }

    /** 校准纪录（最近 8 笔），「设定 → 外接显示器」可以看和复制，出问题时请使用者回报。 */
    static void report(Context c, String text) {
        android.util.Log.i("KM", "显示器校准 " + text);
        android.content.SharedPreferences p = c.getSharedPreferences("screen", 0);
        String all = new java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US).format(new java.util.Date()) + "　" + text + "\n\n" + p.getString("log", "");
        String[] old = all.split("\n\n");
        p.edit().putString("log", String.join("\n\n", java.util.Arrays.copyOf(old, Math.min(8, old.length)))).apply();
    }

    private void endProbe() {
        if (probeView == null) return;
        wm.removeView(probeView);
        probeView = null;
    }

    private void finishProbe(int rot, Point s, int pw, int ph) {
        endProbe();
        Panel p = seenCount == seen.length ? Panel.pick(seen, rot, s.x, s.y, pw, ph) : null;
        if (screenKey == null) { finishTurn(p, rot, s); return; }
        report(this, "方向 " + rot + "，手机 " + s.x + "×" + s.y + "，显示器 " + pw + "×" + ph + "\n收到 " + seenCount + "/" + seen.length + " 下 "
                + java.util.Arrays.deepToString(java.util.Arrays.copyOf(seen, seenCount)) + "\n结果：" + (p == null ? "失败" : p));
        if (p == null && probeTries < 3) return;           // 下一次心跳再试
        uncalibrated = false;
        if (p != null) {
            boolean first = lastKind == -2;
            screenMap = p;
            panels.put(screenKey, p);
            if (p.kind >= 0) lastKind = p.kind;
            if (first && p.kind != Panel.PHONE) toast("已配合外接显示器校准触控位置");
            sendRotation();
        } else if (!toldNoMirror) {
            toldNoMirror = true;
            toast(seenCount == 0 ? "触控落在外接显示器上，游戏收不到。请把投屏改成「镜像／同步手机画面」，不要用桌面模式"
                    : "外接显示器校准没有成功。触控位置不对时，请重新插拔 HDMI 线");
        }
    }

    /** 手机本身的触控方向量完：板子点的落点整面对得上某个方向，就记下和手机方向差几个 90°。 */
    private void finishTurn(Panel p, int rot, Point s) {
        report(this, "手机本身，方向 " + display.getRotation() + "（修正后 " + rot + "），画面 " + s.x + "×" + s.y + "\n收到 " + seenCount + "/" + seen.length + " 下 "
                + java.util.Arrays.deepToString(java.util.Arrays.copyOf(seen, seenCount)) + "\n结果：" + (p == null ? "失败" : p));
        boolean whole = p != null && Math.abs(p.x) < .03f && Math.abs(p.y) < .03f && Math.abs(p.w - 1) < .03f && Math.abs(p.h - 1) < .03f;   // 整面对得上
        if (!whole && probeTries < 3) return;               // 下一次心跳再试
        turnChecked = true;
        probeTries = 0;
        if (!whole || store.touchTurn >= 0) return;
        int raw = display.getRotation(), got = (p.rotation - raw) & 3;
        if (got == store.measuredTurn) return;
        store.measuredTurn = got;
        store.saveOverlay();
        toast(got == 0 ? "触控方向已恢复正常" : "这台设备的触控方向和画面差了 " + got * 90 + "°，已自动校正");
        sendRotation();
    }

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        running = true;
        dp = getResources().getDisplayMetrics().density;
        ui = new Ui(new ContextThemeWrapper(this, android.R.style.Theme_Material), true);   // 叠在游戏上，固定深色
        ui.overGame = true;
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        dm = (DisplayManager) getSystemService(DISPLAY_SERVICE);
        display = dm.getDisplay(Display.DEFAULT_DISPLAY);
        usb = UsbLink.get(this);
        store = Store.get(this);
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel("run", "神映", NotificationManager.IMPORTANCE_LOW));
        startForeground(1, new Notification.Builder(this, "run").setSmallIcon(R.drawable.icon).setContentTitle("神映 执行中")
                .addAction(action("打开/关闭编辑", EDIT, 1)).addAction(action("停止", STOP, 2)).build());
        showBubble();
        usb.add(this);
        dm.registerDisplayListener(rotation, h);
        h.post(tick);
        h.postDelayed(this::sendRotation, 500);
    }

    private Notification.Action action(String text, String act, int id) {
        PendingIntent pi = PendingIntent.getService(this, id, new Intent(this, OverlayService.class).setAction(act), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Action.Builder(null, text, pi).build();
    }

    @Override public int onStartCommand(Intent i, int f, int id) {
        String a = i == null ? null : i.getAction();
        if (STOP.equals(a)) stopSelf();
        else if (APPEARANCE.equals(a)) { hideCursor(); refreshBubble(); turnChecked = false; probeTries = 0; sendRotation(); }
        else if (EDIT.equals(a)) { if (editor != null) closeEditor(true); else openEditor(); }
        return START_NOT_STICKY;
    }

    @Override public void onDestroy() {
        hideCursor();
        endProbe();
        usb.send(UsbLink.CURSOR_ENABLE, (byte) 0);
        closeEditor();
        for (View v : dying) wm.removeView(v);           // 还在等移除的编辑画面
        dying.clear();
        usb.send(UsbLink.SET_ROTATION, (byte) store.current().rotation);   // 之后没人通知方向，恢复成保存时的方向
        h.removeCallbacksAndMessages(null);
        dm.unregisterDisplayListener(rotation);
        usb.remove(this);
        if (bubble != null) wm.removeView(bubble);
        running = false;
        super.onDestroy();
    }

    private WindowManager.LayoutParams params(int w, int hh) {
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(w, hh, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT);
        p.gravity = Gravity.TOP | Gravity.LEFT;
        if (Build.VERSION.SDK_INT >= 30) {
            p.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            p.setFitInsetsTypes(0);
        } else if (Build.VERSION.SDK_INT >= 28) {
            p.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        return p;
    }

    private void showBubble() {
        bubble = new BubbleView(this, dp);
        bubble.setContentDescription("编辑键位");
        WindowManager.LayoutParams p = params(1, 1);
        bubble.setOnTouchListener(new View.OnTouchListener() {
            float sx, sy, lx, ly, vx, vy; long lt; int ox, oy; boolean moved;
            @Override public boolean onTouch(View v, MotionEvent e) {
                if (e.getAction() == MotionEvent.ACTION_DOWN) {
                    sx = e.getRawX(); sy = e.getRawY(); ox = p.x; oy = p.y; moved = false;
                    lx = sx; ly = sy; lt = e.getEventTime();
                    bubble.press(true);
                } else if (e.getAction() == MotionEvent.ACTION_MOVE) {
                    long dtm = e.getEventTime() - lt;
                    if (dtm > 0) {                       // 拖动速度：水滴沿速度方向拉长
                        float k = Math.min(1, dtm / 50f);
                        vx += ((e.getRawX() - lx) * 1000f / dtm - vx) * k;
                        vy += ((e.getRawY() - ly) * 1000f / dtm - vy) * k;
                        lx = e.getRawX(); ly = e.getRawY(); lt = e.getEventTime();
                        if (moved) bubble.drag(vx, vy);
                    }
                    if (Math.hypot(e.getRawX() - sx, e.getRawY() - sy) > 8 * dp) moved = true;
                    if (moved) {
                        Point free = bubbleSpace(p.width);
                        p.x = Math.max(0, Math.min(free.x, ox + (int) (e.getRawX() - sx)));
                        p.y = Math.max(0, Math.min(free.y, oy + (int) (e.getRawY() - sy)));
                        store.bubbleX = p.x / (float) free.x;
                        store.bubbleY = p.y / (float) free.y;
                        wm.updateViewLayout(v, p);
                    }
                } else if (e.getAction() == MotionEvent.ACTION_UP || e.getAction() == MotionEvent.ACTION_CANCEL) {
                    bubble.press(false);
                    bubble.drag(0, 0);                   // 放手：像果冻一样晃回圆形
                    vx = vy = 0;
                    if (e.getAction() == MotionEvent.ACTION_CANCEL) return true;
                    if (moved) store.saveOverlay(); else openEditor();
                }
                return true;
            }
        });
        styleBubble(p);
        wm.addView(bubble, p);
    }

    private Point bubbleSpace(int size) {
        Point s = new Point();
        display.getRealSize(s);
        return new Point(Math.max(1, s.x - size), Math.max(1, s.y - size));
    }

    /** 套用大小、不透明度和记住的位置。 */
    private void styleBubble(WindowManager.LayoutParams p) {
        p.width = p.height = Math.round(store.bubbleSize * dp);
        Point free = bubbleSpace(p.width);
        p.x = Math.round(store.bubbleX * free.x);
        p.y = Math.round(store.bubbleY * free.y);
        bubble.setAlpha(store.bubbleAlpha);
    }

    private void refreshBubble() {
        WindowManager.LayoutParams p = (WindowManager.LayoutParams) bubble.getLayoutParams();
        styleBubble(p);
        wm.updateViewLayout(bubble, p);
    }

    // ------------------------------------------------------------ 编辑器

    private void openEditor() {
        if (closing != null) finishClose(false);        // 收起途中又点了悬浮球
        if (editor != null) return;
        hideCursor();
        Profile p = store.current();
        display.getRealSize(editSize);
        boolean narrow = editSize.x < 620 * dp;
        // 状态列和导航列在悬浮窗上层，会抢走触控，所以按钮要避开
        int top = systemSize("status_bar_height"), bottom = systemSize("navigation_bar_height");
        if (editSize.x < editSize.y) toast("目前是直屏。横屏游戏请先进入游戏画面再编辑");
        else if (usb.webChanged(p)) toast("S3-B 的键位在网页改过，和这里不同。要用网页的版本，先在 APP 控制页按「读回」");

        history.clear();
        last = snapshot(p);
        editor = new FrameLayout(this);
        canvas = new EditorView(this, p, editSize.x, editSize.y, this::select, this::commit);
        editor.addView(canvas, new FrameLayout.LayoutParams(-1, -1));
        ui.wall = canvas;                                // 取不到游戏画面，玻璃只折射编辑画布上的按键圈，游戏直接透过来

        bar = ui.column();
        bar.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout tools = ui.line(), main = ui.line();
        tools.addView(ui.iconButton(R.drawable.ic_plus, "按键", ui.text, () -> addNode(Profile.HOLD)));
        tools.addView(ui.iconButton(R.drawable.ic_swipe, "滑动", ui.text, () -> addNode(Profile.SWIPE)));
        tools.addView(ui.iconButton(R.drawable.ic_game, "多功能", ui.text, () -> addNode(Profile.MENU)));
        tools.addView(ui.iconButton(R.drawable.ic_bag, "背包", ui.text, () -> addNode(Profile.BAG)));
        tools.addView(ui.iconButton(R.drawable.ic_stick, "轮盘", ui.text, () -> { p.joyOn = true; select(EditorView.JOYSTICK); }));
        tools.addView(ui.iconButton(R.drawable.ic_eye, "视角", ui.text, () -> { p.lookOn = true; select(EditorView.LOOK); }));
        tools.addView(ui.iconButton(R.drawable.ic_shot, "截图", ui.text, () -> {
            if (!ShotSource.permitted(this)) {
                toast("请先在 APP 里允许读取相册，再回来点发送截图");
                return;
            }
            try {
                startForegroundService(new Intent(this, PcLinkService.class));
                toast("正在把最新截图发送到电脑…");
            } catch (RuntimeException e) {
                toast("无法启动发送：" + e.getMessage());
            }
        }));
        undo = ui.iconButton(R.drawable.ic_undo, "复原", ui.text, this::undo);
        FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        bp.topMargin = top + ui.px(4);
        bp.bottomMargin = bottom + ui.px(4);
        LinearLayout flip = ui.iconButton(R.drawable.ic_flip, "换边", ui.text, () -> {
            int before = bar.getTop();
            bp.gravity = Gravity.CENTER_HORIZONTAL | ((bp.gravity & Gravity.BOTTOM) == Gravity.BOTTOM ? Gravity.TOP : Gravity.BOTTOM);
            bar.setLayoutParams(bp);
            // 排版完、画出来之前，先放回原位再用弹簧滑过去
            bar.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
                @Override public boolean onPreDraw() {
                    bar.getViewTreeObserver().removeOnPreDrawListener(this);
                    Spring slide = new Spring(.5f, .8f, .5f, bar::setTranslationY);
                    slide.snap(before - bar.getTop());
                    slide.to(0);
                    return true;
                }
            });
        });
        flip.setContentDescription("把工具列移到画面另一侧");
        main.addView(undo);
        main.addView(flip);
        main.addView(ui.iconButton(R.drawable.ic_close, "关闭", ui.text, () -> closeEditor(true)));
        Button save = ui.button("保存", true, this::saveAndSend);
        GlassView.springy(save);
        LinearLayout.LayoutParams vp = Ui.lp(-2, -2, 0);
        vp.leftMargin = ui.px(6);
        main.addView(save, vp);
        // 新增工具和编辑动作各一组玻璃；窄萤幕排成两行
        LinearLayout rows = narrow ? ui.column() : ui.line();
        rows.setGravity(Gravity.CENTER);
        for (LinearLayout group : new LinearLayout[]{tools, main}) {
            group.setPadding(ui.px(5), ui.px(3), ui.px(5), ui.px(3));
            GlassView g = new GlassView(ui, canvas, -1, ui.glassTop).floating();
            g.addView(group, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_VERTICAL));
            LinearLayout.LayoutParams gp = Ui.lp(-2, -2, 0);
            gp.setMargins(ui.px(4), ui.px(3), ui.px(4), ui.px(3));
            rows.addView(g, gp);
        }
        bar.addView(rows, Ui.lp(-2, -2, 0));
        status = ui.text("", 13, ui.text, false);         // 一切正常时不显示
        status.setGravity(Gravity.CENTER);
        status.setMaxWidth(Math.min(editSize.x - ui.px(32), ui.px(480)));
        status.setPadding(ui.px(14), ui.px(5), ui.px(14), ui.px(5));
        ui.glass(status, 16, ui.glassTop);
        LinearLayout.LayoutParams tp = Ui.lp(-2, -2, 0);
        tp.topMargin = ui.px(3);
        bar.addView(status, tp);
        editor.addView(bar, bp);

        // 浮动面板：高度跟著内容，少挡一点游戏画面
        panel = ui.column();
        panel.setPadding(ui.px(18), 0, ui.px(18), ui.px(18));
        panelScroll = new BounceScroll(this);
        panelScroll.setVerticalFadingEdgeEnabled(true);
        panelScroll.addView(panel);
        panelBox = new GlassView(ui, canvas, 28, ui.glassTop).floating();
        panelBox.setClickable(true);                      // 点到空白处不要穿透到画布
        LinearLayout box = ui.column(), head = ui.line();
        head.setPadding(ui.px(18), ui.px(6), ui.px(6), 0);
        panelTitle = ui.text("", 19, ui.text, true);
        head.addView(panelTitle, Ui.lp(0, -2, 1));
        head.addView(ui.button("完成", false, () -> select(null)));
        box.addView(head);
        box.addView(panelScroll, Ui.lp(-1, 0, 1));
        panelBox.addView(box, new FrameLayout.LayoutParams(-1, -2));
        panelBox.setVisibility(View.GONE);
        FrameLayout.LayoutParams pp = new FrameLayout.LayoutParams((int) Math.min(320 * dp, editSize.x * .85f), -2, Gravity.LEFT | Gravity.CENTER_VERTICAL);
        pp.setMargins(ui.px(12), Math.max(top, ui.px(8)), ui.px(12), Math.max(bottom, ui.px(8)));
        editor.addView(panelBox, pp);
        barShow = new Spring(.42f, .78f, .002f, v -> {
            bar.setAlpha(Math.max(0, Math.min(1, v)));
            bar.setScaleX(.9f + .1f * v);
            bar.setScaleY(.9f + .1f * v);
            boolean bottomBar = (((FrameLayout.LayoutParams) bar.getLayoutParams()).gravity & Gravity.BOTTOM) == Gravity.BOTTOM;
            bar.setPivotY(bottomBar ? bar.getHeight() : 0);
            bar.setVisibility(v <= .01f && barShow != null && barShow.target == 0 ? View.INVISIBLE : View.VISIBLE);
        });
        panelShow = new Spring(.42f, .82f, .002f, v -> {
            panelBox.setAlpha(Math.max(0, Math.min(1, v)));
            panelBox.setScaleX(.92f + .08f * v);
            panelBox.setScaleY(.92f + .08f * v);
            panelBox.setPivotX(panelSide == Gravity.LEFT ? 0 : panelBox.getWidth());
            panelBox.setPivotY(panelBox.getHeight() / 2f);
            panelBox.setTranslationX((1 - v) * ui.px(20) * (panelSide == Gravity.LEFT ? -1 : 1));
        });
        barShow.snap(1);                                 // 工具列跟著整个画面从悬浮球涌出来

        wm.addView(editor, params(-1, -1));
        FrameLayout opened = editor;
        editor.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {       // 排版完、第一次画之前：先全部缩在悬浮球里
                opened.getViewTreeObserver().removeOnPreDrawListener(this);
                if (editor == opened) flow(false, null);
                return true;
            }
        });
        popBubble(false);
        usb.connect(true);
        usb.send(UsbLink.SET_EDIT, (byte) 1);
        commit();
    }

    private int systemSize(String name) {
        int id = getResources().getIdentifier(name, "dimen", "android");
        return id > 0 ? getResources().getDimensionPixelSize(id) : (int) (28 * dp);
    }

    private void closeEditor() { closeEditor(false); }

    /** animate：关闭键收起时，整个编辑画面像液体一样流回悬浮球；转屏、停止服务时直接拿掉。 */
    private void closeEditor(boolean animate) {
        if (editor == null) return;
        if (closing != null) { if (!animate) finishClose(false); return; }
        store.save();
        if (usb.boardKnown() && !usb.onBoard(store.current())) toast("修改已存在手机，还没写入 S3-B。按「保存」才会生效");
        usb.send(UsbLink.SET_EDIT, (byte) 0);
        capture = null;
        closing = editor;
        if (!animate || Spring.instant) { finishClose(false); return; }
        WindowManager.LayoutParams lp = (WindowManager.LayoutParams) editor.getLayoutParams();
        lp.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;   // 收起途中触控直接交给游戏
        wm.updateViewLayout(editor, lp);
        flow(true, this::finishClose);
    }

    private void finishClose() { finishClose(true); }

    /**
     * 拿掉收起的编辑画面。later：先把内容藏起来、视窗设成全透明，隔一下再移除，
     * 否则有些手机移除视窗时会用没套效果的画面多画一帧，看起来像整个编辑画面闪一下。
     */
    private void finishClose(boolean later) {
        if (closing == null) return;
        FrameLayout gone = closing;
        for (Spring s : flows) s.stop();
        flows.clear();                                   // 还没出发的弹簧看到自己不在清单里就不动
        ui.wall = null;
        if (editor == closing) editor = null;
        closing = null;
        if (later) {
            gone.setVisibility(View.INVISIBLE);
            WindowManager.LayoutParams lp = (WindowManager.LayoutParams) gone.getLayoutParams();
            lp.alpha = 0;
            lp.windowAnimations = 0;
            wm.updateViewLayout(gone, lp);
            dying.add(gone);
            h.postDelayed(() -> { if (dying.remove(gone)) wm.removeView(gone); }, 150);
        } else wm.removeView(gone);
        bubble.setScaleX(1);
        bubble.setScaleY(1);
        bubble.setAlpha(store.bubbleAlpha);
        bubble.setVisibility(View.VISIBLE);
    }

    // ------------------------------------------------------------ 液体动效：编辑画面和悬浮球之间

    private final java.util.List<Spring> flows = new java.util.ArrayList<>();
    private final java.util.List<View> dying = new java.util.ArrayList<>();   // 已藏起来、等著移除的编辑画面
    private FrameLayout closing;                         // 正在收起的编辑画面
    private Spring bubblePop;

    /**
     * 把编辑画面拆成几块（按键画布、每组工具列、状态、面板），各自用弹簧缩向悬浮球的中心。
     * 离悬浮球越远的越晚出发，看起来像一滩液体被吸进去；往悬浮球方向的那一轴收得慢，被拉长成水滴状，
     * 越接近终点越模糊、越透明。in = true 收进去，false 从悬浮球涌出来。
     */
    private void flow(boolean in, Runnable done) {
        for (Spring s : flows) s.stop();
        flows.clear();
        if (drop(in, done)) return;                      // Android 13+：整个画面变成一滴液态玻璃
        WindowManager.LayoutParams bp = (WindowManager.LayoutParams) bubble.getLayoutParams();
        float bx = bp.x + bp.width / 2f, by = bp.y + bp.height / 2f, size = bp.width;
        java.util.List<View> parts = new java.util.ArrayList<>();
        parts.add(canvas);
        ViewGroup rows = (ViewGroup) bar.getChildAt(0);
        for (int i = 0; i < rows.getChildCount(); i++) parts.add(rows.getChildAt(i));
        if (status.getVisibility() == View.VISIBLE) parts.add(status);
        if (panelBox.getVisibility() == View.VISIBLE) parts.add(panelBox);
        float diag = (float) Math.hypot(editSize.x, editSize.y);
        int[] at = new int[2], left = {parts.size()};
        EditorView board = canvas;
        for (View v : parts) {
            v.getLocationOnScreen(at);
            float w = Math.max(1, v.getWidth()), hh = Math.max(1, v.getHeight());
            float px = bx - at[0], py = by - at[1];
            v.setPivotX(px);
            v.setPivotY(py);
            float end = Math.min(size / w, size / hh) * .5f;  // 最后比悬浮球还小，被它盖住
            float dx = Math.abs(px - w / 2), dy = Math.abs(py - hh / 2);
            boolean wide = dx >= dy;                         // 主要往左右流：横向收得慢
            float dist = (float) Math.hypot(dx, dy);
            Spring sp = new Spring(in ? .48f : .55f, in ? .86f : .8f, .001f, p -> {
                float q = Math.max(0, Math.min(1, p));
                float lead = (float) Math.pow(q, .7), lag = (float) Math.pow(q, 1.35);
                v.setScaleX(1 + (end - 1) * (wide ? lag : lead));
                v.setScaleY(1 + (end - 1) * (wide ? lead : lag));
                v.setAlpha(1 - smooth(.55f, 1, q));
                if (v == board) { board.dim = 1 - Math.min(1, q * 2.2f); board.invalidate(); }
                if (Build.VERSION.SDK_INT >= 31 && !Ui.safe) {
                    float r = q * 14 * dp;
                    v.setRenderEffect(r > .5f ? android.graphics.RenderEffect.createBlurEffect(r, r, android.graphics.Shader.TileMode.DECAL) : null);
                }
            });
            sp.snap(in ? 0 : 1);
            flows.add(sp);
            Runnable each = () -> { if (--left[0] == 0) { if (done != null) done.run(); else settleFlow(parts); } };
            long wait = Math.round(dist / diag * (in ? 140 : 90));
            h.postDelayed(() -> { if (flows.contains(sp)) sp.then(each).to(in ? 1 : 0); }, wait);
        }
        if (in) h.postDelayed(() -> popBubble(true), 200);   // 液体流到时悬浮球鼓一下
    }

    /**
     * 液态玻璃水滴（AGSL）。t = 0 时原样输出；t 增加时，整个编辑画面的矩形一边缩小一边变圆，
     * 中心像透镜一样放大、边缘被压缩并带色散，往悬浮球方向拉长成水滴，表面轻微起伏，
     * 加上边缘光和左上角的高光，最后流到悬浮球中心、缩成悬浮球大小后淡出。
     * 做法是反向映射：每个输出像素算出它来自原画面的哪一点。
     */
    private static final String DROP =
        "uniform shader src; uniform float2 size; uniform float2 target; uniform float r0; uniform float t;\n" +
        "float ss(float a, float b, float x) { float k = clamp((x - a) / (b - a), 0., 1.); return k * k * (3. - 2. * k); }\n" +
        "float edgeLen(float2 d, float2 hs) { float2 a = abs(d) + 1e-4; return min(hs.x / a.x, hs.y / a.y); }\n" +
        "half4 main(float2 p) {\n" +
        "  float2 hs = size * .5, C = hs;\n" +
        "  float k = ss(0., 1., t), w = ss(0., .55, t), wob = sin(3.14159 * t);\n" +
        "  float2 O = mix(C, target, k);\n" +                                    // 水滴的中心从画面中央流向悬浮球
        "  float2 m = target - C; float ml = length(m); m = ml > 1. ? m / ml : float2(0., 1.);\n" +
        "  float st = .6 * wob;\n" +
        "  float2 v = p - O;\n" +
        "  v -= m * dot(v, m) * (st / (1. + st));\n" +                            // 沿流动方向拉长
        "  float d = length(v);\n" +
        "  float2 dir = d > 1e-3 ? v / d : float2(0., -1.);\n" +
        "  float th = atan(dir.y, dir.x);\n" +
        "  float Lr = edgeLen(dir, hs);\n" +                                   // 原画面在这个方向的边界
        "  float B = mix(mix(Lr, min(hs.x, hs.y), w), r0, k);\n" +              // 矩形 → 圆 → 悬浮球大小
        "  B *= 1. + .07 * wob * sin(3. * th + 9. * t) + .03 * wob * sin(5. * th - 13. * t);\n" +   // 液面起伏
        "  float u = d / B;\n" +
        "  float cover = clamp((1. - u) * B + .5, 0., 1.);\n" +
        "  if (cover <= 0.) return half4(0.);\n" +
        "  float q = min(u, 1.) * (1. - .55 * w * (1. - min(u, 1.)));\n" +    // 中心放大约 2 倍、边缘压缩：透镜
        "  float disp = .04 * w * u * u * u;\n" +
        "  half4 c = src.eval(C + dir * q * Lr);\n" +
        "  c.r = src.eval(C + dir * q * (1. + disp) * Lr).r;\n" +              // 边缘色散
        "  c.b = src.eval(C + dir * q * (1. - disp) * Lr).b;\n" +
        "  float body = .12 * w;\n" +                                          // 玻璃本体淡淡的白
        "  c += half4(half3(body), body) * (1. - c.a);\n" +
        "  float rim = ss(.84, 1., u) * w * (.45 + .55 * max(0., dot(dir, float2(-.6, -.8))));\n" +
        "  c += half4(half3(rim * .7), rim * .7);\n" +                         // 边缘光，左上亮
        "  float sp = ss(B * .34, 0., length(p - O - float2(-.32, -.42) * B)) * w * .4;\n" +
        "  c += half4(half3(sp), sp);\n" +                                     // 高光
        "  return min(c, half4(1.)) * cover * (1. - ss(.8, 1., t));\n" +
        "}";

    /** 用水滴著色器收起或涌出；这台手机做不到时回传 false，改用分块缩小。 */
    private boolean drop(boolean in, Runnable done) {
        if (Build.VERSION.SDK_INT < 33 || Ui.safe) return false;
        View v = in ? closing : editor;
        android.graphics.RuntimeShader s;
        try { s = new android.graphics.RuntimeShader(DROP); }
        catch (RuntimeException e) { android.util.Log.w("OverlayService", "水滴著色器无法使用", e); return false; }
        WindowManager.LayoutParams bp = (WindowManager.LayoutParams) bubble.getLayoutParams();
        int[] at = new int[2];
        v.getLocationOnScreen(at);
        s.setFloatUniform("size", v.getWidth(), v.getHeight());
        s.setFloatUniform("target", bp.x + bp.width / 2f - at[0], bp.y + bp.height / 2f - at[1]);
        s.setFloatUniform("r0", bp.width * BubbleView.BODY);
        Spring.Out apply = p -> {
            float t = Math.max(0, Math.min(1, p));
            s.setFloatUniform("t", t);
            v.setRenderEffect(t < .0005f ? null : android.graphics.RenderEffect.createRuntimeShaderEffect(s, "src"));
        };
        Spring sp = new Spring(in ? .62f : .6f, in ? 1 : .9f, .0005f, apply);
        sp.snap(in ? 0 : 1);
        apply.set(in ? 0 : 1);                           // 涌出：第一帧就是缩在悬浮球里
        flows.add(sp);
        sp.then(() -> { if (done != null) done.run(); else { flows.remove(sp); v.setRenderEffect(null); } }).to(in ? 1 : 0);
        if (in) h.postDelayed(() -> { if (flows.contains(sp)) { popBubble(true); bubble.splash(); } }, 420);   // 水滴流到时悬浮球鼓一下
        return true;
    }

    /** 涌出结束：清掉动画留下的轴心、模糊。 */
    private void settleFlow(java.util.List<View> parts) {
        flows.clear();
        for (View v : parts) {
            v.setScaleX(1);
            v.setScaleY(1);
            v.setAlpha(1);
            if (Build.VERSION.SDK_INT >= 31) v.setRenderEffect(null);
        }
        if (canvas != null) { canvas.dim = 1; canvas.invalidate(); }
    }

    private static float smooth(float a, float b, float x) {
        float t = Math.max(0, Math.min(1, (x - a) / (b - a)));
        return t * t * (3 - 2 * t);
    }

    /** show = true：悬浮球从小鼓起来（带一点回弹）；false：缩小消失。 */
    private void popBubble(boolean show) {
        if (bubblePop != null) bubblePop.stop();
        bubblePop = new Spring(show ? .42f : .22f, show ? .52f : 1, .002f, k -> {
            bubble.setScaleX(k);
            bubble.setScaleY(k);
            bubble.setAlpha(store.bubbleAlpha * Math.max(0, Math.min(1, k * 1.6f)));
        });
        bubble.setVisibility(View.VISIBLE);
        bubblePop.snap(show ? .35f : 1);
        if (show) bubblePop.to(1);
        else bubblePop.then(() -> { if (editor != null) bubble.setVisibility(View.GONE); }).to(0);
    }

    private void saveAndSend() {
        Profile p = store.current();
        boolean portrait = editSize.x < editSize.y;
        if (portrait && p.screenW > p.screenH && android.os.SystemClock.elapsedRealtime() > confirmUntil) {
            confirmUntil = android.os.SystemClock.elapsedRealtime() + 5000;
            toast("这套键位是横屏用的。要改成直屏用，请在 5 秒内再按一次保存");
            return;
        }
        commit();
        // 只有按保存才更新萤幕方向，只是打开看看不会改坏键位
        p.screenW = editSize.x;
        p.screenH = editSize.y;
        p.rotation = store.turn(display.getRotation());
        last = snapshot(p);                              // 萤幕方向不算一步可复原的修改
        store.save();
        if (!usb.connected()) { toast("键位已存在手机，但 S3-B 未连接，还没写入"); return; }
        waitingResult = true;
        usb.sendProfile(p);
        h.postDelayed(() -> { if (waitingResult) { waitingResult = false; toast("S3-B 没有回应，请再按一次保存"); } }, 2000);
    }

    @Override public void onProfileResult(int r) {
        if (!waitingResult) return;
        waitingResult = false;
        toast(r == 1 ? "已写入 S3-B" : r == 2 ? "已套用，但 S3-B 存档失败，断电后会丢失"
                : store.current().hasBag() ? "S3-B 固件太旧，不认得背包键：请到 APP「烧录」更新 B 的固件" : "S3-B 拒绝了这份键位");
    }

    private void addNode(int type) {
        Profile p = store.current();
        if (p.nodes.size() >= Profile.MAX_NODES) { toast("最多 " + Profile.MAX_NODES + " 个按键"); return; }
        Profile.Node n = new Profile.Node(type, 0, .5f, .5f);
        p.nodes.add(n);
        select(n);
    }

    private void select(Object item) { commit(); canvas.selected = item; canvas.invalidate(); showPanel(item); }

    // ---- 复原：每次改完和上一份比较，不同就记下

    private static String snapshot(Profile p) {
        try { return Store.toJson(p).toString(); } catch (org.json.JSONException e) { throw new IllegalStateException(e); }
    }

    private void commit() {
        String now = snapshot(store.current());
        if (!now.equals(last)) {
            history.push(last);
            if (history.size() > 100) history.removeLast();
            last = now;
        }
        undo.setEnabled(!history.isEmpty());
        undo.setAlpha(history.isEmpty() ? .4f : 1);
        onStatus();
    }

    private void undo() {
        commit();
        if (history.isEmpty()) return;
        last = history.pop();
        try { store.current().copyFrom(Store.fromJson(new org.json.JSONObject(last))); }
        catch (org.json.JSONException e) { throw new IllegalStateException(e); }
        select(null);                                    // 节点物件已换新，关掉面板
    }

    // ---- 面板

    private void showPanel(Object item) {
        capture = null;
        captureButton = null;
        picker = null;
        fields.clear();
        panel.removeAllViews();
        boolean was = panelBox.getVisibility() == View.VISIBLE && panelShow.target == 1;
        barShow.to(item == null ? 1 : 0);                // 面板会盖住工具列，先收起来
        if (item == null) {
            panelShow.then(() -> { if (panelShow.target == 0) panelBox.setVisibility(View.GONE); }).to(0);
            return;
        }
        panelBox.setVisibility(View.VISIBLE);
        Profile p = store.current();

        // 面板放在选中项目的另一侧，避免挡住它
        float cx = item instanceof Profile.Node ? ((Profile.Node) item).x : item == EditorView.JOYSTICK ? p.joyX
                : item == EditorView.CURSOR ? p.cursorX : p.lookX + p.lookW / 2;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) panelBox.getLayoutParams();
        int side = cx < .5f ? Gravity.RIGHT : Gravity.LEFT;
        lp.gravity = Gravity.CENTER_VERTICAL | side;
        panelBox.setLayoutParams(lp);
        if (!was || side != panelSide) { panelSide = side; panelShow.then(null).snap(0); panelShow.to(1); }
        panelTitle.setText(item instanceof Profile.Node ? "按键" : item == EditorView.JOYSTICK ? "移动轮盘" : item == EditorView.CURSOR ? "游标" : "视角");
        float screenH = editSize.y;

        if (item instanceof Profile.Node) {
            Profile.Node n = (Profile.Node) item;
            Button key = keyField("按键", n.code, c -> n.code = c);
            ui.segments(panel, "触发方式", new String[]{"按住", "切换", "滑动", "多功能", "背包"}, n.type - 1,
                    k -> { n.type = k + 1; canvas.invalidate(); commit(); h.post(() -> { if (canvas != null && canvas.selected == n) showPanel(n); }); });
            ui.note(panel, n.type == Profile.MENU ? "短按：点一下这个位置。长按：手指按住不放，用鼠标拖向要选的东西（像武器轮盘），放开按键就选取。"
                    : n.type == Profile.BAG ? (n.bagHold ? "按住按键：点「开」打开背包，同时叫出游戏游标。放开按键：点「关」关闭背包，游标一起收起。" : "按一下：点「开」打开背包，同时叫出游戏游标。再按一下：点「关」关闭背包，游标一起收起。")
                      + "把「开」对准游戏的背包按钮，「关」对准背包画面里的关闭按钮。"
                    : "按住：跟著按键按下和放开。切换：按一下按住，再按一下放开。滑动：从按键滑到蓝色圆点。多功能：短按点击，长按用鼠标选择。", ui.sub);
            Runnable again = () -> h.post(() -> { if (canvas != null && canvas.selected == n) showPanel(n); });
            boolean wheel = n.code == 0xF5 || n.code == 0xF6;
            if (n.type == Profile.BAG)
                ui.segments(panel, "打开方式", new String[]{"按一下切换", "按住打开"}, n.bagHold ? 1 : 0, k -> { n.bagHold = k == 1; commit(); again.run(); });
            if (n.type == Profile.HOLD && !wheel) {
                ui.segments(panel, "按下后", new String[]{"按住", "点后按住", "连点", "放开才点"}, n.mode,
                        k -> { n.mode = k; commit(); again.run(); });
                ui.note(panel, MODE_NOTES[n.mode], ui.sub);
                if (n.mode == Profile.MODE_REPEAT)
                    ui.slider(panel, "连点间隔", "%.0f ms", n.repeatMs, Profile.REPEAT_MIN, 1000, true, v -> n.repeatMs = Math.round(v), this::commit);
                if (n.mode != Profile.MODE_TAP_RELEASE) {
                    ui.slider(panel, "按住多久才生效", "%.0f ms", n.holdMs, 0, 1000, false, v -> n.holdMs = Math.round(v / 10) * 10, this::commit);
                    ui.note(panel, "按住超过这个时间才开始动作，提早放开就不算。0 = 立刻。", ui.sub);
                }
            }
            if (p.joyOn && p.sprintOn && p.sprintToggle)
                ui.toggle(panel, "按下时取消奔跑", "蹲下、趴下、开镜这类会让游戏停止奔跑的按键打开它。按了这个键之后，再按一下 Shift 就会重新奔跑。", n.stopRun, v -> { n.stopRun = v; commit(); });
            float shortSide = Math.min(editSize.x, editSize.y);
            ui.slider(panel, "按键大小", "%.0f dp", n.size * shortSide * 2 / dp, 16, 120, false,
                    v -> { n.size = v * dp / 2 / shortSide; canvas.invalidate(); }, this::commit);
            ui.slider(panel, "落点随机范围", "%.0f px", n.radius, 1, 30, false, v -> n.radius = Math.round(v), this::commit);
            ui.note(panel, "每次按下的位置在按键中心这个半径内随机，以游戏画面像素计算。预设 5。", ui.sub);
            if (n.type == Profile.MENU) {
                ui.slider(panel, "选单半径", "%.0f dp", n.menuR * screenH / dp, 30, 400, false,
                        v -> { n.menuR = v * dp / screenH; canvas.invalidate(); }, this::commit);
                ui.slider(panel, "选单灵敏度", "%.2f", n.menuSens, .2f, 5, true, v -> n.menuSens = v, this::commit);
                ui.note(panel, "虚线圆是长按后手指能移动的范围，手指不会超出这个圆。", ui.sub);
            }
            remove("删除这个按键", () -> p.nodes.remove(n));
            if (n.code == 0) key.performClick();          // 新按键直接等待绑定
        } else if (item == EditorView.JOYSTICK) {
            String[] names = {"上", "左", "下", "右"};
            for (int i = 0; i < 4; i++) { int k = i; keyField(names[i], p.joyCodes[i], c -> p.joyCodes[k] = c); }
            ui.slider(panel, "轮盘大小", "%.0f dp", p.joyR * screenH * 2 / dp, 60, 600, false,
                    v -> { p.setJoyR(Math.max(.04f, Math.min(.4f, v * dp / 2 / screenH))); canvas.invalidate(); }, this::commit);
            ui.toggle(panel, "Shift 奔跑", "先把绿圈对准游戏轮盘，再上下拖动奔跑钮对准游戏的奔跑图示。" + (p.sprintToggle ? "按一下 Shift 开启奔跑，之后往前（含左前、右前）都会跑，停下来再走也一样；再按一下 Shift 关闭。" : "按住 Shift 和前进键奔跑。"), p.sprintOn,
                    v -> { p.sprintOn = v; canvas.invalidate(); commit(); h.post(() -> { if (canvas != null) showPanel(EditorView.JOYSTICK); }); });
            if (p.sprintOn) {
                ui.segments(panel, "奔跑方式", new String[]{"按住 Shift", "按一下切换"}, p.sprintToggle ? 1 : 0,
                        k -> { p.sprintToggle = k == 1; commit(); h.post(() -> { if (canvas != null) showPanel(EditorView.JOYSTICK); }); });
                if (p.sprintToggle) ui.note(panel, p.stopRunNote(), ui.sub);
                ui.slider(panel, "奔跑钮大小", "%.0f dp", p.sprintR() * screenH * 2 / dp, 20, 240, false,
                        v -> { p.sprintSize = Math.max(.012f, Math.min(.3f, v * dp / 2 / screenH)); canvas.invalidate(); }, this::commit);
                ui.note(panel, "轮盘和奔跑钮分开调大小，也可以拖两个圆右边的蓝点。只用来对准游戏图示，奔跑时手指一样推到奔跑钮中心。", ui.sub);
                ui.slider(panel, "奔跑时斜向角度", "%.0f°", p.sprintAngle, 0, 80, false, v -> p.sprintAngle = Math.round(v), this::commit);
                ui.note(panel, "奔跑中按左或右键，手指绕轮盘中心往侧边转这个角度。斜跑时停下来，就调小一点。", ui.sub);
            }
            ui.toggle(panel, "轮盘位置随机", "给浮动轮盘的游戏用：每次按下方向键，轮盘中心在虚线框内随机。固定轮盘的游戏不要开，按到圈外会没反应。", p.joyRangeOn,
                    v -> { p.joyRangeOn = v; if (v) p.fitRange(); canvas.invalidate(); commit();
                           h.post(() -> { if (canvas != null) showPanel(EditorView.JOYSTICK); }); });
            if (p.joyRangeOn) ui.note(panel, "拖动虚线框移动，拖右下角的点改大小。框比轮盘小时，轮盘固定在框的中心。", ui.sub);
            ui.note(panel, "拟真风格、贝塞尔滑动曲线、动态变速、斜跑持续游走与延迟抬手在 APP 的「曲线」分页调整（所有游戏共用）。", ui.sub);
            remove("移除移动轮盘", () -> p.joyOn = false);
        } else if (item == EditorView.CURSOR) {
            ui.note(panel, (p.cursorHold ? "按住「" + Keys.name(p.toggleCode) + "」显示游戏游标，放开就隐藏。" : "按「" + Keys.name(p.toggleCode) + "」显示游戏游标，再按一次隐藏。")
                    + "游标每次都从这个十字出现，拖动十字可以改位置。按键和呼出方式在 APP 的「设定」更改。", ui.text);
            ui.slider(panel, "游标灵敏度", "%.2f", p.cursorSens, .3f, 3.5f, true, v -> p.cursorSens = Profile.snapCursorSens(v), this::commit);
            ui.note(panel, "1.00 = 滑鼠移动多少，游标就在手机画面上走多少像素。每个游戏分开设定。iPhone 模式的系统指标不受这个影响，要在 iPhone「辅助触控」里调追踪速度。", ui.sub);
            Button center = ui.button("放回画面中心", false, () -> { p.cursorX = p.cursorY = .5f; canvas.invalidate(); commit(); });
            LinearLayout.LayoutParams lp2 = Ui.lp(-1, -2, 0);
            lp2.topMargin = ui.px(10);
            panel.addView(center, lp2);
        } else {
            ui.lookSettings(panel, p, this::commit);
            remove("移除视角区域", () -> p.lookOn = false);
        }
        panelScroll.scrollTo(0, 0);
    }

    private static final String[] MODE_NOTES = {
        "按键按下时手指按住，放开就抬起。",
        "按下先点一下，再按住到放开。适合要点两下并按住的按钮。",
        "按住期间一直点，放开就停。",
        "按住时不动作，放开按键时才点一下。",
    };

    /** 可以复原，所以不再跳确认视窗。 */
    private void remove(String name, Runnable r) {
        Button b = ui.button(name, false, () -> { r.run(); select(null); toast("已移除，按「复原」可以找回"); });
        b.setTextColor(ui.danger);
        LinearLayout.LayoutParams lp = Ui.lp(-1, -2, 0);
        lp.topMargin = lp.bottomMargin = ui.px(12);
        panel.addView(b, lp);
    }

    /** 点一下开始等待，按键盘或从下方选，绑定一次就结束，之后误按不会改掉。 */
    private Button keyField(String name, int code, IntConsumer set) {
        LinearLayout box = ui.column();
        Button b = ui.button(name + "　" + Keys.name(code), false, null);
        b.setTextColor(ui.text);
        TextView note = ui.text("", 14, ui.warn, false);
        LinearLayout.LayoutParams lp = Ui.lp(-1, -2, 0);
        lp.topMargin = ui.px(6);
        box.addView(b, lp);
        box.addView(note);
        panel.addView(box);
        int[] now = {code};
        Runnable show = () -> {
            java.util.List<String> u = store.current().uses(now[0]);
            b.setText(name + "　" + Keys.name(now[0]));
            b.setTextColor(ui.text);
            note.setText("⚠ 同时用于：" + String.join("、", u));
            note.setVisibility(u.size() > 1 ? View.VISIBLE : View.GONE);
        };
        show.run();
        fields.put(b, show);
        b.setOnClickListener(v -> {
            boolean again = captureButton == b;
            endCapture();
            if (again) return;                           // 再点一次取消
            captureButton = b;
            b.setText(name + "　请按键盘或点选");
            b.setTextColor(ui.accent);
            capture = c -> { set.accept(c); now[0] = c; endCapture(); canvas.invalidate(); commit(); };
            picker = keyPicker();
            box.addView(picker);
        });
        return b;
    }

    private void endCapture() {
        if (picker != null) ((ViewGroup) picker.getParent()).removeView(picker);
        picker = null;
        capture = null;
        captureButton = null;
        for (Runnable r : fields.values()) r.run();       // 重复提示可能影响其他栏位
    }

    private View keyPicker() {
        LinearLayout all = ui.column();
        ui.note(all, "鼠标左键要用来操作画面，只能在这里点选。", ui.sub);
        for (Map.Entry<String, int[]> g : Keys.GROUPS.entrySet()) {
            TextView t = ui.text(g.getKey(), 14, ui.sub, true);
            t.setPadding(0, ui.px(8), 0, ui.px(2));
            all.addView(t);
            GridLayout grid = new GridLayout(ui.c);
            grid.setColumnCount(4);
            for (int code : g.getValue()) {
                Button b = ui.button(Keys.name(code), false, () -> { if (capture != null) capture.accept(code); });
                b.setTextColor(ui.text);
                b.setTextSize(14);
                b.setPadding(0, 0, 0, 0);
                GridLayout.LayoutParams gp = new GridLayout.LayoutParams(GridLayout.spec(GridLayout.UNDEFINED), GridLayout.spec(GridLayout.UNDEFINED, 1f));
                gp.width = 0;
                gp.setMargins(ui.px(2), ui.px(2), ui.px(2), ui.px(2));
                grid.addView(b, gp);
            }
            all.addView(grid, Ui.lp(-1, -2, 0));
        }
        return all;
    }

    @Override public void onKey(int code, boolean down) {
        // 左键要用来操作介面，不自动绑定
        if (editor != null && capture != null && down && code != Keys.MOUSE_LEFT) capture.accept(code);
    }

    @Override public void onStatus() { if (!usb.connected()) hideCursor(); if (editor != null) showStatus(); }

    private void showStatus() {
        boolean unsaved = usb.boardKnown() && !usb.onBoard(store.current());
        String t = (usb.links() < 3 ? usb.describe() : "") + (unsaved ? (usb.links() < 3 ? "\n" : "") + "有修改还没保存到 S3-B" : "");
        status.setText(t);
        status.setVisibility(t.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }
}
