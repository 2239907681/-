package com.diy.keymapper;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * 板號：從晶片 MAC 算出來、不會變的 24 位十六進位。板子的 USB 序號可以設成每次插電都換（touch-side/main/usbid.h），
 * 所以燒錄前認板改比這個。只用來防止刷錯板子，不是加密或身分驗證。
 */
final class BoardId {
    static final int REQ = 0x4E, LEN = 24, B = 2;

    /** MAC（12 位十六進位）→ 板號；不是 MAC（例如每次更換的序號）回傳 null。 */
    static String of(String mac) {
        if (mac == null || !mac.matches("[0-9A-Fa-f]{12}")) return null;
        try {
            MessageDigest h = MessageDigest.getInstance("SHA-256");
            h.update(new byte[]{'C', 'H', 'Y', '-', 'B', '-', 'v', '1'});
            for (int i = 0; i < 12; i += 2) h.update((byte) Integer.parseInt(mac.substring(i, i + 2), 16));
            return hex(h.digest(), 0);
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    /** 板子對唯讀查詢的回覆 → S3-B 的板號；長度、格式、板型不對都回傳 null。 */
    static String parse(byte[] d, int n) {
        if (d == null || d.length < LEN || n != LEN || d[0] != 'C' || d[1] != 'H' || d[2] != 'Y' || d[3] != 'B' || d[4] != 1 || d[5] != LEN || d[6] != B || (d[7]&255)>1 || (d[8]&255)>1 || d[10]!=0 || d[11]!=0) return null;
        return hex(d, 12);
    }

    private static String hex(byte[] d, int from) {
        StringBuilder s = new StringBuilder();
        for (int i = from; i < from + 12; i++) s.append(String.format("%02X", d[i] & 0xFF));
        return s.toString();
    }

    private BoardId() {}
}
