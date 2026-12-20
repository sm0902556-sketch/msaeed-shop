package com.msaeed.smartpanel;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.content.ActivityNotFoundException;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.print.PrintAttributes;
import android.print.PrintDocumentAdapter;
import android.print.PrintManager;
import android.provider.MediaStore;
import android.util.Base64;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.FileProvider;
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

public class MainActivity extends Activity {

    static final String HOME = "https://smart-radius.com/smart_a/chart/home";
    static final String VERSION_URL = "https://github.com/sm0902556-sketch/msaeed-shop/releases/download/smartpanel/smartpanel-version.json";
    static final String APK_URL = "https://github.com/sm0902556-sketch/msaeed-shop/releases/download/smartpanel/SmartPanel.apk";
    static final String DESKTOP_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";
    static final String PRINT_HOOK = "(function(){if(!window.__msp){window.__msp=1;window.print=function(){try{AndroidPrint.print();}catch(e){}};}})();";
    static final int REQ_FILE = 11;

    FrameLayout root, popupLayer, errorView;
    SwipeRefreshLayout swipe;
    WebView web, popup;
    ProgressBar bar;
    ValueCallback<Uri[]> fileCb;
    SharedPreferences prefs;
    String mobileUa, lastFailedUrl;
    long lastBack;
    final Handler ui = new Handler(Looper.getMainLooper());

