package com.deskbuddy.app;

import android.app.Notification;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.PowerManager;
import android.service.notification.StatusBarNotification;
import android.util.Log;

import com.getcapacitor.JSObject;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Decides whether a Tapo notification is one we care about, remembers it until
 * the web app asks for it, and wakes and opens the app.
 */
final class AlertStore {
    private static final String TAG = "Deskbuddy";
    private static final String PREFS = "deskbuddy";

    // Matches "Front Door" with straight or curly quotes
    private static final Pattern QUOTED = Pattern.compile("[\"“]([^\"”]+)[\"”]");

    private static final long DUPLICATE_MS = 8000;   // Tapo can post the same alert more than once
    private static final long PENDING_MS = 90000;    // forget an alert nobody picked up
    private static final long OVERLOCK_MS = 60000;   // how long the app may show over the lock screen

    private static String lastCamera = "";
    private static long lastAt = 0;

    /** Until this time the app is allowed to show over the lock screen and turn the screen on. */
    static volatile long overLockUntil = 0;

    private AlertStore() {}

    static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static void onNotification(Context ctx, StatusBarNotification sbn) {
        String pkg = sbn.getPackageName() == null ? "" : sbn.getPackageName().toLowerCase(Locale.ROOT);
        if (!(pkg.contains("tplink") || pkg.contains("tapo"))) return;

        SharedPreferences p = prefs(ctx);
        if (!p.getBoolean("enabled", true)) return;

        Notification n = sbn.getNotification();
        if (n == null || n.extras == null) return;
        String title = text(n.extras.getCharSequence(Notification.EXTRA_TITLE));
        String body = text(n.extras.getCharSequence(Notification.EXTRA_TEXT));
        String big = text(n.extras.getCharSequence(Notification.EXTRA_BIG_TEXT));
        String all = (title + " " + body + " " + big).toLowerCase(Locale.ROOT);

        // Alert words, for example "person"
        String words = p.getString("words", "person");
        if (!isBlank(words) && firstHit(all, words) == null) return;

        // Camera names to react to, for example "Front Door"
        String wanted = p.getString("cameras", "Front Door");
        String hit = firstHit(all, wanted);
        if (!isBlank(wanted) && hit == null) return;

        String camera = quoted(body);
        if (camera.isEmpty()) camera = quoted(big);
        if (camera.isEmpty()) camera = quoted(title);
        if (camera.isEmpty() && hit != null) camera = hit;

        fire(ctx, camera, title, isBlank(body) ? big : body);
    }

    /** Used by the plugin for the test button, and by onNotification. */
    static void fire(Context ctx, String camera, String title, String body) {
        long now = System.currentTimeMillis();
        synchronized (AlertStore.class) {
            if (camera.equalsIgnoreCase(lastCamera) && now - lastAt < DUPLICATE_MS) return;
            lastCamera = camera;
            lastAt = now;
        }

        JSObject alert = new JSObject();
        alert.put("id", now);
        alert.put("camera", camera);
        alert.put("title", title);
        alert.put("text", body);

        SharedPreferences p = prefs(ctx);
        p.edit().putString("pending", alert.toString()).putLong("pending_at", now).apply();
        if (p.getBoolean("overlock", true)) overLockUntil = now + OVERLOCK_MS;

        wake(ctx);
        launch(ctx);
        DeskbuddyPlugin.deliver(alert);
        Log.i(TAG, "Alert for " + camera);
    }

    /** Hands the waiting alert to the web app once. */
    static JSObject takePending(Context ctx) {
        SharedPreferences p = prefs(ctx);
        String json = p.getString("pending", null);
        long at = p.getLong("pending_at", 0);
        if (json == null) return null;
        p.edit().remove("pending").remove("pending_at").apply();
        if (System.currentTimeMillis() - at > PENDING_MS) return null;
        try {
            return new JSObject(json);
        } catch (Exception e) {
            return null;
        }
    }

    private static void wake(Context ctx) {
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            if (pm == null) return;
            @SuppressWarnings("deprecation")
            PowerManager.WakeLock wl = pm.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                            | PowerManager.ACQUIRE_CAUSES_WAKEUP
                            | PowerManager.ON_AFTER_RELEASE,
                    "deskbuddy:alert");
            wl.acquire(10000);
        } catch (Exception e) {
            Log.w(TAG, "Could not wake the screen", e);
        }
    }

    private static void launch(Context ctx) {
        try {
            Intent i = new Intent(ctx, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP
                    | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            ctx.startActivity(i);
        } catch (Exception e) {
            // Android may refuse to start an app from the background. The alert is
            // still saved and the app picks it up next time it is opened.
            Log.w(TAG, "Could not open the app", e);
        }
    }

    private static String quoted(String s) {
        Matcher m = QUOTED.matcher(s);
        return m.find() ? m.group(1).trim() : "";
    }

    /** First item of a comma separated list that appears in the (lower case) text. */
    private static String firstHit(String lowerText, String list) {
        if (isBlank(list)) return null;
        for (String item : list.split(",")) {
            String t = item.trim();
            if (!t.isEmpty() && lowerText.contains(t.toLowerCase(Locale.ROOT))) return t;
        }
        return null;
    }

    private static String text(CharSequence cs) {
        return cs == null ? "" : cs.toString();
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }
}
