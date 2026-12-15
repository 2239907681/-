package com.diy.keymapper;

import java.io.File;
import java.nio.file.Files;

/** 給 tests/update_test.py 叫：open <檔案> <公鑰…>、fetch <網址> <存到> <大小>。成功印 OK，失敗印 NO 和原因。 */
public class UpdateCheck {
    public static void main(String[] a) throws Exception {
        Fetch.pause = 20;
        try {
            if (a[0].equals("open")) {
                String[] keys = java.util.Arrays.copyOfRange(a, 2, a.length);
                System.out.print("OK " + Fetch.sha(new File(a[1])).length() + " " + Signed.open(Files.readAllBytes(new File(a[1]).toPath()), keys));
            } else {
                Fetch.file(a[1], new File(a[2]), Long.parseLong(a[3]), null);
                System.out.print("OK " + Fetch.sha(new File(a[2])));
            }
        } catch (java.io.IOException e) { System.out.print("NO " + e.getMessage()); }
    }
}
