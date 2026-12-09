package com.deskbuddy.app;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.util.Log;

/** Helps the app reach devices on the home network when a VPN is switched on. */
final class NetUtil {
    private static final String TAG = "Deskbuddy";

    private NetUtil() {}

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
