package com.msaeed.ghost;

// فحص عميل معلق - المبرمج محمد سعيد - 01123840671
// نفس منطق نسخة الكمبيوتر: اكتشاف الأكسسات، فحص المعلّقين، الفصل، تركيب السكريبت.

import android.content.Context;
import android.content.SharedPreferences;
import com.jcraft.jsch.ChannelExec;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.Session;
import com.jcraft.jsch.UIKeyboardInteractive;
import com.jcraft.jsch.UserInfo;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

public class Engine {
    static final int MIN_INACTIVE = 15000, MIN_CONNECTED = 20;
    static final String[] DEF_RANGES = {"15", "16", "17", "18", "20", "30", "35", "40", "50", "60", "70", "80", "90", "100"};
    static final Pattern RANGE = Pattern.compile("^\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}$");
    static final Pattern MAC = Pattern.compile("^[0-9a-f]{2}(:[0-9a-f]{2}){5}$");
    static final Pattern IFACE = Pattern.compile("^[\\w.-]{1,20}$");
    static final Pattern IP = Pattern.compile("^\\d{1,3}(\\.\\d{1,3}){3}$");

    private final Context ctx;
    private final SharedPreferences prefs;
    private JSONObject cfg;
    private final AtomicBoolean busy = new AtomicBoolean(false);
    private volatile String pText = "";
    private final AtomicInteger pDone = new AtomicInteger(), pTotal = new AtomicInteger();

    static {
        JSch.setConfig("StrictHostKeyChecking", "no");
        JSch.setConfig("PreferredAuthentications", "password,keyboard-interactive");
        try {
            JSch.setConfig("kex", JSch.getConfig("kex") + ",diffie-hellman-group14-sha1,diffie-hellman-group1-sha1");
            JSch.setConfig("server_host_key", JSch.getConfig("server_host_key") + ",ssh-rsa");
        } catch (Exception e) { }
    }

    public Engine(Context c) {
        ctx = c;
        prefs = c.getSharedPreferences("cfg", Context.MODE_PRIVATE);
        try { cfg = new JSONObject(prefs.getString("json", "{}")); } catch (Exception e) { cfg = new JSONObject(); }
        try {
            if (!cfg.has("ranges")) {
                JSONArray a = new JSONArray();
                for (String r : DEF_RANGES) a.put("192.168." + r);
                cfg.put("ranges", a);
            }
            if (!cfg.has("from")) cfg.put("from", 2);
            if (!cfg.has("to")) cfg.put("to", 254);
            if (!cfg.has("user")) cfg.put("user", "root");
            if (!cfg.has("password")) cfg.put("password", "");
            if (!cfg.has("port")) cfg.put("port", 22);
            if (!cfg.has("aps")) cfg.put("aps", new JSONArray());
        } catch (Exception e) { }
    }

    private synchronized void save() { prefs.edit().putString("json", cfg.toString()).apply(); }

    // الباسورد اللي نجح لكل أكسس، عشان مانجربش كل الباسوردات كل مرة
    private final Map<String,String> ipPass = new ConcurrentHashMap<>();
    private final Map<String,String> ipUser = new ConcurrentHashMap<>();   // اسم المستخدم اللي نجح لكل أكسس
    private final Map<String,Integer> ipPort = new ConcurrentHashMap<>();   // بورت SSH اللي الجهاز رد عليه وقت الاستكشاف
    private volatile String[] lastGoodCred = null;   // آخر (يوزر+باسورد) نجح — نجرّبه الأول على باقي الأجهزة (عشان مانبطّأش)
    private final Set<String> reachable = java.util.concurrent.ConcurrentHashMap.newKeySet(); // أكسسات بتتوصل مباشر (ممكن نستخدمها كجسر)
    private final Map<String,String> relayVia = new ConcurrentHashMap<>();                     // أكسس مقطوع -> جسر على نفس الشبكة
    private final Map<String,String> rangeBridge = new ConcurrentHashMap<>();                   // شبكة -> جسر عرفنا إنه شغّال عليها
    private final Set<String> webReach = java.util.concurrent.ConcurrentHashMap.newKeySet();    // أكسسات اتوصلنا لها بالويب (الـ SSH مقفول فيها)
    static final String NULL_SID = "00000000000000000000000000000000";
    private List<String> pickBridges(String target) {
        // كل الجيران اللي بنوصلهم على نفس الشبكة — نجرّبهم واحد ورا التاني لحد ما واحد يعدّينا
        List<String> out = new ArrayList<>();
        String rg = rangeOf(target);
        for (String b : reachable) if (!b.equals(target) && rangeOf(b).equals(rg) && ipPass.get(b) != null) out.add(b);
        // الجسر اللي اتأكد إنه شغّال على الشبكة دي يتجرّب الأول (توفير وقت كبير)
        String good = rangeBridge.get(rg);
        if (good != null && !good.equals(target) && out.remove(good)) out.add(0, good);
        return out;
    }
    // قائمة الباسوردات اللي البرنامج يجربها (الرئيسي + الإضافيين)
    private List<String> passList() {
        List<String> out = new ArrayList<>();
        if (cfg.optBoolean("multi", false)) {
            LinkedHashMap<String,Boolean> m = new LinkedHashMap<>();
            String main = cfg.optString("password", "");
            if (!main.isEmpty()) m.put(main, true);
            JSONArray ex = cfg.optJSONArray("passwords");
            if (ex != null) for (int i = 0; i < ex.length(); i++) {
                String v = ex.optString(i, "");
                if (!v.isEmpty()) m.put(v, true);
            }
            out.addAll(m.keySet());
        }
        out.add("");   // الفاضي بيتجرّب دايماً (وهو الوحيد لو البحث بأكتر من باسورد مقفول)
        return out;
    }
    // قائمة المحاولات: اليوزر الرئيسي مع كل الباسوردات + أي أزواج (يوزر+باسورد) إضافية. كل عنصر = {user, pass}
    private List<String[]> credList() {
        List<String[]> out = new ArrayList<>();
        String mainUser = cfg.optString("user", "root").trim();
        if (mainUser.isEmpty()) mainUser = "root";
        for (String pw : passList()) out.add(new String[]{ mainUser, pw });
        JSONArray cr = cfg.optJSONArray("creds");
        if (cr != null) for (int i = 0; i < cr.length(); i++) {
            JSONObject c = cr.optJSONObject(i); if (c == null) continue;
            String u = c.optString("u", "").trim();
            if (!u.isEmpty()) out.add(new String[]{ u, c.optString("p", "") });
        }
        return out;
    }

    static String err(String m) {
        try { return new JSONObject().put("error", m).toString(); } catch (Exception e) { return "{\"error\":\"error\"}"; }
    }

    // ---------------- router ----------------
    public String handle(String path, String body) throws Exception {
        JSONObject b = (body == null || body.isEmpty()) ? new JSONObject() : new JSONObject(body);
        List<String> ranges = new ArrayList<>();
        JSONArray ra = b.optJSONArray("ranges");
        if (ra != null) { for (int i = 0; i < ra.length(); i++) if (RANGE.matcher(ra.optString(i)).matches()) ranges.add(ra.optString(i)); }
        else ranges = cfgRanges();

        switch (path) {
            case "pin": return "{\"ok\":true}";
            case "progress": {
                JSONObject p = new JSONObject();
                p.put("busy", busy.get()); p.put("text", pText); p.put("done", pDone.get()); p.put("total", pTotal.get());
                return p.toString();
            }
            case "diag": return diag(b.optString("ip")).toString();
            case "ap_action": {
                String ip = b.optString("ip"), act = b.optString("action");
                if (!IP.matcher(ip).matches()) return err("IP غلط");
                String otype = b.optString("type", "");
                if (("ddwrt".equals(otype) || "realtek".equals(otype)) && "reboot".equals(act)) // أجهزة DD-WRT/Realtek: ريستارت عبر الويب
                    return rebootOther(ip, otype) ? "{\"ok\":true}" : err("فشل الريستارت (" + otype + ")");
                int d = Math.max(1, Math.min(120, b.optInt("delay", 1))); // تأخير بالثواني قبل التنفيذ
                String cmd = null;
                if ("wifi".equals(act) || "reboot".equals(act)) { // بيكمّل حتى لو اتصال الـ SSH اتقفل
                    // الأجهزة اللي بنوصلها بالويب (SSH مقفول): الريستارت بالويب مباشرة
                    if ("reboot".equals(act) && webReach.contains(ip))
                        return webReboot(ip) ? "{\"ok\":true}" : err("فشل الريستارت بالويب");
                    String job = "sleep " + d + "; " + ("reboot".equals(act) ? "reboot" : "wifi");
                    cmd = "if command -v start-stop-daemon >/dev/null 2>&1; then start-stop-daemon -S -b -m -p /tmp/msaeed-act.$$.pid -x /bin/sh -- -c '" + job + "'; "
                        + "else (trap '' HUP INT TERM; " + job + ") >/dev/null 2>&1 </dev/null & fi; echo DONE_OK";
                }
                if (cmd == null) return err("أمر غير معروف");
                Res r = ssh(ip, cmd, null, 30000, true);
                if (r.ok && r.out.contains("DONE_OK")) return "{\"ok\":true}";
                if ("reboot".equals(act) && webReboot(ip)) return "{\"ok\":true}"; // SSH فشل؟ جرّب الريستارت بالويب
                return err(r.err.isEmpty() ? "مارجعش رد" : r.err);
            }
            case "mt_test": {
                try (Ros r = mtOpen()) {
                    List<Map<String, String>> id = r.run("/system/identity/print");
                    return new JSONObject().put("ok", true).put("name", id.isEmpty() ? "" : id.get(0).get("name")).toString();
                } catch (Exception e) { return err(e.getMessage()); }
            }
            case "config": {
                if (b.has("config")) saveConfig(b.getJSONObject("config"));
                JSONObject c = new JSONObject(cfg.toString());
                JSONArray pls = new JSONArray();
                String mainp = c.optString("password", ""); if (!mainp.isEmpty()) pls.put(mainp);
                JSONArray exj = c.optJSONArray("passwords"); if (exj != null) for (int i = 0; i < exj.length(); i++) { String v = exj.optString(i, ""); if (!v.isEmpty()) pls.put(v); }
                boolean has = pls.length() > 0;
                c.put("password", ""); c.put("passwords", pls); c.remove("aps"); c.put("native", true);
                boolean hasMt = !c.optString("mt_pass").isEmpty(); c.put("mt_pass", "");
                JSONObject o = new JSONObject();
                o.put("config", c); o.put("has_password", has); o.put("has_mt_password", hasMt); o.put("ap_count", cfg.optJSONArray("aps").length()); o.put("urls", new JSONArray());
                return o.toString();
            }
        }
        if (!busy.compareAndSet(false, true)) return err("فيه عملية شغالة دلوقتي، استنى لما تخلص");
        try {
            try { KeepAlive.start(ctx); } catch (Throwable ke) {}   // يكمّل في الخلفية لو خرجت — ولو فشل مايعلّقش busy
            switch (path) {
                case "discover": { List<String> f = discover(ranges, false); return new JSONObject().put("found", f.size()).toString(); }
                case "discover_ranges": return discoverRanges().toString();
                case "scan": return scan(ranges, b.optBoolean("fast")).toString();
                case "scan_other": return scanOther(ranges).toString();
                case "kick": return new JSONObject().put("results", kick(b.optJSONArray("items"))).toString();
                case "client_diag": return clientDiag(b.optString("q")).toString();
                case "mt_fix": return new JSONObject().put("error", "البرنامج مبقاش بيمسح حاجة من المايكروتك — قراية بس").toString();
                case "install": return new JSONObject().put("results", install(ranges, b.optBoolean("remove"))).toString();
                case "scan_v6": return new JSONObject().put("results", scanV6(ranges)).toString();
                case "port_scan": return new JSONObject().put("results", portScan(ranges, b.optJSONArray("ports"))).toString();
                case "lock_v6": return new JSONObject().put("results", lockV6(ranges, b.optJSONArray("ips"))).toString();
            }
            return err("not found");
        } finally {
            busy.set(false); pText = ""; pDone.set(0); pTotal.set(0);
            try { KeepAlive.stop(ctx); } catch (Throwable ke) {}
        }
    }

