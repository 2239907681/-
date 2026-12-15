package com.diy.keymapper;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;

/**
 * APP 更新：從自己的伺服器讀簽過名的清單 update.signed（{@link Signed}，用 tools/app_release.py 發佈），比現在新就下載 APK
 * （{@link Fetch}，可以續傳），核對大小、SHA-256、套件和簽名後交給系統安裝。
 *
 *   {"seq": 12, "quark": "https://pan.quark.cn/s/…", "quarkCode": "…",
 *    "android": {"code": 48, "version": "2.9.7", "min": 48, "rollout": 100, "sdk": 26, "path": "android/….apk", "size": …, "sha256": "…", "notes": "…"},
 *    "firmware": {"b": {"build": 2026121508, "sha256": "…", "app": 47}, "p4": {…}}}
 *
 * - 現在的版本比 min 舊 = 一定要更新（MainActivity 用更新頁蓋住整個 APP）。
 * - rollout：只推給百分之幾的手機。每支手機自己抽一個 0..99 的數字記著，不上傳；一定要更新的和自己按檢查的不受影響。
 * - seq 每次發佈加一，比看過的舊就不理，別人不能拿以前的清單來擋更新。
 * - firmware：固件庫裡最新的板子固件，app = 這份固件至少要哪一版 APP 才認得。
 *
 * 驗過的清單原樣存起來，每次打開都重新驗；之後斷網也還記得。從來沒讀到過清單（一直沒有網路）就照常能用。
 * APP 內下載失敗時，更新頁讓人改用夸克網盤。只下載檔案，不上傳任何資料。
 */
final class Update {
    static final String BASE = Repo.BASE;
    private static final String LIST = "update.signed";
    static final String NOTICE = "本軟件為抖音（我是學生）閒魚（我是學生）QQ（陈皓月）開發，如果你是通過購買得來那麼恭喜妳被騙了";

    /** 清單的簽名公鑰：平常用的、備用的。私鑰在發佈的電腦上，見 tools/update_sign.py。換掉就收不到以後的更新。 */
    private static final String[] KEYS = {
        "942133989569d3679aacac5ad0496d36b607872e0f17c065df32956421b4ee286bf2a9d41c9e89dddd850972c9dbab79e4be1c8b97e117c3f0dfb2c507d893a4",
        "d6965eeb3983fdc3a934f0787d5fc6a9fe11b391706d83dc8011a6acaaebf5c288b70ecababd1f5739575004afbee51156a3657e17dab8d744cd0716cdf9535e"};

    /** 這版 APP 的功能需要的板子固件（touch-side/main/version.h 的 FW_BUILD）。用到新的固件功能時一起改。
     *  P4 是 0：固件庫的 P4 還是沒有版本號的舊版，先不提示；等 P4 固件更新上線再改。 */
    static final int NEED_B = 2026121402, NEED_P4 = 0;

    static final int IDLE = 0, LOADING = 1, READY = 2, FAILED = 3;
    private static final long AGAIN = 10 * 60_000;          // 打開 APP 時最多每 10 分鐘問一次伺服器

    private static Update instance;
    private final Context ctx;
    private final SharedPreferences prefs;
    private final Handler main = new Handler(Looper.getMainLooper());
    final int mine;
    final String mineName;

    // 都在主執行緒讀寫
    int state = IDLE;
    float fraction;
    String error;                                            // 下載失敗的原因
    boolean checking;
    String checkError;                                       // 最近一次檢查沒成功的原因，null = 成功或還沒檢查
    Runnable changed;                                        // 畫面開著時由 MainActivity 設定
    private JSONObject all = new JSONObject(), info = new JSONObject();
    private final int bucket;                                // 這支手機抽到的 0..99，見 rollout
    private boolean asked;                                   // 自己按了檢查更新：不看 rollout
    private long checkedAt = -AGAIN;

    static synchronized Update get(Context c) {
        if (instance == null) instance = new Update(c.getApplicationContext());
        return instance;
    }

    private Update(Context c) {
        ctx = c;
        prefs = c.getSharedPreferences("update", 0);
        int code = Integer.MAX_VALUE;                        // 讀不到自己的版本就當作最新，不要把人鎖在外面
        String name = "?";
        try {
            PackageInfo p = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            code = p.versionCode;
            name = p.versionName;
        } catch (Exception e) { /* 用上面的預設值 */ }
        mine = code;
        mineName = name;
        if (!prefs.contains("bucket")) prefs.edit().putInt("bucket", new java.util.Random().nextInt(100)).remove("json").remove("fwB").remove("fwP4").apply();   // 後三個是 2.9.6 以前沒有簽名的清單
        bucket = prefs.getInt("bucket", 0);
        try {
            use(parse(android.util.Base64.decode(prefs.getString("signed", ""), 0)));
            if (!newer()) clean();
            else recall();
        } catch (IOException | IllegalArgumentException e) { /* 當作沒讀過 */ }
    }

