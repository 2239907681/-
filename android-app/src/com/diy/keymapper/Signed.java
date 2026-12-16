package com.diy.keymapper;

import java.io.IOException;
import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;

/**
 * 签过名的更新清单（格式和签法见 tools/update_sign.py）。伺服器被人改了，改出来的清单也过不了这里。
 * 不用 Android 的类别，tests/update_test.py 在电脑上测它。
 */
final class Signed {
    private static final String MAGIC = "KMU1", SPKI = "3059301306072a8648ce3d020106082a8648ce3d03010703420004";
    private static final int HEAD = 5 + 128;              // "KMU1 " + 签名

    private Signed() {}

    /** 任何一把公钥验得过就回传 JSON 原文；都不行就丢 IOException。 */
    static String open(byte[] d, String... keys) throws IOException {
        if (d.length <= HEAD || d[HEAD] != '\n') throw new IOException("更新资料的格式不对");
        String head = new String(d, 0, HEAD, "US-ASCII");
        if (!head.startsWith(MAGIC + " ")) throw new IOException("更新资料的格式不对");
        try {
            byte[] sig = der(hex(head.substring(5)));
            for (String k : keys) {
                Signature s = Signature.getInstance("SHA256withECDSA");
                s.initVerify(KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(hex(SPKI + k))));
                s.update((MAGIC + "\n").getBytes("US-ASCII"));
                s.update(d, HEAD + 1, d.length - HEAD - 1);
                boolean ok = false;
                try { ok = s.verify(sig); } catch (GeneralSecurityException e) { /* 签名的数字不合法，当作不对 */ }
                if (ok) return new String(d, HEAD + 1, d.length - HEAD - 1, "UTF-8");
            }
        } catch (GeneralSecurityException | NumberFormatException e) {
            throw new IOException("更新资料的签名不对", e);
        }
        throw new IOException("更新资料的签名不对");
    }

    private static byte[] hex(String s) {
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return b;
    }

    /** r、s 接在一起的 64 byte → Java 要的 DER */
    private static byte[] der(byte[] v) {
        byte[] r = new BigInteger(1, Arrays.copyOfRange(v, 0, 32)).toByteArray(), s = new BigInteger(1, Arrays.copyOfRange(v, 32, 64)).toByteArray();
        byte[] o = new byte[6 + r.length + s.length];
        o[0] = 0x30; o[1] = (byte) (o.length - 2);
        o[2] = 2; o[3] = (byte) r.length;
        System.arraycopy(r, 0, o, 4, r.length);
        o[4 + r.length] = 2; o[5 + r.length] = (byte) s.length;
        System.arraycopy(s, 0, o, 6 + r.length, s.length);
        return o;
    }
}
