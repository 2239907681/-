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
 * APP 更新：从自己的伺服器读签过名的清单 update.signed（{@link Signed}，用 tools/app_release.py 发布），比现在新就下载 APK
 * （{@link Fetch}，可以续传），核对大小、SHA-256、套件和签名后交给系统安装。
 *
 *   {"seq": 12, "quark": "https://pan.quark.cn/s/…", "quarkCode": "…",
 *    "android": {"code": 48, "version": "2.9.7", "min": 48, "rollout": 100, "sdk": 26, "path": "android/….apk", "size": …, "sha256": "…", "notes": "…"},
 *    "firmware": {"b": {"build": 2026121508, "sha256": "…", "app": 47}, "p4": {…}}}
 *
 * - 现在的版本比 min 旧 = 一定要更新（MainActivity 用更新页盖住整个 APP）。
 * - rollout：只推给百分之几的手机。每支手机自己抽一个 0..99 的数字记著，不上传；一定要更新的和自己按检查的不受影响。
 * - seq 每次发布加一，比看过的旧就不理，别人不能拿以前的清单来挡更新。
 * - firmware：固件库里最新的板子固件，app = 这份固件至少要哪一版 APP 才认得。
 *
 * 验过的清单原样存起来，每次打开都重新验；之后断网也还记得。从来没读到过清单（一直没有网路）就照常能用。
 * APP 内下载失败时，更新页让人改用夸克网盘。只下载档案，不上传任何资料。
 */
final class Update {
    static final String BASE = Repo.BASE;
    private static final String LIST = "update.signed";
    static final String NOTICE = "本软件仅供学习";

    /** 清单的签名公钥：平常用的、备用的。私钥在发布的电脑上，见 tools/update_sign.py。换掉就收不到以后的更新。 */
    private static final String[] KEYS = {
        "942133989569d3679aacac5ad0496d36b607872e0f17c065df32956421b4ee286bf2a9d41c9e89dddd850972c9dbab79e4be1c8b97e117c3f0dfb2c507d893a4",
        "d6965eeb3983fdc3a934f0787d5fc6a9fe11b391706d83dc8011a6acaaebf5c288b70ecababd1f5739575004afbee51156a3657e17dab8d744cd0716cdf9535e"};

    /** 这版 APP 的功能需要的板子固件（touch-side/main/version.h 的 FW_BUILD）。用到新的固件功能时一起改。
     *  P4 是 0：固件库的 P4 还是没有版本号的旧版，先不提示；等 P4 固件更新上线再改。 */
    static final int NEED_B = 2026121402, NEED_P4 = 0;

    static final int IDLE = 0, LOADING = 1, READY = 2, FAILED = 3;
    private static final long AGAIN = 10 * 60_000;          // 打开 APP 时最多每 10 分钟问一次伺服器

    private static Update instance;
    private final Context ctx;
    private final SharedPreferences prefs;
    private final Handler main = new Handler(Looper.getMainLooper());
    final int mine;
    final String mineName;

    // 都在主执行绪读写
    int state = IDLE;
    float fraction;
    String error;                                            // 下载失败的原因
    boolean checking;
    String checkError;                                       // 最近一次检查没成功的原因，null = 成功或还没检查
    Runnable changed;                                        // 画面开著时由 MainActivity 设定
    private JSONObject all = new JSONObject(), info = new JSONObject();
    private final int bucket;                                // 这支手机抽到的 0..99，见 rollout
    private boolean asked;                                   // 自己按了检查更新：不看 rollout
    private long checkedAt = -AGAIN;

    static synchronized Update get(Context c) {
        if (instance == null) instance = new Update(c.getApplicationContext());
        return instance;
    }

    private Update(Context c) {
        ctx = c;
        prefs = c.getSharedPreferences("update", 0);
        int code = Integer.MAX_VALUE;                        // 读不到自己的版本就当作最新，不要把人锁在外面
        String name = "?";
        try {
            PackageInfo p = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            code = p.versionCode;
            name = p.versionName;
        } catch (Exception e) { /* 用上面的预设值 */ }
        mine = code;
        mineName = name;
        if (!prefs.contains("bucket")) prefs.edit().putInt("bucket", new java.util.Random().nextInt(100)).remove("json").remove("fwB").remove("fwP4").apply();   // 后三个是 2.9.6 以前没有签名的清单
        bucket = prefs.getInt("bucket", 0);
        try {
            use(parse(android.util.Base64.decode(prefs.getString("signed", ""), 0)));
            if (!newer()) clean();
            else recall();
        } catch (IOException | IllegalArgumentException e) { /* 当作没读过 */ }
    }

    private static JSONObject parse(byte[] d) throws IOException {
        try { return new JSONObject(Signed.open(d, KEYS)); }
        catch (JSONException e) { throw new IOException("更新资料的格式不对"); }
    }

    private void use(JSONObject j) {
        all = j;
        JSONObject a = j.optJSONObject("android");
        info = a == null ? new JSONObject() : a;
    }

    /** 有这支手机装得了的新版。系统太旧的不提醒，免得卡在装不了的更新页。 */
    private boolean newer() { return info.optInt("code") > mine && !info.optString("path").isEmpty() && android.os.Build.VERSION.SDK_INT >= info.optInt("sdk"); }
    boolean forced() { return newer() && mine < info.optInt("min"); }
    boolean available() { return newer() && (asked || forced() || bucket < info.optInt("rollout", 100)); }
    String version() { return info.optString("version"); }
    String notes() { return info.optString("notes"); }
    String url() { return BASE + info.optString("path"); }

