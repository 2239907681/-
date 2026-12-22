package com.diy.keymapper;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.*;

/** 三个分页：控制（连线和启动，点游戏名称选键位）、烧录（从伺服器更新板子的韧体）、设定。细项放在底部面板。 */
public class MainActivity extends Activity implements UsbLink.Listener {
    private final Handler h = new Handler(Looper.getMainLooper());
    private static final Handler bootH = new Handler(Looper.getMainLooper());   // onPause 会清掉 h，开机检查不能放在 h 上
    private UsbLink usb;
    private Store store;
    private Ui ui;
    private FrameLayout root, stage;                     // stage = 玻璃底下的内容：背景和分页
    private View dim, coverBack;              // 返回键浮在 stage 外面，才能折射底下卷动的内容
    private Ui.Pill pill;
    private static final int TABS = 5;                  // 控制、曲线、轨迹、烧录、设定；游戏改成从控制页点名称打开
    private static final int T_CONTROL = 0, T_CURVE = 1, T_HAND = 2, T_FLASH = 3, T_SETTINGS = 4;
    private static final int REQ_PICK_SHOT = 4302;
    private final ScrollView[] pages = new ScrollView[TABS];
    private final FrameLayout[] roots = new FrameLayout[TABS];   // 每个分页一层，推入的页面也放在这里
    private final LinearLayout[] tabs = new LinearLayout[TABS];
    private LinearLayout dock, items;
    private GlassView sheet, bar, lens;
    private DragFrame sheetFrame, tabFrame;
    private FrameLayout cover, gameSlot;                // cover = 游戏切换页；gameSlot = 控制页放游戏卡片的位置
    private LinearLayout coverList;
    private View gameTile;
    private Spring sheetMove, pos, lift, flip, zoom, swap;
    private boolean lifted;
    private int shown = -1;
    private Profile sheetGame;
    private TextView state, mode, syncText, fwChip, connectDetail;
    private Button write, read;
    private ImageView writeIcon;
    private Runnable pendingShot;
    private boolean waiting, land;
    private java.util.function.IntConsumer keyWait;      // 正在等键盘按键（选呼出游标的键）
    private int tab, insetTop, insetBottom;
    private View statusDot;
    private final View[] navBars = new View[TABS];        // 卷过大标题后浮现的小标题列
    private float stageCorner;
    private static final int BLUE = 0xFF0A84FF, ORANGE = 0xFFFF9F0A, GREEN = 0xFF30D158, INDIGO = 0xFF5E5CE6, GRAY = 0xFF8E8E93, PINK = 0xFFFF375F, PURPLE = 0xFFBF5AF2;
    private static final String[] TITLES = {"", "轮盘曲线", "轨迹采样", "烧录", "设定"};   // 控制页卷动时只出现半透明底，不放字
    // 曲线页
    private JoyConfig joyCfg;
    private View curveDot, curveResetGroup;
    private TextView curveState, curveHint, curveCardTitle, curveCardSub;
    private JoyCurveView curvePreview;
    private boolean curveDragging;
    // 轨迹页
    private View handDot;
    private TextView handState, handHint;
    private FrameLayout handCard, grow;                  // handCard：深色图框；grow：它长大铺满画面的转场
    private final android.graphics.RectF growFrom = new android.graphics.RectF();
    private float growK;
    private Spring growing;
    private boolean grown;                               // 已经铺满并打开采样页，回来时要缩回去
    private Hand hand;
    // 烧录页
    private Flash flash;
    private final Flash.Listener flashListener = this::updateFlash;
    private View flashDot, flashCard;
    private TextView flashState, flashHint, flashVersion, flashFoot, flashTitle, flashPct, flashDetail;
    private FlashViews.Steps flashSteps;
    private FlashViews.Bar flashBar;
    private SlideToConfirm flashSlide;
    private Spring flashShow;
    private boolean flashShown;
    private TextView fwBoard;                            // 烧录页「板上固件」那列
    // 更新
    private Update update;
    private FrameLayout updateCover;                     // 更新页：一层玻璃蒙住整个 APP，一定要更新时关不掉
    private Veil veil;
    private View updateBody;                             // 玻璃上的内容
    private long updateAt;                               // 什么时候开始蒙：先让人看到 APP，再蒙上去
    private boolean updateStill;                         // 重建更新页（转屏、边界改变）时不重播动画
    private TextView updateTitle, updateSub, updateNotes, updateHint, aboutVersion;
    private Button updateGo, updateWeb, updateLater;
    private Veil.Rim updateRim;                          // 沿著圆圈边缘走的下载进度
    private ImageView updateIcon;
    private TextView updatePct;                          // 圆圈里的百分比，下载时代替图示
    private boolean updateOpen;                          // 不强制的更新：使用者自己点开的
    private boolean updatePromptArmed;                   // 每次回到 APP 都允许自动弹一次更新页

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            usb.poll();
            if (keyWait != null && usb.connected()) usb.send(UsbLink.SET_EDIT, (byte) 1);   // 板子 3 秒没收到会自己退出
            onStatus();
            updateFlash();                               // 接上、拔掉板子时更新烧录页的状态卡片
            showUpdate();                                // 烧录中不盖，烧完才盖
            h.postDelayed(this, 1000);
        }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        boot();
        usb = UsbLink.get(this);
        flash = Flash.get(this);
        store = Store.get(this);
        update = Update.get(this);
        ui = new Ui(this, false, true);                   // 方案 A：固定浅色、清爽卡片
        updateStill = b != null && b.getBoolean("veil");
        tab = b == null ? 0 : Math.max(0, Math.min(TABS - 1, b.getInt("tab")));
        setContentView(layout());
        int f = View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
        if (!ui.dark) f |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;   // 浅色背景用深色状态列图示
        root.setSystemUiVisibility(f);
        if (Build.VERSION.SDK_INT >= 29) getWindow().setNavigationBarContrastEnforced(false);
        root.setOnApplyWindowInsetsListener((v, in) -> {
            insets(in.getSystemWindowInsetLeft(), in.getSystemWindowInsetTop(), in.getSystemWindowInsetRight(), in.getSystemWindowInsetBottom());
            return in.consumeSystemWindowInsets();
        });
        if (b == null && Build.VERSION.SDK_INT >= 33) requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
    }

    // ------------------------------------------------------------ 开不起来时自救

    /**
     * 有用户开 APP 一直白屏（小米 14 Pro、HyperOS 2）。开启时先记下「开始」，画面跑满 3 秒才清掉：
     * 主执行绪或绘图卡住时清不掉，下次开启就改用简化画面（不用 RenderEffect、著色器）。
     * 当机时把错误存起来，下次开启显示，用户可以复制传给开发者。
     */
    private void boot() {
        android.content.SharedPreferences bp = getSharedPreferences("boot", 0);
        Ui.loadSafe(this);
        if (!bp.getBoolean("safeFix27", false)) {      // 2.7.0 以前常被误判成白屏而自动打开简化画面：升级后还原一次
            Ui.safe = false;
            bp.edit().putBoolean("safe", false).putBoolean("starting", false).putBoolean("safeFix27", true).commit();
        }
        boolean stuck = bp.getBoolean("starting", false) && !Ui.safe;
        if (stuck) { Ui.safe = true; bp.edit().putBoolean("safe", true).commit(); }
        bp.edit().putBoolean("starting", true).commit();   // 同步写入：卡住被强制关掉前一定要存好
        // 画面真的画出来（连续 3 帧）才清掉。原本是开启 3 秒后才清：3 秒内切去游戏、划掉 APP、或画面重建，
        // 下次开启都会被误判成卡住而改用简化画面
        View decor = getWindow().getDecorView();
        int[] frames = {0};
        android.view.ViewTreeObserver.OnDrawListener[] l = new android.view.ViewTreeObserver.OnDrawListener[1];
        l[0] = () -> {
            if (++frames[0] != 3) return;
            bp.edit().putBoolean("starting", false).apply();
            decor.post(() -> decor.getViewTreeObserver().removeOnDrawListener(l[0]));
        };
        decor.getViewTreeObserver().addOnDrawListener(l[0]);
        String crash = bp.getString("crash", null);
        Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            java.io.StringWriter w = new java.io.StringWriter();
            e.printStackTrace(new java.io.PrintWriter(w));
            String s = "APP " + versionName() + "，Android " + Build.VERSION.RELEASE + "，" + Build.MANUFACTURER + " " + Build.MODEL
                    + "，执行绪 " + t.getName() + "\n" + w;
            bp.edit().putString("crash", s.length() > 6000 ? s.substring(0, 6000) : s).commit();
            if (prev != null) prev.uncaughtException(t, e);
        });
        if (crash != null || stuck) bootH.post(() -> {
            if (isFinishing() || isDestroyed()) return;
            bp.edit().remove("crash").apply();
            String msg = crash != null ? "上次 APP 发生错误而关闭。请按「复制」把错误内容传给开发者。\n\n" + crash
                                       : "上次开启时画面卡住，已自动改用简化画面（不显示玻璃特效）。可以在「设定 → 外观」关掉简化画面。";
            AlertDialog.Builder d = new AlertDialog.Builder(this).setTitle(crash != null ? "APP 上次关闭了" : "已改用简化画面").setMessage(msg)
                    .setPositiveButton("好", null);
            if (crash != null) d.setNeutralButton("复制", (x, y) -> {
                android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                cm.setPrimaryClip(android.content.ClipData.newPlainText("错误", crash));
                toast("已复制");
            });
            d.show();
        });
    }

    private String versionName() {
        try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionName; }
        catch (Exception e) { return "?"; }
    }

    @Override protected void onSaveInstanceState(Bundle b) { super.onSaveInstanceState(b); b.putInt("tab", tab); b.putBoolean("veil", updateCover != null); }
    @Override protected void onResume() { super.onResume(); if (updateCover == null) updatePromptArmed = true; build(); if (veil != null) veil.refresh(); if (grow != null) shrinkSoon(); usb.add(this); flash.add(flashListener); usb.connect(true); update.changed = this::showUpdate; update.check(false); h.post(tick); }
    @Override protected void onPause() { if (!grown) dropGrow(); h.removeCallbacksAndMessages(null); usb.remove(this); flash.remove(flashListener); update.changed = null; waiting = false; super.onPause(); }
    @Override public void onBackPressed() {
        if (grow != null) return;                        // 转场中
        if (updateCover != null) { if (update.forced()) super.onBackPressed(); else closeUpdate(); }
        else if (sheet != null) closeSheet(0);
        else if (cover != null) closeSwitcher();
        else if (tab != 0) show(0);
        else super.onBackPressed();
    }

    // ------------------------------------------------------------ 骨架

    private View layout() {
        root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000);              // 面板打开时页面缩小，露出的四角是黑色（和 iOS 一样）
        stage = new FrameLayout(this);
        stage.setBackgroundColor(ui.bg);                  // 浮层玻璃（标签列、面板、返回键）折射的就是 stage
        stage.setOutlineProvider(new android.view.ViewOutlineProvider() {
            @Override public void getOutline(View v, android.graphics.Outline o) { o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), stageCorner); }
        });
        int width = Math.min(getResources().getDisplayMetrics().widthPixels, ui.px(560));
        for (int i = 0; i < TABS; i++) {
            roots[i] = new FrameLayout(this);
            pages[i] = scroller();
            roots[i].addView(pages[i], new FrameLayout.LayoutParams(width, -1, Gravity.CENTER_HORIZONTAL));
            navBars[i] = navBar(TITLES[i]);
            roots[i].addView(navBars[i], new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));
            stage.addView(roots[i], new FrameLayout.LayoutParams(-1, -1));
        }
        root.addView(stage, new FrameLayout.LayoutParams(-1, -1));

        // 横屏高度不够，写入提示和标签列排成一行
        land = getResources().getDisplayMetrics().widthPixels > getResources().getDisplayMetrics().heightPixels;
        dock = land ? ui.line() : ui.column();
        dock.setGravity(Gravity.CENTER);
        dock.setClipChildren(false);
        dock.setClipToPadding(false);
        dock.addView(tabBar(), Ui.lp(-2, -2, 0));
        root.addView(dock, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        insets(0, 0, 0, 0);
        return root;
    }

    /** 方案 A：固定的应用标题栏，右上角是帮助。 */
    private View navBar(String name) {
        FrameLayout bar = new FrameLayout(this);
        bar.setBackgroundColor(ui.bg);
        LinearLayout row = ui.line();
        row.setPadding(ui.px(20), 0, ui.px(14), 0);
        TextView t = ui.text("神映", 20, ui.text, true);
        row.addView(t, Ui.lp(0, -2, 1));
        TextView help = ui.text("?", 18, ui.sub, true);
        help.setGravity(Gravity.CENTER);
        help.setContentDescription("使用帮助");
        help.setBackground(ui.ripple(ui.card, 999));
        help.setClickable(true);
        help.setFocusable(true);
        help.setOnClickListener(v -> showHelp());
        row.addView(help, Ui.lp(ui.px(36), ui.px(36), 0));
        bar.addView(row, new FrameLayout.LayoutParams(-1, ui.px(44), Gravity.BOTTOM));
        return bar;
    }

    private android.graphics.drawable.Drawable hairline() {
        android.graphics.drawable.LayerDrawable l = new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[]{new android.graphics.drawable.ColorDrawable(ui.line)});
        l.setLayerGravity(0, Gravity.BOTTOM | Gravity.FILL_HORIZONTAL);
        l.setLayerHeight(0, Math.max(1, Math.round(ui.dp / 3)));
        return l;
    }

    /** 大标题卷出去的程度决定标题列的透明度：底色先出现，小标题跟著淡入并微微上移。 */
    private void collapse(View bar, int y) {
        float k = Math.max(0, Math.min(1, (y - ui.px(26)) / (float) ui.px(22)));
        bar.getBackground().setAlpha(Math.round(255 * k));
        View t = ((ViewGroup) bar).getChildAt(0);
        t.setAlpha(k);
        t.setTranslationY((1 - k) * ui.px(6));
        bar.setVisibility(k > 0 ? View.VISIBLE : View.INVISIBLE);
    }

    private BounceScroll scroller() {
        BounceScroll v = new BounceScroll(this);
        v.setVerticalFadingEdgeEnabled(false);
        v.setClipToPadding(false);                        // 卡片的投影会伸进左右留白，不能被裁掉
        v.setClipChildren(false);
        return v;
    }

    // ------------------------------------------------------------ 标签列：按住会浮起一片透镜，可以左右拖到其他分页

    private View tabBar() {
        // 五格要放得进窄手机；横屏时左边还要留位置给「写入」提示
        int pad = ui.px(5), room = getResources().getDisplayMetrics().widthPixels - ui.px(land ? 400 : 40) - 2 * pad;
        int tw = Math.max(ui.px(land ? 52 : 56), Math.min(ui.px(92), room / TABS));
        tabFrame = new DragFrame(this);
        tabFrame.setClipChildren(false);
        bar = new GlassView(ui, stage, -1, ui.glassTop).floating();
        FrameLayout track = new FrameLayout(this);
        track.setPadding(pad, pad, pad, pad);
        track.setClipChildren(false);
        track.setClipToPadding(false);
        bar.setClipChildren(false);
        pill = new Ui.Pill(TABS, ui.dark ? 0x2EFFFFFF : 0x1A000000, pad, 0);   // 平常的选取底色
        track.setBackground(pill);
        items = ui.line();
        int[] icons = {R.drawable.ic_game, R.drawable.ic_stick, R.drawable.ic_trace, R.drawable.ic_bolt, R.drawable.ic_tune};
        String[] names = {"控制", "曲线", "轨迹", "烧录", "设定"};
        for (int i = 0; i < TABS; i++) {
            int k = i;
            tabs[i] = ui.iconButton(icons[i], names[i], ui.text, () -> show(k));   // 只给无障碍服务用，触控由 tabFrame 处理
            tabs[i].setBackground(null);
            items.addView(tabs[i], Ui.lp(tw, -2, 0));
        }
        // 透镜放在图示下面，折射的是背景照片；滑过的图示自己放大，看起来像被透镜放大
        lens = new GlassView(ui, stage, -1, ui.dark ? 0x00FFFFFF : 0x66FFFFFF).lens();   // 清玻璃，不提亮
        lens.setAlpha(1);                                 // 选取的分页平常就有一片透镜，按住时放大
        track.addView(lens, new FrameLayout.LayoutParams(tw, -1));
        track.addView(items, new FrameLayout.LayoutParams(-2, -1));   // 两个都 MATCH_PARENT，FrameLayout 才会把透镜量成标签列内侧的高度
        bar.addView(track);
        tabFrame.addView(bar, new FrameLayout.LayoutParams(-2, -2));

        pos = new Spring(.34f, .78f, .002f, v -> {
            pill.set(v, pill.alpha);
            lens.setTranslationX(v * tw);
            float stretch = Math.min(.16f, Math.abs(pos.velocity) * .025f);   // 移动越快拉得越长
            float base = 1 + .2f * lift.value;
            lens.setScaleX(base * (1 + stretch));
            lens.setScaleY(base * (1 - stretch * .5f));
            magnify();
            int n = Math.max(0, Math.min(TABS - 1, Math.round(v)));
            if (n != shown) {
                shown = n;
                for (int i = 0; i < TABS; i++) Ui.recolor(tabs[i], i == n ? ui.accent : ui.text);
                if (lifted) Ui.tick(tabFrame);
            }
        });
        lift = new Spring(.3f, .65f, .002f, v -> {
            pill.set(pill.pos, 0);
            lens.setScaleX(1 + .2f * v);
            lens.setScaleY(1 + .2f * v);
            magnify();
        });
        tabFrame.drag = new DragFrame.Drag() {
            float offset;
            float at(float x) { return (x - bar.getLeft() - pad - tw / 2f) / tw; }
            @Override public boolean grab(float x, float y) {
                lifted = true;
                lift.to(1);
                int k = Math.max(0, Math.min(TABS - 1, Math.round(at(x))));
                if (k != Math.round(pos.target)) pos.to(k);  // 按到别的分页：透镜先滑过去
                offset = pos.target - at(x);
                return true;
            }
            @Override public void move(float x, float y, float dx, float dy) {
                float t = at(x) + offset;
                if (t < 0) t = -Spring.rubber(-t * tw, bar.getWidth()) / tw;
                else if (t > TABS - 1) t = TABS - 1 + Spring.rubber((t - TABS + 1) * tw, bar.getWidth()) / tw;
                pos.to(t);
            }
            @Override public void end(float vx, float vy) {
                lifted = false;
                int k = Math.max(0, Math.min(TABS - 1, Math.round(pos.target + vx / tw * .06f)));
                pos.to(k);
                lift.to(0);
                show(k);
            }
        };
        pos.snap(tab);
        lift.snap(0);
        return tabFrame;
    }

    /** 透镜浮起时，它正下方的图示跟著放大。 */
    private void magnify() {
        if (lift == null || pos == null) return;
        for (int i = 0; i < TABS; i++) {
            float k = 1 + .14f * lift.value * Math.max(0, 1 - Math.abs(i - pos.value));
            tabs[i].setScaleX(k);
            tabs[i].setScaleY(k);
        }
    }

    private void insets(int l, int t, int r, int b) {
        insetTop = t;
        insetBottom = b;
        for (ScrollView p : pages) { p.setPadding(ui.px(20) + l, 0, ui.px(20) + r, 0); if (p.getChildCount() > 0) pad(p.getChildAt(0)); }
        dock.setPadding(l, ui.px(12), r, Math.max(b, ui.px(8)) + ui.px(8));
        for (View bar : navBars) if (bar != null) bar.getLayoutParams().height = t + ui.px(44);
        if (updateCover != null) h.post(() -> { dropUpdate(); updateStill = true; showUpdate(); });   // 边界变了：重排
    }

    /** 上下留白放在内容里，卷动时才会从状态列和玻璃底下穿过。 */
    private void pad(View content) {
        content.setPadding(0, insetTop + ui.px(44) + ui.px(land ? 8 : 20), 0, insetBottom + ui.px(land ? 96 : 164));
    }

    private void show(int k) {
        int from = tab;
        boolean change = k != from;
        if (change && cover != null) dropSwitcher();
        if (flip != null) { flip.stop(); settle(); }
        tab = k;
        for (int i = 0; i < TABS; i++) {
            roots[i].setVisibility(i == k || change && i == from ? View.VISIBLE : View.GONE);
            tabs[i].setSelected(i == k);
        }
        if (!lifted && Math.round(pos.target) != k) pos.to(k);
        if (!change) return;
        // 视差推入：新页从标签的方向整页推进来，旧页只往反方向退三成并淡出；背景图不动（用 design/tab-motion.html 选的）
        View in = roots[k], out = roots[from];
        in.bringToFront();                               // 新页要盖在旧页上面，往左切时也一样
        float d = (k > from ? 1 : -1) * Math.max(1, root.getWidth());
        flip = new Spring(.5f, 1, .001f, p -> {
            in.setTranslationX(d * (1 - p));
            out.setTranslationX(-.3f * d * p);
            out.setAlpha(Math.max(0, 1 - p));            // 一路淡到全透明，结束时藏起来才不会突然消失
        });
        flip.snap(0);
        flip.then(this::settle).to(1);
    }

    /** 换页动画结束或被打断：藏起旧分页，全部归位。 */
    private void settle() {
        flip = null;
        for (int i = 0; i < TABS; i++) {
            View v = roots[i];
            v.setTranslationX(0);
            v.setScaleX(1);
            v.setScaleY(1);
            v.setAlpha(1);
            v.setVisibility(i == tab ? View.VISIBLE : View.GONE);
        }
    }

    private LinearLayout page(int i) {
        LinearLayout l = ui.column();
        l.setClipChildren(false);
        pad(l);
        int y = pages[i].getScrollY();
        pages[i].removeAllViews();
        pages[i].addView(l, new FrameLayout.LayoutParams(-1, -2));
        pages[i].post(() -> pages[i].scrollTo(0, y));
        return l;
    }

    private void title(LinearLayout to, String s, View action) {
        LinearLayout row = ui.line();
        row.setPadding(ui.px(4), 0, 0, ui.px(16));
        row.setMinimumHeight(ui.px(64));
        TextView t = ui.text(s, 34, ui.text, true);
        t.setLetterSpacing(-.01f);
        row.addView(t, Ui.lp(0, -2, 1));
        if (action != null) row.addView(action, Ui.lp(ui.px(48), ui.px(48), 0));
        to.addView(row);
    }

    private void build() {
        buildControl();
        buildCurve();
        buildHand();
        buildFlash();
        buildSettings();
        if (cover != null) fillSwitcher();
        show(tab);
        onStatus();
    }

    private void choose(int i) { store.selected = i; store.save(); build(); }
    private void changed() { store.save(); onStatus(); }

    /** 读取最新系统截图并发给电脑；第一次先申请相册读取权限。 */
    private void sendShotToPc() {
        if (!ShotSource.permitted(this)) {
            pendingShot = this::startShotLink;
            requestPermissions(new String[]{ShotSource.readPermission()}, 4301);
            return;
        }
        startShotLink();
    }

    private void startShotLink() {
        try {
            startForegroundService(new Intent(this, PcLinkService.class));
            toast("正在把最新截图发送到电脑…");
        } catch (RuntimeException e) {
            toast("无法启动发送：" + e.getMessage());
        }
    }

    private void startShotLink(Uri uri) {
        if (uri == null) return;
        try {
            Intent i = new Intent(this, PcLinkService.class).putExtra("imageUri", uri.toString());
            startForegroundService(i);
            toast("正在把选择的图片发送到电脑…");
        } catch (RuntimeException e) {
            toast("无法启动发送：" + e.getMessage());
        }
    }

    /** 从系统图片选择器选一张游戏画面，不需要相册整体权限。 */
    private void pickShotFromGallery() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("image/*");
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivityForResult(i, REQ_PICK_SHOT);
        } catch (RuntimeException e) {
            toast("没有可用的相册/文件选择器");
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK_SHOT) return;
        if (resultCode == RESULT_OK && data != null && data.getData() != null) startShotLink(data.getData());
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != 4301) return;
        Runnable r = pendingShot;
        pendingShot = null;
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            if (r != null) r.run();
        } else {
            toast("需要允许读取照片/截图才能发送；请在系统设置里允许本 APP 访问相册");
        }
    }

    // ------------------------------------------------------------ 控制

    private FrameLayout tile(LinearLayout content) {
        FrameLayout g = new FrameLayout(this);
        g.setBackground(ui.ripple(ui.card, 26));
        content.setPadding(ui.px(20), ui.px(18), ui.px(20), ui.px(18));
        g.addView(content, new FrameLayout.LayoutParams(-1, -1));
        return g;
    }

    private void buildControl() {
        LinearLayout l = page(0);                       // 控制页不放大标题，直接从状态卡片开始

        LinearLayout left = ui.column(), top = ui.line();
        statusDot = new View(this);
        statusDot.setBackground(ui.round(ui.sub, 999));
        LinearLayout.LayoutParams dp = Ui.lp(ui.px(10), ui.px(10), 0);
        dp.rightMargin = ui.px(10);
        top.addView(statusDot, dp);
        state = ui.text("", 20, ui.text, true);
        top.addView(state, Ui.lp(0, -2, 1));
        left.addView(top);
        mode = ui.text("", 15, ui.sub, false);
        mode.setPadding(ui.px(20), ui.px(3), 0, 0);
        left.addView(mode);

        LinearLayout right = ui.column();
        right.setGravity(Gravity.END);
        fwChip = ui.text("", 13, ui.good, true);
        fwChip.setPadding(ui.px(10), ui.px(4), ui.px(10), ui.px(4));
        fwChip.setBackground(ui.round(0xFFEAF7EF, 999));
        fwChip.setClickable(true);
        fwChip.setOnClickListener(v -> { if (fwOld()) show(T_FLASH); });
        right.addView(fwChip);
        connectDetail = ui.text("连接详情 ›", 14, ui.accent, true);
        connectDetail.setPadding(ui.px(4), ui.px(12), 0, ui.px(4));
        connectDetail.setClickable(true);
        connectDetail.setFocusable(true);
        connectDetail.setOnClickListener(v -> showConnectionDetails());
        right.addView(connectDetail);

        LinearLayout statusRow = ui.line();
        statusRow.addView(left, new LinearLayout.LayoutParams(0, -2, 1));
        statusRow.addView(right);
        FrameLayout hero = tile(statusRow);
        hero.setBackground(ui.round(ui.card, 26));
        l.addView(hero, Ui.lp(-1, -2, 0));

        gameSlot = new FrameLayout(this);               // 换游戏时新旧卡片在这里叠著做视差推入
        gameSlot.setClipChildren(false);
        if (swap != null) swap.stop();
        gameTile = gameTile(store.current(), -1);
        gameSlot.addView(gameTile, new FrameLayout.LayoutParams(-1, -2));
        LinearLayout.LayoutParams gp = Ui.lp(-1, -2, 0);
        gp.topMargin = ui.px(12);
        l.addView(gameSlot, gp);

        boolean allowed = Settings.canDrawOverlays(this), running = OverlayService.running;
        Intent service = new Intent(this, OverlayService.class);
        SlideToConfirm start = new SlideToConfirm(ui, allowed ? "滑动启动悬浮球" : "滑动允许显示悬浮窗", "正在启动", "悬浮球已启动", running && allowed, s -> {
            if (!Settings.canDrawOverlays(this)) {      // 没有权限：打开设定页，回来时重建
                startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())));
                h.postDelayed(s::unlock, 800);
                return;
            }
            startForegroundService(service);
            waitRunning(s, 0);
        }, () -> stopService(service));
        LinearLayout floatCard = ui.column();
        LinearLayout floatHead = ui.line();
        floatHead.addView(ui.text("悬浮球", 13, ui.sub, false));
        floatHead.addView(new Space(this), Ui.lp(0, 1, 1));
        floatHead.addView(ui.text("拖动到不挡按键的位置", 13, ui.sub, false));
        floatCard.addView(floatHead);
        int m = ui.px(16);
        LinearLayout.LayoutParams sp = Ui.lp(-1, -2, 0);
        sp.setMargins(-m, ui.px(4), -m, -ui.px(14));   // 抵掉控件四周给玻璃的留白
        floatCard.addView(start, sp);
        TextView hint = ui.text("", 13, ui.sub, false);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(ui.px(16), ui.px(10), ui.px(16), 0);
        Runnable say = () -> hint.setText(!Settings.canDrawOverlays(this) ? "悬浮球和游戏游标要显示在游戏上方，需要这项权限。"
                : start.done() ? "进入游戏后点悬浮球，就能调整键位。点右边的勾停止悬浮球。" : "滑到最右边启动。启动后再进入游戏，点悬浮球就能调整键位。");
        start.changed = say;
        say.run();
        floatCard.addView(hint, Ui.lp(-1, -2, 0));
        FrameLayout floatTile = tile(floatCard);
        LinearLayout.LayoutParams fp = Ui.lp(-1, -2, 0);
        fp.topMargin = ui.px(12);
        l.addView(floatTile, fp);
    }

    // ------------------------------------------------------------ 游戏卡片：控制页一张，切换页每个游戏一张，版面相同

    /** at = -1：控制页那张，点了打开切换页；否则是切换页第 at 个游戏，点了选用。 */
    private View gameTile(Profile p, int at) {
        boolean main = at < 0, on = main || at == store.selected;
        LinearLayout game = ui.column(), head = ui.line();
        head.setMinimumHeight(ui.px(36));
        if (main) {
            LinearLayout top = ui.line();
            top.setMinimumHeight(ui.px(36));
            top.addView(ui.text("当前游戏", 13, ui.sub, false), Ui.lp(0, -2, 1));
            GlassView swap = new GlassView(ui, null, -1, ui.glassTop).clear();
            LinearLayout in = ui.line();
            in.setPadding(ui.px(14), ui.px(7), ui.px(10), ui.px(7));
            in.addView(ui.text("切换", 15, ui.text, true));
            LinearLayout.LayoutParams ip = Ui.lp(ui.px(13), ui.px(13), 0);
            ip.leftMargin = ui.px(3);
            in.addView(ui.icon(R.drawable.ic_chevron, ui.text), ip);
            swap.addView(in);
            swap.setContentDescription("切换游戏");
            swap.setOnClickListener(v -> openSwitcher());
            GlassView.springy(swap);
            top.addView(swap);
            game.addView(top);
        }
        if (!main && on) {
            ImageView check = ui.icon(R.drawable.ic_check, ui.accent);
            LinearLayout.LayoutParams cp = Ui.lp(ui.px(22), ui.px(22), 0);
            cp.rightMargin = ui.px(8);
            head.addView(check, cp);
        }
        TextView name = ui.text(p.name, main ? 22 : 20, on && !main ? ui.accent : ui.text, true);
        name.setSingleLine();
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        name.setMaxWidth(ui.px(main ? 170 : 200));
        head.addView(name, Ui.lp(-2, -2, 0));
        if (main) {
            TextView count = ui.text(p.nodes.size() + " 个按键", 15, ui.sub, false);
            count.setPadding(ui.px(10), ui.px(2), 0, 0);
            head.addView(count);
        }
        head.addView(new Space(this), Ui.lp(0, 1, 1));
        if (!main) {
            head.addView(ui.text(p.nodes.size() + " 个按键", 15, ui.sub, false));
            ImageView tune = ui.icon(R.drawable.ic_tune, ui.accent);
            tune.setContentDescription(p.name + " 的设定");
            tune.setBackground(ui.ripple(0, 999));
            int pad = ui.px(9);
            tune.setPadding(pad, pad, pad, pad);
            tune.setOnClickListener(v -> gameSheet(p));
            LinearLayout.LayoutParams tp = Ui.lp(ui.px(42), ui.px(42), 0);
            tp.setMargins(ui.px(4), -ui.px(8), -ui.px(10), -ui.px(8));
            head.addView(tune, tp);
        }
        game.addView(head);
        LinearLayout.LayoutParams mp = Ui.lp(-1, -2, 0);
        mp.topMargin = ui.px(14);
        MapView map = new MapView(ui, p);
        map.setBackground(ui.round(ui.dark ? 0xFF2C2C2E : 0xFFF2F2F7, 18));
        game.addView(map, mp);
        if (main) {
            LinearLayout wr = ui.line();
            wr.setPadding(0, ui.px(12), 0, 0);
            writeIcon = ui.icon(R.drawable.ic_check, ui.good);
            LinearLayout.LayoutParams ip = Ui.lp(ui.px(18), ui.px(18), 0);
            ip.rightMargin = ui.px(6);
            wr.addView(writeIcon, ip);
            syncText = ui.text("", 14, ui.sub, false);
            wr.addView(syncText, Ui.lp(0, -2, 1));
            read = ui.button("读回", false, this::readBack);
            read.setVisibility(View.GONE);
            wr.addView(read);
            write = ui.button("写入", false, this::send);
            wr.addView(write);
            game.addView(wr);
            LinearLayout shots = ui.line();
            Button shot = ui.button("发送最新截图", false, this::sendShotToPc);
            Button pick = ui.button("从相册选图", false, this::pickShotFromGallery);
            shots.addView(shot, Ui.lp(0, -2, 1));
            LinearLayout.LayoutParams plp = Ui.lp(0, -2, 1);
            plp.leftMargin = ui.px(8);
            shots.addView(pick, plp);
            LinearLayout.LayoutParams sp = Ui.lp(-1, -2, 0);
            sp.topMargin = ui.px(12);
            game.addView(shots, sp);
            TextView shotNote = ui.text("先系统截图再发送，或从相册选一张游戏画面", 13, ui.sub, false);
            shotNote.setPadding(ui.px(4), ui.px(8), 0, 0);
            game.addView(shotNote);
        }
        FrameLayout t = tile(game);
        if (main) {
            t.setOnClickListener(v -> openSwitcher());
            t.setContentDescription("当前游戏：" + p.name + "，点一下切换游戏");
        } else {
            t.setOnClickListener(v -> { Ui.tick(v); pick(at); });
            t.setContentDescription(p.name + (on ? "，使用中" : "，点一下使用"));
        }
        GlassView.springy(t);
        return t;
    }

    // ------------------------------------------------------------ 游戏切换页：缩放推入，选好后控制页的卡片用视差推入换掉

    private void openSwitcher() {
        if (cover != null || tab != 0) return;
        FrameLayout host = roots[0];
        ScrollView under = pages[0];
        cover = new FrameLayout(this);
        cover.setClipChildren(false);
        BounceScroll sc = scroller();
        LinearLayout l = ui.column();
        l.setClipChildren(false);
        pad(l);
        l.addView(new Space(this), Ui.lp(-1, ui.px(48), 0));
        GlassView add = new GlassView(ui, null, -1, ui.glassTop).clear();
        add.addView(ui.icon(R.drawable.ic_plus, ui.text), new FrameLayout.LayoutParams(ui.px(24), ui.px(24), Gravity.CENTER));
        add.setContentDescription("新增游戏");
        add.setOnClickListener(v -> ask("新增游戏", "", n -> { Profile g = Profile.defaults(n); g.toggleCode = store.toggleCode; g.cursorHold = store.cursorHold; store.profiles.add(g); pick(store.profiles.size() - 1); }));
        GlassView.springy(add);
        title(l, "选择游戏", add);
        coverList = ui.column();
        coverList.setClipChildren(false);
        l.addView(coverList, Ui.lp(-1, -2, 0));
        TextView t = ui.text("点卡片使用这套键位，点右上的图示改名、复制、删除或调整设定。", 15, ui.sub, false);
        t.setPadding(ui.px(16), ui.px(12), ui.px(16), 0);
        l.addView(t);
        sc.addView(l, new FrameLayout.LayoutParams(-1, -2));
        sc.setPadding(under.getPaddingLeft(), 0, under.getPaddingRight(), 0);
        cover.addView(sc, new FrameLayout.LayoutParams(under.getLayoutParams()));
        host.addView(cover, new FrameLayout.LayoutParams(-1, -1));
        coverBack = backButton(this::closeSwitcher);
        fillSwitcher();
        // 缩放推入：切换页从 90% 放大进来，控制页放大到 108% 同时淡出
        zoom = zoomSpring(.85f);
        zoom.snap(0);
        zoom.to(1);
    }

    private Spring zoomSpring(float damping) {
        FrameLayout c = cover;
        ScrollView under = pages[0];
        return new Spring(.45f, damping, .001f, p -> {
            float q = Math.max(0, Math.min(1, p));
            c.setScaleX(1 - .1f * (1 - p));
            c.setScaleY(1 - .1f * (1 - p));
            c.setAlpha(q);
            if (coverBack != null) coverBack.setAlpha(q);
            under.setScaleX(1 + .08f * p);
            under.setScaleY(1 + .08f * p);
            under.setAlpha(Math.max(0, 1 - q * 1.5f));
        });
    }

    private void fillSwitcher() {
        coverList.removeAllViews();
        for (int i = 0; i < store.profiles.size(); i++) {
            LinearLayout.LayoutParams lp = Ui.lp(-1, -2, 0);
            if (i > 0) lp.topMargin = ui.px(12);
            coverList.addView(gameTile(store.profiles.get(i), i), lp);
        }
    }

    /** 关掉切换页：反向缩放回控制页，不回弹。 */
    private void closeSwitcher() {
        if (cover == null) return;
        FrameLayout c = cover;
        float v = zoom.value, speed = zoom.velocity;
        zoom.stop();
        zoom = zoomSpring(1);
        zoom.value = v;
        zoom.then(() -> { if (c == cover) dropSwitcher(); }).to(0, speed);
    }

    private void dropSwitcher() {
        if (zoom != null) zoom.stop();
        ((ViewGroup) cover.getParent()).removeView(cover);
        cover = null;
        coverList = null;
        root.removeView(coverBack);
        coverBack = null;
        View u = pages[0];
        u.setScaleX(1);
        u.setScaleY(1);
        u.setAlpha(1);
    }

    private void pick(int i) {
        boolean change = i != store.selected;
        store.selected = i;
        store.save();
        closeSwitcher();
        if (!change) return;
        buildSettings();                                // 呼出游标按键的冲突提示跟著游戏变
        onStatus();
        h.postDelayed(this::swapGame, 160);             // 等控制页浮现一点再推，才看得到
    }

    /** 视差推入：新卡片从右边整个推进来，旧卡片往左退三成并淡出。 */
    private void swapGame() {
        if (gameSlot == null) return;
        if (swap != null) swap.stop();
        for (int k = gameSlot.getChildCount() - 1; k >= 0; k--)   // 上一次还没推完的直接收掉
            if (gameSlot.getChildAt(k) != gameTile) gameSlot.removeViewAt(k);
        View old = gameTile;
        old.setTranslationX(0);
        old.setAlpha(1);
        View nu = gameTile(store.current(), -1);
        gameSlot.addView(nu, new FrameLayout.LayoutParams(-1, -2));
        gameTile = nu;
        onStatus();
        float w = Math.max(1, root.getWidth());
        FrameLayout slot = gameSlot;
        swap = new Spring(.5f, 1, .001f, p -> {
            nu.setTranslationX(w * (1 - p));
            old.setTranslationX(-.3f * w * p);
            old.setAlpha(Math.max(0, 1 - p));
        });
        swap.snap(0);
        swap.then(() -> slot.removeView(old)).to(1);
    }

    private void gameSheet(Profile p) {
        LinearLayout set = openSheet(p.name);
        sheetGame = p;
        ui.groupColor = ui.dark ? 0xFF2C2C2E : 0xFFFFFFFF;  // 面板里的分组比面板亮一层
        if (p.lookOn) ui.lookSettings(set, p, this::changed);
        if (p.joyOn) {
            Ui.Group g = ui.group(set, "移动", ui.groupColor);
            ui.toggle(g, R.drawable.ic_run, GREEN, "Shift 奔跑", null, p.sprintOn, v -> { p.sprintOn = v; changed(); });
            ui.slider(g, -1, 0, "奔跑时斜向角度", "%.0f°", p.sprintAngle, 0, 80, false, v -> p.sprintAngle = Math.round(v), this::changed);
            ui.footer(set, "给轮盘正上方有奔跑钮的游戏用。开启后到游戏里的编辑画面对准位置。");
        }
        Ui.Group g = ui.group(set, "管理", ui.groupColor);
        actionRow(g, "改名", ui.accent, () -> ask("改名", p.name, s -> { p.name = s; store.save(); closeSheet(0); build(); }));
        actionRow(g, "复制", ui.accent, () -> {
            Profile k = new Profile();
            k.copyFrom(p);
            k.name = p.name + " 副本";
            int at = store.profiles.indexOf(p) + 1;
            store.profiles.add(at, k);
            closeSheet(0);
            choose(at);
        });
        if (store.profiles.size() > 1) actionRow(g, "删除", ui.danger, () -> delete(p));
        ui.groupColor = ui.card;
    }

    /** 只有文字的一列（iOS 的动作列）。 */
    private void actionRow(LinearLayout g, String name, int color, Runnable r) {
        LinearLayout row = ui.row(g, 0, 0, name);
        ((TextView) ((LinearLayout) row.getChildAt(0)).getChildAt(0)).setTextColor(color);
        ui.pressable(row, r);
    }

    private void delete(Profile g) {
        new AlertDialog.Builder(this).setTitle("删除「" + g.name + "」？").setMessage("这套键位会从手机移除，无法复原。")
                .setNegativeButton("取消", null).setPositiveButton("删除", (d, w) -> {
                    Profile now = store.current();
                    store.profiles.remove(g);
                    closeSheet(0);
                    choose(Math.max(0, store.profiles.indexOf(now)));
                }).show().getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(ui.danger);
    }

    /** 按键盘上的键（板子在编辑模式才会回报按键），或从清单点选。左键要用来点画面、滚轮没有按住状态，所以不能用。 */
    private void pickToggle() {
        java.util.List<Integer> codes = new java.util.ArrayList<>();
        java.util.List<String> names = new java.util.ArrayList<>();
        for (java.util.Map.Entry<Integer, String> e : Keys.ALL.entrySet())
            if (toggleAllowed(e.getKey())) { codes.add(e.getKey()); names.add(e.getValue()); }
        boolean live = usb.connected();
        AlertDialog d = new AlertDialog.Builder(this).setTitle(live ? "按一下键盘上要用的键，或从清单选" : "从清单选（接上 S3-B 后也可以直接按键盘）")
                .setNegativeButton("取消", null)
                .setSingleChoiceItems(names.toArray(new String[0]), codes.indexOf(store.toggleCode), (x, k) -> { x.dismiss(); setToggle(codes.get(k)); })
                .create();
        keyWait = c -> { d.dismiss(); setToggle(c); };
        d.setOnDismissListener(x -> { keyWait = null; if (usb.connected()) usb.send(UsbLink.SET_EDIT, (byte) 0); });
        d.show();
        if (live) usb.send(UsbLink.SET_EDIT, (byte) 1);
    }

    private static boolean toggleAllowed(int code) { return code != 0 && code != Keys.MOUSE_LEFT && code < 0xF5; }

    private void setToggle(int code) {
        boolean synced = usb.onBoard(store.current());
        store.setToggle(code);
        if (synced) send();                             // 板子上原本就是这份，直接更新；网页改过时留给使用者决定
        buildSettings();
        onStatus();
        toast("按「" + Keys.name(code) + "」显示／隐藏游戏游标");
    }

    private void setCursorHold(boolean hold) {
        if (hold == store.cursorHold) return;
        boolean synced = usb.onBoard(store.current());
        store.setCursorHold(hold);
        if (synced) send();
        buildSettings();
        onStatus();
        toast(hold ? "按住「" + Keys.name(store.toggleCode) + "」显示游戏游标，放开隐藏" : "按一下「" + Keys.name(store.toggleCode) + "」显示游戏游标，再按一下隐藏");
    }

    @Override public void onKey(int code, boolean down) {
        if (keyWait != null && down && toggleAllowed(code)) keyWait.accept(code);
    }

    // ------------------------------------------------------------ 轮盘曲线调节（与网页 CHY.html 1:1 同步）

    private void buildCurve() {
        joyCfg = JoyConfig.load(this);
        LinearLayout l = page(T_CURVE);
        title(l, "轮盘曲线", null);

        // 顶部连线与同步状态卡
        LinearLayout box = ui.column(), top = ui.line();
        curveDot = new View(this);
        curveDot.setBackground(ui.round(ui.sub, 999));
        LinearLayout.LayoutParams dp = Ui.lp(ui.px(10), ui.px(10), 0);
        dp.rightMargin = ui.px(10);
        top.addView(curveDot, dp);
        curveState = ui.text("", 20, ui.text, true);
        top.addView(curveState, Ui.lp(0, -2, 1));
        box.addView(top);
        curveHint = ui.text("", 15, ui.sub, false);
        curveHint.setPadding(ui.px(20), ui.px(3), 0, 0);
        box.addView(curveHint);
        FrameLayout hero = tile(box);
        hero.setOnClickListener(v -> {
            if (!usb.replying() || usb.fw < 0) return;
            if (!usb.joySupported()) show(T_FLASH);
            else if (!usb.joyOnBoard(joyCfg)) commitJoy(false);
        });
        l.addView(hero, Ui.lp(-1, -2, 0));

        // 深色玻璃轨迹即时预览卡片（呈现不规则贝塞尔／S 摆线／涡旋弧、游走椭圆、斜跑扇区与动态变速白点疏密）
        int high = land ? 196 : 228;
        FrameLayout card = new FrameLayout(this);
        card.setBackground(ui.round(0xFF050810, 26));
        card.setClipToOutline(true);
        HandSky sky = new HandSky(ui).center(.50f, .58f, Math.min(ui.px(320), ui.px(high)) * .28f);
        curvePreview = new JoyCurveView(ui);
        curvePreview.update(joyCfg);
        Ui glass = new Ui(this, true, true);
        glass.wall = sky;
        LinearLayout head = ui.column();
        head.setPadding(ui.px(18), ui.px(14), ui.px(104), 0);
        curveCardTitle = glass.text(joyCfg.summaryTitle(), 17, 0xFFFFFFFF, true);
        curveCardSub = glass.text(joyCfg.summaryDetail(), 12, 0xB8FFFFFF, false);
        curveCardSub.setPadding(0, ui.px(2), 0, 0);
        head.addView(curveCardTitle);
        head.addView(curveCardSub);
        Button reroll = glass.pane("换一组", false, () -> { if (curvePreview != null) curvePreview.nextSeed(); });
        FrameLayout.LayoutParams rp = new FrameLayout.LayoutParams(ui.px(78), ui.px(36), Gravity.TOP | Gravity.RIGHT);
        rp.topMargin = ui.px(13);
        rp.rightMargin = ui.px(14);
        card.addView(sky, new FrameLayout.LayoutParams(-1, ui.px(high)));
        card.addView(curvePreview, new FrameLayout.LayoutParams(-1, ui.px(high)));
        card.addView(head, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));
        card.addView(reroll, rp);
        card.setOnClickListener(v -> { if (curvePreview != null) curvePreview.nextSeed(); });
        LinearLayout.LayoutParams cp = Ui.lp(-1, -2, 0);
        cp.topMargin = ui.px(14);
        l.addView(card, cp);
        ui.footer(l, "点一下预览图或「换一组」可抽样下一笔随机轨迹；白点间距疏密代表单次滑动过程中的忽快忽慢速度变化，橙色扇区为斜向奔跑持续游走范围。");

        // 1. 拟真风格与滑动曲线算法
        Ui.Group gStyle = ui.group(l, "拟真风格与曲线算法");
        ui.segments(gStyle, "轮盘拟真风格", JoyConfig.STYLE_LABELS, joyCfg.style, k -> {
            joyCfg.applyPreset(k);
            commitJoy(true);
        });
        ui.segments(gStyle, "滑动曲线算法", JoyConfig.CURVE_LABELS, joyCfg.curveAlgo, c -> {
            boolean needRebuild = (joyCfg.style == JoyConfig.JOY_CLASSIC) && ((joyCfg.curveAlgo == 0) != (c == 0));
            joyCfg.curveAlgo = c;
            if (c > 0 && joyCfg.arcPct == 0) joyCfg.arcPct = 55;
            commitJoy(needRebuild);
        });
        ui.footer(l, JoyConfig.STYLE_NOTES[joyCfg.style] + "\n• 当前曲线：" + JoyConfig.CURVE_NOTES[joyCfg.curveAlgo]);

        // 2. 轨迹细节与动态变速
        Ui.Group gTune = ui.group(l, "轨迹与动态变速微调");
        if (joyCfg.style > 0) {
            curveSlider(gTune, R.drawable.ic_stick, BLUE, "圈幅与圆心游走", 0, 100, 1, joyCfg.roamPct,
                    v -> v + "%", v -> { joyCfg.roamPct = v; refreshCurvePreview(); });
            curveSlider(gTune, R.drawable.ic_flip, GREEN, "方向随机偏角", 0, 25, 1, joyCfg.angleDeg,
                    v -> v + "°", v -> { joyCfg.angleDeg = v; refreshCurvePreview(); });
        }
        if (joyCfg.style > 0 || joyCfg.curveAlgo > 0) {
            curveSlider(gTune, R.drawable.ic_wave, PURPLE, "曲线弯曲与不规则度", 0, 100, 1, joyCfg.arcPct,
                    v -> v + "%", v -> { joyCfg.arcPct = v; refreshCurvePreview(); });
        }
        if (joyCfg.style > 0) {
            curveSlider(gTune, R.drawable.ic_bolt, ORANGE, "整体跟手速度", 10, 100, 1, joyCfg.speedPct,
                    v -> v + "%", v -> { joyCfg.speedPct = v; refreshCurvePreview(); });
        }
        curveSlider(gTune, R.drawable.ic_swipe, INDIGO, "滑动速度随机变化", 0, 100, 1, joyCfg.speedVar,
                v -> v == 0 ? "固定" : v + "%", v -> { joyCfg.speedVar = v; refreshCurvePreview(); });
        ui.footer(l, "控制单次滑动过程中的忽快忽慢程度（起手爆发、中途微顿与次段加速）以及每笔快慢差异，拒绝固定等速滑动；不规则度控制贝塞尔双控点歪斜与 S 摆线波幅；卡门缝需要极高直线精准度时可调小方向偏角。");

        // 3. 斜向奔跑持续游走与延迟抬手开关
        Ui.Group gRun = ui.group(l, "斜向奔跑与延迟抬手");
        curveSlider(gRun, R.drawable.ic_run, GREEN, "斜向奔跑随机范围", 0, 30, 1, joyCfg.sprintJitter,
                v -> v == 0 ? "关闭" : "±" + v + "°", v -> { joyCfg.sprintJitter = v; refreshCurvePreview(); });
        ui.toggle(gRun, R.drawable.ic_dot, BLUE, "轮盘延迟抬手", "放开键盘后暂不抬指，期内按新键直接滑过去", joyCfg.holdMs > 0, on -> {
            if (on) joyCfg.holdMs = joyCfg.holdMem > 0 ? joyCfg.holdMem : 300;
            else { if (joyCfg.holdMs > 0) joyCfg.holdMem = joyCfg.holdMs; joyCfg.holdMs = 0; }
            commitJoy(true);
        });
        if (joyCfg.holdMs > 0) {
            curveSlider(gRun, -1, 0, "延迟抬手时间", 40, 2000, 20, joyCfg.holdMs,
                    v -> v + " ms", v -> { joyCfg.holdMs = v; joyCfg.holdMem = v; refreshCurvePreview(); });
        }
        ui.footer(l, "• 斜向奔跑：单次按住 Shift＋左前／右前期间，角度在设定范围内持续平滑往复游走，而非只在按下瞬间抽一次；0° 为固定角度。\n"
                + "• 延迟抬手：模拟真手拇指不频繁离屏，放开方向键后先滑回轮盘中心死区（角色立即停步），在延迟时间内按其他方向键会直接沿不规则曲线滑过去而不重新抬手按下；逾时未按键才抬起手指。");

        // 4. 恢复预设参数按钮
        Ui.Group gReset = ui.group(l, null);
        ((LinearLayout.LayoutParams) gReset.getLayoutParams()).topMargin = ui.px(22);
        ui.link(gReset, R.drawable.ic_undo, GRAY, "恢复此档预设参数", null, () -> {
            joyCfg.applyPreset(joyCfg.style);
            commitJoy(true);
        });
        curveResetGroup = gReset;
        curveResetGroup.setVisibility(joyCfg.isCustom() ? View.VISIBLE : View.GONE);
        updateCurve();
    }

    private void curveSlider(Ui.Group to, int icon, int color, String name, int lo, int hi, int step, int value,
                             java.util.function.IntFunction<String> fmt, java.util.function.IntConsumer live) {
        int steps = (hi - lo) / step;
        int at = Math.max(0, Math.min(steps, Math.round((value - lo) / (float) step)));
        TextView[] shown = new TextView[1];
        LinearLayout col = ui.stackRow(to, icon, color, name, shown);
        shown[0].setText(fmt.apply(lo + at * step));
        LiquidSlider s = new LiquidSlider(ui, steps, at, k -> {
            curveDragging = true;
            int v = lo + k * step;
            shown[0].setText(fmt.apply(v));
            live.accept(v);
        }, () -> {
            curveDragging = false;
            commitJoy(false);
        });
        s.setContentDescription(name);
        LinearLayout.LayoutParams sp = Ui.lp(-1, -2, 0);
        sp.topMargin = -ui.px(4);
        sp.bottomMargin = -ui.px(6);
        sp.leftMargin = sp.rightMargin = -ui.px(20);
        col.addView(s, sp);
    }

    private void refreshCurvePreview() {
        if (curvePreview != null) curvePreview.update(joyCfg);
        if (curveCardTitle != null) curveCardTitle.setText(joyCfg.summaryTitle());
        if (curveCardSub != null) curveCardSub.setText(joyCfg.summaryDetail());
        if (curveResetGroup != null) curveResetGroup.setVisibility(joyCfg.isCustom() ? View.VISIBLE : View.GONE);
    }

    private void commitJoy(boolean rebuild) {
        boolean sendNow = usb.replying() && usb.joySupported();
        joyCfg.save(this, !sendNow);
        if (sendNow) usb.sendJoyCfg(joyCfg);
        if (rebuild) buildCurve();
        else { refreshCurvePreview(); updateCurve(); }
    }

    private void updateCurve() {
        if (curveState == null || joyCfg == null) return;
        boolean link = usb.replying() && usb.fw >= 0;
        String s, t;
        int col = ui.sub;
        if (link && !usb.joySupported()) {
            s = usb.name() + " 要更新固件";
            t = "板子固件较旧，还不支援 APP 即时调曲线，点这里到「烧录」更新。";
            col = ui.warn;
        } else if (!link) {
            s = "已暂存 · " + JoyConfig.STYLE_LABELS[joyCfg.style];
            t = "未接上板子；目前设定已存在手机，接上板子后会自动同步套用。";
        } else if (usb.joyOnBoard(joyCfg)) {
            s = "即时生效中 · " + JoyConfig.STYLE_LABELS[joyCfg.style];
            t = usb.name() + " 已同步此页曲线参数，所有游戏共用，与网页设定双向互通。";
            col = ui.good;
        } else {
            s = "正在同步到 " + usb.name() + "…";
            t = "若未自动完成，点这里立即重新写入。";
            col = ui.warn;
        }
        if (!s.contentEquals(curveState.getText())) curveState.setText(s);
        if (!t.contentEquals(curveHint.getText())) curveHint.setText(t);
        ((android.graphics.drawable.GradientDrawable) curveDot.getBackground()).setColor(col);
    }

    @Override public void onJoyCfg(byte[] d) {
        if (curveDragging) return;
        buildCurve();
    }

    @Override public void onJoyResult(int r) {
        if (r == 0) toast(usb.name() + " 拒收了轮盘曲线设定");
        else if (r == 2) toast("已即时生效，但 " + usb.name() + " 存档失败，断电后会还原");
        updateCurve();
    }

    // ------------------------------------------------------------ 轨迹采样

    private void buildHand() {
        hand = Store.loadHand(this);
        LinearLayout l = page(T_HAND);
        title(l, "轨迹采样", null);

        // 状态卡片：S3-B 现在用哪一份；点一下处理（补写入、去烧录页更新）
        LinearLayout box = ui.column(), top = ui.line();
        handDot = new View(this);
        handDot.setBackground(ui.round(ui.sub, 999));
        LinearLayout.LayoutParams dp = Ui.lp(ui.px(10), ui.px(10), 0);
        dp.rightMargin = ui.px(10);
        top.addView(handDot, dp);
        handState = ui.text("", 20, ui.text, true);
        top.addView(handState, Ui.lp(0, -2, 1));
        box.addView(top);
        handHint = ui.text("", 15, ui.sub, false);
        handHint.setPadding(ui.px(20), ui.px(3), 0, 0);
        box.addView(handHint);
        FrameLayout hero = tile(box);
        hero.setOnClickListener(v -> {
            if (!usb.replying() || usb.proto < 0) return;
            if (!usb.handSupported()) show(T_FLASH);
            else if (hand != null && !usb.handOnBoard(hand)) usb.sendHand(hand);
        });
        l.addView(hero, Ui.lp(-1, -2, 0));

        // 深色图框：速度曲线，试播时换成轮盘。底图和采样页相同，控件浮在图上，和底栏同一种玻璃（折射底图的同心圆）
        int high = land ? 270 : 360, foot = 44;           // foot：图往上让给控件的一半高度
        FrameLayout card = new FrameLayout(this);
        card.setBackground(ui.round(0xFF050810, 26));
        card.setClipToOutline(true);
        HandPreview pv = new HandPreview(ui, hand, .30f, foot);
        pv.setVisibility(View.GONE);
        HandSky sky = new HandSky(ui).center(.5f, .5f - foot / (float) high, ui.px(high - 2 * foot) * .30f);
        // 图框是深色的：里面的字和玻璃一律用深色模式的（浅色模式底栏的玻璃带白雾，放在深色图上会变成一块灰）
        Ui glass = new Ui(this, true, true);
        glass.wall = sky;
        LinearLayout chart = HandCurve.titled(glass, hand);
        chart.setPadding(ui.px(20), ui.px(18), ui.px(20), ui.px(2 * foot));
        handCard = card;
        card.addView(sky, new FrameLayout.LayoutParams(-1, ui.px(high)));
        card.addView(pv, new FrameLayout.LayoutParams(-1, ui.px(high)));
        card.addView(chart, new FrameLayout.LayoutParams(-1, ui.px(high)));
        LinearLayout over = ui.line();
        over.setPadding(ui.px(16), ui.px(10), ui.px(16), ui.px(16));
        over.setClipToPadding(false);
        over.setClipChildren(false);
        SlideToConfirm slide = new SlideToConfirm(glass, hand == null ? "滑动开始采样" : "滑动重新采样", "", "", false, v -> root.post(this::growOut), () -> { });
        int mx = ui.px(16), my = ui.px(14);
        LinearLayout.LayoutParams sp = Ui.lp(0, -2, 1);
        sp.setMargins(-mx, -my, -mx, -my);                // 抵掉滑条四周的留白
        if (hand != null) {
            Button[] play = new Button[1];
            play[0] = glass.pane("试播", false, () -> {
                boolean on = !pv.playing();
                pv.demo(on);
                play[0].setText(on ? "停止" : "试播");
                View show = on ? pv : chart, hide = on ? chart : pv;
                show.setVisibility(View.VISIBLE);
                if (show.getAlpha() == 1) show.setAlpha(0);
                show.animate().alpha(1).setDuration(220).withEndAction(null);
                hide.animate().alpha(0).setDuration(160).withEndAction(() -> hide.setVisibility(View.GONE));
            });
            over.addView(play[0], Ui.lp(ui.px(92), ui.px(56), 0));
            sp.leftMargin += ui.px(10);
        }
        over.addView(slide.onGlass(sky), sp);
        card.addView(over, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        LinearLayout.LayoutParams cp = Ui.lp(-1, -2, 0);
        cp.topMargin = ui.px(14);
        l.addView(card, cp);

        ui.footer(l, "录 " + Hand.TOTAL + " 次你推轮盘的轨迹（" + Hand.N_PUSH + " 次推出、" + Hand.TURNS.length
                + " 次转向，约 2 分钟），S3-B 推轮盘时就照你的速度、弧度走。所有游戏共用，轮盘照目前选的游戏画出。");
        if (hand != null) {
            Hand mine = hand;
            Ui.Group g = ui.group(l, "播放");
            ui.slider(g, R.drawable.ic_bolt, ORANGE, "推出时间", "%.0f ms", mine.pushMs, Hand.SPEED_MIN, Hand.SPEED_MAX, false, v -> mine.speed(Math.round(v)), () -> {
                mine.touch();
                Store.saveHand(this, mine);
                if (usb.handSupported()) usb.sendHand(mine);
                updateHand();
            });
            ui.footer(l, "越小越灵敏，转向会跟著变。轨迹的形状和每次的快慢差别保留。");

            g = ui.group(l, "我的轨迹");
            handRow(g, R.drawable.ic_stick, BLUE, "推出", mine, Hand.PUSH);
            handRow(g, R.drawable.ic_flip, GREEN, "转向", mine, Hand.TURN);
            LinearLayout reach = ui.row(g, R.drawable.ic_swipe, INDIGO, "推出距离");
            reach.addView(ui.text(String.format("%.2f 倍半径", mine.range(Hand.PUSH, s -> s.dist)[0]), 15, ui.sub, false));
            ui.link(g, R.drawable.ic_wave, PURPLE, "轨迹与分析", null, () -> openHand(false));

            g = ui.group(l, null);
            ((LinearLayout.LayoutParams) g.getLayoutParams()).topMargin = ui.px(22);
            ui.link(g, R.drawable.ic_undo, GRAY, "恢复内建轮盘", null, this::clearHand);
        }
        updateHand();
    }

    private void handRow(LinearLayout to, int icon, int color, String name, Hand m, int type) {
        ui.row(to, icon, color, name).addView(ui.text(m.count(type) + " 次・平均 " + Math.round(m.range(type, s -> s.ms)[0]) + " ms", 15, ui.sub, false));
    }

    // ------------------------------------------------------------ 转场：深色图框从原位延伸铺满整个画面，再打开采样页；回来时缩回去

    private void growOut() {
        if (grow != null || handCard == null || isFinishing()) return;
        int[] a = new int[2], b = new int[2];
        handCard.getLocationInWindow(a);
        root.getLocationInWindow(b);
        float W = root.getWidth(), H = root.getHeight(), w = handCard.getWidth(), hh = handCard.getHeight();
        growFrom.set(a[0] - b[0], a[1] - b[1], a[0] - b[0] + w, a[1] - b[1] + hh);
        FrameLayout f = new FrameLayout(this);
        f.setClickable(true);                             // 转场中不收触控
        f.setOutlineProvider(new android.view.ViewOutlineProvider() {
            @Override public void getOutline(View v, android.graphics.Outline o) {
                float k = growK;
                o.setRoundRect(Math.round(growFrom.left * (1 - k)), Math.round(growFrom.top * (1 - k)),
                        Math.round(growFrom.right + (v.getWidth() - growFrom.right) * k), Math.round(growFrom.bottom + (v.getHeight() - growFrom.bottom) * k), ui.px(26) * (1 - k));
            }
        });
        f.setClipToOutline(true);
        // 同一个圆心、整个画面大的底图：框长大时同心圆一路往外延伸，不是把图放大
        HandSky sky = new HandSky(ui).center(growFrom.centerX() / W, (growFrom.centerY() - ui.px(44)) / H, (hh - ui.px(88)) * .30f);
        f.addView(sky, new FrameLayout.LayoutParams(-1, -1));
        grow = f;
        grown = false;
        growing = new Spring(.52f, 1, .004f, this::growTo);
        growing.value = 0;
        growTo(0);
        root.addView(f, new FrameLayout.LayoutParams(-1, -1));
        // 手机转成横的时候用淡入淡出，两边都是同一张深色底图，接得起来
        android.view.WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.rotationAnimation = android.view.WindowManager.LayoutParams.ROTATION_ANIMATION_CROSSFADE;
        getWindow().setAttributes(lp);
        growing.then(() -> {
            grown = true;
            startActivity(new android.content.Intent(this, HandActivity.class).putExtra("record", true).putExtra("grow", true));
            overridePendingTransition(0, 0);
        }).to(1);
    }

    private void growTo(float k) {
        if (grow == null) return;
        growK = Math.max(0, Math.min(1, k));
        grow.setAlpha(Math.min(1, growK * 8));            // 一开始盖在图框上，很快淡入盖掉曲线和滑条
        grow.invalidateOutline();
    }

    /** 分页刚重建，等第一次排版完才知道图框在哪里。 */
    private void shrinkSoon() {
        root.getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                root.getViewTreeObserver().removeOnPreDrawListener(this);
                root.post(MainActivity.this::shrink);
                return true;
            }
        });
        root.invalidate();
    }

    private void shrink() {
        if (grow == null) return;
        if (tab != T_HAND || handCard == null || handCard.getWidth() == 0) { dropGrow(); return; }
        int[] a = new int[2], b = new int[2];
        handCard.getLocationInWindow(a);
        root.getLocationInWindow(b);
        growFrom.set(a[0] - b[0], a[1] - b[1], a[0] - b[0] + handCard.getWidth(), a[1] - b[1] + handCard.getHeight());
        growing.then(this::dropGrow).to(0);
    }

    private void dropGrow() {
        if (grow == null) return;
        growing.then(null).stop();
        root.removeView(grow);
        grow = null;
        grown = false;
    }

    private void openHand(boolean record) { startActivity(new android.content.Intent(this, HandActivity.class).putExtra("record", record)); }

    private void clearHand() {
        new AlertDialog.Builder(this).setTitle("恢复内建轮盘？").setMessage("录好的轨迹会删除，要用就得重新采样。")
                .setNegativeButton("取消", null).setPositiveButton("删除轨迹", (d, w) -> {
                    Store.saveHand(this, null);
                    if (usb.handSupported()) usb.sendHand(null);
                    buildHand();
                }).show().getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(ui.danger);
    }

    /** 每秒和写入结果回来时更新；文字没变就不动，避免重新排版。 */
    private void updateHand() {
        if (handState == null) return;
        boolean link = usb.replying() && usb.proto >= 0;
        String s, t;
        int col = ui.sub;
        if (link && !usb.handSupported()) { s = "S3-B 要更新"; t = "这版固件还不能用轨迹，点这里到「烧录」更新。"; col = ui.warn; }
        else if (link && usb.handFromWeb()) { s = "使用网页录的轨迹"; t = hand == null ? "S3-B 正在照网页录的轨迹推轮盘。" : "S3-B 正在照网页录的轨迹推轮盘。点这里改用 APP 这份。"; col = ui.good; }
        else if (hand == null) { s = "还没采样"; t = "目前用内建的轮盘动作。"; }
        else if (!link) { s = "已采样"; t = "接上 S3-B 就会自动写入。"; }
        else if (usb.handOnBoard(hand)) { s = "使用中"; t = "S3-B 正在照你的轨迹推轮盘。"; col = ui.good; }
        else { s = "还没写入 S3-B"; t = "点这里写入。"; col = ui.warn; }
        if (!s.contentEquals(handState.getText())) handState.setText(s);
        if (!t.contentEquals(handHint.getText())) handHint.setText(t);
        ((android.graphics.drawable.GradientDrawable) handDot.getBackground()).setColor(col);
    }

    @Override public void onHandResult(int r) {
        if (r == 0) toast("S3-B 拒收了这份轨迹");
        else if (r == 2) toast("已套用，但 S3-B 存档失败，重新开机后会消失");
        updateHand();
    }

    // ------------------------------------------------------------ 烧录

    private void buildFlash() {
        flash.loadList(false);
        LinearLayout l = page(T_FLASH);
        title(l, "烧录", null);

        // 状态卡片：手机接著什么
        LinearLayout box = ui.column(), top = ui.line();
        flashDot = new View(this);
        flashDot.setBackground(ui.round(ui.sub, 999));
        LinearLayout.LayoutParams dp = Ui.lp(ui.px(10), ui.px(10), 0);
        dp.rightMargin = ui.px(10);
        top.addView(flashDot, dp);
        flashState = ui.text("", 20, ui.text, true);
        top.addView(flashState, Ui.lp(0, -2, 1));
        box.addView(top);
        flashHint = ui.text("", 15, ui.sub, false);
        flashHint.setPadding(ui.px(20), ui.px(3), 0, 0);
        box.addView(flashHint);
        FrameLayout hero = tile(box);
        hero.setBackground(ui.round(ui.card, 26));
        l.addView(hero, Ui.lp(-1, -2, 0));

        // 固件
        Ui.Group g = ui.group(l, "固件");
        ui.choice(g, R.drawable.ic_chip, BLUE, "板子", new String[]{"S3-B", "S3-A"}, flash.targetB ? 0 : 1, k -> {
            if (flash.state == Flash.RUNNING) { toast("烧录中，不能换板子"); return; }
            flash.targetB = k == 0;
            if (flash.state != Flash.IDLE) flash.reset();
            updateFlash();
        });
        LinearLayout ver = ui.row(g, R.drawable.ic_cloud, GREEN, "版本");
        flashVersion = ui.text("", 15, ui.sub, false);
        ver.addView(flashVersion);
        ui.pressable(ver, () -> { if (flash.firmware(flash.targetB) == null) { flash.loadList(true); updateFlash(); } });
        fwBoard = ui.text("", 15, ui.sub, false);
        ui.row(g, R.drawable.ic_chip, INDIGO, "S3-B 板上").addView(fwBoard);
        ui.choice(g, R.drawable.ic_keyboard, ORANGE, "方式", new String[]{"自动", "更新", "全量"}, flash.mode, k -> {
            if (flash.state == Flash.RUNNING) return;
            flash.mode = k;
            updateFlash();
        });
        flashFoot = ui.footer(l, "");
        updateFw();

        // 滑动开始；完成后点勾收起进度
        SlideToConfirm start = new SlideToConfirm(ui, "滑动开始烧录", "正在烧录", "烧录完成", flash.state == Flash.DONE, this::startFlash, () -> flash.reset());
        if (flash.state == Flash.RUNNING) start.busy();
        flashSlide = start;
        int m = ui.px(16);
        LinearLayout.LayoutParams sp = Ui.lp(-1, -2, 0);
        sp.setMargins(-m, ui.px(28) - ui.px(14), -m, -ui.px(14));
        l.addView(start, sp);

        // 进度卡片：开始烧录时从下面浮上来
        LinearLayout pc = ui.column(), head = ui.line();
        flashTitle = ui.text("", 17, ui.text, true);
        head.addView(flashTitle, Ui.lp(0, -2, 1));
        flashPct = ui.text("", 15, ui.sub, false);
        flashPct.setFontFeatureSettings("tnum");
        head.addView(flashPct);
        pc.addView(head);
        flashSteps = new FlashViews.Steps(ui);
        LinearLayout.LayoutParams stp = Ui.lp(-1, -2, 0);
        stp.topMargin = ui.px(16);
        pc.addView(flashSteps, stp);
        flashBar = new FlashViews.Bar(ui);
        LinearLayout.LayoutParams bp = Ui.lp(-1, -2, 0);
        bp.topMargin = ui.px(16);
        pc.addView(flashBar, bp);
        flashDetail = ui.text("", 13, ui.sub, false);
        flashDetail.setPadding(0, ui.px(10), 0, 0);
        flashDetail.setLineSpacing(0, 1.25f);
        pc.addView(flashDetail);
        FrameLayout card = tile(pc);
        card.setBackground(ui.round(ui.card, 26));
        card.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        LinearLayout.LayoutParams cp = Ui.lp(-1, -2, 0);
        cp.topMargin = ui.px(24);
        l.addView(card, cp);
        flashCard = card;
        flashShown = flash.state != Flash.IDLE;
        card.setVisibility(flashShown ? View.VISIBLE : View.GONE);
        flashShow = new Spring(.42f, .78f, .002f, v -> {
            card.setAlpha(Math.max(0, Math.min(1, v)));
            card.setScaleX(.94f + .06f * v);
            card.setScaleY(.94f + .06f * v);
            card.setTranslationY((1 - v) * ui.px(24));
        });
        flashShow.snap(flashShown ? 1 : 0);

        ui.header(l, "说明");
        Accordion help = new Accordion(ui);
        l.addView(help, Ui.lp(-1, -2, 0));
        help(help, R.drawable.ic_book, PINK, "开始使用", "1. 上面选要烧的板子（S3-B 或 S3-A），方式保持「自动」。\n2. 接线：S3-B 照常接手机平常用的 USB 口；S3-A 接 COM 口。\n3. 状态卡片显示「已接上」后，滑动开始烧录。第一次会跳出 USB 权限视窗，按「允许」。\n4. 等六个步骤都打勾（约半分钟到一分半），板子会自己重新开机。烧录时不要拔线、不要关掉 APP。\n\n烧完点滑块右边的勾收起进度。");
        help(help, R.drawable.ic_chip, BLUE, "S3-B 怎么烧", "手机接 S3-B 平常接手机的那个 USB 口就好，APP 会让 S3-B 自己进入下载模式，不用按按键。\n\n板子上的韧体是 2026-12-09 以前的版本时还不支援这样做：这一次改接 S3-B 的 COM 口烧，之后就能直接用 USB 口。");
        help(help, R.drawable.ic_keyboard, ORANGE, "S3-A 怎么烧", "手机接 S3-A 的 COM 口。不要接 S3-A 的 USB 口：那个口的焊盘短接过，会对外输出 5V，接手机可能倒灌。\n\nAPP 会用 COM 口的自动下载电路让板子进入下载模式；烧 A 时键盘滑鼠可以先拔掉。");
        help(help, R.drawable.ic_flip, INDIGO, "第一次烧录还是更新", "选「自动」时，APP 连上板子后先比对板上的分区表和程式名称：和要烧的固件是同一套，就只写有变动的部分（通常只有程式），键位、Wi-Fi 密码、iPhone 模式都留著；板上没有韧体或是别的韧体，就整片写入。板上已经是同一个版本时什么都不写，直接重开。");
        help(help, R.drawable.ic_cloud, GREEN, "固件从哪里来", "从 GitHub Releases 下载固件，下载后会核对 SHA-256，对不上就不烧。下载过的固件留在手机上，下次不用再下载。");
        help(help, R.drawable.ic_eye, GRAY, "烧不进去时", "换一条能传资料的线（有些线只能充电），确认手机支援 OTG。COM 口烧不进去时按住板子的 BOOT 键、按一下 RST，放开 BOOT 再试。烧到一半断掉板子不会坏，重新烧一次就好。");
        updateFlash();
    }

    private void startFlash(SlideToConfirm s) {
        Firmware fw = flash.firmware(flash.targetB);
        if (fw == null) {
            toast(flash.loading() ? "正在读取伺服器上的固件，稍等一下" : "读不到伺服器上的固件，请检查网路");
            flash.loadList(true);
            h.postDelayed(s::unlock, 500);
            return;
        }
        if (update.tooNew(fw)) {                          // 烧了以后这版 APP 就连不上
            toast("这份固件要先把 APP 更新到最新版才能用");
            update.check(true);
            h.postDelayed(s::unlock, 500);
            return;
        }
        if (flash.attached() == Flash.NONE) {
            toast(flash.targetB ? "手机还没接上 S3-B" : "手机还没接上 S3-A 的 COM 口");
            h.postDelayed(s::unlock, 500);
            return;
        }
        if (flash.mode == EspRom.FULL) {                // 全量会清掉键位：先问一次
            new AlertDialog.Builder(this).setTitle("全量烧录？").setMessage("整片重写，板上的键位、Wi-Fi 密码和 iPhone 模式设定都会清空。只想更新程式请选「自动」或「更新」。")
                    .setNegativeButton("取消", (d, w) -> s.unlock()).setOnCancelListener(d -> s.unlock())
                    .setPositiveButton("全量烧录", (d, w) -> flash.start(fw, flash.targetB, EspRom.FULL)).show();
            return;
        }
        flash.start(fw, flash.targetB, flash.mode);
    }

    private void updateFlash() {
        if (flashCard == null) return;
        Flash f = flash;
        boolean b = f.targetB, running = f.state == Flash.RUNNING;
        int a = f.attached();
        String st, hint;
        int dot;
        if (running) { st = "烧录中"; hint = "请不要拔线，也不要关掉 APP"; dot = ui.accent; }
        else if (a == Flash.ROM) { st = "板子在下载模式"; hint = "可以直接烧录"; dot = ui.good; }
        else if (a == Flash.BOARD_B || a == Flash.BOARD_B_IOS) {
            st = "已接上 S3-B";
            hint = (a == Flash.BOARD_B ? "Android 模式" : "iPhone 模式") + (b ? " · 用这条线就能烧" : " · 要烧 S3-A 时改接 S3-A 的 COM 口");
            dot = b ? ui.good : ui.warn;
        } else if (a == Flash.SERIAL) { st = "已接上 USB 串口"; hint = "开发板的 COM 口 · 烧录时会自动进入下载模式"; dot = ui.good; }
        else { st = "还没接上板子"; hint = b ? "手机接 S3-B 的 USB 口或 COM 口" : "手机接 S3-A 的 COM 口"; dot = ui.sub; }
        if (!st.contentEquals(flashState.getText())) flashState.setText(st);
        if (!hint.contentEquals(flashHint.getText())) flashHint.setText(hint);
        ((android.graphics.drawable.GradientDrawable) flashDot.getBackground()).setColor(dot);

        Firmware fw = f.firmware(b);
        flashVersion.setText(fw != null ? fw.version : f.loading() ? "读取中…" : f.listError != null ? "读不到，点一下重试" : "伺服器上没有");
        flashVersion.setTextColor(fw == null && !f.loading() && f.listError != null ? ui.warn : ui.sub);
        String[] how = {"自动：连上后先检查板子。已经有这套韧体就只更新程式、保留键位；空板或原本是别的韧体就全量写入。",
                "更新：只写有变动的部分，键位和设定保留。板上不是这套韧体时会改成全量。",
                "全量：整片重写，等于网页烧录器的完整烧录，键位和设定会清空。"};
        flashFoot.setText((b ? "S3-B 触控输出端，Android／iPhone 通用，单板、双板都用这一个。"
                : "S3-A 键鼠输入端（双板方案），手机要接 S3-A 的 COM 口。") + "\n" + how[Math.max(0, Math.min(2, flash.mode))]);

        boolean show = f.state != Flash.IDLE;
        if (show != flashShown) {
            flashShown = show;
            if (show) { flashCard.setVisibility(View.VISIBLE); flashShow.then(null).to(1); }
            else { View c = flashCard; flashShow.then(() -> c.setVisibility(View.GONE)).to(0); }
        }
        flashTitle.setText(f.title);
        flashTitle.setTextColor(f.state == Flash.FAILED ? ui.danger : ui.text);
        flashPct.setText(running ? Math.round(f.overall() * 100) + "%" : f.state == Flash.DONE ? "100%" : "");
        flashSteps.set(f.state, f.step, f.fraction);
        flashBar.set(f.overall(), f.indeterminate, f.state);
        if (!f.detail.contentEquals(flashDetail.getText())) flashDetail.setText(f.detail);
        flashDetail.setTextColor(f.state == Flash.FAILED ? ui.danger : ui.sub);
        if (flashSlide.busyNow()) {
            if (f.state == Flash.DONE) { flashSlide.success(); Ui.tick(flashSlide); }
            else if (f.state == Flash.FAILED) flashSlide.unlock();
        }
        if (running) getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    // ------------------------------------------------------------ 设定

    private void buildSettings() {
        LinearLayout l = page(T_SETTINGS);
        title(l, "设定", null);
        int[] bubble = {28, 36, 48};
        Ui.Group g = ui.group(l, "悬浮球");
        ui.choice(g, R.drawable.ic_dot, BLUE, "大小", new String[]{"小", "中", "大"}, index(bubble, store.bubbleSize), k -> { store.bubbleSize = bubble[k]; overlayChanged(); });
        ui.slider(g, -1, 0, "不透明度", "%.0f%%", store.bubbleAlpha * 100, 20, 100, false, v -> store.bubbleAlpha = v / 100, this::overlayChanged);

        g = ui.group(l, "游戏游标");
        ui.slider(g, R.drawable.ic_cursor, ORANGE, "大小", "%.0f dp", store.cursorSize, 16, 80, false, v -> store.cursorSize = Math.round(v), this::overlayChanged);
        int[] fps = {60, 90, 120};
        ui.choice(g, R.drawable.ic_wave, GREEN, "帧率", new String[]{"60", "90", "120"}, index(fps, store.cursorFps), k -> { store.cursorFps = fps[k]; overlayChanged(); });
        String key = Keys.name(store.toggleCode);
        LinearLayout pick = ui.link(g, R.drawable.ic_keyboard, INDIGO, "呼出游标的按键", ui.keycap(key), this::pickToggle);
        pick.setContentDescription("呼出游标的按键：" + key);
        ui.choice(g, R.drawable.ic_tune, ORANGE, "呼出方式", new String[]{"按一下切换", "按住显示"}, store.cursorHold ? 1 : 0, k -> setCursorHold(k == 1));
        ui.footer(l, (store.cursorHold ? "按住这个键显示游戏游标，放开就隐藏" : "按一下显示游戏游标，再按一次隐藏")
                + "，所有游戏共用。键盘没有 ` 键时改成别的键。萤幕不支援的帧率会自动降到萤幕的最高刷新率。");
        java.util.List<String> clash = new java.util.ArrayList<>();
        for (Profile p : store.profiles) if (p.uses(store.toggleCode).size() > 1) clash.add(p.name);
        if (!clash.isEmpty()) ui.footer(l, "⚠ 这个键在「" + String.join("」「", clash) + "」也绑了别的功能，按下时会一起触发。").setTextColor(ui.warn);

        g = ui.group(l, "外观");
        ui.toggle(g, R.drawable.ic_eye, GRAY, "降低透明度", null, store.opaque, v -> { GlassView.opaque = store.opaque = v; overlayChanged(); refresh(root); });
        ui.toggle(g, R.drawable.ic_tune, GRAY, "简化画面", "不显示玻璃特效，画面卡住或白屏时用", Ui.safe, v -> {
            Ui.safe = v;
            getSharedPreferences("boot", 0).edit().putBoolean("safe", v).apply();
            recreate();
        });

        g = ui.group(l, "触控方向");
        ui.segments(g, "转向修正", new String[]{"自动", "不转", "90°", "180°", "270°"}, store.touchTurn + 1, k -> { store.touchTurn = k - 1; overlayChanged(); });
        ui.footer(l, "平板常见：滑鼠往上视角却往右、按键点到别处。选「自动」时，开悬浮球后板子会在画面中间点三下量出方向"
                + (store.measuredTurn == 0 ? "" : "，目前量到要转 " + store.measuredTurn * 90 + "°")
                + "。量不对就手动逐个试，直到滑鼠往上、视角也往上，再进编辑按一次保存。");

        g = ui.group(l, "外接显示器");
        ui.link(g, R.drawable.ic_phone, BLUE, "校准纪录", null, this::showScreen);
        ui.footer(l, "用 HDMI 投屏时，悬浮球要开著，APP 会自动校准触控位置。投屏请用镜像，不要用桌面模式。位置不对的话，把校准纪录复制给我们。");

        ui.header(l, "说明");
        Accordion g2 = new Accordion(ui);
        l.addView(g2, Ui.lp(-1, -2, 0));
        help(g2, R.drawable.ic_book, PINK, "开始使用", "1. 在「控制」分页点「切换」，选好游戏的键位。\n2. 在「控制」分页启动悬浮球。\n3. 进入游戏，点悬浮球调整键位，最后按保存。\n\n悬浮球会挡住它下面的触控，请拖到没有按键的位置。");
        help(g2, R.drawable.ic_cursor, ORANGE, "游戏游标", "按 " + key + " 显示箭头，再按一次隐藏。箭头每次从同一个位置出现（预设画面中心，可在编辑画面拖动「游标」十字）。显示时左键点击或拖曳，移动轮盘和其他按键照常可用，视角暂停。按键可在「设定」更改。");
        help(g2, R.drawable.ic_game, PURPLE, "多功能按键", "在编辑画面按「多功能」新增。短按：点一下按键位置。长按：手指按住不放，用鼠标拖向要选的东西（像 GTA 的武器轮盘），放开按键就选取。选单半径和灵敏度在按键的设定里调。");
        help(g2, R.drawable.ic_run, GREEN, "Shift 奔跑", "在游戏的设定里开启，再到编辑画面上下拖动奔跑钮，对准游戏的图示。按住 Shift 和前进键奔跑。");

        g = ui.group(l, "关于");
        LinearLayout ver = ui.row(g, R.drawable.ic_cloud, BLUE, "版本 " + update.mineName);
        aboutVersion = ui.text("", 15, ui.sub, false);
        ver.addView(aboutVersion);
        ui.pressable(ver, () -> {
            if (update.available()) { updateOpen = true; showUpdate(); }
            else update.check(true);
        });
        ui.footer(l, Update.NOTICE);
        aboutText();
    }

    // ------------------------------------------------------------ 更新

    private void aboutText() {
        if (aboutVersion == null) return;
        aboutVersion.setText(update.checking ? "检查中…" : update.available() ? "有新版 " + update.version() : update.checkError != null ? update.checkError + "，点一下重试" : "已是最新版");
        aboutVersion.setTextColor(update.available() ? ui.accent : ui.sub);
    }

    /** 依更新状态打开、更新或收起更新页。每秒和状态变化时都会呼叫。 */
    private void showUpdate() {
        aboutText();
        boolean auto = update.available() && updatePromptArmed && sheet == null && cover == null && keyWait == null;   // 每次打开提醒；按「稍后」后不会在这一轮重复弹
        boolean want = update.available() && (update.forced() || updateOpen || auto) && flash.state != Flash.RUNNING;
        if (!want) { updateAt = 0; if (updateCover != null) closeUpdate(); return; }
        if (updateCover == null) {
            long now = android.os.SystemClock.uptimeMillis();
            if (root.getWidth() == 0 || !updateStill && !updateOpen) {
                if (updateAt == 0) updateAt = now + 500;
                if (root.getWidth() == 0 || now < updateAt) { h.postDelayed(this::showUpdate, 60); return; }
            }
            updatePromptArmed = false;
            if (!update.forced()) updateOpen = true;
            buildUpdate();
        }
        boolean loading = update.state == Update.LOADING, ready = update.state == Update.READY;
        updateTitle.setText(update.forced() ? "请先更新 APP" : "有新版 APP");
        updateSub.setText(update.mineName + "　→　" + update.version());
        updateNotes.setText(update.notes());
        ((View) updateNotes.getParent()).setVisibility(update.notes().isEmpty() ? View.GONE : View.VISIBLE);
        updateRim.set(loading || ready, loading ? update.fraction : 1);
        updatePct.setText(Math.round(update.fraction * 100) + "%");
        updatePct.setVisibility(loading ? View.VISIBLE : View.GONE);
        updateIcon.setVisibility(loading ? View.GONE : View.VISIBLE);
        updateIcon.setImageResource(ready ? R.drawable.ic_check : R.drawable.ic_cloud);
        String go = loading ? "下载中" : ready ? "安装" : update.state == Update.FAILED ? "重试" : "下载并安装";
        if (!go.contentEquals(updateGo.getText())) updateGo.setText(go);
        updateGo.setEnabled(!loading);
        boolean quark = update.quark() != null;
        String web = quark ? "用夸克网盘下载" : "用浏览器下载";
        if (!web.contentEquals(updateWeb.getText())) updateWeb.setText(web);
        String hint = update.state == Update.FAILED ? update.error + (quark ? "。\n也可以用夸克网盘下载，里面永远是最新版" : "")
                       : ready ? "系统询问时，请允许「神映」安装应用程式。键位和设定都会保留。" : "从 GitHub Releases 下载。键位和设定都会保留。";
        if (!hint.contentEquals(updateHint.getText())) updateHint.setText(hint);
        updateHint.setTextColor(update.state == Update.FAILED ? ui.danger : veilSub());
        updateLater.setVisibility(update.forced() ? View.GONE : View.VISIBLE);
    }

    /** 玻璃上的次要文字：底下是雾化的页面，比素色底上的灰再深（浅）一点。 */
    private int veilSub() { return ui.dark ? 0xFFC9CAD2 : 0xFF46474D; }

    private void buildUpdate() {
        FrameLayout box = updateCover = new FrameLayout(this);
        box.setClickable(true);                          // 挡住底下的触控
        box.setElevation(ui.px(40));                      // 盖过有投影的浮层玻璃
        veil = new Veil(ui, root, box);
        box.addView(veil, new FrameLayout.LayoutParams(-1, -1));
        Ui g = new Ui(this, ui.dark, true);              // 这个 Ui 做出来的玻璃折射的是 veil
        g.wall = veil;
        int clear = ui.dark ? 0x0FFFFFFF : 0x1FFFFFFF;

        ScrollView sc = scroller();
        sc.setFillViewport(true);
        LinearLayout l = ui.column();
        l.setClipChildren(false);
        l.setClipToPadding(false);                        // 玻璃和留白齐边，投影会伸进左右留白
        l.setGravity(Gravity.CENTER);
        l.setPadding(ui.px(24), insetTop + ui.px(24), ui.px(24), insetBottom + ui.px(24));
        FrameLayout drop = g.pane(new FrameLayout(this), -1, clear);
        updateIcon = ui.icon(R.drawable.ic_cloud, ui.accent);
        drop.addView(updateIcon, new FrameLayout.LayoutParams(ui.px(40), ui.px(40), Gravity.CENTER));
        updatePct = ui.text("", 22, ui.accent, true);
        updatePct.setGravity(Gravity.CENTER);
        updatePct.setFontFeatureSettings("tnum");         // 数字等宽，跳动时不会左右晃
        drop.addView(updatePct, new FrameLayout.LayoutParams(-1, -1));
        updateRim = new Veil.Rim(ui);
        drop.addView(updateRim, 0, new FrameLayout.LayoutParams(-1, -1));
        l.addView(drop, Ui.lp(ui.px(84), ui.px(84), 0));
        updateTitle = ui.text("", 28, ui.text, true);
        updateTitle.setGravity(Gravity.CENTER);
        updateTitle.setPadding(0, ui.px(22), 0, 0);
        l.addView(updateTitle, Ui.lp(-1, -2, 0));
        updateSub = ui.text("", 16, veilSub(), false);
        updateSub.setGravity(Gravity.CENTER);
        updateSub.setPadding(0, ui.px(6), 0, 0);
        l.addView(updateSub, Ui.lp(-1, -2, 0));
        LinearLayout notes = g.pane(ui.column(), 26, clear);
        notes.setPadding(ui.px(20), ui.px(16), ui.px(20), ui.px(16));
        updateNotes = ui.text("", 15, ui.text, false);
        updateNotes.setLineSpacing(0, 1.3f);
        notes.addView(updateNotes);
        LinearLayout.LayoutParams np = Ui.lp(-1, -2, 0);
        np.topMargin = ui.px(24);
        l.addView(notes, np);
        updateGo = g.pane("", true, () -> {
            if (update.state == Update.READY) update.install(this);
            else update.download(() -> { if (hasWindowFocus()) update.install(this); });   // 下载时切走了：回来自己按「安装」
        });
        updateGo.setTextSize(17);
        g.pane(updateGo, -1, ui.dark ? 0x593291FF : 0x4D3291FF);
        LinearLayout.LayoutParams gp = Ui.lp(-1, ui.px(54), 0);
        gp.topMargin = ui.px(20);
        l.addView(updateGo, gp);
        LinearLayout more = ui.line();
        more.setClipChildren(false);
        Button web = updateWeb = g.pane("", false, () -> {
            String q = update.quark(), code = update.quarkCode();
            if (q != null && !code.isEmpty()) {
                ((android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE)).setPrimaryClip(android.content.ClipData.newPlainText("提取码", code));
                toast("提取码 " + code + " 已复制");
            }
            try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(q != null ? q : update.url()))); }
            catch (android.content.ActivityNotFoundException e) { toast("手机上没有浏览器"); }
        });
        updateLater = g.pane("稍后", false, this::closeUpdate);
        for (Button b : new Button[]{web, updateLater}) g.pane(b, -1, clear);
        more.addView(web, Ui.lp(0, ui.px(48), 1));
        LinearLayout.LayoutParams lp = Ui.lp(0, ui.px(48), 1);
        lp.leftMargin = ui.px(12);
        more.addView(updateLater, lp);
        LinearLayout.LayoutParams mp = Ui.lp(-1, -2, 0);
        mp.topMargin = ui.px(12);
        l.addView(more, mp);
        updateHint = ui.text("", 13, veilSub(), false);
        updateHint.setGravity(Gravity.CENTER);
        updateHint.setPadding(0, ui.px(16), 0, 0);
        l.addView(updateHint, Ui.lp(-1, -2, 0));
        TextView notice = ui.text(Update.NOTICE, 13, veilSub(), false);
        notice.setGravity(Gravity.CENTER);
        notice.setPadding(0, ui.px(18), 0, 0);
        l.addView(notice, Ui.lp(-1, -2, 0));
        sc.addView(l, new FrameLayout.LayoutParams(-1, -1));
        box.addView(sc, new FrameLayout.LayoutParams(Math.min(getResources().getDisplayMetrics().widthPixels, ui.px(480)), -1, Gravity.CENTER_HORIZONTAL));

        // 玻璃从云朵的位置漫开，前缘经过谁，谁就浮上来
        updateBody = sc;
        View[] parts = new View[]{drop, updateTitle, updateSub, notes, updateGo, web, updateLater, updateHint, notice};
        Spring[] rise = new Spring[parts.length], lift = new Spring[parts.length];
        float[] high = new float[parts.length];
        for (int i = 0; i < parts.length; i++) {
            View v = parts[i];
            v.setAlpha(0);
            int k = i;
            // 半透明的时候投影会从玻璃里透出来，所以完全浮现之后投影才长出来
            lift[i] = new Spring(.5f, 1, .002f, p -> v.setElevation(high[k] * p));
            rise[i] = new Spring(.6f, .8f, .002f, p -> {
                if (p >= .99f && lift[k].target == 0) lift[k].to(1);
                v.setAlpha(lift[k].target == 1 ? 1 : Math.max(0, p));
                v.setTranslationY(ui.px(30) * (1 - p));
            });
        }
        boolean still = updateStill;
        updateStill = false;
        Veil glass = veil;
        box.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override public void onLayoutChange(View b, int x0, int y0, int x1, int y1, int a0, int b0, int a1, int b1) {
                if (x1 == x0) return;
                b.removeOnLayoutChangeListener(this);
                float[] top = new float[parts.length];
                float ox = 0;
                for (int i = 0; i < parts.length; i++) {
                    float x = parts[i].getWidth() / 2f, y = parts[i].getHeight() / 2f;
                    for (View v = parts[i]; v != b; v = (View) v.getParent()) { x += v.getLeft(); y += v.getTop(); }
                    top[i] = y;
                    if (i == 0) ox = x;
                    high[i] = parts[i].getElevation();
                    if (!still) parts[i].setElevation(0);
                }
                glass.open(ox, top[0], still, r -> {
                    for (int i = 0; i < parts.length; i++)
                        if (rise[i].target == 0 && r > top[i] - top[0] + ui.px(i == 0 ? 38 : 130)) { if (still) { lift[i].snap(1); rise[i].snap(1); } else rise[i].to(1); }
                });
            }
        });
        root.addView(box, new FrameLayout.LayoutParams(-1, -1));
    }

    /** 内容先淡掉，玻璃再收回一颗水滴消失。 */
    private void closeUpdate() {
        updateOpen = false;
        FrameLayout box = updateCover;
        if (box == null) return;
        box.setClickable(false);
        View body = updateBody;
        Spring fade = new Spring(.28f, 1, .01f, p -> body.setAlpha(Math.max(0, p)));
        fade.value = 1;
        fade.then(() -> body.setVisibility(View.GONE)).to(0);
        veil.close(() -> root.removeView(box));
        updateCover = null;
        veil = null;
    }

    private void dropUpdate() {
        root.removeView(updateCover);
        updateCover = null;
        veil = null;
    }

    private void showScreen() {
        StringBuilder s = new StringBuilder(Build.MANUFACTURER + " " + Build.MODEL + "，Android " + Build.VERSION.RELEASE + "\nAPP " + versionName()
                + "，S3-B " + (usb.replying() ? "协议 " + usb.proto + " 键鼠 " + (usb.flags & 7) + "/" + usb.diag : "没有连线") + "，悬浮球" + (OverlayService.running ? "开著" : "没开") + "\n");
        for (android.view.Display d : ((android.hardware.display.DisplayManager) getSystemService(DISPLAY_SERVICE)).getDisplays()) {
            android.view.Display.Mode m = d.getMode();
            s.append("萤幕 ").append(d.getDisplayId()).append("：").append(m.getPhysicalWidth()).append("×").append(m.getPhysicalHeight())
                    .append("，方向 ").append(d.getRotation()).append(OverlayService.wired(d) ? "，有线外接" : "").append("\n");
        }
        String log = getSharedPreferences("screen", 0).getString("log", "");
        s.append("\n").append(log.isEmpty() ? "还没有校准过。接上显示器、开著悬浮球，等几秒再来看。" : log.trim());
        new AlertDialog.Builder(this).setTitle("外接显示器").setMessage(s).setNegativeButton("关闭", null)
                .setPositiveButton("复制", (x, k) -> {
                    ((android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE)).setPrimaryClip(android.content.ClipData.newPlainText("校准纪录", s));
                    toast("已复制，可以直接贴上传给我们");
                }).show();
    }

    private void space(LinearLayout l) { l.addView(new Space(this), Ui.lp(-1, ui.px(16), 0)); }

    private static void refresh(View v) {
        v.invalidate();
        if (v instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) refresh(((ViewGroup) v).getChildAt(i));
    }

    private void help(Accordion to, int icon, int color, String name, String body) { to.add(icon, color, name, body); }

    /** 左上角的玻璃返回键：放在 stage 外面（标签列下面一层），折射底下卷动的内容。 */
    private View backButton(Runnable r) {
        GlassView back = new GlassView(ui, stage, -1, ui.glassTop).floating();
        back.addView(ui.icon(R.drawable.ic_back, ui.text), new FrameLayout.LayoutParams(ui.px(24), ui.px(24), Gravity.CENTER));
        back.setContentDescription("返回");
        back.setOnClickListener(v -> r.run());
        GlassView.springy(back);
        ScrollView under = pages[tab];
        FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(ui.px(48), ui.px(48));
        bp.leftMargin = ui.px(16) + Math.max(0, (root.getWidth() - under.getWidth()) / 2);
        bp.topMargin = insetTop + ui.px(land ? 4 : 10);
        root.addView(back, root.indexOfChild(dock), bp);
        return back;
    }

    private static int index(int[] a, int v) { for (int i = 0; i < a.length; i++) if (a[i] == v) return i; return 1; }

    // ------------------------------------------------------------ 底部面板

    private LinearLayout openSheet(String name) {
        boolean replace = sheet != null;
        if (replace) root.removeView(sheetFrame);
        else {
            dim = new View(this);
            dim.setBackgroundColor(0x4D000000);          // 30% 压暗
            dim.setContentDescription("关闭面板");
            dim.setOnClickListener(v -> closeSheet(0));
            root.addView(dim, new FrameLayout.LayoutParams(-1, -1));
        }
        sheetFrame = new DragFrame(this);
        sheet = new GlassView(ui, stage, 34, ui.dark ? 0xD91C1C1E : 0xD9F2F2F7).floating();   // 面板：雾面玻璃
        sheet.glass.blur = 20;
        sheet.setClickable(true);
        LinearLayout box = ui.column();
        View grabber = new View(this);
        grabber.setBackground(ui.round(ui.dark ? 0x66FFFFFF : 0x40000000, 3));
        LinearLayout.LayoutParams gp = Ui.lp(ui.px(36), ui.px(5), 0);
        gp.gravity = Gravity.CENTER_HORIZONTAL;
        gp.topMargin = ui.px(6);
        box.addView(grabber, gp);
        LinearLayout head = ui.line();                   // iOS 26：左边玻璃 ✕、中间标题、右边主色玻璃 ✓
        head.setPadding(ui.px(16), ui.px(6), ui.px(16), ui.px(4));
        head.addView(circle(R.drawable.ic_close, false, "关闭"), Ui.lp(ui.px(40), ui.px(40), 0));
        TextView t = ui.text(name, 17, ui.text, true);
        t.setGravity(Gravity.CENTER);
        t.setSingleLine();
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        if (Build.VERSION.SDK_INT >= 28) t.setAccessibilityHeading(true);
        head.addView(t, Ui.lp(0, -2, 1));
        head.addView(circle(R.drawable.ic_check, true, "完成"), Ui.lp(ui.px(40), ui.px(40), 0));
        box.addView(head);
        LinearLayout body = ui.column();
        body.setPadding(ui.px(16), 0, ui.px(16), ui.px(24));
        BounceScroll sv = new BounceScroll(this);
        sv.setVerticalFadingEdgeEnabled(true);
        sv.addView(body);
        box.addView(sv, Ui.lp(-1, 0, 1));
        sheet.addView(box, new FrameLayout.LayoutParams(-1, -2));
        sheetFrame.addView(sheet, new FrameLayout.LayoutParams(-1, -2));
        int w = Math.min(getResources().getDisplayMetrics().widthPixels - ui.px(16), ui.px(560));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        lp.topMargin = insetTop + ui.px(24);
        lp.bottomMargin = insetBottom + ui.px(8);
        root.addView(sheetFrame, lp);
        DragFrame f = sheetFrame;
        if (!replace) {
            float far = Math.max(root.getHeight(), getResources().getDisplayMetrics().heightPixels);
            sheetMove = new Spring(.45f, .88f, .5f, v -> {
                if (sheetFrame == null) return;
                sheetFrame.setTranslationY(v);
                float open = 1 - Math.max(0, v) / Math.max(1, sheetFrame.getHeight() > 0 ? sheetFrame.getHeight() + lp.bottomMargin : far);
                dim.setAlpha(Math.max(0, Math.min(1, open)));
                dock.setAlpha(Math.max(0, 1 - open));
                behind(open);
            });
            sheetMove.snap(far);
            sheetMove.to(0);
        }
        // 往下拖关闭：拖标题列，或内容已卷到顶端时拖任何地方
        f.drag = new DragFrame.Drag() {
            @Override public boolean start(float x, float y, float dx, float dy) {
                return dy > 0 && dy > Math.abs(dx) && (y < head.getBottom() || sv.getScrollY() == 0);
            }
            @Override public void move(float x, float y, float dx, float dy) {
                float v = dy > 0 ? dy : -Spring.rubber(-dy, f.getHeight()) * .3f;
                sheetMove.stop();
                sheetMove.value = v;
                sheetMove.to(v, 0);
            }
            @Override public void end(float vx, float vy) {
                if (vy > 900 * ui.dp || sheetMove.value > f.getHeight() * .3f && vy > -300 * ui.dp) closeSheet(vy);
                else sheetMove.to(0, vy);
            }
        };
        return body;
    }

    /** 面板标题列的圆形玻璃按钮；tinted = 主色。两个都是关闭面板（设定是即时生效的）。 */
    private View circle(int icon, boolean tinted, String name) {
        GlassView b = new GlassView(ui, null, -1, tinted ? ui.fill : ui.glassTop);
        if (!tinted) b.clear();
        b.addView(ui.icon(icon, tinted ? 0xFFFFFFFF : ui.text), new FrameLayout.LayoutParams(ui.px(20), ui.px(20), Gravity.CENTER));
        b.setContentDescription(name);
        b.setOnClickListener(v -> closeSheet(0));
        GlassView.springy(b);
        return b;
    }

    /** 面板打开的程度：后面的页面缩小、圆角、往下沉一点，像 iOS 的卡片式面板。 */
    private void behind(float open) {
        open = Math.max(0, Math.min(1, open));
        float k = 1 - .07f * open;
        stage.setScaleX(k);
        stage.setScaleY(k);
        stage.setTranslationY(ui.px(8) * open);
        stageCorner = ui.px(16) * open;
        stage.setClipToOutline(open > 0);
        stage.invalidateOutline();
    }

    private void closeSheet(float vy) {
        if (sheet == null) return;
        View f = sheetFrame, d = dim;
        sheet = null;
        sheetFrame = null;
        d.setClickable(false);
        float h = f.getHeight() + ((FrameLayout.LayoutParams) f.getLayoutParams()).bottomMargin;
        sheetMove = new Spring(.4f, 1, .5f, v -> {
            f.setTranslationY(v);
            float open = 1 - v / Math.max(1, h);
            d.setAlpha(Math.max(0, open));
            dock.setAlpha(Math.min(1, 1 - open));
            behind(open);
        });
        sheetMove.value = f.getTranslationY();
        sheetMove.then(() -> { root.removeView(f); root.removeView(d); dock.setAlpha(1); behind(0); });
        sheetMove.to(h, vy);
        if (sheetGame != null) { sheetGame = null; build(); }
    }

    // ------------------------------------------------------------ 动作

    /** 等悬浮窗服务真的跑起来再打勾；3 秒还没起来就退回去。 */
    private void waitRunning(SlideToConfirm s, int tries) {
        if (OverlayService.running) { s.success(); return; }
        if (tries > 30) { s.unlock(); toast("悬浮球没有启动，请再试一次"); return; }
        h.postDelayed(() -> waitRunning(s, tries + 1), 100);
    }

    private void overlayChanged() {
        store.saveOverlay();
        if (OverlayService.running) startService(new Intent(this, OverlayService.class).setAction(OverlayService.APPEARANCE));
    }

    private void send() {
        if (!usb.connected()) { usb.connect(true); toast("S3-B 还没连接"); return; }
        waiting = true;
        usb.sendProfile(store.current());
        h.postDelayed(() -> { if (waiting) { waiting = false; toast("S3-B 没有回应，请再试一次"); } }, 2000);
    }

    /** 网页改过 S3-B 的键位时，把板子上的那份拿回目前的游戏。名称和按键大小留著手机的。 */
    private void readBack() {
        byte[] b = usb.board();
        if (b == null || !store.current().adopt(b)) { toast("读不懂 S3-B 上的键位"); return; }
        store.save();
        build();
        toast("已读回网页改过的键位");
    }

    private void showConnectionDetails() {
        String s = usb.describe();
        String product = usb.productLabel();
        if (!product.isEmpty()) s = "板卡：" + product + "\n\n" + s;
        if (usb.replying() && usb.fw >= 0) s += "\n\n固件：" + Update.fwName(usb.fw);
        new AlertDialog.Builder(this).setTitle("连接详情").setMessage(s)
                .setPositiveButton("关闭", null).show();
    }

    private void showHelp() {
        String s = "控制页\n"
                + "1. 在游戏卡片切到要玩的游戏，滑到最右边启动悬浮球。\n"
                + "2. 进入游戏后点悬浮球调整键位。\n\n"
                + "手机截图发到电脑\n"
                + "先用手机系统截图，再在游戏卡片点「发送最新截图」；也可以点「从相册选图」选一张游戏画面。电脑端显示图片后，可以编辑键位并同步回手机写入板子。\n\n"
                + "连接\n"
                + "状态卡显示 S3-B 和手机连接；「连接详情」可查看键鼠、S3-A、固件等详细信息。\n\n"
                + Update.NOTICE;
        new AlertDialog.Builder(this).setTitle("使用帮助").setMessage(s)
                .setPositiveButton("知道了", null).show();
    }

    @Override public void onProfileResult(int r) {
        if (!waiting) return;
        waiting = false;
        if (r != 1) toast(r == 2 ? "已套用，但 S3-B 存档失败，断电后会丢失" : rejected());
    }

    /** S3-B 拒绝键位：有背包键时多半是固件太旧 */
    private String rejected() {
        return store.current().hasBag() ? "S3-B 固件太旧，不认得背包键：请到「烧录」更新 B 的固件" : "S3-B 拒绝了这份键位";
    }

    /** 板子的固件比这版 APP 需要的、或伺服器上最新的旧。还没收到板子回复时不算。 */
    private boolean fwOld() { return usb.replying() && usb.fw >= 0 && usb.fw < update.wantFw(false); }

    private void updateFw() {
        boolean old = fwOld();
        if (fwBoard != null) {
            String s = !usb.replying() || usb.fw < 0 ? "没接上" : old ? "要更新 · " + (usb.fw > 0 ? Update.fwName(usb.fw) : "旧版") : Update.fwName(usb.fw);
            if (!s.contentEquals(fwBoard.getText())) fwBoard.setText(s);
            fwBoard.setTextColor(old ? ui.warn : ui.sub);
        }
    }

    @Override public void onStatus() {
        if (state == null) return;
        updateCurve();
        updateHand();
        updateFw();
        String title, sub;
        if (!usb.present()) { title = "S3-B 未连接"; sub = "检查 USB 线和 OTG"; }
        else if (!usb.connected()) { title = "等待 USB 授权"; sub = "请在弹窗中允许"; }
        else if (!usb.replying()) { title = "S3-B 没有回应"; sub = "重新插拔 USB 线"; }
        else { title = "S3-B 正常"; sub = "手机已连接"; }
        if (!title.contentEquals(state.getText())) state.setText(title);
        if (!sub.contentEquals(mode.getText())) mode.setText(sub);
        boolean ok = usb.replying();
        int links = usb.links();
        ((android.graphics.drawable.GradientDrawable) statusDot.getBackground())
                .setColor(ok ? ui.good : links > 0 ? ui.warn : ui.sub);
        if (fwChip != null) {
            boolean old = fwOld();
            boolean show = ok && usb.fw >= 0;
            String ft = !show ? "" : old ? "固件要更新" : "固件已最新";
            if (!ft.contentEquals(fwChip.getText())) fwChip.setText(ft);
            fwChip.setVisibility(show ? View.VISIBLE : View.GONE);
            fwChip.setTextColor(old ? ui.warn : ui.good);
            fwChip.setBackground(ui.round(old ? 0xFFFFF3E0 : 0xFFEAF7EF, 999));
        }
        if (syncText == null || write == null || read == null) return;
        boolean same = usb.onBoard(store.current());
        boolean web = usb.webChanged(store.current());
        String st;
        if (!usb.connected()) st = "接上 S3-B 后可写入";
        else if (web) st = "网页改过 S3-B 的键位";
        else if (!usb.boardKnown()) st = "正在读取 S3-B";
        else if (same) st = "键位已写入 S3-B";
        else st = "键位还没写入 S3-B";
        if (!st.contentEquals(syncText.getText())) syncText.setText(st);
        syncText.setTextColor(same ? ui.good : ui.sub);
        if (writeIcon != null) writeIcon.setColorFilter(same ? ui.good : ui.ter);
        write.setVisibility(usb.connected() ? View.VISIBLE : View.GONE);
        write.setText(same ? "重新写入" : "写入");
        int rv = web ? View.VISIBLE : View.GONE;
        if (read.getVisibility() != rv) read.setVisibility(rv);
    }

    private interface Text { void accept(String s); }

    private void ask(String title, String value, Text ok) {
        EditText e = new EditText(this);
        e.setText(value);
        e.setHint("游戏名称");
        e.setSingleLine();
        e.setSelection(value.length());
        FrameLayout box = new FrameLayout(this);
        box.setPadding(ui.px(20), ui.px(8), ui.px(20), 0);
        box.addView(e);
        new AlertDialog.Builder(this).setTitle(title).setView(box).setNegativeButton("取消", null).setPositiveButton("完成", (d, w) -> {
            String s = e.getText().toString().trim();
            if (!s.isEmpty()) ok.accept(s);
        }).show();
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }
}