    private void saveConfig(JSONObject n) throws Exception {
        JSONArray r = n.optJSONArray("ranges");
        if (r != null) {
            JSONArray out = new JSONArray();
            for (int i = 0; i < r.length(); i++) { String s = r.optString(i).trim(); if (RANGE.matcher(s).matches()) out.put(s); }
            cfg.put("ranges", out);
        }
        if (n.has("user")) { cfg.put("user", n.optString("user").trim()); ipUser.clear(); }
        if (n.has("creds")) {
            JSONArray cin = n.optJSONArray("creds"), cout = new JSONArray();
            if (cin != null) for (int i = 0; i < cin.length(); i++) {
                JSONObject c = cin.optJSONObject(i); if (c == null) continue;
                String u = c.optString("u", "").trim();
                if (!u.isEmpty()) cout.put(new JSONObject().put("u", u).put("p", c.optString("p", "")));
            }
            cfg.put("creds", cout); ipUser.clear(); ipPass.clear(); lastGoodCred = null;
        }
        if (n.has("multi")) { cfg.put("multi", n.optBoolean("multi")); ipPass.clear(); }
        if (n.has("passwords")) {
            JSONArray pin = n.optJSONArray("passwords");
            JSONArray pout = new JSONArray();
            if (pin != null) for (int i = 0; i < pin.length(); i++) {
                String v = pin.optString(i, "").trim();
                if (!v.isEmpty()) pout.put(v);
            }
            cfg.put("passwords", pout);
            cfg.put("password", pout.length() > 0 ? pout.getString(0) : "");
            ipPass.clear();
        }
        for (String k : new String[]{"from", "to", "port", "mt_port"}) if (n.optInt(k) > 0) cfg.put(k, n.optInt(k));
        if (n.has("ssh_ports")) {
            JSONArray pin = n.optJSONArray("ssh_ports"), pout = new JSONArray();
            if (pin != null) for (int i = 0; i < pin.length(); i++) { int p = pin.optInt(i, 0); if (p > 0 && p < 65536) pout.put(p); }
            cfg.put("ssh_ports", pout); ipPort.clear();
        }
        if (n.has("mt_on")) cfg.put("mt_on", n.optBoolean("mt_on"));
        if (n.has("mt_ip")) cfg.put("mt_ip", n.optString("mt_ip").trim());
        if (n.has("mt_user")) cfg.put("mt_user", n.optString("mt_user").trim());
        if (!n.optString("mt_pass").isEmpty()) cfg.put("mt_pass", n.optString("mt_pass"));
        if (n.optBoolean("mt_clear")) cfg.put("mt_pass", "");
        for (String k : new String[]{"dw_user", "dw_pass", "rt_user", "rt_pass"}) if (n.has(k)) cfg.put(k, n.optString(k));
        if (n.has("other_on")) cfg.put("other_on", n.optBoolean("other_on"));
        save();
    }

    private List<String> cfgRanges() {
        List<String> l = new ArrayList<>();
        JSONArray a = cfg.optJSONArray("ranges");
        for (int i = 0; a != null && i < a.length(); i++) l.add(a.optString(i));
        return l;
    }

    // ---------------- helpers ----------------
    interface Job<T, R> { R run(T t) throws Exception; }

    private <T, R> List<R> pool(List<T> items, int n, Job<T, R> fn) throws Exception {
        ExecutorService ex = Executors.newFixedThreadPool(Math.max(1, Math.min(n, items.size())));
        List<Future<R>> fs = new ArrayList<>();
        for (final T it : items) fs.add(ex.submit(() -> { try { return fn.run(it); } finally { pDone.incrementAndGet(); } }));
        List<R> out = new ArrayList<>();
        for (Future<R> f : fs) { try { out.add(f.get()); } catch (Exception e) { out.add(null); } }
        ex.shutdown();
        ex.awaitTermination(5, TimeUnit.SECONDS);
        return out;
    }

    private void progress(String t, int total) { pText = t; pDone.set(0); pTotal.set(total); KeepAlive.text(ctx, t); }

    static String rangeOf(String ip) { return ip.substring(0, ip.lastIndexOf('.')); }

    static int ipCmp(String a, String b) {
        String[] x = a.split("\\."), y = b.split("\\.");
        for (int i = 0; i < 4; i++) { int d = Integer.parseInt(x[i]) - Integer.parseInt(y[i]); if (d != 0) return d; }
        return 0;
    }

    static String arErr(Throwable e) {
        String m = String.valueOf(e.getMessage());
        if (m.contains("Auth fail") || m.contains("Auth cancel")) return "اسم المستخدم أو الباسورد غلط";
        if (m.contains("cmdtimeout")) return "دخلت على الأكسس بس الأمر ماخلصش في الوقت";
        if (m.contains("socket is not established")) return "بورت 22 مش بيرد";
        if (m.contains("Algorithm negotiation")) return "الـ SSH بتاع الأكسس قديم ومش متوافق (" + m + ")";
        if (m.contains("timeout") || m.contains("timed out")) return "الأكسس مارجّعش رد SSH في الوقت";
        if (m.contains("refused")) return "الـ SSH مقفول على الأكسس";
        if (m.contains("unreachable") || m.contains("No route")) return "مش قادر أوصل للأكسس";
        return m;
    }

    static class Res { String ip, out = "", err = "", raw = ""; boolean ok; long ms; }

    private Res ssh(String ip, String cmd, String stdin, int timeout) {
        return ssh(ip, cmd, stdin, timeout, false);
    }
    // bridge=true: نستخدم الجسر للأجهزة اللي مالهاش جيت‑واي. نفعّله في الأوامر بس مش في الفحص.
    private Res ssh(String ip, String cmd, String stdin, int timeout, boolean bridge) {
        Res r = new Res(); r.ip = ip;
        long t0 = System.currentTimeMillis();
        try { return sshInner(r, ip, cmd, stdin, timeout, bridge); } finally { r.ms = System.currentTimeMillis() - t0; }
    }

    private Res sshInner(Res r, String ip, String cmd, String stdin, int timeout, boolean bridge) {
        // جسر معروف نجح قبل كده (للأوامر بس)
        if (bridge) {
            String via = relayVia.get(ip);
            if (via != null && reachable.contains(via)) {
                Res rr = sshRelay(r, via, ip, cmd, stdin, timeout);
                if (rr.ok) return rr;
                relayVia.remove(ip);
            }
        }
        List<String[]> creds = credList();
        // جرّب اللي نجح قبل كده الأول (لجهاز ده، وإلا آخر واحد نجح عموماً) عشان مانبطّأش
        String gu = ipUser.get(ip), gp = ipPass.get(ip);
        String[] pref = (gu != null && gp != null) ? new String[]{ gu, gp } : lastGoodCred;
        if (pref != null) {
            final String pu = pref[0], pp = pref[1];
            creds.removeIf(c -> c[0].equals(pu) && c[1].equals(pp));
            creds.add(0, new String[]{ pu, pp });
        }
        int tries = 0;
        for (String[] c : creds) {
            tries++;
            Res rr = sshOne(r, ip, cmd, stdin, timeout, c[1], ip, ipPort.getOrDefault(ip, cfg.optInt("port", 22)), c[0]);
            if (rr.ok) { ipPass.put(ip, c[1]); ipUser.put(ip, c[0]); lastGoodCred = new String[]{ c[0], c[1] }; reachable.add(ip); return rr; }
            String raw = String.valueOf(rr.raw);
            boolean authFail = raw.contains("Auth fail") || raw.contains("Auth cancel") || raw.contains("USERAUTH");
            if (!authFail) {
                // الأكسس مش بيرد — مفيش فايدة نجرّب زوج تاني. في الأوامر بس نجرّب جسر على نفس الشبكة
                String low = raw.toLowerCase();
                boolean isTimeout = (raw.contains("not established") || low.contains("timeout") || raw.contains("ETIMEDOUT") || raw.contains("EHOSTUNREACH")) && !low.contains("refused");
                if (bridge && isTimeout) {
                    int relayTO = Math.min(timeout, 3000);
                    int tried2 = 0;
                    for (String b : pickBridges(ip)) {
                        if (tried2++ >= 3) break;
                        Res rb = sshRelay(r, b, ip, cmd, stdin, relayTO);
                        if (rb.ok) { relayVia.put(ip, b); rangeBridge.put(rangeOf(ip), b); return rb; }
                        String rbraw = String.valueOf(rb.raw);
                        if (rbraw.contains("USERAUTH") || rbraw.contains("Auth fail")) return rb;
                    }
                }
                return rr;
            }
            // لوجين غلط — نجرّب الزوج (يوزر+باسورد) اللي بعده
        }
        r.ok = false; r.err = "اسم المستخدم أو الباسورد غلط (جربت " + tries + " محاولة)"; r.raw = "Auth fail";
        return r;
    }

