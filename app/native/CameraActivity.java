package com.deskbuddy.app;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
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

import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.Tracks;
import androidx.media3.common.VideoSize;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.rtsp.RtspMediaSource;

import org.json.JSONObject;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Locale;

/**
 * Full screen live view that plays a camera's RTSP stream straight from the
 * camera over Wi-Fi. No PC and no Tapo app involved.
 *
 * While it is connecting it shows a short log, so a stuck connection says why.
 * If the first stream gives no picture it tries the other one.
 */
public class CameraActivity extends Activity {
    static final String EXTRA_NAME = "name";
    static final String EXTRA_ALERT = "alert";

    private static final String TAG = "Deskbuddy";
    private static final long NO_PICTURE_MS = 10000;
    private static final int MAX_RECONNECTS = 3;
    private static final int LOG_LINES = 12;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable closeRunnable = new Runnable() {
        @Override
        public void run() {
            finish();
        }
    };
    private final Runnable noPicture = new Runnable() {
        @Override
        public void run() {
            if (!gotFrame && player != null) {
                log("No picture after " + (NO_PICTURE_MS / 1000) + " s");
                nextAttemptOrFail("No picture was received.");
            }
        }
    };

    private FrameLayout root;
    private SurfaceView surface;
    private TextView status;
    private TextView logView;
    private TextView title;
    private TextView muteBtn;
    private LinearLayout bar;

    private ExoPlayer player;
    private boolean started = false;
    private boolean muted = true;
    private boolean gotFrame = false;
    private int reconnects = 0;
    private int token = 0;
    private int attemptIdx = 0;
    private int videoW = 0;
    private int videoH = 0;
    private long t0 = 0;
    private final ArrayList<String> lines = new ArrayList<String>();

    private String camName = "";
    private JSONObject cam = null;
    private String ip = "";
    private String[] streams = new String[] {"stream1", "stream2"};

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

    private String versionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        started = false;
        token++;
        handler.removeCallbacks(noPicture);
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

