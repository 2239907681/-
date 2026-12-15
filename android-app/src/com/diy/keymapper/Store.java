package com.diy.keymapper;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;

/** 所有遊戲的鍵位，存在 SharedPreferences。 */
final class Store {
    private static Store instance;
    private final SharedPreferences prefs;
    final List<Profile> profiles = new ArrayList<>();
    int selected;
    // 懸浮球與游標：所有遊戲共用，只存在手機
    int bubbleSize, cursorSize;                          // dp
    int cursorFps;                                       // 遊戲游標的畫面更新率：60 / 90 / 120
    boolean opaque;                                      // 降低透明度：玻璃改成不透明
    /** 手機本身的觸控方向修正（轉幾個 90°）：-1 = 自動，用開懸浮球時量到的 measuredTurn。
     *  有些平板的螢幕是直著裝、再由系統轉成橫屏，USB 觸控跟著面板走，和 APP 讀到的方向差 90°。 */
    int touchTurn, measuredTurn;
    float bubbleAlpha, bubbleX, bubbleY;                 // 位置是可用範圍的比例，轉屏後仍在畫面內
    int toggleCode;                                      // 顯示／隱藏遊戲游標的按鍵，所有遊戲共用（有些鍵盤沒有 `）
    boolean cursorHold;                                  // 呼出游標的方式：false = 按一下切換，true = 按住顯示，所有遊戲共用

    static synchronized Store get(Context c) {
        if (instance == null) instance = new Store(c.getApplicationContext());
        return instance;
    }

    private Store(Context c) {
        prefs = c.getSharedPreferences("profiles", Context.MODE_PRIVATE);
        try {
            JSONArray a = new JSONArray(prefs.getString("list", "[]"));
            for (int i = 0; i < a.length(); i++) profiles.add(fromJson(a.getJSONObject(i)));
        } catch (JSONException e) {
            android.util.Log.e("keymapper", "鍵位存檔損壞", e);
            // 保留原始內容，避免下次保存時覆蓋掉
            prefs.edit().putString("list_broken", prefs.getString("list", "")).apply();
        }
        if (profiles.isEmpty()) profiles.add(Profile.defaults("我的遊戲"));
        GlassView.opaque = opaque = prefs.getBoolean("opaque", false);
        bubbleSize = prefs.getInt("bubbleSize", 36);
        cursorSize = Math.max(16, Math.min(80, prefs.getInt("cursorSize", 28)));   // 2.1 以前只有 22/28/38 三檔
        cursorFps = prefs.getInt("cursorFps", 120);
        bubbleAlpha = prefs.getFloat("bubbleAlpha", .5f);
        touchTurn = prefs.getInt("touchTurn", -1);
        measuredTurn = prefs.getInt("measuredTurn", 0) & 3;
        bubbleX = prefs.getFloat("bubbleX", 0);
        bubbleY = prefs.getFloat("bubbleY", .15f);
        selected = Math.max(0, Math.min(prefs.getInt("selected", 0), profiles.size() - 1));
        toggleCode = prefs.getInt("toggle", current().toggleCode);   // 2.1 以前每個遊戲各存一個，沿用目前遊戲的
        cursorHold = prefs.getBoolean("cursorHold", false);
        for (Profile p : profiles) { p.toggleCode = toggleCode; p.cursorHold = cursorHold; }
    }

    Profile current() { return profiles.get(selected); }

    /** 手機方向 -> 告訴 S3-B 的方向（加上觸控方向修正）。 */
    int turn(int rot) { return (rot + (touchTurn >= 0 ? touchTurn : measuredTurn)) & 3; }

    void saveOverlay() {
        prefs.edit().putInt("bubbleSize", bubbleSize).putInt("cursorSize", cursorSize).putInt("cursorFps", cursorFps).putBoolean("opaque", opaque).putFloat("bubbleAlpha", bubbleAlpha)
                .putInt("touchTurn", touchTurn).putInt("measuredTurn", measuredTurn)
                .putFloat("bubbleX", bubbleX).putFloat("bubbleY", bubbleY).apply();
    }

    void setToggle(int code) {
        toggleCode = code;
        save();
    }

    void setCursorHold(boolean hold) {
        cursorHold = hold;
        save();
    }