    // اتصال عبر جسر: نفتح نفق من الجسر للأكسس المقطوع (نفس الشبكة فبيوصلوا لبعض)
    private Res sshRelay(Res r, String bridgeIp, String target, String cmd, String stdin, int timeout) {
        Session bs = null;
        try {
            JSch j = new JSch();
            bs = j.getSession(cfg.optString("user", "root"), bridgeIp, cfg.optInt("port", 22));
            String bp = ipPass.get(bridgeIp); if (bp == null) bp = "";
            if (!bp.isEmpty()) bs.setPassword(bp);
            bs.setUserInfo(new UI(bp));
            bs.setTimeout(timeout);
            bs.connect(timeout);
            int port = cfg.optInt("port", 22);
            List<String> pl = passList();
            String g = ipPass.get(target); if (g != null) { pl.remove(g); pl.add(0, g); }
            for (String pw : pl) {
                int lport = bs.setPortForwardingL(0, target, port);
                Res rr = sshOne(r, target, cmd, stdin, timeout, pw, "127.0.0.1", lport);
                try { bs.delPortForwardingL(lport); } catch (Exception e) { }
                if (rr.ok) { ipPass.put(target, pw); return rr; }
                String raw = String.valueOf(rr.raw);
                boolean authFail = raw.contains("Auth fail") || raw.contains("Auth cancel") || raw.contains("USERAUTH");
                if (!authFail) return rr;
            }
            r.ok = false; r.err = "فشل عبر الجسر"; r.raw = "relay"; return r;
        } catch (Throwable e) {
            r.ok = false; r.err = "الجسر: " + arErr(e); r.raw = "relay:" + e; return r;
        } finally {
            try { if (bs != null) bs.disconnect(); } catch (Exception e) { }
        }
    }

    private Res sshOne(Res r, String ip, String cmd, String stdin, int timeout, String pass) {
        return sshOne(r, ip, cmd, stdin, timeout, pass, ip, cfg.optInt("port", 22), null);
    }
    private Res sshOne(Res r, String ip, String cmd, String stdin, int timeout, String pass, String host, int port) {
        return sshOne(r, ip, cmd, stdin, timeout, pass, host, port, null);
    }
    private Res sshOne(Res r, String ip, String cmd, String stdin, int timeout, String pass, String host, int port, String user) {
        Session s = null; ChannelExec ch = null;
        try {
            JSch j = new JSch();
            String un = (user != null && !user.isEmpty()) ? user : cfg.optString("user", "root");
            s = j.getSession(un, host, port);
            if (!pass.isEmpty()) s.setPassword(pass);
            s.setUserInfo(new UI(pass));
            s.setTimeout(timeout);
            s.connect(timeout);
            ch = (ChannelExec) s.openChannel("exec");
            ch.setCommand(cmd);
            InputStream in = ch.getInputStream();
            InputStream er = ch.getErrStream();
            OutputStream os = ch.getOutputStream();
            ch.connect(timeout);
            if (stdin != null) os.write(stdin.getBytes(StandardCharsets.UTF_8));
            os.flush(); os.close();
            ByteArrayOutputStream bo = new ByteArrayOutputStream(), be = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            long dead = System.currentTimeMillis() + timeout;
            while (true) {
                while (in.available() > 0) { int n = in.read(buf); if (n < 0) break; bo.write(buf, 0, n); }
                while (er.available() > 0) { int n = er.read(buf); if (n < 0) break; be.write(buf, 0, n); }
                if (ch.isClosed() && in.available() == 0) break;
                if (System.currentTimeMillis() > dead) throw new Exception("cmdtimeout");
                Thread.sleep(40);
            }
            r.out = bo.toString("UTF-8"); r.err = be.toString("UTF-8"); r.ok = true;
        } catch (Throwable e) {
            r.ok = false; r.err = arErr(e); r.raw = String.valueOf(e);
        } finally {
            try { if (ch != null) ch.disconnect(); } catch (Exception e) { }
            try { if (s != null) s.disconnect(); } catch (Exception e) { }
        }
        return r;
    }

    static class UI implements UserInfo, UIKeyboardInteractive {
        final String p; UI(String p) { this.p = p; }
        public String getPassphrase() { return null; }
        public String getPassword() { return p; }
        public boolean promptPassword(String m) { return true; }
        public boolean promptPassphrase(String m) { return false; }
        public boolean promptYesNo(String m) { return true; }
        public void showMessage(String m) { }
        public String[] promptKeyboardInteractive(String d, String n, String i, String[] prompt, boolean[] echo) {
            String[] a = new String[prompt.length]; Arrays.fill(a, p); return a;
        }
    }

    // ---------------- discover ----------------
    private List<String> ipsOf(List<String> ranges) {
        int a = Math.max(1, cfg.optInt("from", 2)), z = Math.min(254, cfg.optInt("to", 254));
        List<String> out = new ArrayList<>();
        for (String r : ranges) for (int i = a; i <= z; i++) out.add(r + "." + i);
        return out;
    }

    // بورتات SSH اللي نجرّبها في الاستكشاف (افتراضي بورت الإعدادات، وتقدر تضيف غيره)
    private List<Integer> sshPorts() {
        List<Integer> out = new ArrayList<>();
        out.add(cfg.optInt("port", 22));
        JSONArray a = cfg.optJSONArray("ssh_ports");
        if (a != null) for (int i = 0; i < a.length(); i++) { int p = a.optInt(i, 0); if (p > 0 && p < 65536 && !out.contains(p)) out.add(p); }
        return out;
    }
    // يجرّب بورتات SSH ويفتكر لكل جهاز البورت اللي رد عليه — نكتشف وندخل في نفس الوقت
    private List<String> probeSshAll(List<String> ips, final List<Integer> ports, int threads, int timeout) throws Exception {
        List<Integer> res = pool(ips, threads, ip -> {
            for (int p : ports) {
                try (Socket so = new Socket()) { so.connect(new InetSocketAddress(ip, p), timeout); return p; }
                catch (Exception e) {}
            }
            return 0;
        });
        List<String> found = new ArrayList<>();
        for (int i = 0; i < ips.size(); i++) { int p = res.get(i) == null ? 0 : res.get(i); if (p > 0) { found.add(ips.get(i)); ipPort.put(ips.get(i), p); } }
        return found;
    }

    private List<String> probeAll(List<String> ips, int port, int threads, int timeout) throws Exception {
        List<Boolean> res = pool(ips, threads, ip -> {
            try (Socket so = new Socket()) { so.connect(new InetSocketAddress(ip, port), timeout); return true; }
            catch (Exception e) { return false; }
        });
        List<String> found = new ArrayList<>();
        for (int i = 0; i < ips.size(); i++) if (Boolean.TRUE.equals(res.get(i))) found.add(ips.get(i));
        return found;
    }

    // أسرع وأدق: لو المايكروتك شغّال، هات الأكسسات من Neighbors بدل ما تلف على الرينج كله
    private List<String> mtApIps(List<String> ranges) throws Exception {
        progress("بجيب الأكسسات من المايكروتك (Neighbors)", 1);
        Set<String> rs = new HashSet<>(ranges);
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        try (Ros r = mtOpen()) {
            for (Map<String, String> x : r.run("/ip/neighbor/print", "=.proplist=address,platform,identity,version")) {
                String a = x.getOrDefault("address", "").trim();
                if (!IP.matcher(a).matches()) continue;
                String tag = (x.getOrDefault("platform", "") + " " + x.getOrDefault("version", "") + " " + x.getOrDefault("identity", "")).toLowerCase();
                if ((tag.contains("mikrotik") || tag.contains("routeros")) && !(tag.contains("openwrt") || tag.contains("linux"))) continue;
                if (rs.contains(rangeOf(a))) out.add(a);
            }
        }
        pDone.incrementAndGet();
        return new ArrayList<>(out);
    }

