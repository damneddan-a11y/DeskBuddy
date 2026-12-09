package com.deskbuddy.app;

import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.view.WindowManager;

import androidx.activity.EdgeToEdge;

import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        registerPlugin(DeskbuddyPlugin.class);
        super.onCreate(savedInstanceState);
        EdgeToEdge.enable(this);
        NetUtil.useWifiIfVpn(this);
        applyOverLock();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        applyOverLock();
    }

    @Override
    public void onResume() {
        super.onResume();
        NetUtil.useWifiIfVpn(this);
        NetUtil.requestLocalNet(this, false);
        applyOverLock();
    }

    /**
     * Only for a short while after a Tapo alert: show over the lock screen and
     * turn the screen on. At any other time the app behaves like a normal app.
     */
    private void applyOverLock() {
        boolean on = System.currentTimeMillis() < AlertStore.overLockUntil;
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(on);
            setTurnScreenOn(on);
        } else {
            int flags = WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                    | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON;
            if (on) getWindow().addFlags(flags);
            else getWindow().clearFlags(flags);
        }
    }
}
