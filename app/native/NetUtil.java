package com.deskbuddy.app;

import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.util.Log;

/** Helps the app reach devices on the home network when a VPN is switched on. */
final class NetUtil {
    private static final String TAG = "Deskbuddy";

    private NetUtil() {}

    /** Android 17 and up blocks traffic to devices on the home network unless this is granted. */
    static final String LOCAL_NET = "android.permission.ACCESS_LOCAL_NETWORK";
    static final int LOCAL_NET_CODE = 4137;
    private static boolean askedThisLaunch = false;

    static boolean localNetNeeded() {
        return Build.VERSION.SDK_INT >= 37;
    }

    static boolean localNetGranted(Context ctx) {
        return !localNetNeeded()
                || ctx.checkSelfPermission(LOCAL_NET) == PackageManager.PERMISSION_GRANTED;
    }

    /** Shows the Android prompt. Only once per launch unless force is set. */
    static void requestLocalNet(Activity a, boolean force) {
        if (localNetGranted(a)) return;
        if (askedThisLaunch && !force) return;
        askedThisLaunch = true;
        try {
            a.requestPermissions(new String[] {LOCAL_NET}, LOCAL_NET_CODE);
        } catch (Exception e) {
            Log.w(TAG, "Could not ask for local network access", e);
        }
    }

    private static ConnectivityManager cm(Context ctx) {
        return (ConnectivityManager) ctx.getApplicationContext().getSystemService(Context.CONNECTIVITY_SERVICE);
    }

    /** Is a VPN carrying this phone's traffic right now? */
    static boolean vpnActive(Context ctx) {
        try {
            ConnectivityManager cm = cm(ctx);
            if (cm == null) return false;
            Network active = cm.getActiveNetwork();
            NetworkCapabilities caps = active == null ? null : cm.getNetworkCapabilities(active);
            return caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
        } catch (Exception e) {
            return false;
        }
    }

    /** Is the phone on Wi-Fi (underneath any VPN)? */
    @SuppressWarnings("deprecation")
    static boolean wifiAvailable(Context ctx) {
        return wifiNetwork(ctx) != null;
    }

    @SuppressWarnings("deprecation")
    private static Network wifiNetwork(Context ctx) {
        try {
            ConnectivityManager cm = cm(ctx);
            if (cm == null) return null;
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities c = cm.getNetworkCapabilities(n);
                if (c != null && c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                        && !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    return n;
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Could not look for the Wi-Fi network", e);
        }
        return null;
    }

    /**
     * With a VPN on, traffic to the home network can be sent down the VPN and go
     * nowhere. While a VPN is active, send this app's traffic over the Wi-Fi
     * directly instead. Returns true if it did that.
     */
    static boolean useWifiIfVpn(Context ctx) {
        try {
            ConnectivityManager cm = cm(ctx);
            if (cm == null) return false;
            if (!vpnActive(ctx)) {
                cm.bindProcessToNetwork(null);
                return false;
            }
            Network wifi = wifiNetwork(ctx);
            if (wifi == null) return false;
            cm.bindProcessToNetwork(wifi);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "Could not switch to the Wi-Fi network", e);
            return false;
        }
    }
}