    private List<String> discover(List<String> ranges, boolean fast) throws Exception {
        Set<String> rs = new HashSet<>(ranges);
        // الأكسسات من Neighbors (سريعة) — بتتضاف دايماً
        List<String> mt = new ArrayList<>();
        if (cfg.optBoolean("mt_on") && !cfg.optString("mt_ip", "").isEmpty()) {
            try { mt = mtApIps(ranges); } catch (Exception e) { mt = new ArrayList<>(); }
        }
        JSONArray old = cfg.optJSONArray("aps");
        // فحص سريع: Neighbors + اللي اتفكر قبل كده بس
        if (fast && !mt.isEmpty()) {
            java.util.LinkedHashSet<String> merged = new java.util.LinkedHashSet<>(mt);
            for (int i = 0; old != null && i < old.length(); i++) { String ip = old.optString(i); if (rs.contains(rangeOf(ip))) merged.add(ip); }
            return saveFound(ranges, new ArrayList<>(merged));
        }
        // الفحص الشامل: يلف على كل الرينج (لفّتين، التانية للأجهزة الأبطأ) + Neighbors + اللي اتفكر
        final List<String> ips = ipsOf(ranges);
        progress("بيلف على كل الرينج", ips.size());
        // لفّتين بس (مش 3) عشان الوقت — ونكتشف بورت SSH وندخل بيه في نفس الوقت
        List<Integer> ports = sshPorts();
        List<String> found = probeSshAll(ips, ports, 160, 1200);
        Set<String> got = new HashSet<>(found);
        List<String> rest = new ArrayList<>();
        for (String ip : ips) if (!got.contains(ip)) rest.add(ip);
        if (!rest.isEmpty()) {
            progress("بحث تاني للأجهزة الأبطأ (لقيت " + found.size() + ")", rest.size());
            found.addAll(probeSshAll(rest, ports, 160, 2500));
        }
        // كمان: الأجهزة اللي الـ SSH مقفول فيها بس الويب مفتوح — نلاقيها بنفسنا عشان نوصلها بالويب (من غير ما نعتمد على المايكروتك)
        Set<String> gotAll = new HashSet<>(found);
        List<String> noSsh = new ArrayList<>();
        for (String ip : ips) if (!gotAll.contains(ip)) noSsh.add(ip);
        if (!noSsh.isEmpty()) {
            progress("بدوّر على أجهزة الويب (SSH مقفول)", noSsh.size());
            found.addAll(probeAll(noSsh, webPort(), 160, 1200));
        }
        java.util.LinkedHashSet<String> merged = new java.util.LinkedHashSet<>(found);
        merged.addAll(mt);
        for (int i = 0; old != null && i < old.length(); i++) { String ip = old.optString(i); if (rs.contains(rangeOf(ip))) merged.add(ip); }
        return saveFound(ranges, new ArrayList<>(merged));
    }

    private List<String> saveFound(List<String> ranges, List<String> found) throws Exception {
        Collections.sort(found, Engine::ipCmp);
        Set<String> rs = new HashSet<>(ranges);
        List<String> all = new ArrayList<>();
        JSONArray old = cfg.optJSONArray("aps");
        for (int i = 0; old != null && i < old.length(); i++) if (!rs.contains(rangeOf(old.optString(i)))) all.add(old.optString(i));
        all.addAll(found);
        Collections.sort(all, Engine::ipCmp);
        cfg.put("aps", new JSONArray(all));
        save();
        return found;
    }

    // استكشاف الرينجات من المايكروتك (IP > Neighbors) — الأكسسات (OpenWrt) بس
    private JSONObject discoverRanges() throws Exception {
        if (!cfg.optBoolean("mt_on") || cfg.optString("mt_ip", "").isEmpty())
            throw new Exception("شغّل المايكروتك في الإعدادات الأول عشان أجيب الرينجات من Neighbors");
        progress("بجيب الرينجات من المايكروتك (Neighbors)", 1);
        java.util.TreeSet<String> set = new java.util.TreeSet<>((a, b) -> {
            String[] x = a.split("\\."), y = b.split("\\.");
            for (int i = 0; i < 3; i++) { int d = Integer.parseInt(x[i]) - Integer.parseInt(y[i]); if (d != 0) return d; }
            return 0;
        });
        try (Ros r = mtOpen()) {
            for (Map<String, String> x : r.run("/ip/neighbor/print", "=.proplist=address,platform,identity,version")) {
                String a = x.getOrDefault("address", "").trim();
                if (!a.matches("\\d{1,3}(\\.\\d{1,3}){3}")) continue;
                String tag = (x.getOrDefault("platform", "") + " " + x.getOrDefault("version", "") + " " + x.getOrDefault("identity", "")).toLowerCase();
                if ((tag.contains("mikrotik") || tag.contains("routeros")) && !(tag.contains("openwrt") || tag.contains("linux"))) continue;
                String[] pp = a.split("\\.");
                set.add(pp[0] + "." + pp[1] + "." + pp[2]);
            }
        }
        pDone.incrementAndGet();
        JSONArray found = new JSONArray();
        for (String r : set) found.put(r);
        return new JSONObject().put("ranges", found);
    }

    // ---------------- scan ----------------
    static final String SCAN_CMD =
        "echo \"H $(uci -q get system.@system[0].hostname || cat /proc/sys/kernel/hostname)\"\n" +
        "[ -x /usr/sbin/msaeed-ghost ] && echo \"G $(pgrep -f /usr/sbin/msaeed-ghost >/dev/null 2>&1 && echo 1 || echo 0) $(grep -o 'GHOST_VER=[0-9]*' /usr/sbin/msaeed-ghost | cut -d= -f2)\"\n" +
        "echo \"U $(cut -d. -f1 /proc/uptime) $(cut -d' ' -f2 /proc/loadavg) $(awk '/MemAvailable/{a=$2}/MemTotal/{t=$2}END{print a+0,t+0}' /proc/meminfo) $(ubus list 'hostapd.*' 2>/dev/null | wc -l) $(dmesg 2>/dev/null | grep -ciE 'mcu.*(timeout|time ?out)|tx hang|firmware (crash|error)|wdt.*reset|message .* timeout') $(iw dev 2>/dev/null | grep -c 'type AP')\"\n" +
        "for i in $(iw dev 2>/dev/null | awk '$1==\"Interface\"{print $2}'); do\n" +
        "  if [ -e /sys/class/net/$i/brport/port_no ]; then\n" +
        "    echo \"I $i $(basename $(readlink /sys/class/net/$i/brport/bridge)) $(($(cat /sys/class/net/$i/brport/port_no)))\"\n" +
        "  fi\n" +
        "  iw dev $i station dump 2>/dev/null | awk -v i=$i '/^Station/{m=$2;a=\"\";s=\"\"} /inactive time:/{a=$3} /^[ \\t]*signal:/{s=$2} /connected time:/{print \"S\",i,m,a,s,$3}'\n" +
        "done\n" +
        "for b in $(ls /sys/class/net/); do\n" +
        "  [ -r /sys/class/net/$b/brforward ] && hexdump -v -e '16/1 \"%02x \" \"\\n\"' /sys/class/net/$b/brforward 2>/dev/null | awk -v b=$b '$8==\"00\"{print \"F\",b,$1\":\"$2\":\"$3\":\"$4\":\"$5\":\"$6,$13$7}'\n" +
        "done\n" +
        "true\n";

    static class Sta { String iface, mac, signal, ip, host; int inactive, connected; boolean wired, web; }
    static class Iface { String br; int port; }
    static class AP { String ip, host = "", err = ""; boolean ok, installed, running, web; int gver; long up; double load; int memA, memT, hapd, derr, wifi = -1; Map<String, Iface> ifaces = new LinkedHashMap<>(); List<Sta> st = new ArrayList<>(); Map<String, Integer> fdb = new HashMap<>(); }

    static AP parse(Res r) {
        AP ap = new AP(); ap.ip = r.ip; ap.ok = r.ok; ap.err = r.err;
        if (!r.ok) return ap;
        for (String line : r.out.split("\n")) {
            String[] p = line.trim().split("\\s+");
            if (p.length == 0) continue;
            try {
                switch (p[0]) {
                    case "H": ap.host = line.trim().substring(1).trim(); break;
                    case "G": ap.installed = true; ap.running = p.length < 2 || !"0".equals(p[1]); ap.gver = p.length >= 3 ? parseInt(p[2]) : 1; break;
                    case "U": if (p.length >= 8) { ap.up = Long.parseLong(p[1]); ap.load = Double.parseDouble(p[2]); ap.memA = parseInt(p[3]); ap.memT = parseInt(p[4]); ap.hapd = parseInt(p[5]); ap.derr = parseInt(p[6]); ap.wifi = parseInt(p[7]); } break;
                    case "I": if (p.length >= 4) { Iface f = new Iface(); f.br = p[2]; f.port = Integer.parseInt(p[3]); ap.ifaces.put(p[1], f); } break;
                    case "S": if (p.length >= 6) { Sta s = new Sta(); s.iface = p[1]; s.mac = p[2].toLowerCase(); s.inactive = parseInt(p[3]); s.signal = p[4]; s.connected = parseInt(p[5]); ap.st.add(s); } break;
                    case "F": if (p.length >= 4) ap.fdb.put(p[1] + " " + p[2], Integer.parseInt(p[3], 16)); break;
                }
            } catch (Exception e) { }
        }
        for (Sta s : ap.st) {
            s.ip = ap.ip; s.host = ap.host;
            Iface f = ap.ifaces.get(s.iface);
            if (f == null) continue;
            Integer port = ap.fdb.get(f.br + " " + s.mac);
            if (port == null) continue;
            boolean wifi = false;
            for (Iface x : ap.ifaces.values()) if (x.br.equals(f.br) && x.port == port) wifi = true;
            s.wired = !wifi;
        }
        return ap;
    }

    static int parseInt(String s) { try { return Integer.parseInt(s); } catch (Exception e) { return 0; } }

    static JSONObject staJson(Sta s) throws Exception {
        JSONObject o = new JSONObject();
        o.put("iface", s.iface); o.put("mac", s.mac); o.put("inactive", s.inactive); o.put("signal", s.signal);
        o.put("connected", s.connected); o.put("wired", s.wired); o.put("ip", s.ip); o.put("host", s.host);
        o.put("web", s.web);
        return o;
    }

    // فحص مخصّص لأجهزة DD-WRT / Realtek بس (بورت 80 + كشف النوع) — مركّز وسريع، مايلمسش منطق OpenWrt
    private JSONObject scanOther(List<String> ranges) throws Exception {
        List<String> ips = ipsOf(ranges);
        progress("بدوّر على أجهزة DD-WRT / Realtek", ips.size());
        List<String> webc = probeAll(ips, 80, 160, 1200);
        JSONArray others = new JSONArray();
        if (!webc.isEmpty()) {
            progress("بتأكد من نوع الأجهزة", webc.size());
            List<String> types = pool(webc, 16, dip -> detectOther(dip));
            for (int i = 0; i < webc.size(); i++) {
                String t = types.get(i); if (t == null) continue;
                others.put(new JSONObject().put("ip", webc.get(i)).put("host", "realtek".equals(t) ? "Realtek AP" : "DD-WRT").put("n", 0).put("type", t).put("restartOnly", true).put("web", true));
            }
        }
        JSONObject o = new JSONObject();
        o.put("onlyOther", true).put("scanned", ips.size()).put("okCount", 0).put("web", 0).put("unreach", 0);
        o.put("failed", new JSONArray()).put("installed", 0).put("clients", 0);
        o.put("ghosts", new JSONArray()).put("dups", new JSONArray()).put("all", new JSONArray());
        o.put("aps", others).put("others", others);
        return o;
    }

