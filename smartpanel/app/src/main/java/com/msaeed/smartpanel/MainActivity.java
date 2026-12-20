package com.msaeed.smartpanel;

import android.app.Activity;
import android.app.DownloadManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.print.PrintAttributes;
import android.print.PrintManager;
import android.provider.MediaStore;
import android.util.Base64;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Two WebViews:
 *  - ui:  the app's own screens (assets/app.html)
 *  - eng: hidden engine logged in to smart-radius.com; data is read from it with JS,
 *         and it is shown full-screen when the user opens a page "in the panel".
 */
public class MainActivity extends Activity {

    static final String TAG = "SmartApp";
    static final String VERSION_URL = "https://github.com/sm0902556-sketch/msaeed-shop/releases/download/smartpanel/smartpanel-version.json";
    static final String APK_URL = "https://github.com/sm0902556-sketch/msaeed-shop/releases/download/smartpanel/SmartPanel.apk";
    static final String DESKTOP_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";
    static final String PRINT_HOOK = "(function(){if(!window.__msp){window.__msp=1;window.print=function(){try{AndroidPrint.print();}catch(e){}};}})();";
    static final int REQ_FILE = 11;

    WebView ui, eng, popup, printKeep;
    LinearLayout engBox, popupBox;
    TextView engTitle;
    SharedPreferences prefs;
    final Handler h = new Handler(Looper.getMainLooper());
    String pendingLoad;
    boolean panelShown;
    ValueCallback<Uri[]> fileCb;
    Intent startIntent;

