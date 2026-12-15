package com.diy.keymapper;

public class BoardIdCheck {
    static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what); }

    public static void main(String[] a) {
        String want = "47B0A664FF14B61A96D06AC4";
        check(want.equals(BoardId.of("001122334455")), "板號和約定的測試值不同：" + BoardId.of("001122334455"));
        check(BoardId.of("aabbccddeeff").equals(BoardId.of("AABBCCDDEEFF")), "大小寫");
        for (String s : new String[]{null, "", "B-001AFF7F8005C39E", "00112233445", "0011223344556", "00112233445G"}) check(BoardId.of(s) == null, "不是 MAC 卻收下：" + s);
        byte[] d = new byte[24];
        byte[] head = {'C', 'H', 'Y', 'B', 1, 24, 2, 0, 1, 3, 0, 0};
        System.arraycopy(head, 0, d, 0, 12);
        for (int i = 0; i < 12; i++) d[12 + i] = (byte) Integer.parseInt(want.substring(2 * i, 2 * i + 2), 16);
        check(want.equals(BoardId.parse(d, 24)), "回覆解析");
        for (int n : new int[]{-1, 0, 12, 23}) check(BoardId.parse(d, n) == null, "短包 " + n);
        for (int i = 0; i < 7; i++) { byte[] x = d.clone(); x[i] ^= 1; check(BoardId.parse(x, 24) == null, "第 " + i + " byte 壞掉卻收下"); }
        for (int i : new int[]{7,8,10,11}) {
            byte[] x = d.clone(); x[i] = 2;
            check(BoardId.parse(x,24)==null, "未拒絕不合法狀態");
        }
        check(BoardId.parse(new byte[2],24)==null, "未拒絕短緩衝區");
        check(UsbPairs.mode(0x303A,0x4010)==0 && UsbPairs.mode(0x303A,0x4015)==1, "舊板模式");
        check(UsbPairs.mode(0x303A,0x1001)<0 && UsbPairs.mode(0x303A,0x4016)<0, "ROM 或 P4 網卡");
        System.out.println("板號測試通過");
    }
}
