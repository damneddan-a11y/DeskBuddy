package com.deskbuddy.app;

import android.app.Notification;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.PowerManager;
import android.service.notification.StatusBarNotification;
import android.util.Log;

import com.getcapacitor.JSObject;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.InetSocketAddress;
import java.net.Socket;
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

        fire(ctx, camera, title, isBlank(body) ? big : body, n.contentIntent, sbn.getPackageName());
    }

    /**
     * Used by the plugin for the test button, and by onNotification.
     * open is what tapping the Tapo notification would do, and pkg is the Tapo app.
     */
    static void fire(Context ctx, final String camera, final String title, final String body,
                     final PendingIntent open, final String pkg) {
        final long now = System.currentTimeMillis();
        synchronized (AlertStore.class) {
            if (camera.equalsIgnoreCase(lastCamera) && now - lastAt < DUPLICATE_MS) return;
            lastCamera = camera;
            lastAt = now;
        }

        final Context app = ctx.getApplicationContext();
        wake(app);

        // Checking the PC needs the network, so do the rest off the main thread
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    dispatch(app, camera, title, body, open, pkg, now);
                } catch (Throwable t) {
                    Log.w(TAG, "Alert dispatch failed", t);
                }
            }
        }, "deskbuddy-alert").start();
    }

    private static void dispatch(Context ctx, String camera, String title, String body,
                                 PendingIntent open, String pkg, long now) {
        SharedPreferences p = prefs(ctx);

        // PC off or helper not running: Deskbuddy has no video to show from the PC
        String fallback = p.getString("fallback", "direct");
        if (!"none".equals(fallback) && !helperReachable(p)) {
            if ("direct".equals(fallback) && openDirect(ctx, camera, true)) {
                Log.i(TAG, "Helper not reachable, opened the camera directly: " + camera);
                return;
            }
            Log.i(TAG, "Helper not reachable, opening the Tapo app for " + camera);
            openTapo(ctx, open, pkg);
            return;
        }

        JSObject alert = new JSObject();
        alert.put("id", now);
        alert.put("camera", camera);
        alert.put("title", title);
        alert.put("text", body);

        p.edit().putString("pending", alert.toString()).putLong("pending_at", now).apply();
        if (p.getBoolean("overlock", true)) overLockUntil = now + OVERLOCK_MS;

        launch(ctx);
        DeskbuddyPlugin.deliver(alert);
        Log.i(TAG, "Alert for " + camera);
    }

    /** Opens the direct camera view. Returns false if no camera with an address is set up. */
    static boolean openDirect(Context ctx, String camera, boolean alert) {
        if (findCamera(ctx, camera) == null) return false;
        try {
            CameraActivity.open(ctx, camera, alert);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "Could not open the camera view", e);
            return false;
        }
    }

    /** The cameras entered in Settings, as sent by the web app. */
    private static JSONArray cameras(Context ctx) {
        try {
            return new JSONArray(prefs(ctx).getString("directCams", "[]"));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    /**
     * Picks the camera to show for a name. Exact match first, then a partial
     * match, then the first camera named in the alert settings, then the first one.
     * Only cameras with an address count.
     */
    static JSONObject findCamera(Context ctx, String name) {
        JSONArray all = cameras(ctx);
        java.util.List<JSONObject> usable = new java.util.ArrayList<JSONObject>();
        for (int i = 0; i < all.length(); i++) {
            JSONObject c = all.optJSONObject(i);
            if (c != null && !isBlank(c.optString("ip", ""))) usable.add(c);
        }
        if (usable.isEmpty()) return null;

        String want = name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
        if (!want.isEmpty()) {
            for (JSONObject c : usable) {
                if (c.optString("name", "").trim().toLowerCase(Locale.ROOT).equals(want)) return c;
            }
            for (JSONObject c : usable) {
                String n = c.optString("name", "").trim().toLowerCase(Locale.ROOT);
                if (!n.isEmpty() && (n.contains(want) || want.contains(n))) return c;
            }
        }
        String named = prefs(ctx).getString("cameras", "Front Door");
        if (!isBlank(named)) {
            for (String item : named.split(",")) {
                String t = item.trim().toLowerCase(Locale.ROOT);
                if (t.isEmpty()) continue;
                for (JSONObject c : usable) {
                    if (c.optString("name", "").toLowerCase(Locale.ROOT).contains(t)) return c;
                }
            }
        }
        return usable.get(0);
    }

    /** rtsp://user:pass@ip:554/stream1 (sharp) or stream2 (fast), with the login escaped. */
    static String rtspUrl(Context ctx, JSONObject cam) {
        String stream = "low".equals(prefs(ctx).getString("directQuality", "high")) ? "stream2" : "stream1";
        String user = android.net.Uri.encode(cam.optString("username", ""));
        String pass = android.net.Uri.encode(cam.optString("password", ""));
        String ip = cam.optString("ip", "").trim();
        String login = user.isEmpty() ? "" : (user + ":" + pass + "@");
        return "rtsp://" + login + ip + ":554/" + stream;
    }

    /** Can this phone reach the camera streaming (go2rtc) on the PC right now? */
    private static boolean helperReachable(SharedPreferences p) {
        String host = p.getString("helperHost", "");
        int port = p.getInt("go2rtcPort", 1984);
        if (isBlank(host)) return false;
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(host.trim(), port), 1200);
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            try { s.close(); } catch (Exception ignored) { /* nothing to do */ }
        }
    }

    /** Does what tapping the Tapo notification does, else just opens the Tapo app. */
    private static void openTapo(Context ctx, PendingIntent open, String pkg) {
        if (open != null) {
            try {
                open.send();
                return;
            } catch (PendingIntent.CanceledException e) {
                Log.w(TAG, "Tapo notification action is no longer valid", e);
            } catch (Exception e) {
                Log.w(TAG, "Could not use the Tapo notification action", e);
            }
        }
        try {
            Intent i = ctx.getPackageManager().getLaunchIntentForPackage(pkg == null ? "com.tplink.iot" : pkg);
            if (i != null) {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(i);
            }
        } catch (Exception e) {
            Log.w(TAG, "Could not open the Tapo app", e);
        }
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
