package com.deskbuddy.app;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.rtsp.RtspMediaSource;

import org.json.JSONObject;

/**
 * Full screen live view that plays a camera's RTSP stream straight from the
 * camera over Wi-Fi. No PC and no Tapo app involved.
 */
public class CameraActivity extends Activity {
    static final String EXTRA_NAME = "name";
    static final String EXTRA_ALERT = "alert";

    private static final String TAG = "Deskbuddy";
    private static final int MAX_AUTO_RETRIES = 3;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable closeRunnable = new Runnable() {
        @Override
        public void run() {
            finish();
        }
    };

    private FrameLayout root;
    private SurfaceView surface;
    private TextView status;
    private TextView title;
    private TextView muteBtn;
    private LinearLayout bar;

    private ExoPlayer player;
    private boolean started = false;
    private boolean muted = true;
    private int retries = 0;
    private int videoW = 0;
    private int videoH = 0;

    private String camName = "";
    private String url = null;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        buildUi();
        handleIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
        if (started) startPlayback();
    }

    @Override
    protected void onStart() {
        super.onStart();
        started = true;
        startPlayback();
    }

    @Override
    protected void onStop() {
        super.onStop();
        started = false;
        releasePlayer();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    // ---------------------------------------------------------------- setup

    private void handleIntent(Intent intent) {
        String wanted = intent == null ? "" : intent.getStringExtra(EXTRA_NAME);
        boolean alert = intent != null && intent.getBooleanExtra(EXTRA_ALERT, false);

        JSONObject cam = AlertStore.findCamera(this, wanted);
        camName = cam == null ? (wanted == null ? "" : wanted) : cam.optString("name", wanted);
        url = cam == null ? null : AlertStore.rtspUrl(this, cam);
        title.setText(camName);
        retries = 0;

        handler.removeCallbacks(closeRunnable);
        if (alert) {
            if (AlertStore.prefs(this).getBoolean("overlock", true)) showOverLock(true);
            int secs = AlertStore.prefs(this).getInt("autoclose", 30);
            if (secs > 0) handler.postDelayed(closeRunnable, secs * 1000L);
        }
    }

    private void showOverLock(boolean on) {
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(on);
            setTurnScreenOn(on);
        } else if (on) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                    | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private TextView button(String label) {
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextColor(Color.WHITE);
        t.setTextSize(15);
        t.setPadding(dp(14), dp(10), dp(14), dp(10));
        t.setBackgroundColor(0x99000000);
        return t;
    }

    @SuppressWarnings("deprecation")
    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        surface = new SurfaceView(this);
        root.addView(surface, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER));

        status = new TextView(this);
        status.setTextColor(Color.WHITE);
        status.setTextSize(16);
        status.setGravity(Gravity.CENTER);
        status.setPadding(dp(24), dp(24), dp(24), dp(24));
        status.setText("Connecting...");
        root.addView(status, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        status.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                retries = 0;
                startPlayback();
            }
        });

        bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(12), dp(12), dp(12), dp(12));

        title = new TextView(this);
        title.setTextColor(Color.WHITE);
        title.setTextSize(16);
        bar.addView(title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        muteBtn = button("Sound off");
        muteBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                muted = !muted;
                if (player != null) player.setVolume(muted ? 0f : 1f);
                muteBtn.setText(muted ? "Sound off" : "Sound on");
            }
        });
        LinearLayout.LayoutParams gap = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        gap.rightMargin = dp(8);
        bar.addView(muteBtn, gap);

        TextView close = button("Close");
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        bar.addView(close);

        root.addView(bar, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        // Keep the buttons clear of the status bar and camera cut outs
        root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                bar.setPadding(dp(12) + insets.getSystemWindowInsetLeft(),
                        dp(12) + insets.getSystemWindowInsetTop(),
                        dp(12) + insets.getSystemWindowInsetRight(), dp(12));
                return insets;
            }
        });
        root.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                fitVideo();
            }
        });

        setContentView(root);
    }

    /** Fit the picture inside the screen without stretching it. */
    private void fitVideo() {
        int cw = root.getWidth();
        int ch = root.getHeight();
        if (cw <= 0 || ch <= 0 || videoW <= 0 || videoH <= 0) return;
        float scale = Math.min(cw / (float) videoW, ch / (float) videoH);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                Math.round(videoW * scale), Math.round(videoH * scale), Gravity.CENTER);
        surface.setLayoutParams(lp);
    }

    // ---------------------------------------------------------------- playback

    private void startPlayback() {
        releasePlayer();
        if (url == null) {
            status.setVisibility(View.VISIBLE);
            status.setText("No camera set up for \"" + camName + "\".\nAdd its IP address and camera login in Deskbuddy settings.");
            return;
        }
        status.setVisibility(View.VISIBLE);
        status.setText("Connecting to " + camName + "...");
        videoW = 0;
        videoH = 0;

        try {
            DefaultLoadControl load = new DefaultLoadControl.Builder()
                    .setBufferDurationsMs(500, 2000, 250, 500)
                    .build();
            player = new ExoPlayer.Builder(this).setLoadControl(load).build();
            player.setVideoSurfaceView(surface);
            player.setVolume(muted ? 0f : 1f);
            player.addListener(new Player.Listener() {
                @Override
                public void onRenderedFirstFrame() {
                    retries = 0;
                    status.setVisibility(View.GONE);
                }

                @Override
                public void onVideoSizeChanged(VideoSize size) {
                    videoW = Math.round(size.width * size.pixelWidthHeightRatio);
                    videoH = size.height;
                    fitVideo();
                }

                @Override
                public void onPlayerError(PlaybackException error) {
                    Log.w(TAG, "Camera stream failed: " + error.getErrorCodeName(), error);
                    showError(error);
                }
            });

            RtspMediaSource source = new RtspMediaSource.Factory()
                    .setForceUseRtpTcp(true)
                    .setTimeoutMs(8000)
                    .createMediaSource(MediaItem.fromUri(Uri.parse(url)));
            player.setMediaSource(source);
            player.prepare();
            player.setPlayWhenReady(true);
        } catch (Throwable t) {
            Log.w(TAG, "Could not start the player", t);
            status.setText("Could not start the player.\n" + t.getMessage());
        }
    }

    private void showError(PlaybackException error) {
        releasePlayer();
        if (retries < MAX_AUTO_RETRIES && started) {
            retries++;
            status.setVisibility(View.VISIBLE);
            status.setText("Reconnecting to " + camName + " (" + retries + ")...");
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (started) startPlayback();
                }
            }, 2000);
            return;
        }
        status.setVisibility(View.VISIBLE);
        status.setText("Could not play " + camName + ".\n" + error.getErrorCodeName()
                + "\nCheck the camera IP address and camera login, and that this phone is on your home Wi-Fi."
                + "\nTap here to try again.");
    }

    private void releasePlayer() {
        if (player != null) {
            try {
                player.release();
            } catch (Exception ignored) {
                // nothing to do
            }
            player = null;
        }
    }

    /** Used by the plugin and the alert code to open the view for a camera. */
    static void open(Context ctx, String name, boolean alert) {
        Intent i = new Intent(ctx, CameraActivity.class);
        i.putExtra(EXTRA_NAME, name == null ? "" : name);
        i.putExtra(EXTRA_ALERT, alert);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        ctx.startActivity(i);
    }
}