    private static JSONObject parse(byte[] d) throws IOException {
        try { return new JSONObject(Signed.open(d, KEYS)); }
        catch (JSONException e) { throw new IOException("更新資料的格式不對"); }
    }

    private void use(JSONObject j) {
        all = j;
        JSONObject a = j.optJSONObject("android");
        info = a == null ? new JSONObject() : a;
    }

    /** 有這支手機裝得了的新版。系統太舊的不提醒，免得卡在裝不了的更新頁。 */
    private boolean newer() { return info.optInt("code") > mine && !info.optString("path").isEmpty() && android.os.Build.VERSION.SDK_INT >= info.optInt("sdk"); }
    boolean forced() { return newer() && mine < info.optInt("min"); }
    boolean available() { return newer() && (asked || forced() || bucket < info.optInt("rollout", 100)); }
    /** 這一版還沒提醒過：自動打開一次，之後只在「關於」看得到。一定要更新的不看這個。 */
    boolean fresh() { return available() && prefs.getInt("offered", 0) != info.optInt("code"); }
    void offered() { prefs.edit().putInt("offered", info.optInt("code")).apply(); }
    String version() { return info.optString("version"); }
    String notes() { return info.optString("notes"); }
    String url() { return BASE + info.optString("path"); }

    /** 夸克網盤的資料夾（APP 內下載不了時用），沒有就是 null。 */
    String quark() { String q = all.optString("quark"); return q.startsWith("https://pan.quark.cn/") ? q : null; }
    String quarkCode() { return all.optString("quarkCode"); }

    private JSONObject board(boolean p4) {
        JSONObject f = all.optJSONObject("firmware"), b = f == null ? null : f.optJSONObject(p4 ? "p4" : "b");
        return b == null ? new JSONObject() : b;
    }
    /** 板子應該有的固件版本：這版 APP 需要的、伺服器上最新的，取新的那個。 */
    int wantFw(boolean p4) { return Math.max(p4 ? NEED_P4 : NEED_B, board(p4).optInt("build")); }
    /** 這份固件要更新的 APP 才認得：燒了現在這版 APP 就連不上。 */
    boolean tooNew(Firmware f) { JSONObject b = board(false); return f.sha256.equals(b.optString("sha256")) && b.optInt("app") > mine; }
    /** 2026121402 → 「2026-12-14 第 2 版」 */
    static String fwName(int v) {
        return v <= 0 ? "沒有版本號的舊版" : String.format("%d-%02d-%02d 第 %d 版", v / 1000000, v / 10000 % 100, v / 100 % 100, v % 100);
    }

    private void post() { if (changed != null) changed.run(); }

    /** now = 使用者自己按的：馬上問，而且不看 rollout。 */
    void check(boolean now) {
        long t = SystemClock.elapsedRealtime();
        asked |= now;
        if (checking || state == LOADING || !now && t - checkedAt < AGAIN) return;
        checking = true;
        checkedAt = t;
        post();
        new Thread(() -> {
            byte[] raw = null;
            JSONObject got = null;
            String err = null;
            try {
                raw = Firmware.get(BASE + LIST, null, 0);
                got = parse(raw);
            } catch (IOException e) {                       // 用上次讀到的清單
                err = offline(e) ? "連不上伺服器" : raw != null ? e.getMessage() : "伺服器上沒有更新資料";
            }
            JSONObject j = got;
            byte[] d = raw;
            String why = err;
            main.post(() -> {
                checking = false;
                boolean old = j != null && j.optInt("seq") < all.optInt("seq");
                checkError = old ? "伺服器上的更新資料是舊的" : why;
                if (j == null || old) checkedAt = SystemClock.elapsedRealtime() - AGAIN + 30_000;   // 30 秒後再打開就重試
                else {
                    String was = info.optString("sha256");
                    use(j);
                    if (!info.optString("sha256").equals(was) && state != LOADING) { state = IDLE; recall(); }
                    prefs.edit().putString("signed", android.util.Base64.encodeToString(d, android.util.Base64.NO_WRAP)).apply();
                }
                post();
            });
        }, "update-check").start();
    }

    /** 網路問題（不是伺服器有回應但內容不對） */
    private static boolean offline(Exception e) {
        return e instanceof java.net.UnknownHostException || e instanceof java.net.SocketException || e instanceof java.net.SocketTimeoutException
                || e instanceof javax.net.ssl.SSLException;
    }

