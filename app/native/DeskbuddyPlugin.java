package com.deskbuddy.app;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;

import org.json.JSONObject;

import java.net.InetSocketAddress;
import java.net.Socket;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

/** Bridge between the web app and the Tapo alert listener. */
@CapacitorPlugin(name = "Deskbuddy")
public class DeskbuddyPlugin extends Plugin {
    private static volatile DeskbuddyPlugin live;

    @Override
    public void load() {
        live = this;
    }

    @Override
    protected void handleOnDestroy() {
        if (live == this) live = null;
    }

    /** Called by AlertStore. Does nothing if the web app is not running. */
    static void deliver(JSObject alert) {
        DeskbuddyPlugin p = live;
        if (p != null) p.notifyListeners("alert", alert, true);
    }

    @PluginMethod
    public void setConfig(PluginCall call) {
        JSObject data = call.getData();
        android.content.SharedPreferences.Editor e = AlertStore.prefs(getContext()).edit();
        if (data.has("enabled")) e.putBoolean("enabled", Boolean.TRUE.equals(call.getBoolean("enabled", true)));
        if (data.has("overlock")) e.putBoolean("overlock", Boolean.TRUE.equals(call.getBoolean("overlock", true)));
        if (data.has("cameras")) e.putString("cameras", call.getString("cameras", ""));
        if (data.has("words")) e.putString("words", call.getString("words", ""));
        if (data.has("helperHost")) e.putString("helperHost", call.getString("helperHost", ""));
        if (data.has("go2rtcPort")) e.putInt("go2rtcPort", call.getInt("go2rtcPort", 1984));
        if (data.has("fallback")) e.putString("fallback", call.getString("fallback", "direct"));
        if (data.has("autoclose")) e.putInt("autoclose", call.getInt("autoclose", 30));
        if (data.has("directQuality")) e.putString("directQuality", call.getString("directQuality", "high"));
        if (data.has("directCams")) {
            com.getcapacitor.JSArray list = call.getArray("directCams");
            if (list != null) e.putString("directCams", list.toString());
        }
        e.apply();
        call.resolve();
    }

    /** Runs the whole alert path, including the PC check and the Tapo fallback. */
    @PluginMethod
    public void testAlert(PluginCall call) {
        String camera = call.getString("camera", "");
        if (camera == null || camera.trim().isEmpty()) camera = "Front Door";
        AlertStore.fire(getContext(), camera, "Test alert", "Test alert", null, "com.tplink.iot");
        call.resolve();
    }

    /** Opens the direct live view for a camera, straight from the camera. */
    @PluginMethod
    public void openCamera(PluginCall call) {
        String name = call.getString("name", "");
        if (AlertStore.openDirect(getContext(), name, false)) call.resolve();
        else call.reject("No camera with an address is set up");
    }

    /**
     * Opens a TCP connection to each target from the phone itself, so the app can
     * say whether the network is the problem. targets: [{label, host, port}]
     */
    @PluginMethod
    public void checkHosts(PluginCall call) {
        final Context ctx = getContext();
        boolean viaWifi = NetUtil.useWifiIfVpn(ctx);
        JSArray targets = call.getArray("targets");
        final int n = targets == null ? 0 : targets.length();
        final JSObject[] results = new JSObject[n];
        Thread[] threads = new Thread[n];

        for (int i = 0; i < n; i++) {
            final int idx = i;
            final JSONObject t = targets.optJSONObject(i);
            threads[i] = new Thread(new Runnable() {
                @Override
                public void run() {
                    JSObject r = new JSObject();
                    String host = t == null ? "" : t.optString("host", "");
                    int port = t == null ? 0 : t.optInt("port", 0);
                    r.put("label", t == null ? "" : t.optString("label", host));
                    r.put("host", host);
                    r.put("port", port);
                    long start = System.currentTimeMillis();
                    Socket s = new Socket();
                    try {
                        s.connect(new InetSocketAddress(host, port), 2500);
                        r.put("ok", true);
                    } catch (Exception e) {
                        r.put("ok", false);
                        r.put("error", e.getClass().getSimpleName()
                                + (e.getMessage() == null ? "" : ": " + e.getMessage()));
                    } finally {
                        try { s.close(); } catch (Exception ignored) { /* nothing to do */ }
                    }
                    r.put("ms", System.currentTimeMillis() - start);
                    results[idx] = r;
                }
            }, "deskbuddy-check-" + i);
            threads[i].start();
        }
        for (int i = 0; i < n; i++) {
            try { threads[i].join(4000); } catch (InterruptedException ignored) { /* carry on */ }
        }

        JSArray list = new JSArray();
        for (JSObject r : results) if (r != null) list.put(r);
        JSObject out = new JSObject();
        out.put("results", list);
        out.put("vpn", NetUtil.vpnActive(ctx));
        out.put("wifi", NetUtil.wifiAvailable(ctx));
        out.put("viaWifi", viaWifi);
        out.put("localNetNeeded", NetUtil.localNetNeeded());
        out.put("localNet", NetUtil.localNetGranted(ctx));
        call.resolve(out);
    }

    @PluginMethod
    public void getPending(PluginCall call) {
        JSObject out = new JSObject();
        JSObject alert = AlertStore.takePending(getContext());
        if (alert != null) out.put("alert", alert);
        call.resolve(out);
    }

    @PluginMethod
    public void status(PluginCall call) {
        Context ctx = getContext();
        String enabled = Settings.Secure.getString(ctx.getContentResolver(), "enabled_notification_listeners");
        boolean listener = enabled != null && enabled.contains(ctx.getPackageName());
        boolean overlay = Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(ctx);
        PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
        boolean battery = pm != null && pm.isIgnoringBatteryOptimizations(ctx.getPackageName());

        JSObject out = new JSObject();
        out.put("listener", listener);
        out.put("overlay", overlay);
        out.put("battery", battery);
        out.put("vpn", NetUtil.vpnActive(ctx));
        out.put("localNetNeeded", NetUtil.localNetNeeded());
        out.put("localNet", NetUtil.localNetGranted(ctx));
        call.resolve(out);
    }

    /** Shows the Android "local network" prompt (Android 17 and up). */
    @PluginMethod
    public void askLocalNet(PluginCall call) {
        boolean granted = NetUtil.localNetGranted(getContext());
        if (!granted) NetUtil.requestLocalNet(getActivity(), true);
        JSObject out = new JSObject();
        out.put("granted", granted);
        out.put("needed", NetUtil.localNetNeeded());
        call.resolve(out);
    }

    /** what: listener, overlay, battery or app */
    @PluginMethod
    public void open(PluginCall call) {
        String what = call.getString("what", "app");
        String pkg = getContext().getPackageName();
        Intent i;
        switch (what) {
            case "listener":
                i = new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS);
                break;
            case "overlay":
                i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + pkg));
                break;
            case "battery":
                i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + pkg));
                break;
            default:
                i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + pkg));
        }
        try {
            getActivity().startActivity(i);
            call.resolve();
        } catch (Exception e) {
            call.reject("Could not open that settings page");
        }
    }
}