    private JSONObject scan(List<String> ranges, boolean rediscover) throws Exception {
        // الأكسسات اللي اتلقت قبل كده بتتفحص برضه حتى لو مردتش في البحث
        Set<String> rs = new HashSet<>(ranges);
        Set<String> prev = new HashSet<>();
        JSONArray aps = cfg.optJSONArray("aps");
        for (int i = 0; aps != null && i < aps.length(); i++) if (rs.contains(rangeOf(aps.optString(i)))) prev.add(aps.optString(i));
        Set<String> tset = new HashSet<>(discover(ranges, rediscover));
        tset.addAll(prev);
        List<String> targets = new ArrayList<>(tset);
        Collections.sort(targets, Engine::ipCmp);
        if (!prev.isEmpty()) { // رجّع القديم للكاش
            JSONArray now = cfg.optJSONArray("aps"); Set<String> all = new HashSet<>();
            for (int i = 0; i < now.length(); i++) all.add(now.optString(i));
            all.addAll(prev); List<String> l = new ArrayList<>(all); Collections.sort(l, Engine::ipCmp);
            cfg.put("aps", new JSONArray(l)); save();
        }
        // نقسم الأجهزة: اللي الـ SSH مفتوح فيه نفحصه بالـ SSH، واللي مقفول نبص لبورت الويب
        progress("بفرز الأجهزة (SSH / ويب)", targets.size());
        List<String> sshTargets = probeSshAll(targets, sshPorts(), 160, 1200);
        Set<String> sshSet = new HashSet<>(sshTargets);
        List<String> rest = new ArrayList<>();
        for (String ip : targets) if (!sshSet.contains(ip)) rest.add(ip);
        // من المتبقّي: اللي بورت الويب مفتوح فيه بس نجرّب ubus؛ الباقي مش بيتوصل من الفون فنتجاهله (مش فشل)
        List<String> webTargets = rest.isEmpty() ? new ArrayList<>() : probeAll(rest, webPort(), 160, 1200);
        int unreach = rest.size() - webTargets.size();
        progress("بفحص الأكسسات", sshTargets.size());
        List<Res> res = pool(sshTargets, 40, ip -> ssh(ip, SCAN_CMD, null, 12000));
        // الأجهزة اللي اتأخرت في الرد (timeout) غالباً من الزحمة — نعيد المحاولة عليها مرة واحدة بهدوء
        final List<String> tg2 = sshTargets;
        List<Integer> slow = new ArrayList<>();
        for (int i = 0; i < res.size(); i++) {
            Res x = res.get(i);
            if (x == null) { slow.add(i); continue; }
            String e = x.err == null ? "" : x.err;
            if (!x.ok && !e.contains("الباسورد") && (e.contains("في الوقت") || e.toLowerCase().contains("timeout") || e.contains("ETIMEDOUT") || e.contains("not established") || e.contains("مارجعش رد"))) slow.add(i);
        }
        if (!slow.isEmpty()) {
            progress("بعيد المحاولة مع الأجهزة اللي اتأخرت", slow.size());
            List<Res> again = pool(slow, 20, i -> ssh(tg2.get(i), SCAN_CMD, null, 12000));
            for (int k = 0; k < slow.size(); k++) if (again.get(k) != null) res.set(slow.get(k), again.get(k));
        }
        List<AP> ok = new ArrayList<>();
        JSONArray failed = new JSONArray(), apList = new JSONArray();
        int installed = 0;
        for (int i = 0; i < sshTargets.size(); i++) {
            Res r = res.get(i);
            if (r == null) { r = new Res(); r.ip = sshTargets.get(i); r.err = "error"; }
            AP ap = parse(r);
            if (!ap.ok) { failed.put(new JSONObject().put("ip", ap.ip).put("err", ap.err).put("raw", r.raw)); continue; }
            ok.add(ap);
            if (ap.installed) installed++;
            apList.put(new JSONObject().put("ip", ap.ip).put("host", ap.host).put("n", ap.st.size()).put("installed", ap.installed).put("running", ap.running).put("gver", ap.gver).put("up", ap.up).put("load", ap.load).put("memA", ap.memA).put("memT", ap.memT).put("hapd", ap.hapd).put("derr", ap.derr).put("wifi", ap.wifi));
        }
        // ---- فحص الأجهزة اللي الـ SSH مقفول فيها عن طريق الويب (ubus) ----
        int webOk = 0;
        if (!webTargets.isEmpty()) {
            progress("بفحص الأجهزة المقفول فيها SSH عن طريق الويب", webTargets.size());
            List<AP> webAps = pool(webTargets, 20, ip -> webScanOne(ip));
            for (AP ap : webAps) {
                if (ap == null) continue;
                if (!ap.ok) continue; // غالباً مش أكسس بتاعنا (بورت 80 مفتوح بس مش OpenWrt) — نتعداه
                ok.add(ap); webOk++;
                apList.put(new JSONObject().put("ip", ap.ip).put("host", ap.host).put("n", ap.st.size()).put("installed", ap.installed).put("running", ap.running).put("gver", ap.gver).put("up", ap.up).put("load", ap.load).put("memA", ap.memA).put("memT", ap.memT).put("hapd", ap.hapd).put("derr", ap.derr).put("wifi", ap.wifi).put("web", true));
            }
            if (webOk > 0) { // خزّن أجهزة الويب في الكاش عشان تفضل معروفة
                Set<String> allw = new HashSet<>();
                JSONArray now2 = cfg.optJSONArray("aps");
                for (int i = 0; now2 != null && i < now2.length(); i++) allw.add(now2.optString(i));
                for (AP ap : webAps) if (ap != null && ap.ok) allw.add(ap.ip);
                List<String> l2 = new ArrayList<>(allw); Collections.sort(l2, Engine::ipCmp);
                cfg.put("aps", new JSONArray(l2)); save();
            }
        }
        // ---- كشف أجهزة DD-WRT / Realtek (ريستارت فقط) من اللي مش OpenWrt ----
        JSONArray otherList = new JSONArray(); // نفس الأجهزة في حقل منفصل عشان الكارت المستقل بزر واحد
        if (cfg.optBoolean("other_on", true)) {
            Set<String> okIps = new HashSet<>(); for (AP a : ok) okIps.add(a.ip);
            List<String> cands = new ArrayList<>();
            for (String tip : targets) if (!okIps.contains(tip)) cands.add(tip);
            if (!cands.isEmpty()) {
                progress("بدوّر على أجهزة DD-WRT / Realtek", cands.size());
                List<String> webc = probeAll(cands, 80, 160, 1200); // بورت الويب 80 مفتوح؟
                if (!webc.isEmpty()) {
                    List<String> types = pool(webc, 16, dip -> detectOther(dip));
                    for (int i = 0; i < webc.size(); i++) {
                        String t = types.get(i); if (t == null) continue;
                        JSONObject od = new JSONObject().put("ip", webc.get(i)).put("host", "realtek".equals(t) ? "Realtek AP" : "DD-WRT").put("n", 0).put("type", t).put("restartOnly", true).put("web", true);
                        apList.put(od);      // يفضل في الفحص العادي (الجدول)
                        otherList.put(od);   // وكمان في الكارت المستقل
                    }
                }
            }
        }
        final int webIdle = cfg.optInt("web_idle", 120000);
        Map<String, List<Sta>> byMac = new LinkedHashMap<>();
        for (AP ap : ok) for (Sta s : ap.st) byMac.computeIfAbsent(s.mac, k -> new ArrayList<>()).add(s);
        JSONArray ghosts = new JSONArray(), dups = new JSONArray(), all = new JSONArray();
        for (Map.Entry<String, List<Sta>> e : byMac.entrySet()) {
            List<Sta> l = e.getValue();
            for (Sta s : l) all.put(staJson(s));
            if (l.size() >= 2) {
                Sta best = l.get(0);
                for (Sta s : l) if (s.inactive < best.inactive) best = s;
                for (Sta s : l) {
                    if (s == best) continue;
                    JSONObject o = staJson(s).put("real", best.ip).put("realHost", best.host);
                    if (s.inactive >= MIN_INACTIVE && s.inactive > best.inactive + 5000) ghosts.put(o.put("reason", "two"));
                    else dups.put(o);
                }
            } else {
                Sta s = l.get(0);
                if (s.wired && s.inactive >= MIN_INACTIVE && s.connected >= MIN_CONNECTED)
                    ghosts.put(staJson(s).put("real", "").put("reason", "wired"));
                else if (s.web && s.inactive >= webIdle)
                    ghosts.put(staJson(s).put("real", "").put("reason", "web"));
            }
        }
        JSONObject o = new JSONObject();
        if (cfg.optBoolean("mt_on") && !cfg.optString("mt_ip", "").isEmpty()) {
            progress("بجيب IP العملاء من المايكروتك", 1);
            try {
                Map<String, String[]> cm = clientMap();
                addClient(ghosts, cm); addClient(dups, cm); addClient(all, cm);
            } catch (Exception e) { o.put("mtErr", e.getMessage()); }
        }
        o.put("scanned", targets.size()); o.put("okCount", ok.size()); o.put("failed", failed);
        o.put("installed", installed); o.put("clients", byMac.size()); o.put("ghosts", ghosts);
        o.put("web", webOk); o.put("unreach", unreach);
        o.put("dups", dups); o.put("all", all); o.put("aps", apList); o.put("others", otherList);
        return o;
    }

