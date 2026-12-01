package org.telegram.ui;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.video.MediaCodecPlayer;

/**
 * Full-screen in-app player for videos downloaded by {@link org.telegram.messenger.InstagramDownloader}.
 * Decodes through {@link MediaCodecPlayer} straight into a {@link SurfaceView}, so the downloaded
 * file is played by Telegram itself instead of an external app.
 */
public class InstagramVideoPlayerActivity extends Activity {

    public static final String EXTRA_VIDEO_PATH = "videoPath";

    private SurfaceView surfaceView;
    private Thread playbackThread;
    private volatile boolean stopping;
    private MediaCodecPlayer player;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        final String path = getIntent() == null ? null : getIntent().getStringExtra(EXTRA_VIDEO_PATH);
        if (path == null || path.isEmpty()) {
            finish();
            return;
        }

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        surfaceView = new SurfaceView(this);
        root.addView(surfaceView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        TextView close = new TextView(this);
        close.setText("\u2715");
        close.setTextColor(Color.WHITE);
        close.setTextSize(24);
        close.setGravity(Gravity.CENTER);
        close.setBackgroundColor(0x66000000);
        FrameLayout.LayoutParams closeParams = new FrameLayout.LayoutParams(
                AndroidUtilities.dp(48), AndroidUtilities.dp(48), Gravity.TOP | Gravity.RIGHT);
        closeParams.topMargin = AndroidUtilities.dp(16);
        closeParams.rightMargin = AndroidUtilities.dp(16);
        close.setOnClickListener(v -> finish());
        root.addView(close, closeParams);

        setContentView(root);

        surfaceView.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder holder) {
                startPlayback(holder.getSurface(), path);
            }

            @Override
            public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
            }

            @Override
            public void surfaceDestroyed(SurfaceHolder holder) {
                stopPlayback();
            }
        });
    }

    private void startPlayback(final android.view.Surface surface, final String path) {
        stopPlayback();
        stopping = false;
        playbackThread = new Thread(() -> {
            MediaCodecPlayer localPlayer = null;
            try {
                localPlayer = new MediaCodecPlayer(path, surface);
                player = localPlayer;
                final long start = SystemClock.elapsedRealtime();
                long last = -1;
                long lastProgress = start;
                while (!stopping) {
                    final long t = SystemClock.elapsedRealtime() - start;
                    if (t <= last) {
                        Thread.sleep(1);
                        continue;
                    }
                    last = t;
                    if (localPlayer.ensure(t)) {
                        lastProgress = SystemClock.elapsedRealtime();
                    } else {
                        // ensure() returns false both when the stream ended and when the decoder
                        // already presented a frame ahead of the requested time. Only stop on a
                        // real end of stream (or if the decoder stalls for a long time).
                        if (localPlayer.isDone()) {
                            break;
                        }
                        if (SystemClock.elapsedRealtime() - lastProgress > 10_000) {
                            break;
                        }
                        Thread.sleep(10);
                    }
                }
            } catch (InterruptedException ignore) {
                // activity is closing
            } catch (Exception e) {
                FileLog.e(e);
            } finally {
                player = null;
                try {
                    if (localPlayer != null) {
                        localPlayer.release();
                    }
                } catch (Exception ignore) {
                }
            }
        }, "InstagramVideoPlayer");
        playbackThread.start();
    }

    private void stopPlayback() {
        stopping = true;
        Thread thread = playbackThread;
        playbackThread = null;
        if (thread != null) {
            try {
                thread.join(1000);
            } catch (InterruptedException ignore) {
            }
        }
    }

    @Override
    protected void onDestroy() {
        stopPlayback();
        super.onDestroy();
    }
}