    void save() {
        try {
            JSONArray a = new JSONArray();
            for (Profile p : profiles) { p.toggleCode = toggleCode; p.cursorHold = cursorHold; a.put(toJson(p)); }   // 新增和複製的遊戲也跟著
            prefs.edit().putString("list", a.toString()).putInt("selected", selected).putInt("toggle", toggleCode).putBoolean("cursorHold", cursorHold).apply();
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    static JSONObject toJson(Profile p) throws JSONException {
        JSONObject o = new JSONObject();
        o.put("name", p.name).put("rotation", p.rotation).put("w", p.screenW).put("h", p.screenH).put("toggle", p.toggleCode).put("cursorHold", p.cursorHold);
        o.put("joyOn", p.joyOn).put("joyX", p.joyX).put("joyY", p.joyY).put("joyR", p.joyR);
        JSONArray jc = new JSONArray();
        for (int c : p.joyCodes) jc.put(c);
        o.put("joyCodes", jc).put("sprintOn", p.sprintOn).put("sprintReach", p.sprintReach).put("sprintSize", p.sprintSize).put("sprintAngle", p.sprintAngle).put("sprintToggle", p.sprintToggle).put("cursorSens", p.cursorSens);
        o.put("joyRangeOn", p.joyRangeOn).put("joyRangeX", p.joyRangeX).put("joyRangeY", p.joyRangeY).put("joyRangeW", p.joyRangeW).put("joyRangeH", p.joyRangeH);
        o.put("cursorX", p.cursorX).put("cursorY", p.cursorY);
        o.put("lookOn", p.lookOn).put("lookX", p.lookX).put("lookY", p.lookY).put("lookW", p.lookW).put("lookH", p.lookH);
        o.put("sensX", p.sensX).put("sensY", p.sensY).put("lookMode", p.lookMode).put("touchMs", p.touchMs);
        JSONArray ns = new JSONArray();
        for (Profile.Node n : p.nodes)
            ns.put(new JSONObject().put("type", n.type).put("code", n.code).put("x", n.x).put("y", n.y).put("x2", n.x2).put("y2", n.y2)
                    .put("size", n.size).put("menuR", n.menuR).put("menuSens", n.menuSens)
                    .put("mode", n.mode).put("holdMs", n.holdMs).put("repeatMs", n.repeatMs).put("radius", n.radius).put("bagHold", n.bagHold).put("stopRun", n.stopRun));
        return o.put("nodes", ns);
    }

    static Profile fromJson(JSONObject o) throws JSONException {
        Profile p = new Profile();
        p.name = o.getString("name");
        p.rotation = o.getInt("rotation"); p.screenW = o.getInt("w"); p.screenH = o.getInt("h"); p.toggleCode = o.getInt("toggle");
        p.cursorHold = o.optBoolean("cursorHold", false);
        p.joyOn = o.getBoolean("joyOn"); p.joyX = f(o, "joyX"); p.joyY = f(o, "joyY"); p.joyR = f(o, "joyR");
        for (int i = 0; i < 4; i++) p.joyCodes[i] = o.getJSONArray("joyCodes").getInt(i);
        p.sprintOn = o.optBoolean("sprintOn", false);    // 舊存檔沒有這兩項
        p.sprintReach = Math.max(1.1f, Math.min(8f, (float) o.optDouble("sprintReach", 2.8)));
        p.sprintSize = Math.max(0, Math.min(.3f, (float) o.optDouble("sprintSize", 0)));
        p.sprintAngle = Math.max(0, Math.min(80, o.optInt("sprintAngle", 45)));
        p.sprintToggle = o.optBoolean("sprintToggle", false);    // APP 2.6.5 新增
        p.cursorSens = Profile.snapCursorSens((float) o.optDouble("cursorSens", 1));   // APP 2.6.6 新增
        // 以下是 APP 2.0 新增，舊存檔用預設值
        p.cursorX = (float) o.optDouble("cursorX", .5); p.cursorY = (float) o.optDouble("cursorY", .5);
        p.joyRangeOn = o.optBoolean("joyRangeOn", false);                // 以下是 APP 2.2 新增
        p.joyRangeX = (float) o.optDouble("joyRangeX", p.joyRangeX); p.joyRangeY = (float) o.optDouble("joyRangeY", p.joyRangeY);
        p.joyRangeW = (float) o.optDouble("joyRangeW", p.joyRangeW); p.joyRangeH = (float) o.optDouble("joyRangeH", p.joyRangeH);
        p.lookOn = o.getBoolean("lookOn"); p.lookX = f(o, "lookX"); p.lookY = f(o, "lookY"); p.lookW = f(o, "lookW"); p.lookH = f(o, "lookH");
        p.sensX = f(o, "sensX"); p.sensY = f(o, "sensY");
        p.lookMode = o.optInt("lookMode", 0);            // 舊存檔沒有這一項
        p.touchMs = Math.max(0, Math.min(20, o.optInt("touchMs", 0)));
        JSONArray ns = o.getJSONArray("nodes");
        for (int i = 0; i < ns.length(); i++) {
            JSONObject j = ns.getJSONObject(i);
            Profile.Node n = new Profile.Node(j.getInt("type"), j.getInt("code"), f(j, "x"), f(j, "y"));
            n.x2 = f(j, "x2"); n.y2 = f(j, "y2");
            n.size = (float) j.optDouble("size", Profile.SIZE);
            n.menuR = (float) j.optDouble("menuR", .2); n.menuSens = (float) j.optDouble("menuSens", 1);
            n.mode = Math.max(0, Math.min(3, j.optInt("mode", Profile.MODE_HOLD)));
            n.holdMs = Math.max(0, Math.min(5000, j.optInt("holdMs", 0)));
            n.repeatMs = Math.max(Profile.REPEAT_MIN, Math.min(5000, j.optInt("repeatMs", 100)));
            n.radius = Math.max(1, Math.min(255, j.optInt("radius", Profile.RADIUS)));
            n.bagHold = j.optBoolean("bagHold", false);           // APP 2.6.5 新增
            n.stopRun = j.optBoolean("stopRun", false);           // APP 2.9.1 新增
            p.nodes.add(n);
        }
        return p;
    }

    private static float f(JSONObject o, String k) throws JSONException { return (float) o.getDouble(k); }

    // ------------------------------------------------------------ 輪盤手勢模型（所有遊戲共用，存在 "hand" 偏好設定）

    static Hand loadHand(android.content.Context c) {
        String v = c.getSharedPreferences("hand", 0).getString("model", null);
        if (v == null) return null;
        try {
            Hand h = Hand.fromBytes(java.util.Base64.getDecoder().decode(v));
            if (h != null) h.setPaths(c.getSharedPreferences("hand", 0).getString("paths", null));
            return h;
        } catch (IllegalArgumentException e) { return null; }
    }

    static void saveHand(android.content.Context c, Hand h) {
        android.content.SharedPreferences.Editor e = c.getSharedPreferences("hand", 0).edit();
        if (h == null) e.remove("model").remove("paths");
        else e.putString("model", java.util.Base64.getEncoder().encodeToString(h.toBytes())).putString("paths", h.paths());
        e.apply();
    }
}
