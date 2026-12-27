package com.ferhat.defter;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Calendar;

/**
 * Ödev, sınav ve ders hatırlatmaları. Liste uygulamadan JSON olarak gelir:
 * tek seferlik {at,title,text} ya da haftalık {day(0=Pazar),min,title,text}.
 * Her zaman yalnızca en yakın olay için tek alarm kurulur.
 */
public class Reminders extends BroadcastReceiver {
    private static final String CHANNEL = "hatirlatma";
    /** Bundan daha çok gecikmiş ders bildirimi artık işe yaramaz. */
    private static final long LESSON_LATE_MS = 30 * 60 * 1000L;

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("hatirlatma", Context.MODE_PRIVATE);
    }

    static synchronized void save(Context c, String json) {
        long now = System.currentTimeMillis();
        fireDue(c, now); // liste değişmeden önce vakti gelmiş olanlar kaybolmasın
        prefs(c).edit().putString("list", json).putLong("done", now).apply();
        schedule(c, now);
    }

    @Override
    public void onReceive(Context c, Intent i) {
        synchronized (Reminders.class) {
            long now = System.currentTimeMillis();
            fireDue(c, now);
            prefs(c).edit().putLong("done", now).apply();
            schedule(c, now);
        }
    }

    private static JSONArray list(Context c) {
        try {
            return new JSONArray(prefs(c).getString("list", "[]"));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    /** Olayın "after" anından sonraki ilk zamanı; yoksa Long.MAX_VALUE. */
    private static long next(JSONObject o, long after) {
        if (o.has("at")) {
            long t = o.optLong("at");
            return t > after ? t : Long.MAX_VALUE;
        }
        Calendar k = Calendar.getInstance();
        k.setTimeInMillis(after);
        k.set(Calendar.HOUR_OF_DAY, o.optInt("min") / 60);
        k.set(Calendar.MINUTE, o.optInt("min") % 60);
        k.set(Calendar.SECOND, 0);
        k.set(Calendar.MILLISECOND, 0);
        k.add(Calendar.DAY_OF_MONTH, (o.optInt("day") + 1 - k.get(Calendar.DAY_OF_WEEK) + 7) % 7);
        if (k.getTimeInMillis() <= after) k.add(Calendar.DAY_OF_MONTH, 7);
        return k.getTimeInMillis();
    }

    private static void fireDue(Context c, long now) {
        long done = prefs(c).getLong("done", now);
        JSONArray l = list(c);
        for (int i = 0; i < l.length(); i++) {
            JSONObject o = l.optJSONObject(i);
            if (o == null) continue;
            boolean weekly = !o.has("at");
            long t = next(o, weekly ? Math.max(done, now - LESSON_LATE_MS) : done);
            if (t <= now) show(c, o.optString("title"), o.optString("text"));
        }
    }

    private static void schedule(Context c, long now) {
        long best = Long.MAX_VALUE;
        JSONArray l = list(c);
        for (int i = 0; i < l.length(); i++) {
            JSONObject o = l.optJSONObject(i);
            if (o != null) best = Math.min(best, next(o, now));
        }
        AlarmManager am = c.getSystemService(AlarmManager.class);
        PendingIntent pi = PendingIntent.getBroadcast(c, 0, new Intent(c, Reminders.class),
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        am.cancel(pi);
        if (best != Long.MAX_VALUE) am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, best, pi);
    }

    private static void show(Context c, String title, String text) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Ders hatırlatmaları", NotificationManager.IMPORTANCE_HIGH));
            b = new Notification.Builder(c, CHANNEL);
        } else {
            b = new Notification.Builder(c).setPriority(Notification.PRIORITY_HIGH).setDefaults(Notification.DEFAULT_ALL);
        }
        Intent open = new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        b.setSmallIcon(R.drawable.ic_bell)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(c, 0, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
        nm.notify((title + text).hashCode(), b.build());
    }
}
