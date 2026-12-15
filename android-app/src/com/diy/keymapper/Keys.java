package com.diy.keymapper;

import java.util.LinkedHashMap;
import java.util.Map;

/** 按鍵代碼，與 common/mapper/profile.h 一致。 */
final class Keys {
    static final int MOUSE_LEFT = 0xF0, MOUSE_RIGHT = 0xF1, MOUSE_MIDDLE = 0xF2, MOUSE_BACK = 0xF3, MOUSE_FORWARD = 0xF4;
    static final Map<Integer, String> ALL = new LinkedHashMap<>();

    static {
        String[] mouse = {"左鍵", "右鍵", "中鍵", "側鍵後", "側鍵前", "滾輪上", "滾輪下"};
        for (int i = 0; i < mouse.length; i++) ALL.put(0xF0 + i, mouse[i]);
        for (int i = 0; i < 26; i++) ALL.put(0x04 + i, String.valueOf((char) ('A' + i)));
        for (int i = 0; i < 10; i++) ALL.put(0x1E + i, String.valueOf((i + 1) % 10));
        String[] a = {"Enter", "Esc", "退格", "Tab", "空格", "-", "=", "[", "]", "\\", "#", ";", "'", "`", ",", ".", "/", "Caps"};
        for (int i = 0; i < a.length; i++) ALL.put(0x28 + i, a[i]);
        for (int i = 0; i < 12; i++) ALL.put(0x3A + i, "F" + (i + 1));
        String[] b = {"Ins", "Home", "PgUp", "Del", "End", "PgDn", "→", "←", "↓", "↑"};
        for (int i = 0; i < b.length; i++) ALL.put(0x49 + i, b[i]);
        String[] m = {"左Ctrl", "左Shift", "左Alt", "左Win", "右Ctrl", "右Shift", "右Alt", "右Win"};
        for (int i = 0; i < m.length; i++) ALL.put(0xE0 + i, m[i]);
    }

    /** 選鍵畫面的分組，常用的在前。 */
    static final Map<String, int[]> GROUPS = new LinkedHashMap<>();
    static {
        GROUPS.put("鼠標", range(0xF0, 0xF6));
        GROUPS.put("常用", new int[]{0x2C, 0x2B, 0x28, 0x29, 0xE0, 0xE1, 0xE2, 0xE3, 0xE4, 0xE5, 0xE6, 0xE7, 0x39, 0x2A});
        GROUPS.put("字母", range(0x04, 0x1D));
        GROUPS.put("數字", range(0x1E, 0x27));
        GROUPS.put("符號", range(0x2D, 0x38));
        GROUPS.put("功能與方向", range(0x3A, 0x45, 0x49, 0x52));
    }

    private static int[] range(int... r) {
        java.util.stream.IntStream s = java.util.stream.IntStream.empty();
        for (int i = 0; i < r.length; i += 2) s = java.util.stream.IntStream.concat(s, java.util.stream.IntStream.rangeClosed(r[i], r[i + 1]));
        return s.toArray();
    }

    static String name(int code) {
        if (code == 0) return "未設定";
        String s = ALL.get(code);
        return s != null ? s : String.format("0x%02X", code);
    }

    private Keys() {}
}
