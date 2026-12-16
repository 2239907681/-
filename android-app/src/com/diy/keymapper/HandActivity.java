package com.diy.keymapper;

import android.app.Activity;
import android.content.Context;
import android.graphics.*;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * 轮盘手势采样页：照目前游戏的轮盘位置画出轮盘，请使用者推 30 次（15 次推出、15 次转向），
 * 分析成手势模型（{@link Hand}）存起来并写入 S3-B。全萤幕横放。
 *
 * 分成几层，会动的只有 {@link Live}，其他都是静止的、只画一次（2.7.4 以前整页每帧重画，会卡）：
 * 底图 {@link HandSky} → 轮盘和收下的轨迹 {@link Wheel} → 圆点和手指的轨迹 {@link Live} → 玻璃面板。
 * 面板和按钮是和主画面相同的 {@link GlassView}，折射的是底图。
 */
public final class HandActivity extends Activity implements UsbLink.Listener {
    private static final int INTRO = 0, RECORD = 1, SUMMARY = 2;
    private static final int ACCENT = 0xFF3291FF, CYAN = 0xFF5AD8FF, GOOD = 0xFF30D158, WARN = 0xFFFFB340, BAD = 0xFFFF6B6B;
    private static final int WHITE = 0xFFFFFFFF, SUB = 0xC8FFFFFF, TER = 0x99FFFFFF;
    private static final long HOLD_TURN_MS = 450, READY_MS = 320;

    private UsbLink usb;
    private Ui ui;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final Random rnd = new Random();
    private final Runnable tick = new Runnable() {
        @Override public void run() { usb.poll(); h.postDelayed(this, 1000); }
    };

    // 画面
    private FrameLayout root, holder;                  // holder：目前状态的面板
    private HandSky sky;
    private Wheel wheel;
    private Live live;
    private GlassView chip;
    private TextView chipText;
    private final Runnable chipOff = () -> chip.animate().alpha(0).translationY(-ui.px(10)).setDuration(220).withEndAction(() -> chip.setVisibility(View.INVISIBLE));
    private int width, height, cutL, cutR;
    private float jx, jy, jr, ringX, ringY, ringR;     // 游戏轮盘的位置、大小（画面比例）；换成这一页的像素
    private int gameH;                                 // 键位的设定画面高度，用来把漂移换成像素

    private boolean grow, entered;                     // grow：从「轨迹」页的图框长大过来的，进出都不用系统动画
    private int state;
    private Hand hand;
    private int writing = -2;                          // -2 没写，-1 写入中，0 格式错误，1 成功，2 已套用但存档失败

    // 录制
    private final List<int[]> tasks = new ArrayList<>();          // {类型, 从（度）, 到（度）}
    private final List<Hand.Result> results = new ArrayList<>();
    private final List<Hand.Take> ghosts = new ArrayList<>();      // 已收下的轨迹，淡淡画在轮盘上

    // 面板上会更新的东西（换状态时清掉）
    private TextView recTitle, recHow, recNote, statusText;
    private final TextView[] recNums = new TextView[3];
    private LinearLayout recTiles;
    private Button recUndo, writeBtn, demoBtn;
    private Progress progress;
    private View statusDot;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        usb = UsbLink.get(this);
        ui = new Ui(this, true, true);
        grow = getIntent().getBooleanExtra("grow", false);
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        if (Build.VERSION.SDK_INT >= 28) lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        lp.rotationAnimation = WindowManager.LayoutParams.ROTATION_ANIMATION_CROSSFADE;
        getWindow().setAttributes(lp);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        Profile p = Store.get(this).current();
        boolean joy = p != null && p.joyOn;
        jx = joy ? p.joyX : .17f; jy = joy ? p.joyY : .72f; jr = joy ? p.joyR : .14f;
        gameH = p != null ? Math.min(p.screenW, p.screenH) : 1080;
        hand = Store.loadHand(this);
        state = hand == null ? INTRO : b == null && getIntent().getBooleanExtra("record", false) ? RECORD : SUMMARY;
        if (state == RECORD) plan();