    // ---------------- IP العملاء من المايكروتك ----------------
    private Ros mtOpen() throws Exception {
        String ip = cfg.optString("mt_ip", "");
        if (ip.isEmpty()) throw new Exception("اكتب IP المايكروتك في الإعدادات");
        return new Ros(ip, cfg.optInt("mt_port", 8728), cfg.optString("mt_user", "admin"), cfg.optString("mt_pass", ""));
    }

    // mac (lowercase) -> [ip, user, name]
    private Map<String, String[]> clientMap() throws Exception {
        Map<String, String[]> m = new HashMap<>();
        try (Ros r = mtOpen()) {
            for (Map<String, String> x : r.run("/ip/dhcp-server/lease/print", "=.proplist=mac-address,address,host-name")) {
                String mac = String.valueOf(x.get("mac-address")).toLowerCase();
                m.put(mac, new String[]{x.getOrDefault("address", ""), "", x.getOrDefault("host-name", "")});
            }
            try {
                for (Map<String, String> x : r.run("/ip/hotspot/host/print", "=.proplist=mac-address,address")) {
                    String mac = String.valueOf(x.get("mac-address")).toLowerCase();
                    String[] v = m.computeIfAbsent(mac, k -> new String[]{"", "", ""});
                    if (v[0].isEmpty()) v[0] = x.getOrDefault("address", "");
                }
                for (Map<String, String> x : r.run("/ip/hotspot/active/print", "=.proplist=mac-address,address,user")) {
                    String mac = String.valueOf(x.get("mac-address")).toLowerCase();
                    String[] v = m.computeIfAbsent(mac, k -> new String[]{"", "", ""});
                    v[0] = x.getOrDefault("address", v[0]); v[1] = x.getOrDefault("user", "");
                }
            } catch (Exception e) { } // مفيش هوتسبوت
        }
        return m;
    }

    // ---------------- تشخيص عميل ----------------
    static JSONArray rows(List<Map<String, String>> l) { JSONArray a = new JSONArray(); for (Map<String, String> m : l) a.put(new JSONObject(m)); return a; }

    private List<Map<String, String>> q(Ros r, String menu, String filter) {
        try { return r.run(menu + "/print", "?" + filter); } catch (Exception e) { return new ArrayList<>(); }
    }

    private JSONObject clientDiag(String query) throws Exception {
        query = query.trim();
        JSONObject o = new JSONObject().put("q", query);
        String mac = null;
        String qm = query.toLowerCase().replaceAll("[^0-9a-f]", "");
        if (qm.length() == 12 && query.matches("(?i)^[0-9a-f:\\-\\. ]+$")) mac = qm.replaceAll("(..)(?!$)", "$1:");
        boolean mtOn = cfg.optBoolean("mt_on") && !cfg.optString("mt_ip", "").isEmpty();
        JSONObject mt = new JSONObject();
        o.put("mtOn", mtOn);
        if (mtOn) {
            progress("بسأل المايكروتك عن العميل", 1);
            try (Ros r = mtOpen()) {
                if (mac == null) { // دوّر بالـ IP أو اسم الكارت
                    List<Map<String, String>> hit = new ArrayList<>();
                    if (IP.matcher(query).matches()) {
                        for (String m : new String[]{"/ip/hotspot/active", "/ip/hotspot/host", "/ip/dhcp-server/lease", "/ip/arp"}) { hit = q(r, m, "address=" + query); if (!hit.isEmpty()) break; }
                    } else {
                        hit = q(r, "/ip/hotspot/active", "user=" + query);
                        if (hit.isEmpty()) hit = q(r, "/ip/hotspot/cookie", "user=" + query);
                    }
                    for (Map<String, String> h : hit) if (h.get("mac-address") != null) { mac = h.get("mac-address").toLowerCase(); break; }
                }
                if (mac != null) {
                    String M = mac.toUpperCase();
                    mt.put("leases", rows(q(r, "/ip/dhcp-server/lease", "mac-address=" + M)));
                    mt.put("hosts", rows(q(r, "/ip/hotspot/host", "mac-address=" + M)));
                    mt.put("active", rows(q(r, "/ip/hotspot/active", "mac-address=" + M)));
                    mt.put("cookies", rows(q(r, "/ip/hotspot/cookie", "mac-address=" + M)));
                    mt.put("arp", rows(q(r, "/ip/arp", "mac-address=" + M)));
                    Set<String> ips = new HashSet<>();
                    for (String k : new String[]{"leases", "hosts", "active", "arp"}) { JSONArray a = mt.getJSONArray(k); for (int i = 0; i < a.length(); i++) { String ad = a.getJSONObject(i).optString("address"); if (!ad.isEmpty()) ips.add(ad); } }
                    JSONArray conf = new JSONArray();
                    for (String ip : ips) for (String m : new String[]{"/ip/dhcp-server/lease", "/ip/arp"})
                        for (Map<String, String> x : q(r, m, "address=" + ip)) if (!M.equalsIgnoreCase(x.getOrDefault("mac-address", M))) { x.put("_src", m.contains("lease") ? "DHCP" : "ARP"); conf.put(new JSONObject(x)); }
                    mt.put("conflicts", conf);
                }
                mt.put("ok", true);
            } catch (Exception e) { mt.put("ok", false).put("err", e.getMessage()); }
        }
        o.put("mt", mt);
        if (mac == null) {
            o.put("error", mtOn ? "مالقيتش العميل ده على المايكروتك. اكتب الماك بتاعه." : "اكتب الماك بتاع العميل، أو شغّل «المايكروتك» من الإعدادات عشان أدوّر بالـ IP أو اسم الكارت.");
            return o;
        }
        o.put("mac", mac);
        // دوّر عليه في كل الأكسسات اللي البرنامج يعرفها
        List<String> targets = new ArrayList<>();
        JSONArray aps = cfg.optJSONArray("aps");
        for (int i = 0; aps != null && i < aps.length(); i++) targets.add(aps.optString(i));
        o.put("apsKnown", targets.size());
        final String fm = mac;
        final String cmd = "echo \"H $(uci -q get system.@system[0].hostname || cat /proc/sys/kernel/hostname)\"\n" +
            "for i in $(iw dev 2>/dev/null | awk '$1==\"Interface\"{print $2}'); do iw dev $i station get " + fm + " 2>/dev/null | awk -v i=$i '/inactive time:/{a=$3} /^[ \\t]*signal:/{s=$2} /connected time:/{c=$3} END{if(a!=\"\")print \"S\",i,a,s,c}'; done\ntrue";
        progress("بدوّر على العميل في الأكسسات", targets.size());
        List<Res> res = pool(targets, 40, ip -> ssh(ip, cmd, null, 12000));
        JSONArray found = new JSONArray();
        int fail = 0;
        for (Res r : res) {
            if (r == null || !r.ok) { fail++; continue; }
            String host = "";
            for (String line : r.out.split("\n")) {
                String[] p = line.trim().split("\\s+");
                if (p.length > 0 && "H".equals(p[0])) host = line.trim().substring(1).trim();
                if (p.length >= 5 && "S".equals(p[0]))
                    found.put(new JSONObject().put("ip", r.ip).put("host", host).put("iface", p[1]).put("inactive", parseInt(p[2])).put("signal", p[3]).put("connected", parseInt(p[4])));
            }
        }
        o.put("aps", found).put("apsFailed", fail);
        return o;
    }

