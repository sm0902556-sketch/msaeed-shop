package com.msaeed.ghost;

// فحص عميل معلق - المبرمج محمد سعيد - 01123840671
//
// التحديث زي برنامج مصنع الأمانة: الواجهة (index.html) بتتسحب من GitHub
// وتتحفظ على الفون وتشتغل على طول من غير تثبيت APK.
// لو التحديث محتاج تغيير في جزء الجافا (ENGINE)، البرنامج بيفتح لينك
// التحميل في المتصفح بدل ما يثبّت بنفسه.

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import androidx.core.content.FileProvider;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import androidx.webkit.WebViewAssetLoader;
import androidx.work.Constraints;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    // زوّد الرقم ده (وفي ghost/engine-version.txt) لما تغيّر في كود الجافا
    static final int ENGINE = 68;
    static final String UPD = "https://github.com/sm0902556-sketch/msaeed-shop/releases/download/ghost-latest/";

    private WebView web;
    private Engine engine;
    private SharedPreferences prefs;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private static volatile String bgScan = null;
    private File pendingApk = null; // APK متحمّل مستني إذن التثبيت

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        engine = new Engine(this);
        bindDefaultNet(); // ابدأ على المسار العادي (يشتغل مع الـ VPN لو انت بتوصل للشبكة عن طريقه)؛ الفحص بيرجع للمحلي تلقائي لو محتاج
        prefs = getSharedPreferences("upd", MODE_PRIVATE);
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        web.setBackgroundColor(0xFF0F0D08);
        web.setWebChromeClient(new WebChromeClient());
        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this)).build();
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                String path = r.getUrl().getPath();
                if ("/assets/index.html".equals(path) && useCache()) {
                    try {
                        return new WebResourceResponse("text/html", "utf-8", new FileInputStream(webFile()));
                    } catch (Exception e) { }
                }
                return loader.shouldInterceptRequest(r.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                String u = r.getUrl().toString();
                if (u.startsWith("https://appassets.androidplatform.net/")) return false;
                openUrl(u);
                return true;
            }
        });
        web.addJavascriptInterface(new Bridge(), "Android");
        setContentView(web);
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); // الشاشة تفضل صاحية والبرنامج مفتوح
        web.loadUrl("https://appassets.androidplatform.net/assets/index.html");
        // إذن الإشعارات (أندرويد 13+) عشان إشعار الشغل في الخلفية
        if (android.os.Build.VERSION.SDK_INT >= 33 && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != android.content.pm.PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1);
        scheduleUpdateCheck();
    }

    // إشعار تحديث في الخلفية كل 6 ساعات، حتى لو البرنامج مقفول
    private void scheduleUpdateCheck() {
        try {
            Constraints con = new Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build();
            PeriodicWorkRequest w = new PeriodicWorkRequest.Builder(UpdateWorker.class, 6, TimeUnit.HOURS)
                    .setConstraints(con).build();
            WorkManager.getInstance(this).enqueueUniquePeriodicWork("ghostUpdateCheck", ExistingPeriodicWorkPolicy.KEEP, w);
        } catch (Throwable t) { }
    }

    private File webFile() { return new File(getFilesDir(), "index.html"); }

    private int apkCode() {
        try { PackageInfo p = getPackageManager().getPackageInfo(getPackageName(), 0); return p.versionCode; } catch (Exception e) { return 0; }
    }

    // نستخدم النسخة المتحملة لو هي أحدث من اللي جوه الـ APK
    private boolean useCache() { return webFile().exists() && prefs.getInt("web", 0) > apkCode(); }

    private int currentCode() { return useCache() ? prefs.getInt("web", 0) : apkCode(); }

    private void openUrl(String u) {
        runOnUiThread(() -> { try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(u))); } catch (Exception e) { } });
    }

    private HttpURLConnection open(String u, int depth) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
        c.setInstanceFollowRedirects(true);
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setRequestProperty("Cache-Control", "no-cache");
        int code = c.getResponseCode();
        if (code / 100 == 3 && depth < 5) { String loc = c.getHeaderField("Location"); c.disconnect(); return open(loc, depth + 1); }
        if (code != 200) throw new Exception("HTTP " + code);
        return c;
    }

    private byte[] get(String u) throws Exception {
        HttpURLConnection c = open(u + (u.contains("?") ? "&" : "?") + "t=" + System.currentTimeMillis(), 0);
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        try (InputStream in = c.getInputStream()) { byte[] buf = new byte[16384]; int n; while ((n = in.read(buf)) > 0) b.write(buf, 0, n); }
        return b.toByteArray();
    }

    // auto=true: تحديث صامت عند الفتح
    private synchronized String checkUpdate(boolean auto) throws Exception {
        JSONObject v = new JSONObject(new String(get(UPD + "version.json"), StandardCharsets.UTF_8));
        int code = v.optInt("code"), eng = v.optInt("engine", 1);
        JSONObject r = new JSONObject();
        r.put("name", v.optString("name")); r.put("notes", v.optString("notes"));
        if (code <= currentCode()) return r.put("latest", true).toString();
        if (eng > ENGINE) return r.put("apk", true).put("url", UPD + "MsaeedGhostHunter.apk").toString();
        byte[] html = get(UPD + "index.html");
        String h = new String(html, StandardCharsets.UTF_8);
        if (html.length < 2000 || !(h.contains("صياد الشبح") || h.contains("فحص عميل معلق"))) throw new Exception("bad file");
        File tmp = new File(getFilesDir(), "index.html.tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) { out.write(html); }
        if (!tmp.renameTo(webFile())) throw new Exception("save failed");
        prefs.edit().putInt("web", code).putString("webName", v.optString("name")).putString("webNotes", v.optString("notes")).putBoolean("justUpdated", true).apply();
        runOnUiThread(() -> web.reload());
        return r.put("updated", true).toString();
    }

    public class Bridge {
        @JavascriptInterface
        public String appVersion() {
            return useCache() ? prefs.getString("webName", "") : "1." + apkCode();
        }

        // بيرجع ملاحظات التحديث مرة واحدة بعد ما البرنامج يتحدّث
        @JavascriptInterface
        public String justUpdated() {
            if (!prefs.getBoolean("justUpdated", false)) return "";
            prefs.edit().putBoolean("justUpdated", false).apply();
            try { return new JSONObject().put("name", prefs.getString("webName", "")).put("notes", prefs.getString("webNotes", "")).toString(); }
            catch (Exception e) { return ""; }
        }

        // فحص بعد الريستارت بيتعمل من الجافا عشان يحصل حتى لو البرنامج في الخلفية
        @JavascriptInterface
        public void scheduleScan(final String rangesJson, final double atMillis) {
            KeepAlive.start(MainActivity.this);
            pool.submit(() -> {
                try {
                    long wait = (long) atMillis - System.currentTimeMillis();
                    if (wait > 0) Thread.sleep(wait);
                    KeepAlive.text(MainActivity.this, "بعمل فحص بعد الريستارت...");
                    String r = null;
                    for (int i = 0; i < 12; i++) { // لو فيه فحص تاني شغال، استنى
                        r = engine.handle("scan", "{\"ranges\":" + rangesJson + "}");
                        if (!r.contains("فيه عملية شغالة")) break;
                        Thread.sleep(10000);
                    }
                    bgScan = r;
                    final String js = "window.__bgScan&&window.__bgScan(" + JSONObject.quote(r) + ")";
                    runOnUiThread(() -> web.evaluateJavascript(js, null));
                    String msg = "افتح البرنامج تشوف النتيجة";
                    try {
                        JSONObject j = new JSONObject(r);
                        msg = j.optInt("okCount") + " أكسس رد" + (j.optJSONArray("failed") != null && j.optJSONArray("failed").length() > 0 ? " و" + j.optJSONArray("failed").length() + " لسه مارجعوش" : "") + " — افتح البرنامج تشوف النتيجة";
                    } catch (Exception e) { }
                    KeepAlive.done(MainActivity.this, "الفحص بعد الريستارت خلص", msg);
                } catch (Exception e) {
                } finally { KeepAlive.stop(MainActivity.this); }
            });
        }

        // ---------- الدخول (Firebase في الواجهة) ----------
        // ===== البصمة =====
        @JavascriptInterface
        public String bioState() {
            try {
                if (Build.VERSION.SDK_INT >= 29) {
                    android.hardware.biometrics.BiometricManager bm = getSystemService(android.hardware.biometrics.BiometricManager.class);
                    int c = bm.canAuthenticate();
                    if (c == android.hardware.biometrics.BiometricManager.BIOMETRIC_SUCCESS) return "ok";
                    if (c == android.hardware.biometrics.BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED) return "none";
                    return "nohw";
                }
                if (Build.VERSION.SDK_INT >= 28) {
                    android.hardware.fingerprint.FingerprintManager fm = getSystemService(android.hardware.fingerprint.FingerprintManager.class);
                    if (fm == null || !fm.isHardwareDetected()) return "nohw";
                    return fm.hasEnrolledFingerprints() ? "ok" : "none";
                }
            } catch (Throwable t) { }
            return "old";
        }
        @JavascriptInterface
        public void bioAuth(final String id) {
            runOnUiThread(() -> {
                if (Build.VERSION.SDK_INT < 28) { bioCb(id, "err:الموبايل ده مش بيدعم البصمة"); return; }
                try {
                    android.hardware.biometrics.BiometricPrompt bp = new android.hardware.biometrics.BiometricPrompt.Builder(MainActivity.this)
                        .setTitle("فحص عميل معلق")
                        .setSubtitle("حط صباعك على البصمة عشان تفتح البرنامج")
                        .setNegativeButton("دخول بالباسورد", getMainExecutor(), (d, w) -> bioCb(id, "pw"))
                        .build();
                    bp.authenticate(new CancellationSignal(), getMainExecutor(), new android.hardware.biometrics.BiometricPrompt.AuthenticationCallback() {
                        @Override public void onAuthenticationSucceeded(android.hardware.biometrics.BiometricPrompt.AuthenticationResult r) { bioCb(id, "ok"); }
                        @Override public void onAuthenticationError(int code, CharSequence msg) { bioCb(id, "err:" + msg); }
                    });
                } catch (Throwable t) { bioCb(id, "err:" + t.getMessage()); }
            });
        }
        @JavascriptInterface public void lockSet(boolean open) { Lock.set(open); }
        @JavascriptInterface public void lockLogout() { Lock.logout(); }
        @JavascriptInterface public void bindLocalNet() { MainActivity.this.bindLocalNet(); } // (قديمة) ربط بالواي فاي المحلي
        @JavascriptInterface public void useLocalNet() { MainActivity.this.bindLocalNet(); }   // استخدم الواي فاي المحلي (تخطّي الـ VPN)
        @JavascriptInterface public void useDefaultNet() { MainActivity.this.bindDefaultNet(); } // استخدم المسار العادي (عبر الـ VPN لو موجود)

        @JavascriptInterface
        public String takeBgScan() { String r = bgScan; bgScan = null; return r == null ? "" : r; }

        @JavascriptInterface
        public void openLink(String u) { if (u != null && u.startsWith("https://")) openUrl(u); }

        // ينزّل الـ APK جوه البرنامج ويفتح شاشة التثبيت على طول (بدل ما المستخدم يدوّر على الملف)
        @JavascriptInterface
        public void installUpdate(final String u) {
            if (u == null || !u.startsWith("https://")) return;
            new Thread(() -> {
                try {
                    HttpURLConnection c = open(u + (u.contains("?") ? "&" : "?") + "t=" + System.currentTimeMillis(), 0);
                    int total = c.getContentLength();
                    File dir = new File(getExternalFilesDir(null), "upd"); dir.mkdirs();
                    File f = new File(dir, "update.apk");
                    long got = 0; int lastPct = -1;
                    try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(f)) {
                        byte[] buf = new byte[32768]; int n;
                        while ((n = in.read(buf)) > 0) {
                            out.write(buf, 0, n); got += n;
                            if (total > 0) { int pct = (int) (got * 100 / total); if (pct != lastPct) { lastPct = pct; final int p = pct; runOnUiThread(() -> web.evaluateJavascript("window.updDlProg&&window.updDlProg(" + p + ")", null)); } }
                        }
                    }
                    if (f.length() < 100000) throw new Exception("ملف صغير");
                    runOnUiThread(() -> { web.evaluateJavascript("window.updDlDone&&window.updDlDone()", null); launchInstall(f); });
                } catch (Exception e) { runOnUiThread(() -> { web.evaluateJavascript("window.updDlErr&&window.updDlErr()", null); openUrl(u); }); } // لو فشل، افتحه في المتصفح
            }).start();
        }

        @JavascriptInterface
        public void call(final String id, final String path, final String body) {
            pool.submit(() -> {
                String r;
                try {
                    if ("upd_check".equals(path)) r = checkUpdate(false);
                    else if (!Lock.isOpen(MainActivity.this)) r = Engine.err("locked");   // القفل في الجافا نفسه
                    else r = engine.handle(path, body);
                } catch (Throwable t) {
                    r = "upd_check".equals(path) ? Engine.err("مفيش نت أو مقدرتش أوصل لسيرفر التحديث") : Engine.err(String.valueOf(t.getMessage()));
                }
                final String js = "window.__cb(" + JSONObject.quote(id) + "," + JSONObject.quote(r) + ")";
                runOnUiThread(() -> web.evaluateJavascript(js, null));
            });
        }
    }

    @Override
    public void onBackPressed() {
        // زرار الرجوع بيخرّجك من غير ما يقفل البرنامج، فالفحص يكمّل
        if (web.canGoBack()) web.goBack(); else moveTaskToBack(true);
    }

    private long pausedAt = 0;
    private void bioCb(String id, String r) {
        final String js = "window.__cb(" + JSONObject.quote(id) + "," + JSONObject.quote(r) + ")";
        runOnUiThread(() -> web.evaluateJavascript(js, null));
    }

    // يربط كل اتصالات البرنامج بشبكة محلية (واي فاي/إيثرنت) مش الـ VPN — عشان الوصول للأجهزة ميفصلش لما يكون فيه VPN شغّال
    @Override
    protected void onPause() { super.onPause(); pausedAt = System.currentTimeMillis(); web.resumeTimers(); } // العدّاد يكمّل في الخلفية
    void bindLocalNet() {
        try {
            if (Build.VERSION.SDK_INT < 23) return;
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager) getSystemService(android.content.Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            android.net.Network pick = null, anyNonVpn = null;
            for (android.net.Network n : cm.getAllNetworks()) {
                android.net.NetworkCapabilities c = cm.getNetworkCapabilities(n);
                if (c == null) continue;
                if (c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) continue; // عدّي شبكة الـ VPN
                if (c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) || c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)) { pick = n; break; }
                if (anyNonVpn == null) anyNonVpn = n;
            }
            if (pick == null) pick = anyNonVpn; // لو مفيش واي فاي، أي شبكة غير الـ VPN
            cm.bindProcessToNetwork(pick); // pick=null معناها رجوع للشبكة الافتراضية
        } catch (Throwable e) { }
    }

    // المسار الافتراضي للنظام (بيستخدم الـ VPN لو انت بتوصل للشبكة عن طريقه)
    void bindDefaultNet() {
        try {
            if (Build.VERSION.SDK_INT < 23) return;
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager) getSystemService(android.content.Context.CONNECTIVITY_SERVICE);
            if (cm != null) cm.bindProcessToNetwork(null);
        } catch (Throwable e) { }
    }

    @Override
    protected void onResume() {
        super.onResume();
        bindDefaultNet(); // ارجع للمسار العادي عند العودة للبرنامج؛ الفحص بيختار المحلي تلقائي لو لزم
        // لو البرنامج فضل في الخلفية أكتر من دقيقة، يطلب البصمة تاني
        if (pausedAt > 0 && System.currentTimeMillis() - pausedAt > 60000 && web != null)
            web.evaluateJavascript("window.bioRelock&&window.bioRelock()", null);
        pausedAt = 0;
        // لو فيه تحديث متحمّل كان مستني إذن التثبيت، وبعد ما المستخدم أدّى الإذن — نكمّل التثبيت
        if (pendingApk != null && Build.VERSION.SDK_INT >= 26 && getPackageManager().canRequestPackageInstalls()) {
            File f = pendingApk; pendingApk = null; launchInstall(f);
        }
    }

    // يفتح شاشة تثبيت الـ APK (ويطلب إذن «تثبيت تطبيقات مجهولة» أول مرة بس)
    private void launchInstall(File f) {
        try {
            if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
                pendingApk = f; // نكمّل في onResume بعد الإذن
                try { startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName()))); }
                catch (Exception e) { openUrl(UPD + "MsaeedGhostHunter.apk"); }
                return;
            }
            Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", f);
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception e) { openUrl(UPD + "MsaeedGhostHunter.apk"); }
    }
}