        cam = AlertStore.findCamera(this, wanted);
        camName = cam == null ? (wanted == null ? "" : wanted) : cam.optString("name", wanted);
        ip = cam == null ? "" : cam.optString("ip", "").trim();
        boolean low = "low".equals(AlertStore.prefs(this).getString("directQuality", "high"));
        streams = low ? new String[] {"stream2", "stream1"} : new String[] {"stream1", "stream2"};
        title.setText(camName);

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
                startPlayback();
            }
        });

        logView = new TextView(this);
        logView.setTextColor(0xCCFFFFFF);
        logView.setBackgroundColor(0x66000000);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextSize(11);
        logView.setPadding(dp(10), dp(8), dp(10), dp(8));
        root.addView(logView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));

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

    // ---------------------------------------------------------------- on screen log

    private void log(String text) {
        float secs = (System.currentTimeMillis() - t0) / 1000f;
        lines.add(String.format(Locale.US, "%4.1fs %s", secs, text));
        while (lines.size() > LOG_LINES) lines.remove(0);
        StringBuilder sb = new StringBuilder();
        for (String l : lines) sb.append(l).append('\n');
        logView.setText(sb.toString().trim());
        Log.i(TAG, "camera: " + text);
    }

    private void showStatus(String text) {
        status.setText(text);
        status.setVisibility(View.VISIBLE);
        logView.setVisibility(View.VISIBLE);
    }

    private static String describe(PlaybackException e) {
        StringBuilder sb = new StringBuilder(e.getErrorCodeName());
        if (e.getMessage() != null) sb.append(": ").append(e.getMessage());
        Throwable c = e.getCause();
        if (c != null && c.getMessage() != null) sb.append(" (").append(c.getMessage()).append(")");
        return sb.toString();
    }

    private static String stateName(int st) {
        switch (st) {
            case Player.STATE_IDLE: return "idle";
            case Player.STATE_BUFFERING: return "buffering";
            case Player.STATE_READY: return "ready";
            case Player.STATE_ENDED: return "ended";
            default: return String.valueOf(st);
        }
    }

    // ---------------------------------------------------------------- playback

    /** Start again from the beginning, with the preferred stream. */
    private void startPlayback() {
        token++;
        releasePlayer();
        handler.removeCallbacks(noPicture);
        lines.clear();
        t0 = System.currentTimeMillis();
        gotFrame = false;
        reconnects = 0;
        videoW = 0;
        videoH = 0;
        boolean viaWifi = NetUtil.useWifiIfVpn(this);
        log("Deskbuddy " + versionName() + (NetUtil.vpnActive(this) ? ", VPN on" : ", no VPN")
                + (viaWifi ? " (using Wi-Fi directly)" : "")
                + (NetUtil.localNetNeeded()
                        ? (NetUtil.localNetGranted(this) ? ", local network OK" : ", LOCAL NETWORK BLOCKED")
                        : ""));
        if (cam == null) {
            showStatus("No camera set up for \"" + camName + "\".\nAdd its IP address and camera login in Deskbuddy settings.");
            return;
        }
        begin(0);
    }

    private void begin(int idx) {
        attemptIdx = idx;
        final int tk = ++token;
        releasePlayer();
        handler.removeCallbacks(noPicture);
        showStatus("Connecting to " + camName + " (" + streams[idx] + ")...");
        log("Trying " + streams[idx] + " on " + ip);

        if (idx != 0) {
            startPlayer(tk);
            return;
        }

        // A wrong address or Wi-Fi that hides the camera would otherwise leave the
        // player waiting a long time, so check the RTSP port first.
        final String host = ip;
        new Thread(new Runnable() {
            @Override
            public void run() {
                long s = System.currentTimeMillis();
                String err = null;
                Socket sock = new Socket();
                try {
                    sock.connect(new InetSocketAddress(host, 554), 2500);
                } catch (Exception e) {
                    err = e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
                } finally {
                    try { sock.close(); } catch (Exception ignored) { /* nothing to do */ }
                }
                final long ms = System.currentTimeMillis() - s;
                final String failure = err;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (tk != token || !started) return;
                        if (failure != null) {
                            log("Port 554 on " + host + " not reachable (" + failure + ")");
                            fail("Cannot reach the camera at " + host + ".\nCheck the IP address, that this phone is on the same Wi-Fi as the camera, and that the router is not isolating Wi-Fi devices.\nTap here to try again.");
                        } else {
                            log("Port 554 open (" + ms + " ms)");
                            startPlayer(tk);
                        }
                    }
                });
            }
        }, "deskbuddy-cam-check").start();
    }

    private void startPlayer(int tk) {
        if (tk != token || cam == null) return;
        String stream = streams[attemptIdx];
        try {
            String shown = AlertStore.rtspUrl(cam, stream).replaceAll("://([^:@/]*):[^@]*@", "://$1:****@");
            log(shown);

            DefaultLoadControl load = new DefaultLoadControl.Builder()
                    .setBufferDurationsMs(500, 2000, 250, 500)
                    .build();
            player = new ExoPlayer.Builder(this).setLoadControl(load).build();
            player.setVideoSurfaceView(surface);
            player.setVolume(muted ? 0f : 1f);
            player.addListener(new Player.Listener() {
                @Override
                public void onPlaybackStateChanged(int state) {
                    log("State: " + stateName(state));
                }

                @Override
                public void onTracksChanged(Tracks tracks) {
                    StringBuilder sb = new StringBuilder();
                    for (Tracks.Group g : tracks.getGroups()) {
                        if (g.length == 0) continue;
                        Format f = g.getTrackFormat(0);
                        if (sb.length() > 0) sb.append(", ");
                        sb.append(f.sampleMimeType);
                        if (f.width > 0) sb.append(' ').append(f.width).append('x').append(f.height);
                        if (!g.isSupported()) sb.append(" (not supported)");
                    }
                    log("Tracks: " + (sb.length() == 0 ? "none yet" : sb.toString()));
                }

                @Override
                public void onRenderedFirstFrame() {
                    gotFrame = true;
                    handler.removeCallbacks(noPicture);
                    log("First picture");
                    status.setVisibility(View.GONE);
                    logView.setVisibility(View.GONE);
                }

                @Override
                public void onVideoSizeChanged(VideoSize size) {
                    videoW = Math.round(size.width * size.pixelWidthHeightRatio);
                    videoH = size.height;
                    fitVideo();
                }

                @Override
                public void onPlayerError(PlaybackException error) {
                    Log.w(TAG, "Camera stream failed", error);
                    log("Error: " + describe(error));
                    handleError(error);
                }
            });

            RtspMediaSource source = new RtspMediaSource.Factory()
                    .setForceUseRtpTcp(true)
                    .setTimeoutMs(8000)
                    .createMediaSource(MediaItem.fromUri(Uri.parse(AlertStore.rtspUrl(cam, stream))));
            player.setMediaSource(source);
            player.prepare();
            player.setPlayWhenReady(true);
            handler.postDelayed(noPicture, NO_PICTURE_MS);
        } catch (Throwable t) {
            Log.w(TAG, "Could not start the player", t);
            log("Could not start the player: " + t);
            fail("Could not start the player.\n" + t.getMessage() + "\nTap here to try again.");
        }
    }

    private void handleError(PlaybackException error) {
        handler.removeCallbacks(noPicture);
        if (gotFrame && reconnects < MAX_RECONNECTS && started) {
            // The picture was working and then dropped: reconnect to the same stream
            reconnects++;
            gotFrame = false;
            releasePlayer();
            showStatus("Reconnecting to " + camName + " (" + reconnects + ")...");
            final int tk = token;
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (tk == token && started) begin(attemptIdx);
                }
            }, 1500);
            return;
        }
        nextAttemptOrFail(describe(error));
    }

    private void nextAttemptOrFail(String why) {
        releasePlayer();
        handler.removeCallbacks(noPicture);
        if (attemptIdx + 1 < streams.length) {
            log("Trying the other stream");
            begin(attemptIdx + 1);
        } else {
            fail("Could not play " + camName + ".\n" + why
                    + "\nCheck the camera IP address and the camera account login, then tap here to try again.");
        }
    }

    private void fail(String message) {
        token++;
        releasePlayer();
        handler.removeCallbacks(noPicture);
        showStatus(message);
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