    /** 夸克网盘的资料夹（APP 内下载不了时用），没有就是 null。 */
    String quark() { String q = all.optString("quark"); return q.startsWith("https://pan.quark.cn/") ? q : null; }
    String quarkCode() { return all.optString("quarkCode"); }

    private JSONObject board(boolean p4) {
        JSONObject f = all.optJSONObject("firmware"), b = f == null ? null : f.optJSONObject(p4 ? "p4" : "b");
        return b == null ? new JSONObject() : b;
    }
    /** 板子应该有的固件版本：这版 APP 需要的、伺服器上最新的，取新的那个。 */
    int wantFw(boolean p4) { return Math.max(p4 ? NEED_P4 : NEED_B, board(p4).optInt("build")); }
    /** 这份固件要更新的 APP 才认得：烧了现在这版 APP 就连不上。 */
    boolean tooNew(Firmware f) { JSONObject b = board(false); return f.sha256.equals(b.optString("sha256")) && b.optInt("app") > mine; }
    /** 2026121402 → 「2026-12-14 第 2 版」 */
    static String fwName(int v) {
        return v <= 0 ? "没有版本号的旧版" : String.format("%d-%02d-%02d 第 %d 版", v / 1000000, v / 10000 % 100, v / 100 % 100, v % 100);
    }

    private void post() { if (changed != null) changed.run(); }

    /** now = 使用者自己按的：马上问，而且不看 rollout。 */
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
            } catch (IOException e) {                       // 用上次读到的清单
                err = offline(e) ? "连不上伺服器" : raw != null ? e.getMessage() : "伺服器上没有更新资料";
            }
            JSONObject j = got;
            byte[] d = raw;
            String why = err;
            main.post(() -> {
                checking = false;
                boolean old = j != null && j.optInt("seq") < all.optInt("seq");
                checkError = old ? "伺服器上的更新资料是旧的" : why;
                if (j == null || old) checkedAt = SystemClock.elapsedRealtime() - AGAIN + 30_000;   // 30 秒后再打开就重试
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

    /** 网路问题（不是伺服器有回应但内容不对） */
    private static boolean offline(Exception e) {
        return e instanceof java.net.UnknownHostException || e instanceof java.net.SocketException || e instanceof java.net.SocketTimeoutException
                || e instanceof javax.net.ssl.SSLException;
    }

    static File file(Context c) { return new File(c.getCacheDir(), "update.apk"); }
    private static File part(Context c, String sha) { return new File(c.getCacheDir(), "update-" + sha.substring(0, Math.min(16, sha.length())) + ".part"); }

    /** 已经是最新版：留下来的安装档没用了。 */
    private void clean() {
        File[] l = ctx.getCacheDir().listFiles((d, n) -> n.equals("update.apk") || n.startsWith("update-") && n.endsWith(".part"));
        if (l != null) for (File f : l) f.delete();
    }

    /** 上次已经下载好（还没安装就关掉了 APP）：直接可以装。 */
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

    /** 下载完成后呼叫 done（主执行绪）。 */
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
                if (!Fetch.sha(part).equals(sha)) { part.delete(); throw new IOException("下载的档案校验不符，请再试一次"); }
                f.delete();
                if (!part.renameTo(f)) throw new IOException("手机存不下更新档，请清出一点空间再试");
                refuse(f, code);
            } catch (IOException e) {
                err = offline(e) ? "连不上伺服器，请检查网路" : e.getMessage() == null ? "下载失败" : e.getMessage();
            }
            String x = err;
            main.post(() -> {
                boolean changed = !sha.equals(sha());         // 下载途中清单换成更新的版本了
                state = changed ? IDLE : x == null ? READY : FAILED;
                fraction = x == null ? 1 : 0;
                error = x;
                post();
                if (x == null && !changed) done.run();
            });
        }, "update-download").start();
    }

    /** 装不上的档案先讲清楚原因，不要让人看到系统那句「应用程式未安装」。 */
    private void refuse(File f, int code) throws IOException {
        PackageManager pm = ctx.getPackageManager();
        PackageInfo p = pm.getPackageArchiveInfo(f.getPath(), PackageManager.GET_SIGNATURES);
        if (p == null || !ctx.getPackageName().equals(p.packageName) || p.versionCode != code) { f.delete(); throw new IOException("伺服器上的安装档不对，请稍后再试"); }
        try {
            Signature[] a = p.signatures, b = pm.getPackageInfo(ctx.getPackageName(), PackageManager.GET_SIGNATURES).signatures;
            if (a != null && a.length > 0 && b != null && b.length > 0 && !a[0].equals(b[0]))   // 档案对得上签过名的清单，所以是现在装著的这个不是官方版
                throw new IOException("这支手机装的不是官方版本，系统不让新版盖过去。请先卸载，再从夸克网盘下载安装");
        } catch (PackageManager.NameNotFoundException e) { /* 读不到就交给系统检查 */ }
    }

    /** 打开系统的安装画面（第一次会先请使用者允许这个 APP 安装软体）。安装档被系统清掉或坏了就重新下载。 */
    void install(android.app.Activity a) {
        boolean ok;
        try { ok = Fetch.sha(file(ctx)).equals(sha()); } catch (IOException e) { ok = false; }
        if (!ok) { state = IDLE; download(() -> install(a)); return; }
        try {
            a.startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("content://" + ApkProvider.authority(a) + "/update.apk"), ApkProvider.TYPE)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        } catch (android.content.ActivityNotFoundException e) {
            state = FAILED;
            error = "这台手机打不开安装画面";
            post();
        }
    }
}
