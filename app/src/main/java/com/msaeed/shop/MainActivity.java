package com.msaeed.shop;

import android.Manifest;
import android.content.ActivityNotFoundException;
import android.content.ContentValues;
import android.os.Environment;
import android.provider.MediaStore;
import android.print.PrintAttributes;
import android.print.PrintDocumentAdapter;
import android.print.PrintManager;
import android.util.Base64;
import java.io.OutputStream;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.content.SharedPreferences;
import org.json.JSONObject;
import java.io.File;
import java.io.FileOutputStream;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.WebResourceResponse;
import androidx.webkit.WebViewAssetLoader;
import android.widget.Toast;

public class MainActivity extends Activity {
    private WebView web;
    private ValueCallback<Uri[]> fileCb;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(true);
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams params) {
                if (fileCb != null) fileCb.onReceiveValue(null);
                fileCb = cb;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                try { startActivityForResult(Intent.createChooser(i, "اختار ملف النسخة"), 42); }
                catch (Exception e) { fileCb = null; return false; }
                return true;
            }
        });
        prepareLive();
        final WebViewAssetLoader.AssetsPathHandler bundled = new WebViewAssetLoader.AssetsPathHandler(this);
        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", path -> {
                    if (useLive) {
                        File f = new File(liveDir(), path);
                        if (f.isFile()) {
                            try {
                                String mime = path.endsWith(".html") ? "text/html" : path.endsWith(".js") ? "application/javascript" : path.endsWith(".css") ? "text/css" : path.endsWith(".json") ? "application/json" : path.endsWith(".png") ? "image/png" : path.endsWith(".svg") ? "image/svg+xml" : path.endsWith(".jpg") ? "image/jpeg" : "application/octet-stream";
                                return new WebResourceResponse(mime, "utf-8", new java.io.FileInputStream(f));
                            } catch (Exception ignored) { }
                        }
                    }
                    return bundled.handle(path);
                }).build();
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                return loader.shouldInterceptRequest(r.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                String u = r.getUrl().toString();
                if (u.startsWith("https://appassets.androidplatform.net/")) return false;
                openExternal(u);
                return true;
            }
        });
        web.addJavascriptInterface(new Bridge(), "Android");
        setContentView(web);
        web.loadUrl("https://appassets.androidplatform.net/assets/index.html");
        checkLive();

        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
        ReminderReceiver.schedule(this);
        BackupWorker.schedule(this);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == 42 && fileCb != null) {
            Uri u = (res == RESULT_OK && data != null) ? data.getData() : null;
            fileCb.onReceiveValue(u != null ? new Uri[]{u} : null);
            fileCb = null;
        }
    }

    private void openExternal(String u) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(u)));
        } catch (Exception e) {
            Toast.makeText(this, "واتساب مش متسطب على الموبايل", Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (web != null) web.evaluateJavascript("window.checkUpd&&window.checkUpd()", null);
        if (System.currentTimeMillis() - lastLive > 5 * 60 * 1000) checkLive();
    }

    // ===== تحديث تلقائي من غير APK: بينزل ملفات البرنامج الجديدة من الموقع =====
    static final String SITE = "https://sm0902556-sketch.github.io/msaeed-shop/";
    volatile boolean useLive = false, liveBusy = false;
    long lastLive = 0;
    File liveDir() { return new File(getFilesDir(), "web"); }
    JSONObject readJson(java.io.InputStream in) throws Exception {
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192]; int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        in.close();
        return new JSONObject(bo.toString("UTF-8"));
    }
    JSONObject bundledMeta() { try { return readJson(getAssets().open("web.json")); } catch (Exception e) { return null; } }
    JSONObject liveMeta() { try { return readJson(new java.io.FileInputStream(new File(liveDir(), "web.json"))); } catch (Exception e) { return null; } }
    static void rmrf(File f) { File[] l = f.listFiles(); if (l != null) for (File x : l) rmrf(x); f.delete(); }
    void prepareLive() {
        JSONObject b = bundledMeta(), l = liveMeta();
        long bv = b == null ? 0 : b.optLong("v"), lv = l == null ? 0 : l.optLong("v");
        if (lv > bv) useLive = true; else { rmrf(liveDir()); useLive = false; }
    }
    byte[] fetch(String url) throws Exception {
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
        c.setUseCaches(false); c.setConnectTimeout(15000); c.setReadTimeout(30000);
        c.setRequestProperty("Cache-Control", "no-cache");
        if (c.getResponseCode() != 200) throw new Exception("http " + c.getResponseCode());
        java.io.InputStream in = c.getInputStream();
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[16384]; int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        in.close();
        return bo.toByteArray();
    }
    static String sha1(byte[] d) throws Exception {
        byte[] h = java.security.MessageDigest.getInstance("SHA-1").digest(d);
        StringBuilder sb = new StringBuilder(); for (byte x : h) sb.append(String.format("%02x", x)); return sb.toString();
    }
    void js(final String code) { if (web != null) web.post(() -> web.evaluateJavascript(code, null)); }
    void checkLive() {
        if (liveBusy) return;
        liveBusy = true; lastLive = System.currentTimeMillis();
        new Thread(() -> {
            boolean shown = false;
            try {
                JSONObject remote = new JSONObject(new String(fetch(SITE + "web.json?t=" + System.currentTimeMillis()), "UTF-8"));
                JSONObject cur = useLive ? liveMeta() : bundledMeta();
                long cv = cur == null ? 0 : cur.optLong("v"), rv = remote.optLong("v");
                if (rv <= cv) return;
                JSONObject rf = remote.getJSONObject("files"), cf = cur == null ? new JSONObject() : cur.optJSONObject("files");
                if (cf == null) cf = new JSONObject();
                js("window.onLiveUpd&&window.onLiveUpd('start')"); shown = true;
                File tmp = new File(getFilesDir(), "web_tmp"); rmrf(tmp); tmp.mkdirs();
                java.util.List<String> changed = new java.util.ArrayList<>();
                java.util.Iterator<String> it = rf.keys();
                while (it.hasNext()) {
                    String path = it.next(), h = rf.getString(path);
                    if (h.equals(cf.optString(path))) continue;
                    byte[] data = fetch(SITE + path + "?h=" + h);
                    if (!sha1(data).equals(h)) throw new Exception("hash " + path);
                    File f = new File(tmp, path); f.getParentFile().mkdirs();
                    try (FileOutputStream o = new FileOutputStream(f)) { o.write(data); }
                    changed.add(path);
                }
                File dir = liveDir(); dir.mkdirs();
                for (String path : changed) { File d = new File(dir, path); d.getParentFile().mkdirs(); d.delete(); if (!new File(tmp, path).renameTo(d)) throw new Exception("move " + path); }
                try (FileOutputStream o = new FileOutputStream(new File(dir, "web.json"))) { o.write(remote.toString().getBytes("UTF-8")); }
                rmrf(tmp);
                useLive = true;
                js("window.onLiveUpd&&window.onLiveUpd('done'," + JSONObject.quote(remote.optString("notes")) + ")");
            } catch (Exception e) {
                if (shown) js("window.onLiveUpd&&window.onLiveUpd('fail')");
            } finally { liveBusy = false; }
        }).start();
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack(); else super.onBackPressed();
    }

    File writeCache(String b64, String name) throws Exception {
        File dir = new File(getCacheDir(), "share");
        dir.mkdirs();
        File f = new File(dir, name.replaceAll("[\\\\/:*?\"<>|]", "_"));
        try (FileOutputStream o = new FileOutputStream(f)) { o.write(Base64.decode(b64, Base64.DEFAULT)); }
        return f;
    }

    void toastUi(final String m) { runOnUiThread(() -> Toast.makeText(MainActivity.this, m, Toast.LENGTH_LONG).show()); }

    class Bridge {
        @JavascriptInterface
        public void openUrl(final String u) { runOnUiThread(() -> openExternal(u)); }

        @JavascriptInterface
        public void setDue(String json, int hour) {
            getSharedPreferences("shop", MODE_PRIVATE).edit().putString("due", json).putInt("hour", hour).apply();
            ReminderReceiver.schedule(MainActivity.this);
        }

        @JavascriptInterface
        public void saveData(String json) {
            try (FileOutputStream o = new FileOutputStream(new File(getFilesDir(), "backup.json"))) {
                o.write(json.getBytes("UTF-8"));
            } catch (Exception ignored) { }
        }

        @JavascriptInterface
        public void setMail(String email, String pass, boolean enabled, int every) {
            SharedPreferences.Editor e = BackupWorker.prefs(MainActivity.this).edit()
                    .putString("email", email.trim()).putBoolean("enabled", enabled).putInt("every", every).putString("err", "");
            if (pass != null && !pass.isEmpty()) e.putString("pass", pass);
            e.apply();
            BackupWorker.schedule(MainActivity.this);
        }

        @JavascriptInterface
        public String mailStatus() {
            SharedPreferences p = BackupWorker.prefs(MainActivity.this);
            try {
                return new JSONObject().put("email", p.getString("email", "")).put("enabled", p.getBoolean("enabled", false))
                        .put("hasPass", !p.getString("pass", "").isEmpty()).put("every", p.getInt("every", 2))
                        .put("last", p.getLong("last", 0)).put("err", p.getString("err", "")).toString();
            } catch (Exception e) { return "{}"; }
        }

        @JavascriptInterface
        public String getClipboard() {
            try {
                android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip().getItemCount() > 0) {
                    CharSequence t = cm.getPrimaryClip().getItemAt(0).coerceToText(MainActivity.this);
                    return t == null ? "" : t.toString();
                }
            } catch (Exception ignored) { }
            return "";
        }

        @JavascriptInterface
        public int versionCode() {
            try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionCode; } catch (Exception e) { return 0; }
        }

        @JavascriptInterface
        public void checkUpdate() {
            new Thread(() -> {
                try {
                    java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(
                            "https://github.com/sm0902556-sketch/msaeed-shop/releases/download/latest/version.json").openConnection();
                    c.setInstanceFollowRedirects(true);
                    c.setUseCaches(false);
                    c.setConnectTimeout(15000);
                    c.setReadTimeout(15000);
                    java.io.InputStream in = c.getInputStream();
                    java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
                    in.close();
                    final String js = "window.onUpdate&&window.onUpdate(" + JSONObject.quote(bo.toString("UTF-8")) + ")";
                    web.post(() -> web.evaluateJavascript(js, null));
                } catch (Exception ignored) { }
            }).start();
        }

        @JavascriptInterface
        public void sharePdf(String b64, String name, String phone, String text) {
            try {
                File f = writeCache(b64, name);
                Uri uri = Uri.parse("content://" + getPackageName() + ".files/share/" + Uri.encode(f.getName()));
                Intent i = new Intent(Intent.ACTION_SEND);
                i.setType("application/pdf");
                i.putExtra(Intent.EXTRA_STREAM, uri);
                if (text != null && !text.isEmpty()) i.putExtra(Intent.EXTRA_TEXT, text);
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                String ph = phone == null ? "" : phone.replaceAll("\\D", "");
                if (ph.startsWith("0")) ph = "2" + ph;
                if (!ph.isEmpty()) {
                    for (String pkg : new String[]{"com.whatsapp", "com.whatsapp.w4b"}) {
                        try {
                            Intent wi = new Intent(i);
                            wi.setPackage(pkg);
                            wi.putExtra("jid", ph + "@s.whatsapp.net");
                            startActivity(wi);
                            return;
                        } catch (ActivityNotFoundException ignored) { }
                    }
                }
                startActivity(Intent.createChooser(i, "إرسال الفاتورة"));
            } catch (Exception e) { toastUi("حصلت مشكلة في إرسال الملف"); }
        }

        @JavascriptInterface
        public void saveFile(String b64, String name, String mime) {
            try {
                byte[] data = Base64.decode(b64, Base64.DEFAULT);
                if (Build.VERSION.SDK_INT >= 29) {
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.Downloads.DISPLAY_NAME, name);
                    cv.put(MediaStore.Downloads.MIME_TYPE, mime);
                    cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/محل الإخوة");
                    Uri u = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                    try (OutputStream o = getContentResolver().openOutputStream(u)) { o.write(data); }
                    toastUi("✅ اتحفظ في التنزيلات ← محل الإخوة: " + name);
                } else {
                    File f = writeCache(b64, name);
                    Uri uri = Uri.parse("content://" + getPackageName() + ".files/share/" + Uri.encode(f.getName()));
                    Intent i = new Intent(Intent.ACTION_SEND);
                    i.setType(mime);
                    i.putExtra(Intent.EXTRA_STREAM, uri);
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(Intent.createChooser(i, "حفظ / إرسال الملف"));
                }
            } catch (Exception e) { toastUi("حصلت مشكلة في حفظ الملف"); }
        }

        @JavascriptInterface
        public void print(final String title) {
            runOnUiThread(() -> {
                PrintManager pm = (PrintManager) getSystemService(PRINT_SERVICE);
                String t = title == null ? "محل الإخوة" : title;
                PrintDocumentAdapter ad = web.createPrintDocumentAdapter(t);
                pm.print(t, ad, new PrintAttributes.Builder().setMediaSize(PrintAttributes.MediaSize.ISO_A4).build());
            });
        }

        @JavascriptInterface
        public void sendNow() { BackupWorker.sendNow(MainActivity.this); }

        @JavascriptInterface
        public void share(final String title, final String text) {
            runOnUiThread(() -> {
                Intent i = new Intent(Intent.ACTION_SEND);
                i.setType("text/plain");
                i.putExtra(Intent.EXTRA_SUBJECT, title);
                i.putExtra(Intent.EXTRA_TEXT, text);
                startActivity(Intent.createChooser(i, title));
            });
        }
    }
}
