package com.diy.keymapper;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * 板号：从晶片 MAC 算出来、不会变的 24 位十六进位。板子的 USB 序号可以设成每次插电都换（touch-side/main/usbid.h），
 * 所以烧录前认板改比这个。只用来防止刷错板子，不是加密或身分验证。
 */
final class BoardId {
    static final int REQ = 0x4E, LEN = 24, B = 2;

    /** MAC（12 位十六进位）→ 板号；不是 MAC（例如每次更换的序号）回传 null。 */
    static String of(String mac) {
        if (mac == null || !mac.matches("[0-9A-Fa-f]{12}")) return null;
        try {
            MessageDigest h = MessageDigest.getInstance("SHA-256");
            h.update(new byte[]{'C', 'H', 'Y', '-', 'B', '-', 'v', '1'});
            for (int i = 0; i < 12; i += 2) h.update((byte) Integer.parseInt(mac.substring(i, i + 2), 16));
            return hex(h.digest(), 0);
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    /** 板子对唯读查询的回复 → S3-B 的板号；长度、格式、板型不对都回传 null。 */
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