    int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density + 0.5f); }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("sp", MODE_PRIVATE);
        startIntent = getIntent();
        getWindow().setStatusBarColor(Color.parseColor("#0A0A0B"));
        getWindow().setNavigationBarColor(Color.parseColor("#0A0A0B"));

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#0A0A0B"));

        // ---- engine (bottom layer) ----
        engBox = new LinearLayout(this);
        engBox.setOrientation(LinearLayout.VERTICAL);
        engBox.setBackgroundColor(Color.WHITE);
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(Color.parseColor("#0A0A0B"));
        bar.setPadding(dp(4), dp(2), dp(8), dp(2));
        Button back = flatBtn("✕ رجوع للتطبيق");
        back.setOnClickListener(v -> hidePanel());
        Button prn = flatBtn("🖨 طباعة");
        prn.setOnClickListener(v -> doPrint(eng));
        engTitle = new TextView(this);
        engTitle.setTextColor(Color.parseColor("#94A3B8"));
        engTitle.setTextSize(12);
        engTitle.setSingleLine(true);
        bar.addView(back);
        bar.addView(prn);
        bar.addView(engTitle, new LinearLayout.LayoutParams(0, -2, 1f));
        bar.setVisibility(View.GONE);
        bar.setTag("bar");
        engBox.addView(bar, new LinearLayout.LayoutParams(-1, dp(48)));
        eng = new WebView(this);
        setupEngine(eng);
        engBox.addView(eng, new LinearLayout.LayoutParams(-1, 0, 1f));
        root.addView(engBox, new FrameLayout.LayoutParams(-1, -1));

        // ---- popup windows opened by the panel (print pages etc.) ----
        popupBox = new LinearLayout(this);
        popupBox.setOrientation(LinearLayout.VERTICAL);
        popupBox.setBackgroundColor(Color.WHITE);
        popupBox.setVisibility(View.GONE);

        // ---- ui (top layer) ----
        ui = new WebView(this);
        WebSettings s = ui.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setTextZoom(100);
        ui.setBackgroundColor(Color.parseColor("#0A0A0B"));
        ui.addJavascriptInterface(new NativeBridge(), "Native");
        ui.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                openExternal(r.getUrl().toString());
                return true;
            }
        });
        root.addView(ui, new FrameLayout.LayoutParams(-1, -1));
        root.addView(popupBox, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);

        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(eng, true);

        if (startIntent != null && startIntent.getBooleanExtra("demo", false)) prefs.edit().putBoolean("demo", true).apply();
        ui.loadUrl("file:///android_asset/app.html");
        checkUpdate(false);
    }

    Button flatBtn(String t) {
        Button b = new Button(this);
        b.setText(t);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setBackgroundColor(Color.TRANSPARENT);
        return b;
    }

    void setupEngine(WebView w) {
        WebSettings s = w.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setUserAgentString(DESKTOP_UA);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        s.setSupportMultipleWindows(true);
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        s.setAllowFileAccess(true); // only for the bundled demo pages
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        s.setTextZoom(100);
        w.addJavascriptInterface(new EngBridge(), "Eng");
        w.addJavascriptInterface(new PrintBridge(w), "AndroidPrint");
        w.addJavascriptInterface(new DlBridge(), "AndroidDl");
        w.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                String sc = u.getScheme();
                if ("http".equals(sc) || "https".equals(sc) || "file".equals(sc) || "about".equals(sc) || "blob".equals(sc) || "data".equals(sc)) {
                    String host = u.getHost();
                    if (host == null || host.endsWith("smart-radius.com") || "file".equals(sc)) return false;
                    if (v == popup) return false;
                }
                openExternal(u.toString());
                return true;
            }

            @Override public void onPageFinished(WebView v, String url) {
                v.evaluateJavascript(PRINT_HOOK, null);
                CookieManager.getInstance().flush();
                if (v == eng) {
                    engTitle.setText(url);
                    if (pendingLoad != null) {
                        final String id = pendingLoad;
                        pendingLoad = null;
                        toUi("App.cb(" + JSONObject.quote(id) + "," + JSONObject.quote(url) + ")");
                    }
                }
            }

            @Override public void onReceivedError(WebView v, WebResourceRequest r, android.webkit.WebResourceError e) {
                if (v == eng && r.isForMainFrame() && pendingLoad != null) {
                    final String id = pendingLoad;
                    pendingLoad = null;
                    toUi("App.cb(" + JSONObject.quote(id) + ",'ERR')");
                }
            }
        });
        w.setWebChromeClient(new WebChromeClient() {
            @Override public void onProgressChanged(WebView v, int p) { v.evaluateJavascript(PRINT_HOOK, null); }

            @Override public boolean onCreateWindow(WebView v, boolean dialog, boolean gesture, Message msg) {
                openPopup();
                ((WebView.WebViewTransport) msg.obj).setWebView(popup);
                msg.sendToTarget();
                return true;
            }

            @Override public void onCloseWindow(WebView w2) { if (w2 == popup) closePopup(); }

            @Override public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (fileCb != null) fileCb.onReceiveValue(null);
                fileCb = cb;
                try {
                    Intent i = p.createIntent();
                    i.setType("*/*");
                    startActivityForResult(Intent.createChooser(i, "اختار ملف"), REQ_FILE);
                } catch (Exception e) {
                    fileCb = null;
                    return false;
                }
                return true;
            }
        });
        w.setDownloadListener((url, ua, cd, mime, len) -> download(w, url, cd, mime));
    }

    void toUi(String js) { h.post(() -> ui.evaluateJavascript(js, null)); }

    // ================= bridges =================
    class EngBridge {
        @JavascriptInterface public void done(String id, String data) {
            toUi("App.cb(" + JSONObject.quote(id) + "," + JSONObject.quote(data == null ? "null" : data) + ")");
        }
        @JavascriptInterface public void log(String s) { Log.i(TAG, "ENG " + s); }
    }

    class NativeBridge {
        @JavascriptInterface public void load(String id, String url) {
            h.post(() -> { pendingLoad = id; eng.loadUrl(url); });
        }
        @JavascriptInterface public void expect(String id) { h.post(() -> pendingLoad = id); }
        @JavascriptInterface public void run(String id, String js) {
            h.post(() -> eng.evaluateJavascript(js, null));
        }
        @JavascriptInterface public void printHtml(String html, String name) {
            h.post(() -> {
                final WebView pw = new WebView(MainActivity.this);
                pw.getSettings().setJavaScriptEnabled(false);
                pw.setWebViewClient(new WebViewClient() {
                    @Override public void onPageFinished(WebView v, String url) {
                        try {
                            PrintManager pm = (PrintManager) getSystemService(Context.PRINT_SERVICE);
                            String jn = (name == null || name.isEmpty() ? "كروت" : name) + "-" + System.currentTimeMillis();
                            pm.print(jn, v.createPrintDocumentAdapter(jn), new PrintAttributes.Builder().setMediaSize(PrintAttributes.MediaSize.ISO_A4).build());
                        } catch (Exception e) { Toast.makeText(MainActivity.this, "الطباعة مش متاحة", Toast.LENGTH_SHORT).show(); }
                    }
                });
                printKeep = pw;
                pw.loadDataWithBaseURL("file:///android_asset/", html, "text/html", "UTF-8", null);
            });
        }
        @JavascriptInterface public void showPanel(String url) {
            h.post(() -> {
                panelShown = true;
                engBox.findViewWithTag("bar").setVisibility(View.VISIBLE);
                eng.getSettings().setUserAgentString(prefs.getBoolean("panelMobile", true) ? null : DESKTOP_UA);
                eng.getSettings().setUseWideViewPort(!prefs.getBoolean("panelMobile", true));
                if (url != null && !url.isEmpty()) eng.loadUrl(url); else eng.reload();
                ui.setVisibility(View.GONE);
            });
        }
        @JavascriptInterface public String pref(String k) { return prefs.getString(k, ""); }
        @JavascriptInterface public void setPref(String k, String v) { prefs.edit().putString(k, v).apply(); }
        @JavascriptInterface public boolean demo() { return prefs.getBoolean("demo", false); }
        @JavascriptInterface public String extra(String k) {
            if (startIntent == null) return "";
            String v = startIntent.getStringExtra(k);
            return v == null ? "" : v;
        }
        @JavascriptInterface public void logout() {
            h.post(() -> {
                prefs.edit().remove("u").remove("p").putBoolean("demo", false).apply();
                CookieManager.getInstance().removeAllCookies(null);
                CookieManager.getInstance().flush();
                eng.clearCache(true);
                eng.loadUrl("about:blank");
            });
        }
        @JavascriptInterface public void dial(String num) { openExternal("tel:" + num); }
        @JavascriptInterface public void whatsapp(String num, String text) {
            String n = num.replaceAll("[^0-9]", "");
            if (n.startsWith("0")) n = "2" + n;
            openExternal("https://wa.me/" + n + (text == null || text.isEmpty() ? "" : "?text=" + Uri.encode(text)));
        }
        @JavascriptInterface public boolean hasApp(String pkg) {
            try { getPackageManager().getPackageInfo(pkg, 0); return true; } catch (Exception e) { return false; }
        }
        @JavascriptInterface public void waSend(String num, String text, String pkg) {
            String n = num.replaceAll("[^0-9]", "");
            if (n.startsWith("0")) n = "2" + n;
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse("https://api.whatsapp.com/send?phone=" + n + "&text=" + Uri.encode(text)));
            if (pkg != null && !pkg.isEmpty()) i.setPackage(pkg);
            final Intent fi = i;
            h.post(() -> {
                try { startActivity(fi); }
                catch (Exception e) { fi.setPackage(null); try { startActivity(fi); } catch (Exception e2) { Toast.makeText(MainActivity.this, "واتساب مش متسطب", Toast.LENGTH_SHORT).show(); } }
            });
        }
        @JavascriptInterface public void share(String text) {
            h.post(() -> {
                Intent i = new Intent(Intent.ACTION_SEND);
                i.setType("text/plain");
                i.putExtra(Intent.EXTRA_TEXT, text);
                startActivity(Intent.createChooser(i, "مشاركة"));
            });
        }
        @JavascriptInterface public void toast(String s) { h.post(() -> Toast.makeText(MainActivity.this, s, Toast.LENGTH_SHORT).show()); }
        @JavascriptInterface public void log(String s) { Log.i(TAG, s); }
        @JavascriptInterface public int version() { return myVersion(); }
        @JavascriptInterface public void checkUpdates() { checkUpdate(true); }
        @JavascriptInterface public void exitApp() { h.post(() -> finish()); }
    }

    void hidePanel() {
        panelShown = false;
        engBox.findViewWithTag("bar").setVisibility(View.GONE);
        eng.getSettings().setUserAgentString(DESKTOP_UA);
        eng.getSettings().setUseWideViewPort(true);
        ui.setVisibility(View.VISIBLE);
        toUi("App.panelClosed&&App.panelClosed()");
    }

    // ================= popups / print / downloads =================
    void openPopup() {
        closePopup();
        popup = new WebView(this);
        setupEngine(popup);
        LinearLayout top = new LinearLayout(this);
        top.setBackgroundColor(Color.parseColor("#0A0A0B"));
        Button c = flatBtn("✕ قفل");
        c.setOnClickListener(v -> closePopup());
        Button p = flatBtn("🖨 طباعة / PDF");
        p.setOnClickListener(v -> doPrint(popup));
        top.addView(c);
        top.addView(p);
        popupBox.removeAllViews();
        popupBox.addView(top, new LinearLayout.LayoutParams(-1, dp(48)));
        popupBox.addView(popup, new LinearLayout.LayoutParams(-1, 0, 1f));
        popupBox.setVisibility(View.VISIBLE);
        h.postDelayed(new Runnable() {
            @Override public void run() {
                if (popup == null) return;
                popup.evaluateJavascript(PRINT_HOOK, null);
                h.postDelayed(this, 400);
            }
        }, 200);
    }

    void closePopup() {
        if (popup != null) {
            WebView p = popup;
            popup = null;
            popupBox.removeAllViews();
            p.destroy();
        }
        popupBox.setVisibility(View.GONE);
    }

    class PrintBridge {
        final WebView w;
        PrintBridge(WebView w) { this.w = w; }
        @JavascriptInterface public void print() { h.post(() -> doPrint(w)); }
    }

    void doPrint(WebView w) {
        if (w == null) return;
        try {
            PrintManager pm = (PrintManager) getSystemService(Context.PRINT_SERVICE);
            String name = "SmartRadius-" + System.currentTimeMillis();
            pm.print(name, w.createPrintDocumentAdapter(name), new PrintAttributes.Builder().setMediaSize(PrintAttributes.MediaSize.ISO_A4).build());
        } catch (Exception e) {
            Toast.makeText(this, "الطباعة مش متاحة", Toast.LENGTH_SHORT).show();
        }
    }

    void download(WebView w, String url, String cd, String mime) {
        String name = URLUtil.guessFileName(url, cd, mime);
        if (url.startsWith("blob:")) {
            w.evaluateJavascript("(function(){var x=new XMLHttpRequest();x.open('GET','" + url + "',true);x.responseType='blob';"
                    + "x.onload=function(){var r=new FileReader();r.onloadend=function(){AndroidDl.save(r.result," + JSONObject.quote(name) + ");};r.readAsDataURL(x.response);};x.send();})();", null);
            return;
        }
        if (url.startsWith("data:")) { saveData(url, name); return; }
        try {
            DownloadManager.Request r = new DownloadManager.Request(Uri.parse(url));
            String ck = CookieManager.getInstance().getCookie(url);
            if (ck != null) r.addRequestHeader("Cookie", ck);
            r.addRequestHeader("User-Agent", w.getSettings().getUserAgentString());
            r.setMimeType(mime);
            r.setTitle(name);
            r.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            r.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name);
            ((DownloadManager) getSystemService(DOWNLOAD_SERVICE)).enqueue(r);
            Toast.makeText(this, "جاري تنزيل " + name, Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            openExternal(url);
        }
    }

    void saveData(String dataUrl, String name) {
        try {
            int comma = dataUrl.indexOf(',');
            String head = dataUrl.substring(5, comma);
            String mime = head.split(";")[0];
            if (mime.isEmpty()) mime = "application/octet-stream";
            byte[] data = head.contains("base64") ? Base64.decode(dataUrl.substring(comma + 1), Base64.DEFAULT)
                    : Uri.decode(dataUrl.substring(comma + 1)).getBytes("UTF-8");
            if (name == null || name.isEmpty() || name.equals("downloadfile.bin")) name = "smart-" + System.currentTimeMillis();
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Downloads.DISPLAY_NAME, name);
                cv.put(MediaStore.Downloads.MIME_TYPE, mime);
                Uri out = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                try (OutputStream os = getContentResolver().openOutputStream(out)) { os.write(data); }
            } else {
                File f = new File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), name);
                try (FileOutputStream os = new FileOutputStream(f)) { os.write(data); }
            }
            final String fn = name;
            h.post(() -> Toast.makeText(this, "اتحفظ في التنزيلات: " + fn, Toast.LENGTH_LONG).show());
        } catch (Exception e) {
            h.post(() -> Toast.makeText(this, "فشل حفظ الملف", Toast.LENGTH_SHORT).show());
        }
    }

    class DlBridge {
        @JavascriptInterface public void save(String d, String n) { saveData(d, n); }
    }

    // ================= misc =================
    void openExternal(String url) {
        try {
            Intent i;
            if (url.startsWith("intent:")) {
                i = Intent.parseUri(url, Intent.URI_INTENT_SCHEME);
                i.addCategory(Intent.CATEGORY_BROWSABLE);
                i.setComponent(null);
                i.setSelector(null);
            } else i = new Intent(url.startsWith("tel:") ? Intent.ACTION_DIAL : Intent.ACTION_VIEW, Uri.parse(url));
            startActivity(i);
        } catch (Exception e) {
            h.post(() -> Toast.makeText(this, "مفيش برنامج يفتح ده", Toast.LENGTH_SHORT).show());
        }
    }

    int myVersion() {
        try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionCode; } catch (Exception e) { return 0; }
    }

    void checkUpdate(boolean manual) {
        new Thread(() -> {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(VERSION_URL).openConnection();
                c.setConnectTimeout(8000);
                c.setReadTimeout(8000);
                StringBuilder sb = new StringBuilder();
                try (BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"))) {
                    String line;
                    while ((line = r.readLine()) != null) sb.append(line);
                }
                JSONObject j = new JSONObject(sb.toString());
                int code = j.optInt("code");
                h.post(() -> {
                    if (isFinishing()) return;
                    if (code > myVersion()) {
                        new android.app.AlertDialog.Builder(this).setTitle("فيه تحديث جديد " + j.optString("name"))
                                .setMessage(j.optString("notes"))
                                .setPositiveButton("تنزيل التحديث", (d, i) -> openExternal(APK_URL))
                                .setNegativeButton("بعدين", null).show();
                    } else if (manual) Toast.makeText(this, "إنت على آخر نسخة", Toast.LENGTH_SHORT).show();
                });
            } catch (Exception e) {
                if (manual) h.post(() -> Toast.makeText(this, "مقدرتش أوصل لسيرفر التحديثات", Toast.LENGTH_SHORT).show());
            }
        }).start();
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_FILE && fileCb != null) {
            fileCb.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(res, data));
            fileCb = null;
        }
    }

    @Override
    public void onBackPressed() {
        if (popup != null) { if (popup.canGoBack()) popup.goBack(); else closePopup(); return; }
        if (panelShown) { if (eng.canGoBack()) eng.goBack(); else hidePanel(); return; }
        ui.evaluateJavascript("App.back()", v -> { if (!"true".equals(v)) finish(); });
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (ui != null) toUi("App.resumed&&App.resumed()");
    }

    @Override
    protected void onPause() {
        super.onPause();
        CookieManager.getInstance().flush();
    }
}
