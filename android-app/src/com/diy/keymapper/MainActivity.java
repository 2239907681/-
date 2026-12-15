package com.diy.keymapper;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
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

/** 三個分頁：控制（連線和啟動，點遊戲名稱選鍵位）、燒錄（從伺服器更新板子的韌體）、設定。細項放在底部面板。 */
public class MainActivity extends Activity implements UsbLink.Listener {
    private final Handler h = new Handler(Looper.getMainLooper());
    private static final Handler bootH = new Handler(Looper.getMainLooper());   // onPause 會清掉 h，開機檢查不能放在 h 上
    private UsbLink usb;
    private Store store;
    private Ui ui;
    private FrameLayout root, stage;                     // stage = 玻璃底下的內容：背景和分頁
    private View dim, coverBack;              // 返回鍵浮在 stage 外面，才能折射底下捲動的內容
    private Ui.Pill pill;
    private static final int TABS = 4;                  // 控制、軌跡、燒錄、設定；遊戲改成從控制頁點名稱打開
    private static final int T_CONTROL = 0, T_HAND = 1, T_FLASH = 2, T_SETTINGS = 3;
    private final ScrollView[] pages = new ScrollView[TABS];
    private final FrameLayout[] roots = new FrameLayout[TABS];   // 每個分頁一層，推入的頁面也放在這裡
    private final LinearLayout[] tabs = new LinearLayout[TABS];
    private LinearLayout dock, items;
    private GlassView sync, sheet, bar, lens;
    private DragFrame sheetFrame, tabFrame;
    private FrameLayout cover, gameSlot;                // cover = 遊戲切換頁；gameSlot = 控制頁放遊戲卡片的位置
    private LinearLayout coverList;
    private View gameTile;
    private Spring sheetMove, pos, lift, syncShow, flip, zoom, swap;
    private boolean syncOn, lifted;
    private int shown = -1;
    private Profile sheetGame;
    private ChainView chain;
    private TextView state, stateDetail, mode, syncText;
    private Button write, read;
    private boolean waiting, land;
    private java.util.function.IntConsumer keyWait;      // 正在等鍵盤按鍵（選呼出游標的鍵）
    private int tab, insetTop, insetBottom;
    private View statusDot;
    private final View[] navBars = new View[TABS];        // 捲過大標題後浮現的小標題列
    private float stageCorner;
    private static final int BLUE = 0xFF0A84FF, ORANGE = 0xFFFF9F0A, GREEN = 0xFF30D158, INDIGO = 0xFF5E5CE6, GRAY = 0xFF8E8E93, PINK = 0xFFFF375F, PURPLE = 0xFFBF5AF2;
    private static final String[] TITLES = {"", "軌跡採樣", "燒錄", "設定"};   // 控制頁捲動時只出現半透明底，不放字
    // 軌跡頁
    private View handDot;
    private TextView handState, handHint;
    private FrameLayout handCard, grow;                  // handCard：深色圖框；grow：它長大鋪滿畫面的轉場
    private final android.graphics.RectF growFrom = new android.graphics.RectF();
    private float growK;
    private Spring growing;
    private boolean grown;                               // 已經鋪滿並打開採樣頁，回來時要縮回去
    private Hand hand;
    // 燒錄頁
    private Flash flash;
    private final Flash.Listener flashListener = this::updateFlash;
    private View flashDot, flashCard;
    private TextView flashState, flashHint, flashVersion, flashFoot, flashTitle, flashPct, flashDetail;
    private FlashViews.Steps flashSteps;
    private FlashViews.Bar flashBar;
    private SlideToConfirm flashSlide;
    private Spring flashShow;
    private boolean flashShown;
    private View fwCard;                                 // 控制頁：板子固件太舊的提醒
    private TextView fwTitle, fwDetail, fwBoard;         // fwBoard：燒錄頁「板上固件」那列
    // 更新
    private Update update;
    private FrameLayout updateCover;                     // 更新頁：一層玻璃蒙住整個 APP，一定要更新時關不掉
    private Veil veil;
    private View updateBody;                             // 玻璃上的內容
    private long updateAt;                               // 什麼時候開始蒙：先讓人看到 APP，再蒙上去
    private boolean updateStill;                         // 重建更新頁（轉屏、邊界改變）時不重播動畫
    private TextView updateTitle, updateSub, updateNotes, updateHint, aboutVersion;
    private Button updateGo, updateWeb, updateLater;
    private Veil.Rim updateRim;                          // 沿著圓圈邊緣走的下載進度
    private ImageView updateIcon;
    private TextView updatePct;                          // 圓圈裡的百分比，下載時代替圖示
    private boolean updateOpen;                          // 不強制的更新：使用者自己點開的

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            usb.poll();
            if (keyWait != null && usb.connected()) usb.send(UsbLink.SET_EDIT, (byte) 1);   // 板子 3 秒沒收到會自己退出
            onStatus();
            updateFlash();                               // 接上、拔掉板子時更新燒錄頁的狀態卡片
            showUpdate();                                // 燒錄中不蓋，燒完才蓋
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
        ui = new Ui(this, Ui.night(this), true);          // iOS 設定 App 樣式：素色背景、分組清單，跟隨系統深淺色
        updateStill = b != null && b.getBoolean("veil");
        tab = b == null ? 0 : Math.max(0, Math.min(TABS - 1, b.getInt("tab")));
        setContentView(layout());
        int f = View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
        if (!ui.dark) f |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;   // 淺色背景用深色狀態列圖示
        root.setSystemUiVisibility(f);
        if (Build.VERSION.SDK_INT >= 29) getWindow().setNavigationBarContrastEnforced(false);
        root.setOnApplyWindowInsetsListener((v, in) -> {
            insets(in.getSystemWindowInsetLeft(), in.getSystemWindowInsetTop(), in.getSystemWindowInsetRight(), in.getSystemWindowInsetBottom());
            return in.consumeSystemWindowInsets();
        });
        if (b == null && Build.VERSION.SDK_INT >= 33) requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
    }

    // ------------------------------------------------------------ 開不起來時自救

    /**
     * 有用戶開 APP 一直白屏（小米 14 Pro、HyperOS 2）。開啟時先記下「開始」，畫面跑滿 3 秒才清掉：
     * 主執行緒或繪圖卡住時清不掉，下次開啟就改用簡化畫面（不用 RenderEffect、著色器）。
     * 當機時把錯誤存起來，下次開啟顯示，用戶可以複製傳給開發者。
     */
    private void boot() {
        android.content.SharedPreferences bp = getSharedPreferences("boot", 0);
        Ui.loadSafe(this);
        if (!bp.getBoolean("safeFix27", false)) {      // 2.7.0 以前常被誤判成白屏而自動打開簡化畫面：升級後還原一次
            Ui.safe = false;
            bp.edit().putBoolean("safe", false).putBoolean("starting", false).putBoolean("safeFix27", true).commit();
        }
        boolean stuck = bp.getBoolean("starting", false) && !Ui.safe;
        if (stuck) { Ui.safe = true; bp.edit().putBoolean("safe", true).commit(); }
        bp.edit().putBoolean("starting", true).commit();   // 同步寫入：卡住被強制關掉前一定要存好
        // 畫面真的畫出來（連續 3 幀）才清掉。原本是開啟 3 秒後才清：3 秒內切去遊戲、劃掉 APP、或畫面重建，
        // 下次開啟都會被誤判成卡住而改用簡化畫面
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
                    + "，執行緒 " + t.getName() + "\n" + w;
            bp.edit().putString("crash", s.length() > 6000 ? s.substring(0, 6000) : s).commit();
            if (prev != null) prev.uncaughtException(t, e);
        });
        if (crash != null || stuck) bootH.post(() -> {
            if (isFinishing() || isDestroyed()) return;
            bp.edit().remove("crash").apply();
            String msg = crash != null ? "上次 APP 發生錯誤而關閉。請按「複製」把錯誤內容傳給開發者。\n\n" + crash
                                       : "上次開啟時畫面卡住，已自動改用簡化畫面（不顯示玻璃特效）。可以在「設定 → 外觀」關掉簡化畫面。";
            AlertDialog.Builder d = new AlertDialog.Builder(this).setTitle(crash != null ? "APP 上次關閉了" : "已改用簡化畫面").setMessage(msg)
                    .setPositiveButton("好", null);
            if (crash != null) d.setNeutralButton("複製", (x, y) -> {
                android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                cm.setPrimaryClip(android.content.ClipData.newPlainText("錯誤", crash));
                toast("已複製");
            });
            d.show();
        });
    }

    private String versionName() {
        try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionName; }
        catch (Exception e) { return "?"; }
    }

    @Override protected void onSaveInstanceState(Bundle b) { super.onSaveInstanceState(b); b.putInt("tab", tab); b.putBoolean("veil", updateCover != null); }
    @Override protected void onResume() { super.onResume(); build(); if (veil != null) veil.refresh(); if (grow != null) shrinkSoon(); usb.add(this); flash.add(flashListener); usb.connect(true); update.changed = this::showUpdate; update.check(false); h.post(tick); }
    @Override protected void onPause() { if (!grown) dropGrow(); h.removeCallbacksAndMessages(null); usb.remove(this); flash.remove(flashListener); update.changed = null; waiting = false; super.onPause(); }
    @Override public void onBackPressed() {
        if (grow != null) return;                        // 轉場中
        if (updateCover != null) { if (update.forced()) super.onBackPressed(); else closeUpdate(); }
        else if (sheet != null) closeSheet(0);
        else if (cover != null) closeSwitcher();
        else if (tab != 0) show(0);
        else super.onBackPressed();
    }

    // ------------------------------------------------------------ 骨架

    private View layout() {
        root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000);              // 面板打開時頁面縮小，露出的四角是黑色（和 iOS 一樣）
        stage = new FrameLayout(this);
        stage.setBackgroundColor(ui.bg);                  // 浮層玻璃（標籤列、面板、返回鍵）折射的就是 stage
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
            ScrollView sc = pages[i];
            View bar = navBars[i];
            sc.setOnScrollChangeListener((v, x, y, ox, oy) -> collapse(bar, y));
            collapse(bar, 0);
            stage.addView(roots[i], new FrameLayout.LayoutParams(-1, -1));
        }
        root.addView(stage, new FrameLayout.LayoutParams(-1, -1));

        // 橫屏高度不夠，寫入提示和標籤列排成一行
        land = getResources().getDisplayMetrics().widthPixels > getResources().getDisplayMetrics().heightPixels;
        dock = land ? ui.line() : ui.column();
        dock.setGravity(Gravity.CENTER);
        dock.setClipChildren(false);
        dock.setClipToPadding(false);
        // 鍵位還沒寫入時才出現，浮在標籤列上方
        sync = new GlassView(ui, stage, -1, ui.glassTop).floating();
        LinearLayout row = ui.line();
        row.setPadding(ui.px(20), ui.px(5), ui.px(5), ui.px(5));
        syncText = ui.text("", 15, ui.text, true);
        row.addView(syncText, Ui.lp(0, -2, 1));
        read = ui.button("讀回", false, this::readBack);
        GlassView.springy(read);
        row.addView(read);
        LinearLayout.LayoutParams gap = Ui.lp(-2, -2, 0);
        gap.leftMargin = ui.px(6);
        write = ui.button("寫入", true, this::send);
        GlassView.springy(write);
        row.addView(write, gap);
        sync.addView(row);
        LinearLayout.LayoutParams sp = Ui.lp(Math.min(width - ui.px(40), ui.px(340)), -2, 0);
        if (land) sp.rightMargin = ui.px(10); else sp.bottomMargin = ui.px(10);
        dock.addView(sync, sp);
        sync.setVisibility(View.GONE);
        syncShow = new Spring(.4f, .7f, .002f, v -> {
            sync.setAlpha(Math.max(0, Math.min(1, v)));
            sync.setScaleX(.86f + .14f * v);
            sync.setScaleY(.86f + .14f * v);
            sync.setTranslationY((1 - v) * ui.px(18));
        });

        dock.addView(tabBar(), Ui.lp(-2, -2, 0));
        root.addView(dock, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        insets(0, 0, 0, 0);
        return root;
    }

    /** iOS 的大標題：往上捲過大標題後，頂端浮現一條半透明的標題列，標題縮成置中的小字。 */
    private View navBar(String name) {
        FrameLayout bar = new FrameLayout(this);
        bar.setBackground(new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[]{
                new android.graphics.drawable.ColorDrawable(ui.dark ? 0xF0121212 : 0xF0F8F8FA), hairline()}));
        TextView t = ui.text(name, 17, ui.text, true);
        t.setGravity(Gravity.CENTER);
        t.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);   // 大標題已經唸過
        bar.addView(t, new FrameLayout.LayoutParams(-1, ui.px(44), Gravity.BOTTOM));
        return bar;
    }

    private android.graphics.drawable.Drawable hairline() {
        android.graphics.drawable.LayerDrawable l = new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[]{new android.graphics.drawable.ColorDrawable(ui.line)});
        l.setLayerGravity(0, Gravity.BOTTOM | Gravity.FILL_HORIZONTAL);
        l.setLayerHeight(0, Math.max(1, Math.round(ui.dp / 3)));
        return l;
    }

    /** 大標題捲出去的程度決定標題列的透明度：底色先出現，小標題跟著淡入並微微上移。 */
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
        v.setClipToPadding(false);                        // 卡片的投影會伸進左右留白，不能被裁掉
        v.setClipChildren(false);
        return v;
    }

    // ------------------------------------------------------------ 標籤列：按住會浮起一片透鏡，可以左右拖到其他分頁

    private View tabBar() {
        // 四格要放得進窄手機；橫屏時左邊還要留位置給「寫入」提示
        int pad = ui.px(5), room = getResources().getDisplayMetrics().widthPixels - ui.px(land ? 400 : 40) - 2 * pad;
        int tw = Math.max(ui.px(56), Math.min(ui.px(92), room / TABS));
        tabFrame = new DragFrame(this);
        tabFrame.setClipChildren(false);
        bar = new GlassView(ui, stage, -1, ui.glassTop).floating();
        FrameLayout track = new FrameLayout(this);
        track.setPadding(pad, pad, pad, pad);
        track.setClipChildren(false);
        track.setClipToPadding(false);
        bar.setClipChildren(false);
        pill = new Ui.Pill(TABS, ui.dark ? 0x2EFFFFFF : 0x1A000000, pad, 0);   // 平常的選取底色
        track.setBackground(pill);
        items = ui.line();
        int[] icons = {R.drawable.ic_link, R.drawable.ic_trace, R.drawable.ic_bolt, R.drawable.ic_tune};
        String[] names = {"控制", "軌跡", "燒錄", "設定"};
        for (int i = 0; i < TABS; i++) {
            int k = i;
            tabs[i] = ui.iconButton(icons[i], names[i], ui.text, () -> show(k));   // 只給無障礙服務用，觸控由 tabFrame 處理
            tabs[i].setBackground(null);
            items.addView(tabs[i], Ui.lp(tw, -2, 0));
        }
        // 透鏡放在圖示下面，折射的是背景照片；滑過的圖示自己放大，看起來像被透鏡放大
        lens = new GlassView(ui, stage, -1, ui.dark ? 0x00FFFFFF : 0x66FFFFFF).lens();   // 清玻璃，不提亮
        lens.setAlpha(1);                                 // 選取的分頁平常就有一片透鏡，按住時放大
        track.addView(lens, new FrameLayout.LayoutParams(tw, -1));
        track.addView(items, new FrameLayout.LayoutParams(-2, -1));   // 兩個都 MATCH_PARENT，FrameLayout 才會把透鏡量成標籤列內側的高度
        bar.addView(track);
        tabFrame.addView(bar, new FrameLayout.LayoutParams(-2, -2));

        pos = new Spring(.34f, .78f, .002f, v -> {
            pill.set(v, pill.alpha);
            lens.setTranslationX(v * tw);
            float stretch = Math.min(.16f, Math.abs(pos.velocity) * .025f);   // 移動越快拉得越長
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
                if (k != Math.round(pos.target)) pos.to(k);  // 按到別的分頁：透鏡先滑過去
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

    /** 透鏡浮起時，它正下方的圖示跟著放大。 */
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
        if (updateCover != null) h.post(() -> { dropUpdate(); updateStill = true; showUpdate(); });   // 邊界變了：重排
    }

    /** 上下留白放在內容裡，捲動時才會從狀態列和玻璃底下穿過。 */
    private void pad(View content) { content.setPadding(0, insetTop + ui.px(land ? 8 : 20), 0, insetBottom + ui.px(land ? 96 : 164)); }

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
        // 視差推入：新頁從標籤的方向整頁推進來，舊頁只往反方向退三成並淡出；背景圖不動（用 design/tab-motion.html 選的）
        View in = roots[k], out = roots[from];
        in.bringToFront();                               // 新頁要蓋在舊頁上面，往左切時也一樣
        float d = (k > from ? 1 : -1) * Math.max(1, root.getWidth());
        flip = new Spring(.5f, 1, .001f, p -> {
            in.setTranslationX(d * (1 - p));
            out.setTranslationX(-.3f * d * p);
            out.setAlpha(Math.max(0, 1 - p));            // 一路淡到全透明，結束時藏起來才不會突然消失
        });
        flip.snap(0);
        flip.then(this::settle).to(1);
    }

    /** 換頁動畫結束或被打斷：藏起舊分頁，全部歸位。 */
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
        buildHand();
        buildFlash();
        buildSettings();
        if (cover != null) fillSwitcher();
        show(tab);
        onStatus();
    }

    private void choose(int i) { store.selected = i; store.save(); build(); }
    private void changed() { store.save(); onStatus(); }

    // ------------------------------------------------------------ 控制

    private FrameLayout tile(LinearLayout content) {
        FrameLayout g = new FrameLayout(this);
        g.setBackground(ui.ripple(ui.card, 26));
        content.setPadding(ui.px(20), ui.px(18), ui.px(20), ui.px(18));
        g.addView(content, new FrameLayout.LayoutParams(-1, -1));
        return g;
    }

    private void buildControl() {
        LinearLayout l = page(0);                       // 控制頁不放大標題，直接從狀態卡片開始

        LinearLayout link = ui.column(), top = ui.line();
        statusDot = new View(this);
        statusDot.setBackground(ui.round(ui.sub, 999));
        LinearLayout.LayoutParams dp = Ui.lp(ui.px(10), ui.px(10), 0);
        dp.rightMargin = ui.px(10);
        top.addView(statusDot, dp);
        state = ui.text("", 20, ui.text, true);
        top.addView(state, Ui.lp(0, -2, 1));
        link.addView(top);
        mode = ui.text("", 15, ui.sub, false);
        mode.setPadding(ui.px(20), ui.px(3), 0, 0);
        link.addView(mode);
        stateDetail = ui.text("", 15, ui.sub, false);
        stateDetail.setPadding(ui.px(20), ui.px(3), 0, 0);
        link.addView(stateDetail);
        chain = new ChainView(ui);
        LinearLayout.LayoutParams cp = Ui.lp(-1, -2, 0);
        cp.topMargin = ui.px(20);
        link.addView(chain, cp);
        FrameLayout hero = tile(link);
        hero.setBackground(ui.round(ui.card, 26));
        l.addView(hero, Ui.lp(-1, -2, 0));

        // 固件版本校驗：板子的固件比需要的舊才出現，點了到燒錄頁
        LinearLayout old = ui.column();
        fwTitle = ui.text("", 17, ui.warn, true);
        old.addView(fwTitle);
        fwDetail = ui.text("", 15, ui.sub, false);
        fwDetail.setPadding(0, ui.px(4), 0, 0);
        fwDetail.setLineSpacing(0, 1.2f);
        old.addView(fwDetail);
        FrameLayout oldTile = tile(old);
        oldTile.setOnClickListener(v -> { if (flash.state != Flash.RUNNING) flash.targetB = true; show(T_FLASH); });
        GlassView.springy(oldTile);
        LinearLayout.LayoutParams op = Ui.lp(-1, -2, 0);
        op.topMargin = ui.px(12);
        l.addView(oldTile, op);
        oldTile.setVisibility(View.GONE);
        fwCard = oldTile;
        ui.header(l, "目前遊戲");

        gameSlot = new FrameLayout(this);               // 換遊戲時新舊卡片在這裡疊著做視差推入
        gameSlot.setClipChildren(false);
        if (swap != null) swap.stop();
        gameTile = gameTile(store.current(), -1);
        gameSlot.addView(gameTile, new FrameLayout.LayoutParams(-1, -2));
        l.addView(gameSlot, Ui.lp(-1, -2, 0));

        boolean allowed = Settings.canDrawOverlays(this), running = OverlayService.running;
        Intent service = new Intent(this, OverlayService.class);
        SlideToConfirm start = new SlideToConfirm(ui, allowed ? "滑動啟動懸浮球" : "滑動允許顯示懸浮窗", "正在啟動", "懸浮球已啟動", running && allowed, s -> {
            if (!Settings.canDrawOverlays(this)) {      // 沒有權限：打開設定頁，回來時重建
                startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())));
                h.postDelayed(s::unlock, 800);
                return;
            }
            startForegroundService(service);
            waitRunning(s, 0);
        }, () -> stopService(service));
        int m = ui.px(16);
        LinearLayout.LayoutParams sp = Ui.lp(-1, -2, 0);
        sp.setMargins(-m, ui.px(28) - ui.px(14), -m, -ui.px(14));   // 抵掉控件四周給玻璃的留白
        l.addView(start, sp);
        TextView hint = ui.text("", 13, ui.sub, false);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(ui.px(16), ui.px(10), ui.px(16), 0);
        Runnable say = () -> hint.setText(!Settings.canDrawOverlays(this) ? "懸浮球和遊戲游標要顯示在遊戲上方，需要這項權限。"
                : start.done() ? "進入遊戲後點懸浮球，就能調整鍵位。點右邊的勾停止懸浮球。" : "滑到最右邊啟動。啟動後再進入遊戲，點懸浮球就能調整鍵位。");
        start.changed = say;
        say.run();
        l.addView(hint, Ui.lp(-1, -2, 0));
        TextView notice = ui.text(Update.NOTICE, 13, ui.sub, false);
        notice.setGravity(Gravity.CENTER);
        notice.setPadding(ui.px(16), ui.px(28), ui.px(16), 0);
        l.addView(notice, Ui.lp(-1, -2, 0));
    }

    // ------------------------------------------------------------ 遊戲卡片：控制頁一張，切換頁每個遊戲一張，版面相同

    /** at = -1：控制頁那張，點了打開切換頁；否則是切換頁第 at 個遊戲，點了選用。 */
    private View gameTile(Profile p, int at) {
        boolean main = at < 0, on = main || at == store.selected;
        LinearLayout game = ui.column(), head = ui.line();
        head.setMinimumHeight(ui.px(36));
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
            TextView count = ui.text(p.nodes.size() + " 個按鍵", 15, ui.sub, false);
            count.setPadding(ui.px(10), ui.px(2), 0, 0);
            head.addView(count);
        }
        head.addView(new Space(this), Ui.lp(0, 1, 1));
        if (main) {                                      // 玻璃膠囊「切換 ›」
            GlassView swap = new GlassView(ui, null, -1, ui.glassTop).clear();
            LinearLayout in = ui.line();
            in.setPadding(ui.px(14), ui.px(7), ui.px(10), ui.px(7));
            in.addView(ui.text("切換", 15, ui.text, true));
            LinearLayout.LayoutParams ip = Ui.lp(ui.px(13), ui.px(13), 0);
            ip.leftMargin = ui.px(3);
            in.addView(ui.icon(R.drawable.ic_chevron, ui.text), ip);
            swap.addView(in);
            swap.setContentDescription("切換遊戲");
            swap.setOnClickListener(v -> openSwitcher());
            GlassView.springy(swap);
            head.addView(swap);
        } else {
            head.addView(ui.text(p.nodes.size() + " 個按鍵", 15, ui.sub, false));
            ImageView tune = ui.icon(R.drawable.ic_tune, ui.accent);
            tune.setContentDescription(p.name + " 的設定");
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
        FrameLayout t = tile(game);
        if (main) {
            t.setOnClickListener(v -> openSwitcher());
            t.setContentDescription("目前遊戲：" + p.name + "，點一下切換遊戲");
        } else {
            t.setOnClickListener(v -> { Ui.tick(v); pick(at); });
            t.setContentDescription(p.name + (on ? "，使用中" : "，點一下使用"));
        }
        GlassView.springy(t);
        return t;
    }

    // ------------------------------------------------------------ 遊戲切換頁：縮放推入，選好後控制頁的卡片用視差推入換掉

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
        add.setContentDescription("新增遊戲");
        add.setOnClickListener(v -> ask("新增遊戲", "", n -> { Profile g = Profile.defaults(n); g.toggleCode = store.toggleCode; g.cursorHold = store.cursorHold; store.profiles.add(g); pick(store.profiles.size() - 1); }));
        GlassView.springy(add);
        title(l, "選擇遊戲", add);
        coverList = ui.column();
        coverList.setClipChildren(false);
        l.addView(coverList, Ui.lp(-1, -2, 0));
        TextView t = ui.text("點卡片使用這套鍵位，點右上的圖示改名、複製、刪除或調整設定。", 15, ui.sub, false);
        t.setPadding(ui.px(16), ui.px(12), ui.px(16), 0);
        l.addView(t);
        sc.addView(l, new FrameLayout.LayoutParams(-1, -2));
        sc.setPadding(under.getPaddingLeft(), 0, under.getPaddingRight(), 0);
        cover.addView(sc, new FrameLayout.LayoutParams(under.getLayoutParams()));
        host.addView(cover, new FrameLayout.LayoutParams(-1, -1));
        coverBack = backButton(this::closeSwitcher);
        fillSwitcher();
        // 縮放推入：切換頁從 90% 放大進來，控制頁放大到 108% 同時淡出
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

    /** 關掉切換頁：反向縮放回控制頁，不回彈。 */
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
        buildSettings();                                // 呼出游標按鍵的衝突提示跟著遊戲變
        onStatus();
        h.postDelayed(this::swapGame, 160);             // 等控制頁浮現一點再推，才看得到
    }

    /** 視差推入：新卡片從右邊整個推進來，舊卡片往左退三成並淡出。 */
    private void swapGame() {
        if (gameSlot == null) return;
        if (swap != null) swap.stop();
        for (int k = gameSlot.getChildCount() - 1; k >= 0; k--)   // 上一次還沒推完的直接收掉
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
        ui.groupColor = ui.dark ? 0xFF2C2C2E : 0xFFFFFFFF;  // 面板裡的分組比面板亮一層
        if (p.lookOn) ui.lookSettings(set, p, this::changed);
        if (p.joyOn) {
            Ui.Group g = ui.group(set, "移動", ui.groupColor);
            ui.toggle(g, R.drawable.ic_run, GREEN, "Shift 奔跑", null, p.sprintOn, v -> { p.sprintOn = v; changed(); });
            ui.slider(g, -1, 0, "奔跑時斜向角度", "%.0f°", p.sprintAngle, 0, 80, false, v -> p.sprintAngle = Math.round(v), this::changed);
            ui.footer(set, "給輪盤正上方有奔跑鈕的遊戲用。開啟後到遊戲裡的編輯畫面對準位置。");
        }
        Ui.Group g = ui.group(set, "管理", ui.groupColor);
        actionRow(g, "改名", ui.accent, () -> ask("改名", p.name, s -> { p.name = s; store.save(); closeSheet(0); build(); }));
        actionRow(g, "複製", ui.accent, () -> {
            Profile k = new Profile();
            k.copyFrom(p);
            k.name = p.name + " 副本";
            int at = store.profiles.indexOf(p) + 1;
            store.profiles.add(at, k);
            closeSheet(0);
            choose(at);
        });
        if (store.profiles.size() > 1) actionRow(g, "刪除", ui.danger, () -> delete(p));
        ui.groupColor = ui.card;
    }

    /** 只有文字的一列（iOS 的動作列）。 */
    private void actionRow(LinearLayout g, String name, int color, Runnable r) {
        LinearLayout row = ui.row(g, 0, 0, name);
        ((TextView) ((LinearLayout) row.getChildAt(0)).getChildAt(0)).setTextColor(color);
        ui.pressable(row, r);
    }

    private void delete(Profile g) {
        new AlertDialog.Builder(this).setTitle("刪除「" + g.name + "」？").setMessage("這套鍵位會從手機移除，無法復原。")
                .setNegativeButton("取消", null).setPositiveButton("刪除", (d, w) -> {
                    Profile now = store.current();
                    store.profiles.remove(g);
                    closeSheet(0);
                    choose(Math.max(0, store.profiles.indexOf(now)));
                }).show().getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(ui.danger);
    }

    /** 按鍵盤上的鍵（板子在編輯模式才會回報按鍵），或從清單點選。左鍵要用來點畫面、滾輪沒有按住狀態，所以不能用。 */
    private void pickToggle() {
        java.util.List<Integer> codes = new java.util.ArrayList<>();
        java.util.List<String> names = new java.util.ArrayList<>();
        for (java.util.Map.Entry<Integer, String> e : Keys.ALL.entrySet())
            if (toggleAllowed(e.getKey())) { codes.add(e.getKey()); names.add(e.getValue()); }
        boolean live = usb.connected();
        AlertDialog d = new AlertDialog.Builder(this).setTitle(live ? "按一下鍵盤上要用的鍵，或從清單選" : "從清單選（接上 S3-B 後也可以直接按鍵盤）")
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
        if (synced) send();                             // 板子上原本就是這份，直接更新；網頁改過時留給使用者決定
        buildSettings();
        onStatus();
        toast("按「" + Keys.name(code) + "」顯示／隱藏遊戲游標");
    }

    private void setCursorHold(boolean hold) {
        if (hold == store.cursorHold) return;
        boolean synced = usb.onBoard(store.current());
        store.setCursorHold(hold);
        if (synced) send();
        buildSettings();
        onStatus();
        toast(hold ? "按住「" + Keys.name(store.toggleCode) + "」顯示遊戲游標，放開隱藏" : "按一下「" + Keys.name(store.toggleCode) + "」顯示遊戲游標，再按一下隱藏");
    }

    @Override public void onKey(int code, boolean down) {
        if (keyWait != null && down && toggleAllowed(code)) keyWait.accept(code);
    }

    // ------------------------------------------------------------ 軌跡採樣

    private void buildHand() {
        hand = Store.loadHand(this);
        LinearLayout l = page(T_HAND);
        title(l, "軌跡採樣", null);

        // 狀態卡片：S3-B 現在用哪一份；點一下處理（補寫入、去燒錄頁更新）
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

        // 深色圖框：速度曲線，試播時換成輪盤。底圖和採樣頁相同，控件浮在圖上，和底欄同一種玻璃（折射底圖的同心圓）
        int high = land ? 270 : 360, foot = 44;           // foot：圖往上讓給控件的一半高度
        FrameLayout card = new FrameLayout(this);
        card.setBackground(ui.round(0xFF050810, 26));
        card.setClipToOutline(true);
        HandPreview pv = new HandPreview(ui, hand, .30f, foot);
        pv.setVisibility(View.GONE);
        HandSky sky = new HandSky(ui).center(.5f, .5f - foot / (float) high, ui.px(high - 2 * foot) * .30f);
        // 圖框是深色的：裡面的字和玻璃一律用深色模式的（淺色模式底欄的玻璃帶白霧，放在深色圖上會變成一塊灰）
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
        SlideToConfirm slide = new SlideToConfirm(glass, hand == null ? "滑動開始採樣" : "滑動重新採樣", "", "", false, v -> root.post(this::growOut), () -> { });
        int mx = ui.px(16), my = ui.px(14);
        LinearLayout.LayoutParams sp = Ui.lp(0, -2, 1);
        sp.setMargins(-mx, -my, -mx, -my);                // 抵掉滑條四周的留白
        if (hand != null) {
            Button[] play = new Button[1];
            play[0] = glass.pane("試播", false, () -> {
                boolean on = !pv.playing();
                pv.demo(on);
                play[0].setText(on ? "停止" : "試播");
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

        ui.footer(l, "錄 " + Hand.TOTAL + " 次你推輪盤的軌跡（" + Hand.N_PUSH + " 次推出、" + Hand.TURNS.length
                + " 次轉向，約 2 分鐘），S3-B 推輪盤時就照你的速度、弧度走。所有遊戲共用，輪盤照目前選的遊戲畫出。");
        if (hand != null) {
            Hand mine = hand;
            Ui.Group g = ui.group(l, "播放");
            ui.slider(g, R.drawable.ic_bolt, ORANGE, "推出時間", "%.0f ms", mine.pushMs, Hand.SPEED_MIN, Hand.SPEED_MAX, false, v -> mine.speed(Math.round(v)), () -> {
                mine.touch();
                Store.saveHand(this, mine);
                if (usb.handSupported()) usb.sendHand(mine);
                updateHand();
            });
            ui.footer(l, "越小越靈敏，轉向會跟著變。軌跡的形狀和每次的快慢差別保留。");

            g = ui.group(l, "我的軌跡");
            handRow(g, R.drawable.ic_stick, BLUE, "推出", mine, Hand.PUSH);
            handRow(g, R.drawable.ic_flip, GREEN, "轉向", mine, Hand.TURN);
            LinearLayout reach = ui.row(g, R.drawable.ic_swipe, INDIGO, "推出距離");
            reach.addView(ui.text(String.format("%.2f 倍半徑", mine.range(Hand.PUSH, s -> s.dist)[0]), 15, ui.sub, false));
            ui.link(g, R.drawable.ic_wave, PURPLE, "軌跡與分析", null, () -> openHand(false));

            g = ui.group(l, null);
            ((LinearLayout.LayoutParams) g.getLayoutParams()).topMargin = ui.px(22);
            ui.link(g, R.drawable.ic_undo, GRAY, "恢復內建輪盤", null, this::clearHand);
        }
        updateHand();
    }

    private void handRow(LinearLayout to, int icon, int color, String name, Hand m, int type) {
        ui.row(to, icon, color, name).addView(ui.text(m.count(type) + " 次・平均 " + Math.round(m.range(type, s -> s.ms)[0]) + " ms", 15, ui.sub, false));
    }

    // ------------------------------------------------------------ 轉場：深色圖框從原位延伸鋪滿整個畫面，再打開採樣頁；回來時縮回去

    private void growOut() {
        if (grow != null || handCard == null || isFinishing()) return;
        int[] a = new int[2], b = new int[2];
        handCard.getLocationInWindow(a);
        root.getLocationInWindow(b);
        float W = root.getWidth(), H = root.getHeight(), w = handCard.getWidth(), hh = handCard.getHeight();
        growFrom.set(a[0] - b[0], a[1] - b[1], a[0] - b[0] + w, a[1] - b[1] + hh);
        FrameLayout f = new FrameLayout(this);
        f.setClickable(true);                             // 轉場中不收觸控
        f.setOutlineProvider(new android.view.ViewOutlineProvider() {
            @Override public void getOutline(View v, android.graphics.Outline o) {
                float k = growK;
                o.setRoundRect(Math.round(growFrom.left * (1 - k)), Math.round(growFrom.top * (1 - k)),
                        Math.round(growFrom.right + (v.getWidth() - growFrom.right) * k), Math.round(growFrom.bottom + (v.getHeight() - growFrom.bottom) * k), ui.px(26) * (1 - k));
            }
        });
        f.setClipToOutline(true);
        // 同一個圓心、整個畫面大的底圖：框長大時同心圓一路往外延伸，不是把圖放大
        HandSky sky = new HandSky(ui).center(growFrom.centerX() / W, (growFrom.centerY() - ui.px(44)) / H, (hh - ui.px(88)) * .30f);
        f.addView(sky, new FrameLayout.LayoutParams(-1, -1));
        grow = f;
        grown = false;
        growing = new Spring(.52f, 1, .004f, this::growTo);
        growing.value = 0;
        growTo(0);
        root.addView(f, new FrameLayout.LayoutParams(-1, -1));
        // 手機轉成橫的時候用淡入淡出，兩邊都是同一張深色底圖，接得起來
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
        grow.setAlpha(Math.min(1, growK * 8));            // 一開始蓋在圖框上，很快淡入蓋掉曲線和滑條
        grow.invalidateOutline();
    }

    /** 分頁剛重建，等第一次排版完才知道圖框在哪裡。 */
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
        new AlertDialog.Builder(this).setTitle("恢復內建輪盤？").setMessage("錄好的軌跡會刪除，要用就得重新採樣。")
                .setNegativeButton("取消", null).setPositiveButton("刪除軌跡", (d, w) -> {
                    Store.saveHand(this, null);
                    if (usb.handSupported()) usb.sendHand(null);
                    buildHand();
                }).show().getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(ui.danger);
    }

    /** 每秒和寫入結果回來時更新；文字沒變就不動，避免重新排版。 */
    private void updateHand() {
        if (handState == null) return;
        boolean link = usb.replying() && usb.proto >= 0;
        String s, t;
        int col = ui.sub;
        if (link && !usb.handSupported()) { s = "S3-B 要更新"; t = "這版固件還不能用軌跡，點這裡到「燒錄」更新。"; col = ui.warn; }
        else if (link && usb.handFromWeb()) { s = "使用網頁錄的軌跡"; t = hand == null ? "S3-B 正在照網頁錄的軌跡推輪盤。" : "S3-B 正在照網頁錄的軌跡推輪盤。點這裡改用 APP 這份。"; col = ui.good; }
        else if (hand == null) { s = "還沒採樣"; t = "目前用內建的輪盤動作。"; }
        else if (!link) { s = "已採樣"; t = "接上 S3-B 就會自動寫入。"; }
        else if (usb.handOnBoard(hand)) { s = "使用中"; t = "S3-B 正在照你的軌跡推輪盤。"; col = ui.good; }
        else { s = "還沒寫入 S3-B"; t = "點這裡寫入。"; col = ui.warn; }
        if (!s.contentEquals(handState.getText())) handState.setText(s);
        if (!t.contentEquals(handHint.getText())) handHint.setText(t);
        ((android.graphics.drawable.GradientDrawable) handDot.getBackground()).setColor(col);
    }

    @Override public void onHandResult(int r) {
        if (r == 0) toast("S3-B 拒收了這份軌跡");
        else if (r == 2) toast("已套用，但 S3-B 存檔失敗，重新開機後會消失");
        updateHand();
    }

    // ------------------------------------------------------------ 燒錄

    private void buildFlash() {
        flash.loadList(false);
        LinearLayout l = page(T_FLASH);
        title(l, "燒錄", null);

        // 狀態卡片：手機接著什麼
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
            if (flash.state == Flash.RUNNING) { toast("燒錄中，不能換板子"); return; }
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
        ui.choice(g, R.drawable.ic_keyboard, ORANGE, "方式", new String[]{"自動", "更新", "全量"}, flash.mode, k -> {
            if (flash.state == Flash.RUNNING) return;
            flash.mode = k;
            updateFlash();
        });
        flashFoot = ui.footer(l, "");
        updateFw();

        // 滑動開始；完成後點勾收起進度
        SlideToConfirm start = new SlideToConfirm(ui, "滑動開始燒錄", "正在燒錄", "燒錄完成", flash.state == Flash.DONE, this::startFlash, () -> flash.reset());
        if (flash.state == Flash.RUNNING) start.busy();
        flashSlide = start;
        int m = ui.px(16);
        LinearLayout.LayoutParams sp = Ui.lp(-1, -2, 0);
        sp.setMargins(-m, ui.px(28) - ui.px(14), -m, -ui.px(14));
        l.addView(start, sp);

        // 進度卡片：開始燒錄時從下面浮上來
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

        ui.header(l, "說明");
        Accordion help = new Accordion(ui);
        l.addView(help, Ui.lp(-1, -2, 0));
        help(help, R.drawable.ic_book, PINK, "開始使用", "1. 上面選要燒的板子（S3-B 或 S3-A），方式保持「自動」。\n2. 接線：S3-B 照常接手機平常用的 USB 口；S3-A 接 COM 口。\n3. 狀態卡片顯示「已接上」後，滑動開始燒錄。第一次會跳出 USB 權限視窗，按「允許」。\n4. 等六個步驟都打勾（約半分鐘到一分半），板子會自己重新開機。燒錄時不要拔線、不要關掉 APP。\n\n燒完點滑塊右邊的勾收起進度。");
        help(help, R.drawable.ic_chip, BLUE, "S3-B 怎麼燒", "手機接 S3-B 平常接手機的那個 USB 口就好，APP 會讓 S3-B 自己進入下載模式，不用按按鍵。\n\n板子上的韌體是 2026-12-09 以前的版本時還不支援這樣做：這一次改接 S3-B 的 COM 口燒，之後就能直接用 USB 口。");
        help(help, R.drawable.ic_keyboard, ORANGE, "S3-A 怎麼燒", "手機接 S3-A 的 COM 口。不要接 S3-A 的 USB 口：那個口的焊盤短接過，會對外輸出 5V，接手機可能倒灌。\n\nAPP 會用 COM 口的自動下載電路讓板子進入下載模式；燒 A 時鍵盤滑鼠可以先拔掉。");
        help(help, R.drawable.ic_flip, INDIGO, "第一次燒錄還是更新", "選「自動」時，APP 連上板子後先比對板上的分區表和程式名稱：和要燒的固件是同一套，就只寫有變動的部分（通常只有程式），鍵位、Wi-Fi 密碼、iPhone 模式都留著；板上沒有韌體或是別的韌體，就整片寫入。板上已經是同一個版本時什麼都不寫，直接重開。");
        help(help, R.drawable.ic_cloud, GREEN, "固件從哪裡來", "從 GitHub Releases 下載固件，下載後會核對 SHA-256，對不上就不燒。下載過的固件留在手機上，下次不用再下載。");
        help(help, R.drawable.ic_eye, GRAY, "燒不進去時", "換一條能傳資料的線（有些線只能充電），確認手機支援 OTG。COM 口燒不進去時按住板子的 BOOT 鍵、按一下 RST，放開 BOOT 再試。燒到一半斷掉板子不會壞，重新燒一次就好。");
        updateFlash();
    }

    private void startFlash(SlideToConfirm s) {
        Firmware fw = flash.firmware(flash.targetB);
        if (fw == null) {
            toast(flash.loading() ? "正在讀取伺服器上的固件，稍等一下" : "讀不到伺服器上的固件，請檢查網路");
            flash.loadList(true);
            h.postDelayed(s::unlock, 500);
            return;
        }
        if (update.tooNew(fw)) {                          // 燒了以後這版 APP 就連不上
            toast("這份固件要先把 APP 更新到最新版才能用");
            update.check(true);
            h.postDelayed(s::unlock, 500);
            return;
        }
        if (flash.attached() == Flash.NONE) {
            toast(flash.targetB ? "手機還沒接上 S3-B" : "手機還沒接上 S3-A 的 COM 口");
            h.postDelayed(s::unlock, 500);
            return;
        }
        if (flash.mode == EspRom.FULL) {                // 全量會清掉鍵位：先問一次
            new AlertDialog.Builder(this).setTitle("全量燒錄？").setMessage("整片重寫，板上的鍵位、Wi-Fi 密碼和 iPhone 模式設定都會清空。只想更新程式請選「自動」或「更新」。")
                    .setNegativeButton("取消", (d, w) -> s.unlock()).setOnCancelListener(d -> s.unlock())
                    .setPositiveButton("全量燒錄", (d, w) -> flash.start(fw, flash.targetB, EspRom.FULL)).show();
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
        if (running) { st = "燒錄中"; hint = "請不要拔線，也不要關掉 APP"; dot = ui.accent; }
        else if (a == Flash.ROM) { st = "板子在下載模式"; hint = "可以直接燒錄"; dot = ui.good; }
        else if (a == Flash.BOARD_B || a == Flash.BOARD_B_IOS) {
            st = "已接上 S3-B";
            hint = (a == Flash.BOARD_B ? "Android 模式" : "iPhone 模式") + (b ? " · 用這條線就能燒" : " · 要燒 S3-A 時改接 S3-A 的 COM 口");
            dot = b ? ui.good : ui.warn;
        } else if (a == Flash.SERIAL) { st = "已接上 USB 串口"; hint = "開發板的 COM 口 · 燒錄時會自動進入下載模式"; dot = ui.good; }
        else { st = "還沒接上板子"; hint = b ? "手機接 S3-B 的 USB 口或 COM 口" : "手機接 S3-A 的 COM 口"; dot = ui.sub; }
        if (!st.contentEquals(flashState.getText())) flashState.setText(st);
        if (!hint.contentEquals(flashHint.getText())) flashHint.setText(hint);
        ((android.graphics.drawable.GradientDrawable) flashDot.getBackground()).setColor(dot);

        Firmware fw = f.firmware(b);
        flashVersion.setText(fw != null ? fw.version : f.loading() ? "讀取中…" : f.listError != null ? "讀不到，點一下重試" : "伺服器上沒有");
        flashVersion.setTextColor(fw == null && !f.loading() && f.listError != null ? ui.warn : ui.sub);
        String[] how = {"自動：連上後先檢查板子。已經有這套韌體就只更新程式、保留鍵位；空板或原本是別的韌體就全量寫入。",
                "更新：只寫有變動的部分，鍵位和設定保留。板上不是這套韌體時會改成全量。",
                "全量：整片重寫，等於網頁燒錄器的完整燒錄，鍵位和設定會清空。"};
        flashFoot.setText((b ? "S3-B 觸控輸出端，Android／iPhone 通用，單板、雙板都用這一個。"
                : "S3-A 鍵鼠輸入端（雙板方案），手機要接 S3-A 的 COM 口。") + "\n" + how[Math.max(0, Math.min(2, flash.mode))]);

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

    // ------------------------------------------------------------ 設定

    private void buildSettings() {
        LinearLayout l = page(T_SETTINGS);
        title(l, "設定", null);
        int[] bubble = {28, 36, 48};
        Ui.Group g = ui.group(l, "懸浮球");
        ui.choice(g, R.drawable.ic_dot, BLUE, "大小", new String[]{"小", "中", "大"}, index(bubble, store.bubbleSize), k -> { store.bubbleSize = bubble[k]; overlayChanged(); });
        ui.slider(g, -1, 0, "不透明度", "%.0f%%", store.bubbleAlpha * 100, 20, 100, false, v -> store.bubbleAlpha = v / 100, this::overlayChanged);

        g = ui.group(l, "遊戲游標");
        ui.slider(g, R.drawable.ic_cursor, ORANGE, "大小", "%.0f dp", store.cursorSize, 16, 80, false, v -> store.cursorSize = Math.round(v), this::overlayChanged);
        int[] fps = {60, 90, 120};
        ui.choice(g, R.drawable.ic_wave, GREEN, "幀率", new String[]{"60", "90", "120"}, index(fps, store.cursorFps), k -> { store.cursorFps = fps[k]; overlayChanged(); });
        String key = Keys.name(store.toggleCode);
        LinearLayout pick = ui.link(g, R.drawable.ic_keyboard, INDIGO, "呼出游標的按鍵", ui.keycap(key), this::pickToggle);
        pick.setContentDescription("呼出游標的按鍵：" + key);
        ui.choice(g, R.drawable.ic_tune, ORANGE, "呼出方式", new String[]{"按一下切換", "按住顯示"}, store.cursorHold ? 1 : 0, k -> setCursorHold(k == 1));
        ui.footer(l, (store.cursorHold ? "按住這個鍵顯示遊戲游標，放開就隱藏" : "按一下顯示遊戲游標，再按一次隱藏")
                + "，所有遊戲共用。鍵盤沒有 ` 鍵時改成別的鍵。螢幕不支援的幀率會自動降到螢幕的最高刷新率。");
        java.util.List<String> clash = new java.util.ArrayList<>();
        for (Profile p : store.profiles) if (p.uses(store.toggleCode).size() > 1) clash.add(p.name);
        if (!clash.isEmpty()) ui.footer(l, "⚠ 這個鍵在「" + String.join("」「", clash) + "」也綁了別的功能，按下時會一起觸發。").setTextColor(ui.warn);

        g = ui.group(l, "外觀");
        ui.toggle(g, R.drawable.ic_eye, GRAY, "降低透明度", null, store.opaque, v -> { GlassView.opaque = store.opaque = v; overlayChanged(); refresh(root); });
        ui.toggle(g, R.drawable.ic_tune, GRAY, "簡化畫面", "不顯示玻璃特效，畫面卡住或白屏時用", Ui.safe, v -> {
            Ui.safe = v;
            getSharedPreferences("boot", 0).edit().putBoolean("safe", v).apply();
            recreate();
        });

        g = ui.group(l, "觸控方向");
        ui.segments(g, "轉向修正", new String[]{"自動", "不轉", "90°", "180°", "270°"}, store.touchTurn + 1, k -> { store.touchTurn = k - 1; overlayChanged(); });
        ui.footer(l, "平板常見：滑鼠往上視角卻往右、按鍵點到別處。選「自動」時，開懸浮球後板子會在畫面中間點三下量出方向"
                + (store.measuredTurn == 0 ? "" : "，目前量到要轉 " + store.measuredTurn * 90 + "°")
                + "。量不對就手動逐個試，直到滑鼠往上、視角也往上，再進編輯按一次保存。");

        g = ui.group(l, "外接顯示器");
        ui.link(g, R.drawable.ic_phone, BLUE, "校準紀錄", null, this::showScreen);
        ui.footer(l, "用 HDMI 投屏時，懸浮球要開著，APP 會自動校準觸控位置。投屏請用鏡像，不要用桌面模式。位置不對的話，把校準紀錄複製給我們。");

        ui.header(l, "說明");
        Accordion g2 = new Accordion(ui);
        l.addView(g2, Ui.lp(-1, -2, 0));
        help(g2, R.drawable.ic_book, PINK, "開始使用", "1. 在「控制」分頁點「切換」，選好遊戲的鍵位。\n2. 在「控制」分頁啟動懸浮球。\n3. 進入遊戲，點懸浮球調整鍵位，最後按保存。\n\n懸浮球會擋住它下面的觸控，請拖到沒有按鍵的位置。");
        help(g2, R.drawable.ic_cursor, ORANGE, "遊戲游標", "按 " + key + " 顯示箭頭，再按一次隱藏。箭頭每次從同一個位置出現（預設畫面中心，可在編輯畫面拖動「游標」十字）。顯示時左鍵點擊或拖曳，移動輪盤和其他按鍵照常可用，視角暫停。按鍵可在「設定」更改。");
        help(g2, R.drawable.ic_game, PURPLE, "多功能按鍵", "在編輯畫面按「多功能」新增。短按：點一下按鍵位置。長按：手指按住不放，用鼠標拖向要選的東西（像 GTA 的武器輪盤），放開按鍵就選取。選單半徑和靈敏度在按鍵的設定裡調。");
        help(g2, R.drawable.ic_run, GREEN, "Shift 奔跑", "在遊戲的設定裡開啟，再到編輯畫面上下拖動奔跑鈕，對準遊戲的圖示。按住 Shift 和前進鍵奔跑。");

        g = ui.group(l, "關於");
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
        aboutVersion.setText(update.checking ? "檢查中…" : update.available() ? "有新版 " + update.version() : update.checkError != null ? update.checkError + "，點一下重試" : "已是最新版");
        aboutVersion.setTextColor(update.available() ? ui.accent : ui.sub);
    }

    /** 依更新狀態打開、更新或收起更新頁。每秒和狀態變化時都會呼叫。 */
    private void showUpdate() {
        aboutText();
        boolean auto = update.fresh() && sheet == null && cover == null && keyWait == null;   // 不強制的新版：每一版自動提醒一次
        boolean want = update.available() && (update.forced() || updateOpen || auto) && flash.state != Flash.RUNNING;
        if (!want) { updateAt = 0; if (updateCover != null) closeUpdate(); return; }
        if (updateCover == null) {
            long now = android.os.SystemClock.uptimeMillis();
            if (root.getWidth() == 0 || !updateStill && !updateOpen) {
                if (updateAt == 0) updateAt = now + 500;
                if (root.getWidth() == 0 || now < updateAt) { h.postDelayed(this::showUpdate, 60); return; }
            }
            if (!update.forced()) updateOpen = true;
            update.offered();
            buildUpdate();
        }
        boolean loading = update.state == Update.LOADING, ready = update.state == Update.READY;
        updateTitle.setText(update.forced() ? "請先更新 APP" : "有新版 APP");
        updateSub.setText(update.mineName + "　→　" + update.version());
        updateNotes.setText(update.notes());
        ((View) updateNotes.getParent()).setVisibility(update.notes().isEmpty() ? View.GONE : View.VISIBLE);
        updateRim.set(loading || ready, loading ? update.fraction : 1);
        updatePct.setText(Math.round(update.fraction * 100) + "%");
        updatePct.setVisibility(loading ? View.VISIBLE : View.GONE);
        updateIcon.setVisibility(loading ? View.GONE : View.VISIBLE);
        updateIcon.setImageResource(ready ? R.drawable.ic_check : R.drawable.ic_cloud);
        String go = loading ? "下載中" : ready ? "安裝" : update.state == Update.FAILED ? "重試" : "下載並安裝";
        if (!go.contentEquals(updateGo.getText())) updateGo.setText(go);
        updateGo.setEnabled(!loading);
        boolean quark = update.quark() != null;
        String web = quark ? "用夸克網盤下載" : "用瀏覽器下載";
        if (!web.contentEquals(updateWeb.getText())) updateWeb.setText(web);
        String hint = update.state == Update.FAILED ? update.error + (quark ? "。\n也可以用夸克網盤下載，裡面永遠是最新版" : "")
                       : ready ? "系統詢問時，請允許「延迟键鼠映射」安裝應用程式。鍵位和設定都會保留。" : "從 GitHub Releases 下載。鍵位和設定都會保留。";
        if (!hint.contentEquals(updateHint.getText())) updateHint.setText(hint);
        updateHint.setTextColor(update.state == Update.FAILED ? ui.danger : veilSub());
        updateLater.setVisibility(update.forced() ? View.GONE : View.VISIBLE);
    }

    /** 玻璃上的次要文字：底下是霧化的頁面，比素色底上的灰再深（淺）一點。 */
    private int veilSub() { return ui.dark ? 0xFFC9CAD2 : 0xFF46474D; }

    private void buildUpdate() {
        FrameLayout box = updateCover = new FrameLayout(this);
        box.setClickable(true);                          // 擋住底下的觸控
        box.setElevation(ui.px(40));                      // 蓋過有投影的浮層玻璃
        veil = new Veil(ui, root, box);
        box.addView(veil, new FrameLayout.LayoutParams(-1, -1));
        Ui g = new Ui(this, ui.dark, true);              // 這個 Ui 做出來的玻璃折射的是 veil
        g.wall = veil;
        int clear = ui.dark ? 0x0FFFFFFF : 0x1FFFFFFF;

        ScrollView sc = scroller();
        sc.setFillViewport(true);
        LinearLayout l = ui.column();
        l.setClipChildren(false);
        l.setClipToPadding(false);                        // 玻璃和留白齊邊，投影會伸進左右留白
        l.setGravity(Gravity.CENTER);
        l.setPadding(ui.px(24), insetTop + ui.px(24), ui.px(24), insetBottom + ui.px(24));
        FrameLayout drop = g.pane(new FrameLayout(this), -1, clear);
        updateIcon = ui.icon(R.drawable.ic_cloud, ui.accent);
        drop.addView(updateIcon, new FrameLayout.LayoutParams(ui.px(40), ui.px(40), Gravity.CENTER));
        updatePct = ui.text("", 22, ui.accent, true);
        updatePct.setGravity(Gravity.CENTER);
        updatePct.setFontFeatureSettings("tnum");         // 數字等寬，跳動時不會左右晃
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
            else update.download(() -> { if (hasWindowFocus()) update.install(this); });   // 下載時切走了：回來自己按「安裝」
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
                ((android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE)).setPrimaryClip(android.content.ClipData.newPlainText("提取碼", code));
                toast("提取碼 " + code + " 已複製");
            }
            try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(q != null ? q : update.url()))); }
            catch (android.content.ActivityNotFoundException e) { toast("手機上沒有瀏覽器"); }
        });
        updateLater = g.pane("稍後", false, this::closeUpdate);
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

        // 玻璃從雲朵的位置漫開，前緣經過誰，誰就浮上來
        updateBody = sc;
        View[] parts = new View[]{drop, updateTitle, updateSub, notes, updateGo, web, updateLater, updateHint, notice};
        Spring[] rise = new Spring[parts.length], lift = new Spring[parts.length];
        float[] high = new float[parts.length];
        for (int i = 0; i < parts.length; i++) {
            View v = parts[i];
            v.setAlpha(0);
            int k = i;
            // 半透明的時候投影會從玻璃裡透出來，所以完全浮現之後投影才長出來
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

    /** 內容先淡掉，玻璃再收回一顆水滴消失。 */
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
                + "，S3-B " + (usb.replying() ? "協議 " + usb.proto + " 鍵鼠 " + (usb.flags & 7) + "/" + usb.diag : "沒有連線") + "，懸浮球" + (OverlayService.running ? "開著" : "沒開") + "\n");
        for (android.view.Display d : ((android.hardware.display.DisplayManager) getSystemService(DISPLAY_SERVICE)).getDisplays()) {
            android.view.Display.Mode m = d.getMode();
            s.append("螢幕 ").append(d.getDisplayId()).append("：").append(m.getPhysicalWidth()).append("×").append(m.getPhysicalHeight())
                    .append("，方向 ").append(d.getRotation()).append(OverlayService.wired(d) ? "，有線外接" : "").append("\n");
        }
        String log = getSharedPreferences("screen", 0).getString("log", "");
        s.append("\n").append(log.isEmpty() ? "還沒有校準過。接上顯示器、開著懸浮球，等幾秒再來看。" : log.trim());
        new AlertDialog.Builder(this).setTitle("外接顯示器").setMessage(s).setNegativeButton("關閉", null)
                .setPositiveButton("複製", (x, k) -> {
                    ((android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE)).setPrimaryClip(android.content.ClipData.newPlainText("校準紀錄", s));
                    toast("已複製，可以直接貼上傳給我們");
                }).show();
    }

    private void space(LinearLayout l) { l.addView(new Space(this), Ui.lp(-1, ui.px(16), 0)); }

    private static void refresh(View v) {
        v.invalidate();
        if (v instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) refresh(((ViewGroup) v).getChildAt(i));
    }

    private void help(Accordion to, int icon, int color, String name, String body) { to.add(icon, color, name, body); }

    /** 左上角的玻璃返回鍵：放在 stage 外面（標籤列下面一層），折射底下捲動的內容。 */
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
            dim.setBackgroundColor(0x4D000000);          // 30% 壓暗
            dim.setContentDescription("關閉面板");
            dim.setOnClickListener(v -> closeSheet(0));
            root.addView(dim, new FrameLayout.LayoutParams(-1, -1));
        }
        sheetFrame = new DragFrame(this);
        sheet = new GlassView(ui, stage, 34, ui.dark ? 0xD91C1C1E : 0xD9F2F2F7).floating();   // 面板：霧面玻璃
        sheet.glass.blur = 20;
        sheet.setClickable(true);
        LinearLayout box = ui.column();
        View grabber = new View(this);
        grabber.setBackground(ui.round(ui.dark ? 0x66FFFFFF : 0x40000000, 3));
        LinearLayout.LayoutParams gp = Ui.lp(ui.px(36), ui.px(5), 0);
        gp.gravity = Gravity.CENTER_HORIZONTAL;
        gp.topMargin = ui.px(6);
        box.addView(grabber, gp);
        LinearLayout head = ui.line();                   // iOS 26：左邊玻璃 ✕、中間標題、右邊主色玻璃 ✓
        head.setPadding(ui.px(16), ui.px(6), ui.px(16), ui.px(4));
        head.addView(circle(R.drawable.ic_close, false, "關閉"), Ui.lp(ui.px(40), ui.px(40), 0));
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
        // 往下拖關閉：拖標題列，或內容已捲到頂端時拖任何地方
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

    /** 面板標題列的圓形玻璃按鈕；tinted = 主色。兩個都是關閉面板（設定是即時生效的）。 */
    private View circle(int icon, boolean tinted, String name) {
        GlassView b = new GlassView(ui, null, -1, tinted ? ui.fill : ui.glassTop);
        if (!tinted) b.clear();
        b.addView(ui.icon(icon, tinted ? 0xFFFFFFFF : ui.text), new FrameLayout.LayoutParams(ui.px(20), ui.px(20), Gravity.CENTER));
        b.setContentDescription(name);
        b.setOnClickListener(v -> closeSheet(0));
        GlassView.springy(b);
        return b;
    }

    /** 面板打開的程度：後面的頁面縮小、圓角、往下沉一點，像 iOS 的卡片式面板。 */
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

    // ------------------------------------------------------------ 動作

    /** 等懸浮窗服務真的跑起來再打勾；3 秒還沒起來就退回去。 */
    private void waitRunning(SlideToConfirm s, int tries) {
        if (OverlayService.running) { s.success(); return; }
        if (tries > 30) { s.unlock(); toast("懸浮球沒有啟動，請再試一次"); return; }
        h.postDelayed(() -> waitRunning(s, tries + 1), 100);
    }

    private void overlayChanged() {
        store.saveOverlay();
        if (OverlayService.running) startService(new Intent(this, OverlayService.class).setAction(OverlayService.APPEARANCE));
    }

    private void send() {
        if (!usb.connected()) { usb.connect(true); toast("S3-B 還沒連接"); return; }
        waiting = true;
        usb.sendProfile(store.current());
        h.postDelayed(() -> { if (waiting) { waiting = false; toast("S3-B 沒有回應，請再試一次"); } }, 2000);
    }

    /** 網頁改過 S3-B 的鍵位時，把板子上的那份拿回目前的遊戲。名稱和按鍵大小留著手機的。 */
    private void readBack() {
        byte[] b = usb.board();
        if (b == null || !store.current().adopt(b)) { toast("讀不懂 S3-B 上的鍵位"); return; }
        store.save();
        build();
        toast("已讀回網頁改過的鍵位");
    }

    @Override public void onProfileResult(int r) {
        if (!waiting) return;
        waiting = false;
        if (r != 1) toast(r == 2 ? "已套用，但 S3-B 存檔失敗，斷電後會丟失" : rejected());
    }

    /** S3-B 拒絕鍵位：有背包鍵時多半是固件太舊 */
    private String rejected() {
        return store.current().hasBag() ? "S3-B 固件太舊，不認得背包鍵：請到「燒錄」更新 B 的固件" : "S3-B 拒絕了這份鍵位";
    }

    /** 板子的固件比這版 APP 需要的、或伺服器上最新的舊。還沒收到板子回覆時不算。 */
    private boolean fwOld() { return usb.replying() && usb.fw >= 0 && usb.fw < update.wantFw(false); }

    private void updateFw() {
        boolean old = fwOld();
        if (fwCard != null) {
            if (old) {
                String t = "S3-B" + " 固件要更新", d = "板子上是" + (usb.fw > 0 ? " " : "") + Update.fwName(usb.fw) + "，需要 " + Update.fwName(update.wantFw(false)) + "。舊固件會讓部分設定沒有作用。"
                        + ("點這裡到「燒錄」更新，鍵位會保留。");
                if (!t.contentEquals(fwTitle.getText())) fwTitle.setText(t);
                if (!d.contentEquals(fwDetail.getText())) fwDetail.setText(d);
            }
            int vis = old ? View.VISIBLE : View.GONE;
            if (fwCard.getVisibility() != vis) fwCard.setVisibility(vis);
        }
        if (fwBoard != null) {
            String s = !usb.replying() || usb.fw < 0 ? "沒接上" : old ? "要更新 · " + (usb.fw > 0 ? Update.fwName(usb.fw) : "舊版") : Update.fwName(usb.fw);
            if (!s.contentEquals(fwBoard.getText())) fwBoard.setText(s);
            fwBoard.setTextColor(old ? ui.warn : ui.sub);
        }
    }

    @Override public void onStatus() {
        if (chain == null) return;
        updateHand();
        updateFw();
        String s = usb.describe();
        int cut = s.indexOf('。');
        String first = cut < 0 ? s : s.substring(0, cut), rest = cut < 0 ? "" : s.substring(cut + 1);
        int dot = first.lastIndexOf('・');
        String m = dot < 0 ? "未連線" : first.substring(dot + 1);
        if (dot >= 0) first = first.substring(0, dot);
        if (!first.contentEquals(state.getText())) state.setText(first);
        String product = usb.productLabel();
        if (!product.isEmpty()) rest = rest.isEmpty() ? product : product + " · " + rest;
        if (!rest.contentEquals(stateDetail.getText())) stateDetail.setText(rest);
        if (!m.contentEquals(mode.getText())) mode.setText(m);   // 每秒都會呼叫，文字沒變就不要觸發重新排版
        int vis = rest.isEmpty() ? View.GONE : View.VISIBLE;
        if (stateDetail.getVisibility() != vis) stateDetail.setVisibility(vis);
        int links = usb.links();
        ((android.graphics.drawable.GradientDrawable) statusDot.getBackground()).setColor(links >= 3 ? ui.good : links > 0 ? ui.warn : ui.sub);
        chain.set(usb.links(), "連線狀況：" + s);
        boolean same = usb.onBoard(store.current());
        boolean want = usb.boardKnown() && !same || usb.connected() && !usb.boardKnown();
        if (want != syncOn) {                            // 玻璃膠囊從下方浮現，消失時縮回去
            syncOn = want;
            if (want) { sync.setVisibility(View.VISIBLE); syncShow.then(null).to(1); }
            else syncShow.then(() -> sync.setVisibility(View.GONE)).to(0);
        }
        boolean web = usb.webChanged(store.current());
        String st = web ? "網頁改過 S3-B 的鍵位" : usb.boardKnown() ? "鍵位還沒寫入 S3-B" : "正在讀取 S3-B";
        if (!st.contentEquals(syncText.getText())) syncText.setText(st);
        int rv = web ? View.VISIBLE : View.GONE;
        if (read.getVisibility() != rv) read.setVisibility(rv);
    }

    private interface Text { void accept(String s); }

    private void ask(String title, String value, Text ok) {
        EditText e = new EditText(this);
        e.setText(value);
        e.setHint("遊戲名稱");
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