    static File file(Context c) { return new File(c.getCacheDir(), "update.apk"); }
    private static File part(Context c, String sha) { return new File(c.getCacheDir(), "update-" + sha.substring(0, Math.min(16, sha.length())) + ".part"); }

    /** 已經是最新版：留下來的安裝檔沒用了。 */
    private void clean() {
        File[] l = ctx.getCacheDir().listFiles((d, n) -> n.equals("update.apk") || n.startsWith("update-") && n.endsWith(".part"));
        if (l != null) for (File f : l) f.delete();
    }

    /** 上次已經下載好（還沒安裝就關掉了 APP）：直接可以裝。 */
    private void recall() {
        File f = file(ctx);
        String sha = sha();
        int code = info.optInt("code");
        if (!newer() || f.length() != info.optInt("size")) return;
        new Thread(() -> {
            boolean ok;
            try { ok = Fetch.sha(f).equals(sha); if (ok) refuse(f, code); } catch (IOException e) { ok = false; }
            boolean good = ok;
            main.post(() -> { if (good && state == IDLE && sha.equals(sha())) { state = READY; fraction = 1; post(); } });
        }, "update-recall").start();
    }

    private String sha() { return info.optString("sha256").toLowerCase(); }

    /** 下載完成後呼叫 done（主執行緒）。 */
    void download(Runnable done) {
        if (state == LOADING) return;
        state = LOADING;
        fraction = 0;
        error = null;
        post();
        String url = url(), sha = sha();
        int size = info.optInt("size"), code = info.optInt("code");
        new Thread(() -> {
            String err = null;
            File part = part(ctx, sha), f = file(ctx);
            try {
                long[] last = {0};
                Fetch.file(url, part, size, (n, total) -> {
                    long t = SystemClock.uptimeMillis();
                    if (t - last[0] < 50) return;
                    last[0] = t;
                    float x = total > 0 ? n / (float) total : 0;
                    main.post(() -> { if (state == LOADING) { fraction = x; post(); } });
                });
                if (!Fetch.sha(part).equals(sha)) { part.delete(); throw new IOException("下載的檔案校驗不符，請再試一次"); }
                f.delete();
                if (!part.renameTo(f)) throw new IOException("手機存不下更新檔，請清出一點空間再試");
                refuse(f, code);
            } catch (IOException e) {
                err = offline(e) ? "連不上伺服器，請檢查網路" : e.getMessage() == null ? "下載失敗" : e.getMessage();
            }
            String x = err;
            main.post(() -> {
                boolean changed = !sha.equals(sha());         // 下載途中清單換成更新的版本了
                state = changed ? IDLE : x == null ? READY : FAILED;
                fraction = x == null ? 1 : 0;
                error = x;
                post();
                if (x == null && !changed) done.run();
            });
        }, "update-download").start();
    }

    /** 裝不上的檔案先講清楚原因，不要讓人看到系統那句「應用程式未安裝」。 */
    private void refuse(File f, int code) throws IOException {
        PackageManager pm = ctx.getPackageManager();
        PackageInfo p = pm.getPackageArchiveInfo(f.getPath(), PackageManager.GET_SIGNATURES);
        if (p == null || !ctx.getPackageName().equals(p.packageName) || p.versionCode != code) { f.delete(); throw new IOException("伺服器上的安裝檔不對，請稍後再試"); }
        try {
            Signature[] a = p.signatures, b = pm.getPackageInfo(ctx.getPackageName(), PackageManager.GET_SIGNATURES).signatures;
            if (a != null && a.length > 0 && b != null && b.length > 0 && !a[0].equals(b[0]))   // 檔案對得上簽過名的清單，所以是現在裝著的這個不是官方版
                throw new IOException("這支手機裝的不是官方版本，系統不讓新版蓋過去。請先卸載，再從夸克網盤下載安裝");
        } catch (PackageManager.NameNotFoundException e) { /* 讀不到就交給系統檢查 */ }
    }

    /** 打開系統的安裝畫面（第一次會先請使用者允許這個 APP 安裝軟體）。安裝檔被系統清掉或壞了就重新下載。 */
    void install(android.app.Activity a) {
        boolean ok;
        try { ok = Fetch.sha(file(ctx)).equals(sha()); } catch (IOException e) { ok = false; }
        if (!ok) { state = IDLE; download(() -> install(a)); return; }
        try {
            a.startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("content://" + ApkProvider.AUTHORITY + "/update.apk"), ApkProvider.TYPE)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        } catch (android.content.ActivityNotFoundException e) {
            state = FAILED;
            error = "這台手機打不開安裝畫面";
            post();
        }
    }
}