    int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density + 0.5f); }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("sp", MODE_PRIVATE);
        getWindow().setStatusBarColor(Color.parseColor("#262A36"));

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#262A36"));

        swipe = new SwipeRefreshLayout(this);
        web = new WebView(this);
        setupWeb(web);
        mobileUa = web.getSettings().getUserAgentString().replace("; wv", "");
        applyUa(web);
        swipe.addView(web, new ViewGroup.LayoutParams(-1, -1));
        swipe.setColorSchemeColors(Color.parseColor("#8B5CF6"));
        swipe.setOnChildScrollUpCallback((p, c) -> !prefs.getBoolean("pull", true) || web.getScrollY() > 0);
        swipe.setOnRefreshListener(() -> web.reload());
        root.addView(swipe, new FrameLayout.LayoutParams(-1, -1));

        bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        root.addView(bar, new FrameLayout.LayoutParams(-1, dp(3), Gravity.TOP));

        buildErrorView();
        popupLayer = new FrameLayout(this);
        popupLayer.setVisibility(View.GONE);
        root.addView(popupLayer, new FrameLayout.LayoutParams(-1, -1));

        TextView fab = new TextView(this);
        fab.setText("☰");
        fab.setTextSize(20);
        fab.setTextColor(Color.WHITE);
        fab.setGravity(Gravity.CENTER);
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(Color.parseColor("#CC8B5CF6"));
        fab.setBackground(g);
        fab.setElevation(dp(6));
        fab.setOnClickListener(v -> showMenu());
        FrameLayout.LayoutParams fl = new FrameLayout.LayoutParams(dp(46), dp(46), Gravity.BOTTOM | Gravity.LEFT);
        fl.setMargins(dp(14), 0, 0, dp(18));
        root.addView(fab, fl);

        setContentView(root);

        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(web, true);

        if (b != null) web.restoreState(b);
        else web.loadUrl(HOME);
        checkUpdate(false);
    }

    void applyUa(WebView w) {
        boolean desk = prefs.getBoolean("desktop", false);
        WebSettings s = w.getSettings();
        s.setUserAgentString(desk ? DESKTOP_UA : mobileUa);
        s.setUseWideViewPort(desk);
        s.setLoadWithOverviewMode(desk);
    }

    void setupWeb(WebView w) {
        WebSettings s = w.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        s.setSupportZoom(true);
        s.setSupportMultipleWindows(true);
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        s.setTextZoom(100);
        s.setAllowFileAccess(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        w.setBackgroundColor(Color.parseColor("#262A36"));
        w.addJavascriptInterface(new PrintBridge(w), "AndroidPrint");
        w.addJavascriptInterface(new DlBridge(), "AndroidDl");
        w.setWebViewClient(new Client(w));
        w.setWebChromeClient(new Chrome(w));
        w.setDownloadListener((url, ua, cd, mime, len) -> download(w, url, cd, mime));
    }

    boolean isPanel(Uri u) {
        String h = u.getHost();
        return h != null && (h.equals("smart-radius.com") || h.endsWith(".smart-radius.com"));
    }

    void openExternal(String url) {
        try {
            Intent i;
            if (url.startsWith("intent:")) {
                i = Intent.parseUri(url, Intent.URI_INTENT_SCHEME);
                i.addCategory(Intent.CATEGORY_BROWSABLE);
                i.setComponent(null);
                i.setSelector(null);
            } else {
                i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            }
            startActivity(i);
        } catch (Exception e) {
            toast("مفيش برنامج يفتح الرابط ده");
        }
    }

    class Client extends WebViewClient {
        final WebView owner;
        Client(WebView w) { owner = w; }

        @Override
        public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
            Uri u = r.getUrl();
            String sc = u.getScheme();
            if (("http".equals(sc) || "https".equals(sc)) && (isPanel(u) || owner == popup)) return false;
            if ("about".equals(sc) || "blob".equals(sc) || "data".equals(sc) || "javascript".equals(sc)) return false;
            openExternal(u.toString());
            return true;
        }

        @Override
        public void onPageFinished(WebView v, String url) {
            v.evaluateJavascript(PRINT_HOOK, null);
            if (v == web) swipe.setRefreshing(false);
            CookieManager.getInstance().flush();
        }

        @Override
        public void onReceivedError(WebView v, WebResourceRequest r, WebResourceError e) {
            if (r.isForMainFrame() && v == web) {
                lastFailedUrl = r.getUrl().toString();
                swipe.setRefreshing(false);
                errorView.setVisibility(View.VISIBLE);
            }
        }
    }

    class Chrome extends WebChromeClient {
        final WebView owner;
        Chrome(WebView w) { owner = w; }

        @Override
        public void onProgressChanged(WebView v, int p) {
            if (v == web) {
                bar.setProgress(p);
                bar.setVisibility(p >= 100 ? View.GONE : View.VISIBLE);
            }
            v.evaluateJavascript(PRINT_HOOK, null);
        }

        @Override
        public boolean onCreateWindow(WebView v, boolean dialog, boolean gesture, Message msg) {
            openPopup();
            ((WebView.WebViewTransport) msg.obj).setWebView(popup);
            msg.sendToTarget();
            return true;
        }

        @Override
        public void onCloseWindow(WebView w) {
            if (w == popup) closePopup();
        }

        @Override
        public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
            if (fileCb != null) fileCb.onReceiveValue(null);
            fileCb = cb;
            try {
                Intent i = p.createIntent();
                i.setType("*/*");
                startActivityForResult(Intent.createChooser(i, "اختار ملف"), REQ_FILE);
            } catch (ActivityNotFoundException e) {
                fileCb = null;
                toast("مفيش برنامج لاختيار الملفات");
                return false;
            }
            return true;
        }
    }

    void openPopup() {
        closePopup();
        popup = new WebView(this);
        setupWeb(popup);
        applyUa(popup);
        CookieManager.getInstance().setAcceptThirdPartyCookies(popup, true);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(Color.WHITE);
        LinearLayout top = new LinearLayout(this);
        top.setBackgroundColor(Color.parseColor("#262A36"));
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(dp(6), dp(4), dp(6), dp(4));
        Button close = smallBtn("✕ قفل");
        close.setOnClickListener(v -> closePopup());
        Button print = smallBtn("🖨 طباعة / PDF");
        print.setOnClickListener(v -> doPrint(popup));
        top.addView(close);
        top.addView(print);
        box.addView(top, new LinearLayout.LayoutParams(-1, -2));
        box.addView(popup, new LinearLayout.LayoutParams(-1, 0, 1f));
        popupLayer.removeAllViews();
        popupLayer.addView(box, new FrameLayout.LayoutParams(-1, -1));
        popupLayer.setVisibility(View.VISIBLE);
        // document.write popups don't fire page events, so keep re-hooking print
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                if (popup == null) return;
                popup.evaluateJavascript(PRINT_HOOK, null);
                ui.postDelayed(this, 400);
            }
        }, 200);
    }

    Button smallBtn(String t) {
        Button b = new Button(this);
        b.setText(t);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setBackgroundColor(Color.TRANSPARENT);
        return b;
    }

    void closePopup() {
        if (popup != null) {
            WebView p = popup;
            popup = null;
            popupLayer.removeAllViews();
            p.destroy();
        }
        popupLayer.setVisibility(View.GONE);
    }

    class PrintBridge {
        final WebView w;
        PrintBridge(WebView w) { this.w = w; }
        @JavascriptInterface public void print() { ui.post(() -> doPrint(w)); }
    }

    void doPrint(WebView w) {
        if (w == null) return;
        try {
            PrintManager pm = (PrintManager) getSystemService(Context.PRINT_SERVICE);
            String name = "SmartRadius-" + System.currentTimeMillis();
            PrintDocumentAdapter ad = w.createPrintDocumentAdapter(name);
            pm.print(name, ad, new PrintAttributes.Builder().setMediaSize(PrintAttributes.MediaSize.ISO_A4).build());
        } catch (Exception e) {
            toast("الطباعة مش متاحة: " + e.getMessage());
        }
    }

    // ---------- downloads ----------
    void download(WebView w, String url, String cd, String mime) {
        String name = URLUtil.guessFileName(url, cd, mime);
        if (url.startsWith("blob:")) {
            String js = "(function(){var x=new XMLHttpRequest();x.open('GET','" + url + "',true);x.responseType='blob';"
                    + "x.onload=function(){var r=new FileReader();r.onloadend=function(){AndroidDl.save(r.result," + JSONObject.quote(name) + ");};r.readAsDataURL(x.response);};x.send();})();";
            w.evaluateJavascript(js, null);
            return;
        }
        if (url.startsWith("data:")) {
            new DlBridge().save(url, name);
            return;
        }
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
            toast("جاري تنزيل " + name);
        } catch (Exception e) {
            openExternal(url);
        }
    }

    class DlBridge {
        @JavascriptInterface
        public void save(String dataUrl, String name) {
            try {
                int comma = dataUrl.indexOf(',');
                String head = dataUrl.substring(5, comma);
                String mime = head.split(";")[0];
                if (mime.isEmpty()) mime = "application/octet-stream";
                byte[] data = head.contains("base64") ? Base64.decode(dataUrl.substring(comma + 1), Base64.DEFAULT)
                        : Uri.decode(dataUrl.substring(comma + 1)).getBytes("UTF-8");
                if (name == null || name.isEmpty() || name.equals("downloadfile.bin")) name = "smart-" + System.currentTimeMillis();
                Uri out;
                if (Build.VERSION.SDK_INT >= 29) {
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.Downloads.DISPLAY_NAME, name);
                    cv.put(MediaStore.Downloads.MIME_TYPE, mime);
                    out = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                    try (OutputStream os = getContentResolver().openOutputStream(out)) { os.write(data); }
                } else {
                    File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                    File f = new File(dir, name);
                    try (FileOutputStream os = new FileOutputStream(f)) { os.write(data); }
                    out = FileProvider.getUriForFile(MainActivity.this, "com.msaeed.smartpanel.files", f);
                }
                final Uri fu = out;
                final String fm = mime, fn = name;
                ui.post(() -> {
                    toast("اتحفظ في التنزيلات: " + fn);
                    try {
                        Intent i = new Intent(Intent.ACTION_VIEW);
                        i.setDataAndType(fu, fm);
                        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        startActivity(i);
                    } catch (Exception ignored) { }
                });
            } catch (Exception e) {
                ui.post(() -> toast("فشل حفظ الملف"));
            }
        }
    }

    // ---------- error view ----------
    void buildErrorView() {
        errorView = new FrameLayout(this);
        errorView.setBackgroundColor(Color.parseColor("#262A36"));
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setGravity(Gravity.CENTER);
        TextView t = new TextView(this);
        t.setText("مفيش اتصال باللوحة\nاتأكد من النت وجرب تاني");
        t.setTextColor(Color.WHITE);
        t.setTextSize(18);
        t.setGravity(Gravity.CENTER);
        Button b = new Button(this);
        b.setText("إعادة المحاولة");
        b.setOnClickListener(v -> {
            errorView.setVisibility(View.GONE);
            if (lastFailedUrl != null) web.loadUrl(lastFailedUrl); else web.reload();
        });
        l.addView(t);
        l.addView(b);
        errorView.addView(l, new FrameLayout.LayoutParams(-1, -1));
        errorView.setVisibility(View.GONE);
        root.addView(errorView, new FrameLayout.LayoutParams(-1, -1));
    }

    // ---------- menu ----------
    void showMenu() {
        boolean desk = prefs.getBoolean("desktop", false);
        boolean pull = prefs.getBoolean("pull", true);
        String[] items = {
                "🏠 الصفحة الرئيسية",
                "🔄 تحديث الصفحة",
                "◀ رجوع",
                "🖨 طباعة الصفحة / حفظ PDF",
                desk ? "📱 رجوع لوضع الموبايل" : "🖥 وضع الكمبيوتر (اللوحة كاملة)",
                pull ? "⛔ إيقاف السحب للتحديث" : "✅ تشغيل السحب للتحديث",
                "🚪 تسجيل خروج من التطبيق",
                "⬆ البحث عن تحديث للبرنامج",
                "ℹ عن البرنامج"
        };
        new AlertDialog.Builder(this).setTitle("لوحة سمارت").setItems(items, (d, i) -> {
            switch (i) {
                case 0: web.loadUrl(HOME); break;
                case 1: web.reload(); break;
                case 2: if (web.canGoBack()) web.goBack(); break;
                case 3: doPrint(web); break;
                case 4:
                    prefs.edit().putBoolean("desktop", !desk).apply();
                    applyUa(web);
                    web.reload();
                    break;
                case 5: prefs.edit().putBoolean("pull", !pull).apply(); break;
                case 6:
                    new AlertDialog.Builder(this).setMessage("هتحتاج تكتب اليوزر والباسورد تاني. متأكد؟")
                            .setPositiveButton("أيوه", (x, y) -> {
                                CookieManager.getInstance().removeAllCookies(v -> {
                                    CookieManager.getInstance().flush();
                                    web.clearCache(true);
                                    web.loadUrl(HOME);
                                });
                            }).setNegativeButton("لأ", null).show();
                    break;
                case 7: checkUpdate(true); break;
                case 8: about(); break;
            }
        }).show();
    }

    int myVersion() {
        try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionCode; } catch (Exception e) { return 0; }
    }

    void about() {
        new AlertDialog.Builder(this).setTitle("لوحة سمارت")
                .setMessage("تطبيق لإدارة لوحة Smart Radius من الموبايل\n\nالمبرمج محمد سعيد\nواتساب: 01123840671\n\nالإصدار " + myVersion())
                .setPositiveButton("واتساب", (d, i) -> openExternal("https://wa.me/201123840671"))
                .setNegativeButton("تمام", null).show();
    }

    void checkUpdate(boolean manual) {
        new Thread(() -> {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(VERSION_URL).openConnection();
                c.setConnectTimeout(8000);
                c.setReadTimeout(8000);
                c.setInstanceFollowRedirects(true);
                StringBuilder sb = new StringBuilder();
                try (BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"))) {
                    String line;
                    while ((line = r.readLine()) != null) sb.append(line);
                }
                JSONObject j = new JSONObject(sb.toString());
                int code = j.optInt("code");
                String notes = j.optString("notes");
                ui.post(() -> {
                    if (isFinishing()) return;
                    if (code > myVersion()) {
                        new AlertDialog.Builder(this).setTitle("فيه تحديث جديد " + j.optString("name"))
                                .setMessage(notes)
                                .setPositiveButton("تنزيل التحديث", (d, i) -> openExternal(APK_URL))
                                .setNegativeButton("بعدين", null).show();
                    } else if (manual) toast("إنت على آخر نسخة");
                });
            } catch (Exception e) {
                if (manual) ui.post(() -> toast("مقدرتش أوصل لسيرفر التحديثات"));
            }
        }).start();
    }

    void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }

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
        if (popup != null) {
            if (popup.canGoBack()) popup.goBack(); else closePopup();
            return;
        }
        if (errorView.getVisibility() == View.VISIBLE) errorView.setVisibility(View.GONE);
        if (web.canGoBack()) { web.goBack(); return; }
        if (System.currentTimeMillis() - lastBack < 2000) { super.onBackPressed(); return; }
        lastBack = System.currentTimeMillis();
        toast("دوس رجوع تاني للخروج");
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        web.saveState(out);
    }

    @Override
    protected void onPause() {
        super.onPause();
        CookieManager.getInstance().flush();
    }
}