        root = new FrameLayout(this);
        root.setClipChildren(false);
        sky = new HandSky(ui);
        ui.wall = sky;
        wheel = new Wheel(this);
        live = new Live(this);
        holder = new FrameLayout(this);
        holder.setClipChildren(false);
        wheel.setVisibility(View.GONE);                  // 量到画面大小、算好轮盘位置后才出现
        live.setVisibility(View.GONE);
        root.addView(sky, new FrameLayout.LayoutParams(-1, -1));
        root.addView(wheel, new FrameLayout.LayoutParams(0, 0));
        root.addView(live, new FrameLayout.LayoutParams(-1, -1));
        root.addView(holder, new FrameLayout.LayoutParams(-1, -1));
        chip = new GlassView(ui, sky, -1, ui.glassTop).floating();
        chipText = ui.text("", 14, WHITE, true);
        chipText.setPadding(ui.px(18), ui.px(9), ui.px(18), ui.px(9));
        chip.addView(chipText);
        chip.setVisibility(View.INVISIBLE);
        root.addView(chip, new FrameLayout.LayoutParams(-2, -2));
        root.setOnApplyWindowInsetsListener((v, in) -> {
            if (Build.VERSION.SDK_INT >= 28 && in.getDisplayCutout() != null) {
                int l = in.getDisplayCutout().getSafeInsetLeft(), r = in.getDisplayCutout().getSafeInsetRight();
                if (l != cutL || r != cutR) { cutL = l; cutR = r; if (width > 0) root.post(this::place); }
            }
            return in;
        });
        root.addOnLayoutChangeListener((v, l, t, r, bt, ol, ot, or, ob) -> {
            if (r - l == width && bt - t == height) return;
            width = r - l; height = bt - t;
            root.post(this::place);
        });
        setContentView(root);
    }

    @Override protected void onResume() { super.onResume(); usb.add(this); usb.connect(true); h.post(tick); immersive(); }
    @Override protected void onPause() { h.removeCallbacks(tick); usb.remove(this); super.onPause(); }
    @Override public void onWindowFocusChanged(boolean f) { super.onWindowFocusChanged(f); if (f) immersive(); }
    @Override public void onStatus() { updateStatus(); }
    @Override public void onHandResult(int r) { writing = r; updateStatus(); }
    @Override public void onBackPressed() { if (state == RECORD) go(hand != null ? SUMMARY : INTRO); else super.onBackPressed(); }

    @Override public void finish() { super.finish(); if (grow) overridePendingTransition(0, 0); }

    @SuppressWarnings("deprecation")
    private void immersive() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    // ------------------------------------------------------------ 状态

    /** 画面大小确定（或改变）后：算轮盘位置，建立目前状态的面板。 */
    private void place() {
        if (width == 0 || height == 0) return;
        ringR = Math.max(ui.px(48), jr * height);
        ringX = clamp(jx * width, ringR + ui.px(36), width * .5f);
        ringY = clamp(jy * height, ringR + ui.px(36), Math.max(ringR + ui.px(36), height - ringR - ui.px(36)));
        sky.center(ringX / width, ringY / height, ringR);
        int box = Math.round(ringR * 4.4f);              // 推出圈外最多约 1.6 倍，留一点线宽
        FrameLayout.LayoutParams wp = (FrameLayout.LayoutParams) wheel.getLayoutParams();
        wp.width = wp.height = box;
        wp.leftMargin = Math.round(ringX - box / 2f);
        wp.topMargin = Math.round(ringY - box / 2f);
        wheel.setLayoutParams(wp);
        build();
        if (entered) return;
        entered = true;                                  // 第一次进来：轮盘从小长到定位，圆点跟著淡入
        wheel.setAlpha(0); wheel.setScaleX(.6f); wheel.setScaleY(.6f);
        wheel.animate().alpha(1).scaleX(1).scaleY(1).setDuration(420).setInterpolator(new android.view.animation.DecelerateInterpolator(2.2f));
        live.setAlpha(0);
        live.animate().alpha(1).setStartDelay(160).setDuration(260);
    }

    private void go(int s) {
        state = s;
        if (s == RECORD) plan();
        build();
    }

    private void build() {
        if (width == 0) return;
        recTitle = recHow = recNote = statusText = null; recTiles = null; recUndo = writeBtn = demoBtn = null; progress = null; statusDot = null;
        holder.removeAllViews();
        boolean ring = state != SUMMARY;
        wheel.setVisibility(ring ? View.VISIBLE : View.GONE);
        live.setVisibility(ring ? View.VISIBLE : View.GONE);
        live.reset();
        wheel.invalidate();
        if (state == INTRO) intro(); else if (state == RECORD) record(); else summary();
        updateStatus();
        holder.setAlpha(0);
        holder.animate().alpha(1).setDuration(260).withLayer();
    }

    /** 30 次的顺序：推出打乱（同一方向不连续），转向也打乱、排在最后。 */
    private void plan() {
        tasks.clear(); results.clear(); ghosts.clear();
        List<Integer> dirs = new ArrayList<>(), extra = new ArrayList<>();
        for (int d = 0; d < 8; d++) { dirs.add(d * 45); extra.add(d * 45); }
        Collections.shuffle(extra, rnd);
        dirs.addAll(extra.subList(0, Hand.N_PUSH - 8));
        do Collections.shuffle(dirs, rnd); while (repeats(dirs));
        for (int d : dirs) tasks.add(new int[]{Hand.PUSH, 0, d > 180 ? d - 360 : d});
        List<int[]> turns = new ArrayList<>();
        for (int[] t : Hand.TURNS) turns.add(new int[]{Hand.TURN, t[0], t[1]});
        Collections.shuffle(turns, rnd);
        tasks.addAll(turns);
    }

    private static boolean repeats(List<Integer> d) { for (int i = 1; i < d.size(); i++) if (d.get(i).equals(d.get(i - 1))) return true; return false; }

    private int[] task() { return state == RECORD && results.size() < tasks.size() ? tasks.get(results.size()) : null; }

    private void finishRecording() {
        hand = Hand.build(results, rnd.nextInt());
        Store.saveHand(this, hand);
        writing = -2;
        if (usb.handSupported()) { usb.sendHand(hand); writing = -1; }
        go(SUMMARY);
    }

    /** 放开手指：分析这一次，收下或请使用者重推。 */
    private void done(Hand.Take k) {
        Hand.Result r = Hand.analyze(k);
        if (r.stroke == null) {
            say(r.problem, BAD);
            live.shakeAt = SystemClock.uptimeMillis();
            root.performHapticFeedback(Build.VERSION.SDK_INT >= 30 ? HapticFeedbackConstants.REJECT : HapticFeedbackConstants.LONG_PRESS);
            return;
        }
        live.burst(k.to);
        results.add(r); ghosts.add(k);
        if (results.size() == tasks.size()) { finishRecording(); return; }
        wheel.invalidate();
        updateRecord();
        if (results.size() == Hand.N_PUSH) say("推出完成！接下来 " + Hand.TURNS.length + " 次是转向", GOOD);
        else { String[] s = {"很好", "收到", "漂亮", "不错", "好"}; say("✓ " + s[rnd.nextInt(s.length)], GOOD); }
    }

    // ------------------------------------------------------------ 提示

    /** 顶端的玻璃胶囊，2 秒后自己消失。录制时在轮盘上方，其他时候置中。 */
    private void say(String s, int color) {
        h.removeCallbacks(chipOff);
        chipText.setText(s);
        chipText.setTextColor(color);
        chip.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.AT_MOST), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.AT_MOST));
        float w = chip.getMeasuredWidth(), cx = state == SUMMARY ? width / 2f : ringX, lo = cutL + ui.px(14);
        chip.setX(clamp(cx - w / 2, lo, Math.max(lo, width - cutR - ui.px(14) - w)));
        boolean shown = chip.getVisibility() == View.VISIBLE && chip.getAlpha() > .5f;
        chip.animate().cancel();
        chip.setVisibility(View.VISIBLE);
        if (!shown) { chip.setAlpha(0); chip.setTranslationY(ui.px(4)); }
        chip.animate().alpha(1).translationY(ui.px(18)).setDuration(200).withEndAction(null);
        h.postDelayed(chipOff, 2000);
    }

    // 马达的呼叫要跨行程，放在自己的执行绪，不耽误画面
    private static final java.util.concurrent.ExecutorService BUZZ = java.util.concurrent.Executors.newSingleThreadExecutor(r -> { Thread t = new Thread(r, "buzz"); t.setDaemon(true); return t; });

    /** 震动：轻 = 手指推到圆点，重 = 这次完成（圆点变绿，可以放开）。用马达直接震，系统关掉触感回馈也会震。 */
    private void vibrate(boolean heavy) {
        android.os.Vibrator v = getSystemService(android.os.Vibrator.class);
        if (v == null) return;
        BUZZ.execute(() -> {
            if (Build.VERSION.SDK_INT >= 29)
                v.vibrate(android.os.VibrationEffect.createPredefined(heavy ? android.os.VibrationEffect.EFFECT_HEAVY_CLICK : android.os.VibrationEffect.EFFECT_TICK));
            else v.vibrate(android.os.VibrationEffect.createOneShot(heavy ? 45 : 12, heavy ? 255 : 90));
        });
    }

    // ------------------------------------------------------------ 面板

    private GlassView glass(float radius) {
        GlassView g = new GlassView(ui, sky, radius, ui.glassTop).floating();
        g.setClickable(true);                            // 面板上的触控不要漏到下面的轮盘
        return g;
    }

    /** 右侧的玻璃面板：上面是可卷动的内容（大字级时放不下），下面是按钮列。回传 {内容, 按钮列}。 */
    private LinearLayout[] panel() {
        float l = Math.max(ringX + ringR + ui.px(56), width * .52f), r = width - ui.px(24) - cutR;
        if (r - l < ui.px(300)) l = r - ui.px(300);
        GlassView g = glass(28);
        LinearLayout col = ui.column(), body = ui.column(), foot = ui.line();
        col.setPadding(ui.px(22), ui.px(20), ui.px(22), ui.px(18));
        col.setClipChildren(false);
        col.setClipToPadding(false);
        foot.setClipChildren(false);
        ScrollView sc = new ScrollView(this);
        sc.setVerticalScrollBarEnabled(false);
        sc.setOverScrollMode(View.OVER_SCROLL_NEVER);
        sc.addView(body, new FrameLayout.LayoutParams(-1, -2));
        col.addView(sc, Ui.lp(-1, 0, 1));
        LinearLayout.LayoutParams fp = Ui.lp(-1, -2, 0);
        fp.topMargin = ui.px(12);
        col.addView(foot, fp);
        g.addView(col, new FrameLayout.LayoutParams(-1, -1));
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(Math.round(r - l), Math.min(height - ui.px(36), ui.px(350)), Gravity.CENTER_VERTICAL | Gravity.LEFT);
        p.leftMargin = Math.round(l);
        holder.addView(g, p);
        return new LinearLayout[]{body, foot};
    }

    private TextView add(LinearLayout to, String s, float size, int color, boolean bold, int top) {
        TextView t = ui.text(s, size, color, bold);
        t.setLineSpacing(ui.px(2), 1);
        LinearLayout.LayoutParams p = Ui.lp(-1, -2, 0);
        p.topMargin = ui.px(top);
        to.addView(t, p);
        return t;
    }

    private static void gap(LinearLayout row, Ui ui) { row.addView(new View(ui.c), Ui.lp(ui.px(10), 1, 0)); }

    private void intro() {
        LinearLayout[] pn = panel();
        LinearLayout b = pn[0];
        add(b, "录制你的轮盘轨迹", 22, WHITE, true, 0);
        add(b, "S3-B 推轮盘时会照你的手势走：每次从你录的轨迹里挑两条混合，速度、弧度都像你自己推的。", 14, SUB, false, 8);
        String[] steps = {"左边是你游戏里轮盘的位置和大小", "像玩游戏一样往发光的圆点推，推出圈外也没关系，按住到圆点变绿再放开",
                "共 " + Hand.TOTAL + " 次：" + Hand.N_PUSH + " 次推出、" + Hand.TURNS.length + " 次转向，大约 2 分钟。推到圆点会轻震，完成会重震"};
        for (int i = 0; i < steps.length; i++) {
            LinearLayout r = ui.line();
            r.setGravity(Gravity.TOP);
            TextView n = ui.text(String.valueOf(i + 1), 12, WHITE, true);
            n.setGravity(Gravity.CENTER);
            n.setBackground(ui.round(ACCENT, 999));
            LinearLayout.LayoutParams np = Ui.lp(ui.px(20), ui.px(20), 0);
            np.rightMargin = ui.px(10);
            r.addView(n, np);
            r.addView(ui.text(steps[i], 14, WHITE, false), Ui.lp(0, -2, 1));
            LinearLayout.LayoutParams p = Ui.lp(-1, -2, 0);
            p.topMargin = ui.px(i == 0 ? 14 : 9);
            b.addView(r, p);
        }
        pn[1].addView(ui.pane(hand != null ? "返回" : "取消", false, () -> { if (hand != null) go(SUMMARY); else finish(); }), Ui.lp(0, -2, 1));
        gap(pn[1], ui);
        pn[1].addView(ui.pane("开始采样", true, () -> go(RECORD)), Ui.lp(0, -2, 2));
    }

    private void record() {
        LinearLayout[] pn = panel();
        LinearLayout b = pn[0], top = ui.line(), words = ui.column();
        recTitle = add(words, "", 22, WHITE, true, 0);
        recHow = add(words, "", 14, SUB, false, 6);
        top.addView(words, Ui.lp(0, -2, 1));
        progress = new Progress(ui);
        LinearLayout.LayoutParams pp = Ui.lp(ui.px(68), ui.px(68), 0);
        pp.leftMargin = ui.px(12);
        top.addView(progress, pp);
        b.addView(top);
        recNote = add(b, "", 12, TER, false, 14);
        recTiles = ui.line();
        recTiles.setClipChildren(false);
        String[] names = {"时间", "弧度", "最快处"};
        for (int i = 0; i < 3; i++) {
            if (i > 0) recTiles.addView(new View(this), Ui.lp(ui.px(8), 1, 0));
            LinearLayout t = ui.column();
            t.setPadding(ui.px(13), ui.px(9), ui.px(8), ui.px(9));
            recNums[i] = ui.text("", 17, WHITE, true);
            recNums[i].setSingleLine();
            t.addView(recNums[i]);
            t.addView(ui.text(names[i], 12, TER, false));
            recTiles.addView(ui.pane(t, 16, ui.glassTop), Ui.lp(0, -2, 1));
        }
        LinearLayout.LayoutParams tp = Ui.lp(-1, -2, 0);
        tp.topMargin = ui.px(8);
        b.addView(recTiles, tp);
        recUndo = ui.pane("上一步", false, () -> {
            if (results.isEmpty()) return;
            results.remove(results.size() - 1); ghosts.remove(ghosts.size() - 1);
            wheel.invalidate();
            updateRecord();
            say("已撤回上一次", WHITE);
        });
        pn[1].addView(recUndo, Ui.lp(0, -2, 1));
        gap(pn[1], ui);
        pn[1].addView(ui.pane("取消", false, () -> go(hand != null ? SUMMARY : INTRO)), Ui.lp(0, -2, 1));
        updateRecord();
    }

    private void updateRecord() {
        int[] t = task();
        if (t == null || recTitle == null) return;
        boolean push = t[0] == Hand.PUSH;
        recTitle.setText(push ? "推出" : "转向");
        recHow.setText(push ? "像玩游戏一样往发光的圆点推，推出圈外也没关系。按住到圆点变绿再放开。"
                            : "先往发光的圆点推并按住，等它沿著圆圈滑走，像游戏里转弯一样滑过去，变绿再放开。");
        int n = results.size();
        progress.set(n, tasks.size());
        recUndo.setEnabled(n > 0);
        recUndo.setAlpha(n > 0 ? 1 : .4f);
        recNote.setText(n == 0 ? "照平常玩游戏的速度推就好" : "上一次");
        recTiles.setVisibility(n == 0 ? View.INVISIBLE : View.VISIBLE);
        if (n == 0) return;
        Hand.Stroke s = results.get(n - 1).stroke;
        recNums[0].setText(s.ms + " ms");
        recNums[1].setText(String.format("%.1f%%", Math.abs(s.bow()) * 100));
        recNums[2].setText(Math.round(s.peak() * 100) + "%");
    }

    private void summary() {
        int m = ui.px(24);
        LinearLayout page = ui.column();
        page.setPadding(m + cutL, ui.px(18), m + cutR, ui.px(18));
        page.setClipChildren(false);
        page.setClipToPadding(false);
        holder.addView(page, new FrameLayout.LayoutParams(-1, -1));

        // 标题和 S3-B 状态
        LinearLayout top = ui.line(), words = ui.column();
        top.setClipChildren(false);
        add(words, "你的轮盘轨迹", 22, WHITE, true, 0);
        add(words, hand.count(Hand.PUSH) + " 次推出 · " + hand.count(Hand.TURN) + " 次转向 · 所有游戏共用", 13, SUB, false, 1);
        top.addView(words, Ui.lp(0, -2, 1));
        GlassView pill = new GlassView(ui, sky, -1, ui.glassTop).floating();
        LinearLayout pl = ui.line();
        pl.setPadding(ui.px(14), ui.px(8), ui.px(16), ui.px(8));
        statusDot = new View(this);
        statusDot.setBackground(ui.round(TER, 999));
        LinearLayout.LayoutParams dp = Ui.lp(ui.px(8), ui.px(8), 0);
        dp.rightMargin = ui.px(8);
        pl.addView(statusDot, dp);
        statusText = ui.text("", 13, WHITE, true);
        pl.addView(statusText);
        pill.addView(pl);
        top.addView(pill, Ui.lp(-2, -2, 0));
        page.addView(top, Ui.lp(-1, -2, 0));

        // 三张卡片：轨迹、速度曲线、数字和推出时间
        LinearLayout mid = ui.line();
        mid.setClipChildren(false);
        LinearLayout.LayoutParams mp = Ui.lp(-1, 0, 1);
        mp.topMargin = mp.bottomMargin = ui.px(12);
        page.addView(mid, mp);

        GlassView c1 = glass(24);
        HandPreview pv = new HandPreview(ui, hand, .30f, 0);
        c1.addView(pv, new FrameLayout.LayoutParams(-1, -1));
        c1.addView(corner("轨迹"));
        mid.addView(c1, Ui.lp(0, -1, 30));
        gap(mid, ui);

        GlassView c2 = glass(24);
        LinearLayout cc = HandCurve.titled(ui, hand);
        cc.setPadding(ui.px(18), ui.px(14), ui.px(18), ui.px(12));
        c2.addView(cc, new FrameLayout.LayoutParams(-1, -1));
        mid.addView(c2, Ui.lp(0, -1, 38));
        gap(mid, ui);

        LinearLayout c3 = ui.column();
        c3.setClipChildren(false);
        GlassView nums = glass(24);
        LinearLayout nl = ui.column();
        nl.setPadding(ui.px(16), ui.px(6), ui.px(16), ui.px(6));
        float[] ms = hand.range(Hand.PUSH, s -> s.ms), bow = hand.range(Hand.PUSH, s -> Math.abs(s.bow()) * 100), reach = hand.range(Hand.PUSH, s -> s.dist);
        stat(nl, "你推的时间", Math.round(ms[0]) + " ms");
        stat(nl, "弧度", String.format("%.1f%%", bow[0]));
        stat(nl, "推出距离", String.format("%.2f 倍", reach[0]));
        stat(nl, "按住时漂移", hand.driftR == 0 ? "不动" : String.format("%.1f px", hand.driftR * jr * gameH));
        nums.addView(nl, new FrameLayout.LayoutParams(-1, -1));
        c3.addView(nums, Ui.lp(-1, 0, 1));
        c3.addView(new View(this), Ui.lp(1, ui.px(10), 0));
        GlassView speed = glass(24);
        LinearLayout sl = ui.column();
        Hand mine = hand;
        ui.slider(sl, "推出时间", "%.0f ms", mine.pushMs, Hand.SPEED_MIN, Hand.SPEED_MAX, false, v -> mine.speed(Math.round(v)), () -> {
            mine.touch();
            Store.saveHand(this, mine);
            writing = -2;
            if (usb.handSupported()) { usb.sendHand(mine); writing = -1; }
            updateStatus();
        });
        speed.addView(sl);
        c3.addView(speed, Ui.lp(-1, -2, 0));
        mid.addView(c3, Ui.lp(0, -1, 32));

        // 按钮
        LinearLayout foot = ui.line();
        foot.setClipChildren(false);
        foot.addView(ui.pane("恢复内建轮盘", false, this::clear), Ui.lp(-2, -2, 0));
        foot.addView(new View(this), Ui.lp(0, 1, 1));
        demoBtn = ui.pane("试播", false, () -> { pv.demo(!pv.playing()); demoBtn.setText(pv.playing() ? "停止试播" : "试播"); });
        foot.addView(demoBtn, Ui.lp(-2, -2, 0));
        gap(foot, ui);
        foot.addView(ui.pane("重新采样", false, () -> go(RECORD)), Ui.lp(-2, -2, 0));
        gap(foot, ui);
        writeBtn = ui.pane("", true, () -> {
            if (usb.handOnBoard(hand)) { finish(); return; }
            if (!usb.handSupported()) { say(usb.replying() ? "S3-B 固件太旧，先到「烧录」更新" : "没连接 S3-B", WARN); return; }
            usb.sendHand(hand); writing = -1;
            updateStatus();
        });
        foot.addView(writeBtn, Ui.lp(-2, -2, 0));
        page.addView(foot, Ui.lp(-1, -2, 0));
    }

    private TextView corner(String s) {
        TextView t = ui.text(s, 15, WHITE, true);
        t.setPadding(ui.px(18), ui.px(14), 0, 0);
        return t;
    }

    private void stat(LinearLayout to, String name, String value) {
        LinearLayout r = ui.line();
        r.addView(ui.text(name, 13, SUB, false), Ui.lp(0, -2, 1));
        r.addView(ui.text(value, 16, WHITE, true));
        to.addView(r, Ui.lp(-1, 0, 1));
    }

    private void clear() {
        new android.app.AlertDialog.Builder(this).setTitle("恢复内建轮盘？").setMessage("录好的轨迹会删除，要用就得重新采样。")
                .setNegativeButton("取消", null).setPositiveButton("删除轨迹", (d, w) -> {
                    Store.saveHand(this, null);
                    if (usb.handSupported()) usb.sendHand(null);
                    hand = null;
                    go(INTRO);
                    say("已改回内建的轮盘动作", WHITE);
                }).show().getButton(android.app.AlertDialog.BUTTON_POSITIVE).setTextColor(BAD);
    }

    /** 每秒和每次通讯都会呼叫：内容没变就不碰，避免重新排版。 */
    private void updateStatus() {
        if (statusText == null || hand == null) return;
        String s; int col;
        boolean on = usb.handOnBoard(hand);
        if (!usb.present()) { s = "没连接 S3-B"; col = TER; }
        else if (!usb.replying() || usb.proto < 0) { s = "正在连接 S3-B…"; col = TER; }
        else if (!usb.handSupported()) { s = "S3-B 固件太旧，要更新才能用"; col = WARN; }
        else if (writing == 0) { s = "S3-B 拒收了这份轨迹"; col = BAD; }
        else if (writing == 2) { s = "已套用，但 S3-B 存档失败"; col = WARN; }
        else if (on) { s = "S3-B 正在用这份轨迹"; col = GOOD; }
        else if (usb.handFromWeb()) { s = "S3-B 正在用网页录的轨迹"; col = WARN; }
        else { s = "S3-B 还没有这份轨迹"; col = WARN; }
        if (!s.contentEquals(statusText.getText())) {
            statusText.setText(s);
            ((android.graphics.drawable.GradientDrawable) statusDot.getBackground()).setColor(col);
        }
        String w = on ? "完成" : writing == -1 ? "写入中…" : "写入 S3-B";
        if (!w.contentEquals(writeBtn.getText())) writeBtn.setText(w);
    }

    private static float clamp(float v, float lo, float hi) { return Math.max(lo, Math.min(hi, v)); }
    private static float ease(float u) { float k = 1 - clamp(u, 0, 1); return 1 - k * k * k; }
    private static int alpha(float a, int rgb) { return Math.round(clamp(a, 0, 1) * 255) << 24 | rgb & 0xFFFFFF; }

    // ================================================================ 静止的图

    /** 轮盘和已收下的轨迹，只在收下或撤回时重画。 */
    private final class Wheel extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        Wheel(Context c) { super(c); setLayerType(LAYER_TYPE_HARDWARE, null); }

        @Override protected void onDraw(Canvas c) {
            float cx = getWidth() / 2f, cy = getHeight() / 2f, min = 2 * ui.dp;
            HandPreview.ring(c, p, ui.dp, cx, cy, ringR);
            if (state != RECORD) return;
            p.setStyle(Paint.Style.STROKE); p.setStrokeCap(Paint.Cap.ROUND); p.setStrokeJoin(Paint.Join.ROUND);
            p.setStrokeWidth(1.5f * ui.dp);
            for (int i = 0; i < ghosts.size(); i++) {
                Hand.Take k = ghosts.get(i);
                path.reset();
                float lx = 0, ly = 0;
                for (int q = 0; q < k.n; q++) {
                    float x = cx + k.x[q] * ringR, y = cy + k.y[q] * ringR;
                    if (q == 0) path.moveTo(x, y); else if (Math.hypot(x - lx, y - ly) < min) continue; else path.lineTo(x, y);
                    lx = x; ly = y;
                }
                p.setColor(i == ghosts.size() - 1 ? 0x993291FF : 0x403291FF);
                c.drawPath(path, p);
            }
        }
    }

    /** 进度环：一次一格，推出和转向颜色不同。 */
    private static final class Progress extends View {
        private final Ui ui;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int done, total = 1;
        Progress(Ui ui) { super(ui.c); this.ui = ui; setLayerType(LAYER_TYPE_HARDWARE, null); }
        void set(int d, int t) { done = d; total = t; setContentDescription("第 " + (d + 1) + " 次，共 " + t + " 次"); invalidate(); }

        @Override protected void onDraw(Canvas c) {
            float w = 4.5f * ui.dp, s = getWidth(), seg = 360f / total, sp = getResources().getDisplayMetrics().scaledDensity;
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(w);
            for (int i = 0; i < total; i++) {
                p.setColor(i < done ? (i >= Hand.N_PUSH ? CYAN : ACCENT) : i == done ? WHITE : 0x30FFFFFF);
                c.drawArc(w, w, s - w, s - w, -90 + i * seg + 2, seg - 4, false, p);
            }
            p.setStyle(Paint.Style.FILL);
            p.setTextAlign(Paint.Align.CENTER);
            p.setColor(WHITE);
            p.setTypeface(Typeface.DEFAULT_BOLD);
            p.setTextSize(20 * sp);
            c.drawText(String.valueOf(Math.min(done + 1, total)), s / 2, s / 2 + 4 * ui.dp, p);
            p.setColor(TER);
            p.setTypeface(Typeface.DEFAULT);
            p.setTextSize(11 * sp);
            c.drawText("/ " + total, s / 2, s / 2 + 18 * ui.dp, p);
        }
    }

    // ================================================================ 会动的图和触控

    /** 发光的圆点、手指的轨迹、完成的波纹；也负责收触点。说明页时播放示范。 */
    private final class Live extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path(), tickMark = new Path();
        private final float dp = ui.dp, orbR = 13 * ui.dp;
        private final Shader[] halo = new Shader[2], ball = new Shader[2];   // 0 = 蓝，1 = 绿；每帧重建渐层很浪费
        private final PathEffect dash = new DashPathEffect(new float[]{4 * ui.dp, 6 * ui.dp}, 0);

        private Hand.Take cur;
        private int pointer = -1;
        private long downAt, nearSince, glideAt;
        /** 这次已经震到哪一步：1 = 转向的第一个圆点、2 = 目标圆点、3 = 完成。同一步只震一次（手指在边界抖动不会一直震）。 */
        private int buzz;
        private boolean switched;
        private float px, py;                          // 轨迹线最后一点
        long shakeAt = -10000;
        private long burstAt = -10000;
        private float burstX, burstY;

        Live(Context c) {
            super(c);
            for (int i = 0; i < 2; i++) {
                int col = i == 0 ? ACCENT : GOOD;
                halo[i] = new RadialGradient(0, 0, orbR * 2.6f, alpha(.45f, col), alpha(0, col), Shader.TileMode.CLAMP);
                ball[i] = new RadialGradient(-orbR * .3f, -orbR * .3f, orbR * 1.2f, WHITE, col, Shader.TileMode.CLAMP);
            }
            tickMark.moveTo(-5 * dp, 0); tickMark.lineTo(-1.5f * dp, 3.5f * dp); tickMark.lineTo(5.5f * dp, -4 * dp);
        }

        void reset() { cur = null; pointer = -1; switched = false; nearSince = 0; buzz = 0; wheel.setTranslationX(0); invalidate(); }

        void burst(float deg) {
            float[] e = Hand.dirVec(deg);
            burstX = ringX + e[0] * ringR; burstY = ringY + e[1] * ringR;
            burstAt = SystemClock.uptimeMillis();
        }

        // ---------------- 触控

        @Override public boolean onTouchEvent(MotionEvent e) {
            int a = e.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN) {
                int[] t = task();
                if (t == null) return true;
                reset();
                cur = new Hand.Take();
                cur.type = t[0]; cur.from = t[1]; cur.to = t[2];
                pointer = e.getPointerId(0);
                downAt = e.getEventTime();
                path.reset();
                add(e, 0, -1);
                return true;
            }
            if (cur == null) return true;
            int i = e.findPointerIndex(pointer);
            if (a == MotionEvent.ACTION_MOVE && i >= 0) {
                for (int k = 0; k < e.getHistorySize(); k++) add(e, i, k);
                add(e, i, -1);
            } else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_POINTER_UP && e.getPointerId(e.getActionIndex()) == pointer) {
                if (i >= 0) add(e, i, -1);
                Hand.Take k = cur;
                reset();
                done(k);
            } else if (a == MotionEvent.ACTION_CANCEL) reset();
            return true;
        }

        /** 分析用的触点全部保留；画线用的只在离上一点够远时才加，按住不动时线不会越积越多。 */
        private void add(MotionEvent e, int i, int k) {
            float x = k < 0 ? e.getX(i) : e.getHistoricalX(i, k), y = k < 0 ? e.getY(i) : e.getHistoricalY(i, k);
            cur.add((k < 0 ? e.getEventTime() : e.getHistoricalEventTime(k)) - downAt, (x - ringX) / ringR, (y - ringY) / ringR);
            if (path.isEmpty()) path.moveTo(x, y);
            else if (Math.hypot(x - px, y - py) < 2.5f * dp) return;
            else path.lineTo(x, y);
            px = x; py = y;
        }

        private boolean near(float deg) {
            if (cur == null || cur.n == 0) return false;
            float x = cur.x[cur.n - 1], y = cur.y[cur.n - 1];
            if (Math.hypot(x, y) < .6f) return false;
            float[] w = Hand.dirVec(deg);
            return Math.abs(Math.toDegrees(Math.atan2(x * w[1] - y * w[0], x * w[0] + y * w[1]))) <= 25;
        }

        // ---------------- 绘制

        @Override protected void onDraw(Canvas c) {
            long now = SystemClock.uptimeMillis();
            float shake = now - shakeAt < 380 ? (float) Math.sin((now - shakeAt) / 380.0 * Math.PI * 6) * 7 * dp * (1 - (now - shakeAt) / 380f) : 0;
            if (wheel.getTranslationX() != shake) wheel.setTranslationX(shake);
            c.save();
            c.translate(shake, 0);
            if (state == INTRO) demo(c, now); else target(c, now);
            if (cur != null) trace(c);
            float k = (now - burstAt) / 520f;
            if (k >= 0 && k <= 1) stroke(c, burstX, burstY, 14 * dp + ease(k) * 46 * dp, 3 * dp * (1 - k), alpha(1 - k, GOOD));
            c.restore();
            postInvalidateOnAnimation();
        }

        private void stroke(Canvas c, float x, float y, float r, float w, int color) {
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(w);
            p.setColor(color);
            c.drawCircle(x, y, r, p);
            p.setStyle(Paint.Style.FILL);
        }

        private void target(Canvas c, long now) {
            int[] t = task();
            if (t == null) return;
            boolean turn = t[0] == Hand.TURN, ready = false;
            if (cur != null && turn && !switched) {        // 转向：在第一个圆点按住一阵子后圆点滑走
                if (near(t[1])) {
                    if (buzz < 1) { buzz = 1; vibrate(false); }
                    if (nearSince == 0) nearSince = now;
                    if (now - nearSince >= HOLD_TURN_MS) { switched = true; glideAt = now; cur.switchMs = now - downAt; nearSince = 0; }
                } else nearSince = 0;
            }
            if (cur != null && (!turn || switched)) {
                if (near(t[2])) {
                    if (nearSince == 0) nearSince = now;
                    if (buzz < 2) { buzz = 2; vibrate(false); }
                    ready = now - nearSince >= READY_MS;
                    if (ready && buzz < 3) { buzz = 3; vibrate(true); }
                } else nearSince = 0;
            }
            float deg = !turn ? t[2] : !switched ? t[1] : t[1] + (t[2] - t[1]) * ease((now - glideAt) / 280f);   // 沿圆弧滑过去
            float[] v = Hand.dirVec(deg);
            float ox = ringX + v[0] * ringR, oy = ringY + v[1] * ringR;
            p.setStyle(Paint.Style.STROKE);
            p.setPathEffect(dash);
            if (cur == null) { p.setStrokeWidth(1.5f * dp); p.setColor(0x663291FF); c.drawLine(ringX, ringY, ox, oy, p); }
            if (turn && !switched) {                       // 预告第二个方向
                p.setStrokeWidth(2 * dp); p.setColor(0x59FFFFFF);
                c.drawArc(ringX - ringR, ringY - ringR, ringX + ringR, ringY + ringR, t[1] - 90, t[2] - t[1], false, p);
            }
            p.setPathEffect(null);
            p.setStyle(Paint.Style.FILL);
            if (turn && !switched) {
                float[] v2 = Hand.dirVec(t[2]);
                p.setColor(0x73FFFFFF);
                c.drawCircle(ringX + v2[0] * ringR, ringY + v2[1] * ringR, 5 * dp, p);
            }
            orb(c, ox, oy, now, ready);
        }

        private void orb(Canvas c, float x, float y, long now, boolean ready) {
            float pulse = now % 1300 / 1300f;
            int k = ready ? 1 : 0;
            stroke(c, x, y, orbR + pulse * 22 * dp, 2 * dp, alpha(.6f * (1 - pulse), ready ? GOOD : ACCENT));
            c.save();
            c.translate(x, y);
            p.setColor(WHITE);
            p.setShader(halo[k]);
            c.drawCircle(0, 0, orbR * 2.6f, p);
            p.setShader(ball[k]);
            c.drawCircle(0, 0, orbR, p);
            p.setShader(null);
            if (ready) {
                p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(2.4f * dp); p.setStrokeCap(Paint.Cap.ROUND); p.setStrokeJoin(Paint.Join.ROUND);
                c.drawPath(tickMark, p);
                p.setStyle(Paint.Style.FILL);
            }
            c.restore();
        }

        /** 手指的轨迹：三层线叠出光晕。 */
        private void trace(Canvas c) {
            if (cur.n == 0) return;
            float x = ringX + cur.x[cur.n - 1] * ringR, y = ringY + cur.y[cur.n - 1] * ringR;
            p.setStyle(Paint.Style.STROKE); p.setStrokeCap(Paint.Cap.ROUND); p.setStrokeJoin(Paint.Join.ROUND);
            p.setStrokeWidth(14 * dp); p.setColor(0x1F3291FF); c.drawPath(path, p);
            p.setStrokeWidth(7 * dp); p.setColor(0x403291FF); c.drawPath(path, p);
            p.setStrokeWidth(2.6f * dp); p.setColor(CYAN); c.drawPath(path, p);
            c.drawLine(px, py, x, y, p);                   // 补到手指现在的位置
            p.setStyle(Paint.Style.FILL);
            p.setColor(0x40FFFFFF); c.drawCircle(x, y, 16 * dp, p);
            p.setColor(WHITE); c.drawCircle(x, y, 5 * dp, p);
        }

        /** 说明页的示范：一个光点从中心推到边缘、按住、放开，轮流换方向。 */
        private void demo(Canvas c, long now) {
            long cyc = 1800, ph = now % cyc;
            float[] v = Hand.dirVec((int) (now / cyc % 8) * 45);
            float u = ph < 260 ? 0 : Math.min(1, (ph - 260) / 220f), k = ease(u), side = (float) Math.sin(u * Math.PI) * .12f;
            orb(c, ringX + v[0] * ringR, ringY + v[1] * ringR, now, ph > 700 && ph < 1400);
            if (ph >= 1400) return;
            float x = ringX + (v[0] * k - v[1] * side) * ringR, y = ringY + (v[1] * k + v[0] * side) * ringR;
            p.setColor(0x38FFFFFF); c.drawCircle(x, y, 18 * dp, p);
            p.setColor(0xE6FFFFFF); c.drawCircle(x, y, 6 * dp, p);
        }
    }
}
