package com.msaeed.ghost;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import androidx.annotation.NonNull;
import androidx.work.Worker;
import androidx.work.WorkerParameters;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

// بيشيّك على التحديث في الخلفية كل كام ساعة، ويبعت إشعار لو فيه نسخة جديدة — حتى لو البرنامج مقفول
public class UpdateWorker extends Worker {
    public UpdateWorker(@NonNull Context c, @NonNull WorkerParameters p) { super(c, p); }

    private byte[] fetch(String u) throws Exception {
        for (int depth = 0; depth < 6; depth++) {
            HttpURLConnection c = (HttpURLConnection) new URL(u + (u.contains("?") ? "&" : "?") + "t=" + System.currentTimeMillis()).openConnection();
            c.setInstanceFollowRedirects(true);
            c.setConnectTimeout(15000);
            c.setReadTimeout(20000);
            c.setRequestProperty("Cache-Control", "no-cache");
            int code = c.getResponseCode();
            if (code / 100 == 3 && depth < 5) { String loc = c.getHeaderField("Location"); c.disconnect(); u = loc; continue; }
            if (code != 200) throw new Exception("HTTP " + code);
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            try (InputStream in = c.getInputStream()) { byte[] buf = new byte[16384]; int n; while ((n = in.read(buf)) > 0) b.write(buf, 0, n); }
            return b.toByteArray();
        }
        throw new Exception("too many redirects");
    }

    @NonNull
    @Override
    public Result doWork() {
        Context ctx = getApplicationContext();
        try {
            JSONObject v = new JSONObject(new String(fetch(MainActivity.UPD + "version.json"), StandardCharsets.UTF_8));
            int code = v.optInt("code");
            String name = v.optString("name"), notes = v.optString("notes");
            SharedPreferences p = ctx.getSharedPreferences("upd", Context.MODE_PRIVATE);
            int apk = 0;
            try { apk = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionCode; } catch (Exception e) { }
            int web = p.getInt("web", 0);
            int cur = Math.max(apk, web);
            if (code > cur && p.getInt("notifiedCode", 0) != code) {
                notifyUpdate(ctx, name, notes);
                p.edit().putInt("notifiedCode", code).apply();
            }
            return Result.success();
        } catch (Exception e) {
            return Result.retry();
        }
    }

    private void notifyUpdate(Context ctx, String name, String notes) {
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel("updates", "تحديثات البرنامج", NotificationManager.IMPORTANCE_HIGH);
            ch.setDescription("إشعار لما يكون فيه تحديث جديد");
            nm.createNotificationChannel(ch);
        }
        Intent i = new Intent(ctx, MainActivity.class);
        i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent pi = PendingIntent.getActivity(ctx, 0, i, flags);

        String title = "فيه تحديث جديد" + (name != null && !name.isEmpty() ? " (" + name + ")" : "");
        String body = (notes != null && !notes.isEmpty() ? notes + "\n" : "") + "افتح البرنامج عشان يتحدّث.";

        Notification.Builder nb = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(ctx, "updates") : new Notification.Builder(ctx);
        nb.setSmallIcon(R.drawable.ic_app)
          .setContentTitle(title)
          .setContentText(notes != null && !notes.isEmpty() ? notes : "افتح البرنامج عشان يتحدّث.")
          .setStyle(new Notification.BigTextStyle().bigText(body))
          .setAutoCancel(true)
          .setContentIntent(pi);
        if (Build.VERSION.SDK_INT < 26) nb.setPriority(Notification.PRIORITY_HIGH);
        nm.notify(7788, nb.build());
    }
}