    static void addClient(JSONArray a, Map<String, String[]> m) throws Exception {
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.getJSONObject(i);
            String[] v = m.get(o.optString("mac"));
            if (v != null) { o.put("cip", v[0]); o.put("cuser", v[1]); o.put("cname", v[2]); }
        }
    }

    // ---------------- اختبار أكسس خطوة بخطوة ----------------
    private JSONObject diag(String ip) throws Exception {
        JSONArray st = new JSONArray();
        JSONObject o = new JSONObject().put("ip", ip).put("steps", st);
        if (!IP.matcher(ip).matches()) { st.put(step(false, "IP غلط")); return o; }
        int port = cfg.optInt("port", 22);
        long t0 = System.currentTimeMillis();
        try (Socket so = new Socket()) {
            so.connect(new InetSocketAddress(ip, port), 4000);
            st.put(step(true, "بورت " + port + " مفتوح (" + (System.currentTimeMillis() - t0) + " ms)"));
            so.setSoTimeout(8000);
            InputStream in = so.getInputStream();
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            long t1 = System.currentTimeMillis();
            try { int c; while (b.size() < 200 && (c = in.read()) >= 0 && c != '\n') b.write(c); } catch (Exception e) { }
            String banner = b.toString("UTF-8").trim();
            long bt = System.currentTimeMillis() - t1;
            if (banner.startsWith("SSH-")) st.put(step(true, "رد بـ " + banner + " (" + bt + " ms)"));
            else if (banner.isEmpty()) { st.put(step(false, "البورت مفتوح بس مارجّعش أي رد SSH خلال 8 ثواني. غالباً الجهاز مش أوبن ورت، أو الـ SSH بتاعه واقف.")); return o; }
            else { st.put(step(false, "الجهاز رد بحاجة مش SSH: " + banner)); return o; }
        } catch (Exception e) {
            st.put(step(false, "بورت " + port + " مش بيرد (" + e.getMessage() + ")")); return o;
        }
        Res r = ssh(ip, "echo LOGIN_OK; cat /etc/openwrt_release 2>/dev/null | grep DISTRIB_DESCRIPTION; uname -m", null, 40000, true);
        if (!r.ok) { st.put(step(false, r.err + " (" + (r.ms / 1000.0) + " ثانية)")); st.put(step(false, "التفاصيل: " + r.raw)); return o; }
        st.put(step(true, "دخلت ونفذت أمر في " + (r.ms / 1000.0) + " ثانية"));
        String info = r.out.replace("LOGIN_OK", "").trim().replace("\n", " — "); if (!info.isEmpty()) st.put(step(true, info));
        Res sc = ssh(ip, SCAN_CMD, null, 40000, true);
        if (sc.ok) st.put(step(true, "أمر الفحص خلص في " + (sc.ms / 1000.0) + " ثانية"));
        else st.put(step(false, "أمر الفحص: " + sc.err + " (" + (sc.ms / 1000.0) + " ثانية)"));
        return o;
    }

    static JSONObject step(boolean ok, String t) throws Exception { return new JSONObject().put("ok", ok).put("text", t); }

    // ---------------- مسار الويب (ubus) للأجهزة اللي الـ SSH مقفول فيها ----------------
    private int webPort() { int p = cfg.optInt("web_port", 80); return (p > 0 && p < 65536) ? p : 80; }

    private JSONObject ubusHttp(String ip, JSONObject req, int timeout) throws Exception {
        HttpURLConnection c = null;
        try {
            URL u = new URL("http://" + ip + ":" + webPort() + "/ubus");
            c = (HttpURLConnection) u.openConnection();
            c.setConnectTimeout(timeout); c.setReadTimeout(timeout);
            c.setRequestMethod("POST");
            c.setRequestProperty("Content-Type", "application/json");
            c.setDoOutput(true);
            try (OutputStream os = c.getOutputStream()) { os.write(req.toString().getBytes(StandardCharsets.UTF_8)); }
            int code = c.getResponseCode();
            InputStream is = (code >= 400) ? c.getErrorStream() : c.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream(); byte[] buf = new byte[4096]; int n;
            if (is != null) while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
            return new JSONObject(bo.toString("UTF-8"));
        } finally {
            try { if (c != null) c.disconnect(); } catch (Exception e) {}
        }
    }

    private JSONObject ubusCall(String ip, String sid, String obj, String method, JSONObject args, int timeout) throws Exception {
        JSONArray params = new JSONArray().put(sid).put(obj).put(method).put(args == null ? new JSONObject() : args);
        JSONObject req = new JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "call").put("params", params);
        return ubusHttp(ip, req, timeout);
    }

    // تسجيل دخول ubus بكل (يوزر+باسورد) — يرجّع التوكن أو null
    private String ubusLogin(String ip, int timeout) {
        boolean first = true;
        for (String[] cr : credList()) {
            try {
                JSONObject a = new JSONObject().put("username", cr[0]).put("password", cr[1]);
                JSONObject r = ubusCall(ip, NULL_SID, "session", "login", a, timeout);
                JSONArray res = r.optJSONArray("result");
                if (res != null && res.optInt(0) == 0) {
                    JSONObject d = res.optJSONObject(1);
                    String sid = d == null ? "" : d.optString("ubus_rpc_session", "");
                    if (sid != null && sid.length() == 32) { ipUser.put(ip, cr[0]); ipPass.put(ip, cr[1]); return sid; }
                }
                first = false;
            } catch (Exception e) {
                // أول محاولة فشلت اتصالاً = الجهاز مش بيرد على الويب، نوقف بسرعة
                if (first) return null;
            }
        }
        return null;
    }

    // أسماء واجهات الواي فاي عن طريق luci-rpc (iwinfo devices مقفول في الـ ACL)
    private List<String> webIfaces(String ip, String sid, int timeout) {
        List<String> out = new ArrayList<>();
        try {
            JSONObject r = ubusCall(ip, sid, "luci-rpc", "getWirelessDevices", null, timeout);
            JSONArray res = r.optJSONArray("result");
            JSONObject dev = (res != null && res.length() >= 2) ? res.optJSONObject(1) : null;
            if (dev != null) {
                java.util.Iterator<String> it = dev.keys();
                while (it.hasNext()) {
                    JSONObject radio = dev.optJSONObject(it.next());
                    JSONArray ifs = radio == null ? null : radio.optJSONArray("interfaces");
                    for (int i = 0; ifs != null && i < ifs.length(); i++) {
                        JSONObject itf = ifs.optJSONObject(i);
                        String ifn = itf == null ? "" : itf.optString("ifname", "");
                        if (!ifn.isEmpty() && IFACE.matcher(ifn).matches() && !out.contains(ifn)) out.add(ifn);
                    }
                }
            }
        } catch (Exception e) {}
        return out;
    }

    // فحص أكسس بالويب — يرجّع AP فيه العملاء (أو AP فاشل)
    private AP webScanOne(String ip) {
        AP ap = new AP(); ap.ip = ip; ap.web = true;
        int to = 6000;
        String sid = ubusLogin(ip, to);
        if (sid == null) { ap.ok = false; ap.err = "مش بيرد على الويب (ubus)"; return ap; }
        try {
            JSONObject b = ubusCall(ip, sid, "system", "board", null, to);
            JSONArray res = b.optJSONArray("result");
            JSONObject d = (res != null && res.length() >= 2) ? res.optJSONObject(1) : null;
            if (d != null) ap.host = d.optString("hostname", "");
        } catch (Exception e) {}
        List<String> ifaces = webIfaces(ip, sid, to);
        for (String ifn : ifaces) {
            try {
                JSONObject a = new JSONObject().put("device", ifn);
                JSONObject r = ubusCall(ip, sid, "iwinfo", "assoclist", a, to);
                JSONArray res = r.optJSONArray("result");
                JSONObject d = (res != null && res.length() >= 2) ? res.optJSONObject(1) : null;
                JSONArray results = d == null ? null : d.optJSONArray("results");
                for (int i = 0; results != null && i < results.length(); i++) {
                    JSONObject st = results.optJSONObject(i);
                    if (st == null) continue;
                    Sta s = new Sta();
                    s.iface = ifn; s.mac = st.optString("mac", "").toLowerCase();
                    s.inactive = st.optInt("inactive", 0);
                    s.signal = String.valueOf(st.optInt("signal", 0));
                    s.connected = st.optInt("connected_time", 0);
                    s.ip = ip; s.host = ap.host; s.web = true; s.wired = false;
                    if (MAC.matcher(s.mac).matches()) ap.st.add(s);
                }
            } catch (Exception e) {}
        }
        ap.ok = true; ap.hapd = ifaces.size(); ap.wifi = ifaces.size();
        webReach.add(ip);
        return ap;
    }

    // طرد عميل بالويب (del_client عن طريق ubus) — يرجّع true لو اتفصل
    private boolean webKickOne(String ip, String iface, String mac) {
        int to = 6000;
        String sid = ubusLogin(ip, to);
        if (sid == null) return false;
        try {
            JSONObject a = new JSONObject().put("addr", mac).put("reason", 5).put("deauth", true).put("ban_time", 0);
            JSONObject r = ubusCall(ip, sid, "hostapd." + iface, "del_client", a, to);
            JSONArray res = r.optJSONArray("result");
            return res != null && res.optInt(0) == 0;
        } catch (Exception e) { return false; }
    }

    // ريستارت للأكسس بالويب (system reboot عن طريق ubus) — للأجهزة اللي الـ SSH مقفول فيها
    private boolean webReboot(String ip) {
        String sid = ubusLogin(ip, 6000);
        if (sid == null) return false;
        try {
            JSONObject r = ubusCall(ip, sid, "system", "reboot", new JSONObject(), 6000);
            JSONArray res = r.optJSONArray("result");
            return res != null && res.optInt(0) == 0;
        } catch (Exception e) { return false; }
    }

    // ============ DD-WRT / Realtek (ريستارت فقط عبر الويب) ============
    private String otherUser(String type) { return cfg.optString("realtek".equals(type) ? "rt_user" : "dw_user", "realtek".equals(type) ? "" : "admin"); }
    private String otherPass(String type) { return cfg.optString("realtek".equals(type) ? "rt_pass" : "dw_pass", "realtek".equals(type) ? "" : "admin"); }

    // طلب HTTP عام (GET/POST) مع لوجين اختياري — يرجّع نص الرد أو null
    private String httpReq(String ip, String path, String method, String body, String user, String pass, int timeout) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL("http://" + ip + path).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(timeout); c.setReadTimeout(timeout);
            c.setRequestMethod(method);
            if ((user != null && !user.isEmpty()) || (pass != null && !pass.isEmpty())) {
                String tok = android.util.Base64.encodeToString(((user == null ? "" : user) + ":" + (pass == null ? "" : pass)).getBytes("UTF-8"), android.util.Base64.NO_WRAP);
                c.setRequestProperty("Authorization", "Basic " + tok);
            }
            if ("POST".equals(method)) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                try (OutputStream os = c.getOutputStream()) { os.write((body == null ? "" : body).getBytes("UTF-8")); }
            }
            int code = c.getResponseCode();
            InputStream is = (code >= 400) ? c.getErrorStream() : c.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream(); byte[] buf = new byte[4096]; int n;
            if (is != null) while ((n = is.read(buf)) > 0) { bo.write(buf, 0, n); if (bo.size() > 262144) break; }
            return bo.toString("ISO-8859-1");
        } catch (Exception e) { return null; }
        finally { try { if (c != null) c.disconnect(); } catch (Exception e) {} }
    }

    // كشف نوع الجهاز من صفحة الويب (بورت 80): ddwrt / realtek / null
    private String detectOther(String ip) {
        for (String path : new String[]{"/", "/home.htm", "/Info.htm"}) {
            String s = httpReq(ip, path, "GET", null, null, null, 3500);
            if (s == null) continue;
            String low = s.toLowerCase();
            if (low.contains("dd-wrt") || low.contains("ddwrt")) return "ddwrt";
            if (low.contains("realtek") || low.contains("wlan access point") || low.contains("/boafrm/")) return "realtek";
        }
        return null;
    }

    // POST ويرجّع رقم الحالة (status)، أو 0 لو الاتصال اتقطع/انتهت المهلة (غالباً الجهاز بيعمل ريستارت)
    private int httpPost(String ip, String path, String body, String user, String pass, int timeout) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL("http://" + ip + path).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(timeout); c.setReadTimeout(timeout);
            c.setRequestMethod("POST");
            if ((user != null && !user.isEmpty()) || (pass != null && !pass.isEmpty())) {
                String tok = android.util.Base64.encodeToString(((user == null ? "" : user) + ":" + (pass == null ? "" : pass)).getBytes("UTF-8"), android.util.Base64.NO_WRAP);
                c.setRequestProperty("Authorization", "Basic " + tok);
            }
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            try (OutputStream os = c.getOutputStream()) { os.write((body == null ? "" : body).getBytes("UTF-8")); }
            return c.getResponseCode();
        } catch (Exception e) { return 0; }
        finally { try { if (c != null) c.disconnect(); } catch (Exception e) {} }
    }

    // ريستارت لـ DD-WRT / Realtek عبر الويب — true لو نجح أو الاتصال اتقطع (الجهاز بيعمل ريستارت)، false لو يوزر/باسورد غلط
    private boolean rebootOther(String ip, String type) {
        int st;
        if ("realtek".equals(type)) st = httpPost(ip, "/boafrm/formSysCmd", "sysCmd=reboot&apply=Apply&submit-url=%2Fsyscmd.htm", otherUser("realtek"), otherPass("realtek"), 9000);
        else if ("ddwrt".equals(type)) st = httpPost(ip, "/apply.cgi", "submit_button=Management&action=Reboot&change_action=&submit_type=", otherUser("ddwrt"), otherPass("ddwrt"), 9000);
        else return false;
        if (st == 401 || st == 403) return false; // يوزر/باسورد غلط
        return true;
    }

    // ---------------- kick ----------------
    private JSONArray kick(JSONArray items) throws Exception {
        List<JSONObject> l = new ArrayList<>();
        for (int i = 0; items != null && i < items.length(); i++) {
            JSONObject x = items.optJSONObject(i);
            if (x != null && MAC.matcher(x.optString("mac")).matches() && IFACE.matcher(x.optString("iface")).matches() && IP.matcher(x.optString("ip")).matches()) l.add(x);
        }
        progress("بفصل العملاء المعلقين", l.size());
        List<JSONObject> res = pool(l, 10, x -> {
            String ifc = x.getString("iface"), mac = x.getString("mac"), ip = x.getString("ip");
            boolean ok; String err = "";
            if (webReach.contains(ip) || x.optBoolean("web")) {
                ok = webKickOne(ip, ifc, mac);
                if (!ok) err = "فشل الطرد بالويب";
            } else {
                String cmd = "ubus call hostapd." + ifc + " del_client '{\"addr\":\"" + mac + "\",\"reason\":3,\"deauth\":true,\"ban_time\":0}' >/dev/null 2>&1 || iw dev " + ifc + " station del " + mac + " && echo KICKED";
                Res r = ssh(ip, cmd, null, 12000, true);
                ok = r.ok && r.out.contains("KICKED");
                if (!ok) { boolean w = webKickOne(ip, ifc, mac); if (w) ok = true; else err = r.err; } // SSH مقفول؟ جرّب الويب
            }
            return new JSONObject().put("ip", ip).put("mac", mac).put("ok", ok).put("err", err);
        });
        JSONArray a = new JSONArray();
        for (JSONObject o : res) if (o != null) a.put(o);
        return a;
    }

    // ---------------- install ----------------
    static final String UNINSTALL =
        "/etc/init.d/msaeed-ghost stop 2>/dev/null; /etc/init.d/msaeed-ghost disable 2>/dev/null\n" +
        "rm -f /usr/sbin/msaeed-ghost /etc/init.d/msaeed-ghost\n" +
        "sed -i '/msaeed-ghost/d' /etc/sysupgrade.conf 2>/dev/null\n" +
        "echo \"msaeed-ghost removed OK\"\n";

    private String installer() throws Exception {
        try (InputStream in = ctx.getAssets().open("msaeed-ghost-install.sh")) {
            ByteArrayOutputStream b = new ByteArrayOutputStream(); byte[] buf = new byte[4096]; int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            return b.toString("UTF-8");
        }
    }

    private JSONArray install(List<String> ranges, boolean remove) throws Exception {
        final String script = remove ? UNINSTALL : installer();
        List<String> targets = discover(ranges, false);
        progress(remove ? "بشيل السكريبت" : "بركّب السكريبت", targets.size());
        List<JSONObject> res = pool(targets, 20, ip -> {
            Res r = ssh(ip, "sh -s", script, 20000, true);
            boolean ok = r.ok && r.out.contains("OK");
            String e = ok ? "" : (r.err.isEmpty() ? r.out : r.err);
            if (e.length() > 200) e = e.substring(0, 200);
            return new JSONObject().put("ip", ip).put("ok", ok).put("err", e);
        });
        JSONArray a = new JSONArray();
        for (JSONObject o : res) if (o != null) a.put(o);
        return a;
    }

    // أمر إيقاف IPv6 على OpenWrt: فوري + دائم بعد الريستارت + يوقف RA/DHCPv6، من غير network reload
    private static final String LOCK_V6_CMD =
        "uci -q set dhcp.lan.dhcpv6='disabled' 2>/dev/null\n" +
        "uci -q set dhcp.lan.ra='disabled' 2>/dev/null\n" +
        "uci -q set dhcp.lan.ndp='disabled' 2>/dev/null\n" +
        "uci -q delete network.wan6 2>/dev/null\n" +
        "uci -q delete network.globals.ula_prefix 2>/dev/null\n" +
        "uci -q commit dhcp 2>/dev/null; uci -q commit network 2>/dev/null\n" +
        "printf 'net.ipv6.conf.all.disable_ipv6=1\\nnet.ipv6.conf.default.disable_ipv6=1\\n' > /etc/sysctl.d/99-msaeed-noipv6.conf 2>/dev/null\n" +
        "sysctl -w net.ipv6.conf.all.disable_ipv6=1 >/dev/null 2>&1\n" +
        "sysctl -w net.ipv6.conf.default.disable_ipv6=1 >/dev/null 2>&1\n" +
        "/etc/init.d/odhcpd stop >/dev/null 2>&1; /etc/init.d/odhcpd disable >/dev/null 2>&1\n" +
        "echo DONE_OK";

    // أمر يكشف حالة IPv6 على الأكسس
    private static final String V6_CHECK_CMD =
        "echo \"H $(uci -q get system.@system[0].hostname 2>/dev/null || cat /proc/sys/kernel/hostname 2>/dev/null)\"\n" +
        "echo \"A $(ip -6 addr show scope global 2>/dev/null | grep -c inet6)\"\n" +
        "echo \"D $(sysctl -n net.ipv6.conf.all.disable_ipv6 2>/dev/null)\"";

    // الخطوة 1: فحص الرينج ورجوع حالة IPv6 لكل جهاز
    // اكتشاف البورتات: كل جهاز فاتح عنده أنهي بورتات (SSH/Telnet/ويب)
    private JSONArray portScan(List<String> ranges, JSONArray portsIn) throws Exception {
        final List<Integer> list = new ArrayList<>();
        if (portsIn != null) for (int i = 0; i < portsIn.length(); i++) { int p = portsIn.optInt(i, 0); if (p > 0 && p < 65536) list.add(p); }
        if (list.isEmpty()) { list.add(22); list.add(23); list.add(80); list.add(443); }
        List<String> ips = ipsOf(ranges);
        progress("بكتشف البورتات", ips.size());
        List<JSONObject> res = pool(ips, 128, ip -> {
            JSONArray open = new JSONArray();
            for (int p : list) {
                try (Socket so = new Socket()) { so.connect(new InetSocketAddress(ip, p), 1200); open.put(p); }
                catch (Exception e) {}
            }
            pDone.incrementAndGet();
            return open.length() > 0 ? new JSONObject().put("ip", ip).put("ports", open) : null;
        });
        JSONArray out = new JSONArray();
        for (JSONObject o : res) if (o != null) out.put(o);
        return out;
    }

    private JSONArray scanV6(List<String> ranges) throws Exception {
        List<String> targets = discover(ranges, false);
        progress("بفحص IPv6", targets.size());
        List<JSONObject> res = pool(targets, 40, ip -> {
            Res r = ssh(ip, V6_CHECK_CMD, null, 12000);
            String host = ""; int a = 0; String d = "";
            if (r.ok) for (String line : r.out.split("\n")) {
                String[] p = line.trim().split("\\s+");
                if (p.length >= 1 && p[0].equals("H")) host = line.trim().length() > 2 ? line.trim().substring(2).trim() : "";
                else if (p.length >= 2 && p[0].equals("A")) try { a = Integer.parseInt(p[1]); } catch (Exception e) {}
                else if (p.length >= 2 && p[0].equals("D")) d = p[1];
            }
            boolean v6 = r.ok && a > 0 && !d.equals("1");
            String e = r.ok ? "" : (r.err.isEmpty() ? "مارجعش رد" : r.err);
            if (e.length() > 200) e = e.substring(0, 200);
            return new JSONObject().put("ip", ip).put("ok", r.ok).put("host", host).put("v6", v6).put("err", e);
        });
        JSONArray a = new JSONArray();
        for (JSONObject o : res) if (o != null) a.put(o);
        return a;
    }

    // الخطوة 2: قفل IPv6 على قايمة أجهزة محددة (أو كل الرينج لو مفيش قايمة)
    private JSONArray lockV6(List<String> ranges, JSONArray ips) throws Exception {
        List<String> targets;
        if (ips != null && ips.length() > 0) {
            targets = new ArrayList<>();
            for (int i = 0; i < ips.length(); i++) { String s = ips.optString(i, ""); if (IP.matcher(s).matches()) targets.add(s); }
        } else targets = discover(ranges, false);
        progress("بقفل IPv6", targets.size());
        List<JSONObject> res = pool(targets, 20, ip -> {
            Res r = ssh(ip, LOCK_V6_CMD, null, 20000, true);
            boolean ok = r.ok && r.out.contains("DONE_OK");
            String e = ok ? "" : (r.err.isEmpty() ? r.out : r.err);
            if (e.isEmpty()) e = "مارجعش رد";
            if (e.length() > 200) e = e.substring(0, 200);
            return new JSONObject().put("ip", ip).put("ok", ok).put("err", e);
        });
        JSONArray a = new JSONArray();
        for (JSONObject o : res) if (o != null) a.put(o);
        return a;
    }
}
