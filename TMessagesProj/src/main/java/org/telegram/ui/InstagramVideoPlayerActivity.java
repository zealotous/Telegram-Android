package org.telegram.ui;

import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.SurfaceTexture;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.media3.common.C;
import androidx.media3.common.Player;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.ui.Components.VideoPlayer;

import java.io.File;

/**
 * Full-screen in-app player for videos downloaded by {@link org.telegram.messenger.InstagramDownloader}.
 * Uses the regular Telegram {@link VideoPlayer} (media3/ExoPlayer), so the file plays with sound and
 * proper audio/video synchronisation instead of a hand-rolled decoder loop.
 */
public class InstagramVideoPlayerActivity extends Activity implements VideoPlayer.VideoPlayerDelegate {

    public static final String EXTRA_VIDEO_PATH = "videoPath";
    public static final String EXTRA_START_POSITION = "startPosition";

    private TextureView textureView;
    private VideoPlayer videoPlayer;
    private SeekBar seekBar;
    private PlayPauseView playButton;
    private TextView timeView;
    private TextView closeButton;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean prepared;
    private boolean dragging;
    private boolean ended;
    private int videoWidth;
    private int videoHeight;
    private long startPosition;
    private float videoPixelRatio = 1f;

    private final Runnable progressRunnable = new Runnable() {
        @Override
        public void run() {
            updateProgress();
            handler.postDelayed(this, 300);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        final String path = getIntent() == null ? null : getIntent().getStringExtra(EXTRA_VIDEO_PATH);
        startPosition = getIntent() == null ? 0 : getIntent().getLongExtra(EXTRA_START_POSITION, 0);
        if (path == null || path.isEmpty() || !new File(path).exists()) {
            finish();
            return;
        }

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        textureView = new TextureView(this);
        textureView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
                prepare(path);
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {
                applyVideoTransform();
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture surface) {
            }
        });
        textureView.setOnClickListener(v -> togglePlayback());
        textureView.addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) ->
                applyVideoTransform());
        root.addView(textureView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        closeButton = new TextView(this);
        closeButton.setText("\u2715");
        closeButton.setTextColor(Color.WHITE);
        closeButton.setTextSize(22);
        closeButton.setGravity(Gravity.CENTER);
        closeButton.setBackgroundColor(0x66000000);
        FrameLayout.LayoutParams closeParams = new FrameLayout.LayoutParams(
                AndroidUtilities.dp(44), AndroidUtilities.dp(44), Gravity.TOP | Gravity.RIGHT);
        closeParams.topMargin = AndroidUtilities.dp(16);
        closeParams.rightMargin = AndroidUtilities.dp(16);
        closeButton.setOnClickListener(v -> finish());
        root.addView(closeButton, closeParams);

        FrameLayout bottomPanel = new FrameLayout(this);
        bottomPanel.setBackgroundColor(0x66000000);
        FrameLayout.LayoutParams bottomParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, AndroidUtilities.dp(64), Gravity.BOTTOM);
        root.addView(bottomPanel, bottomParams);

        playButton = new PlayPauseView(this);
        FrameLayout.LayoutParams playParams = new FrameLayout.LayoutParams(
                AndroidUtilities.dp(48), AndroidUtilities.dp(48), Gravity.LEFT | Gravity.CENTER_VERTICAL);
        playParams.leftMargin = AndroidUtilities.dp(4);
        playButton.setOnClickListener(v -> togglePlayback());
        bottomPanel.addView(playButton, playParams);

        timeView = new TextView(this);
        timeView.setTextColor(Color.WHITE);
        timeView.setTextSize(12);
        timeView.setGravity(Gravity.RIGHT | Gravity.CENTER_VERTICAL);
        FrameLayout.LayoutParams timeParams = new FrameLayout.LayoutParams(
                AndroidUtilities.dp(96), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.RIGHT | Gravity.CENTER_VERTICAL);
        timeParams.rightMargin = AndroidUtilities.dp(8);
        bottomPanel.addView(timeView, timeParams);

        seekBar = new SeekBar(this);
        seekBar.setProgressTintList(ColorStateList.valueOf(Color.WHITE));
        seekBar.setThumbTintList(ColorStateList.valueOf(Color.WHITE));
        FrameLayout.LayoutParams seekParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, AndroidUtilities.dp(40), Gravity.CENTER_VERTICAL);
        seekParams.leftMargin = AndroidUtilities.dp(52);
        seekParams.rightMargin = AndroidUtilities.dp(104);
        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (fromUser) {
                    updateTimeLabel(progress, getDurationMs());
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
                dragging = true;
                handler.removeCallbacks(progressRunnable);
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
                dragging = false;
                if (videoPlayer != null) {
                    videoPlayer.seekTo(bar.getProgress());
                }
                handler.post(progressRunnable);
            }
        });
        bottomPanel.addView(seekBar, seekParams);

        setContentView(root);

        videoPlayer = new VideoPlayer();
        videoPlayer.setDelegate(this);
        videoPlayer.setTextureView(textureView);
        handler.post(progressRunnable);
    }

    private void prepare(String path) {
        if (prepared || videoPlayer == null) {
            return;
        }
        prepared = true;
        try {
            videoPlayer.preparePlayer(Uri.fromFile(new File(path)), "other");
            videoPlayer.setLooping(false);
            if (startPosition > 0) {
                videoPlayer.seekTo(startPosition);
            }
            videoPlayer.play();
        } catch (Exception e) {
            FileLog.e(e);
            onError(videoPlayer, e);
        }
    }

    private void togglePlayback() {
        if (videoPlayer == null) {
            return;
        }
        if (ended) {
            ended = false;
            videoPlayer.seekTo(0);
            videoPlayer.play();
            return;
        }
        if (videoPlayer.isPlaying()) {
            videoPlayer.pause();
        } else {
            videoPlayer.play();
        }
        updatePlayButton();
    }

    private void updateProgress() {
        if (videoPlayer == null) {
            return;
        }
        final long duration = getDurationMs();
        if (duration > 0) {
            seekBar.setMax((int) duration);
            if (!dragging) {
                final int position = (int) Math.min(videoPlayer.getCurrentPosition(), duration);
                seekBar.setProgress(position);
                updateTimeLabel(position, duration);
            }
        }
        updatePlayButton();
    }

    private long getDurationMs() {
        if (videoPlayer == null) {
            return 0;
        }
        final long duration = videoPlayer.getDuration();
        return duration == C.TIME_UNSET ? 0 : duration;
    }

    private void updateTimeLabel(long position, long duration) {
        if (timeView == null) {
            return;
        }
        timeView.setText(AndroidUtilities.formatDuration((int) (position / 1000), false)
                + " / " + AndroidUtilities.formatDuration((int) (duration / 1000), false));
    }

    private void updatePlayButton() {
        if (playButton == null || videoPlayer == null) {
            return;
        }
        playButton.setPlaying(!ended && videoPlayer.isPlaying());
    }

    private void applyVideoTransform() {
        if (textureView == null || videoWidth <= 0 || videoHeight <= 0) {
            return;
        }
        final int viewWidth = textureView.getWidth();
        final int viewHeight = textureView.getHeight();
        if (viewWidth <= 0 || viewHeight <= 0) {
            return;
        }
        final float videoAspect = (videoWidth * videoPixelRatio) / (float) videoHeight;
        final float viewAspect = viewWidth / (float) viewHeight;
        float scaleX = 1f;
        float scaleY = 1f;
        if (videoAspect > viewAspect) {
            scaleY = viewAspect / videoAspect;
        } else if (videoAspect < viewAspect) {
            scaleX = videoAspect / viewAspect;
        }
        Matrix matrix = new Matrix();
        matrix.setScale(scaleX, scaleY, viewWidth / 2f, viewHeight / 2f);
        textureView.setTransform(matrix);
    }

    private static class PlayPauseView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private boolean playing = true;

        PlayPauseView(Context context) {
            super(context);
            paint.setColor(Color.WHITE);
        }

        void setPlaying(boolean playing) {
            if (this.playing != playing) {
                this.playing = playing;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            final float size = Math.min(getWidth(), getHeight()) * 0.34f;
            final float cx = getWidth() / 2f;
            final float cy = getHeight() / 2f;
            if (playing) {
                final float barWidth = size * 0.30f;
                final float gap = size * 0.22f;
                canvas.drawRoundRect(cx - gap - barWidth / 2f, cy - size / 2f, cx - gap + barWidth / 2f, cy + size / 2f, 2, 2, paint);
                canvas.drawRoundRect(cx + gap - barWidth / 2f, cy - size / 2f, cx + gap + barWidth / 2f, cy + size / 2f, 2, 2, paint);
            } else {
                path.reset();
                path.moveTo(cx - size * 0.35f, cy - size / 2f);
                path.lineTo(cx + size * 0.55f, cy);
                path.lineTo(cx - size * 0.35f, cy + size / 2f);
                path.close();
                canvas.drawPath(path, paint);
            }
        }
    }

    @Override
    public void onStateChanged(boolean playWhenReady, int playbackState) {
        ended = playbackState == Player.STATE_ENDED;
        if (ended) {
            updateProgress();
        }
        updatePlayButton();
    }

    @Override
    public void onError(VideoPlayer player, Exception e) {
        FileLog.e(e);
        Toast.makeText(this, "Could not play this video", Toast.LENGTH_LONG).show();
        finish();
    }

    @Override
    public void onVideoSizeChanged(int width, int height, int unappliedRotationDegrees, float pixelWidthHeightRatio) {
        videoWidth = width;
        videoHeight = height;
        videoPixelRatio = pixelWidthHeightRatio > 0 ? pixelWidthHeightRatio : 1f;
        applyVideoTransform();
    }

    @Override
    public void onRenderedFirstFrame() {
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (videoPlayer != null) {
            videoPlayer.pause();
        }
        updatePlayButton();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (videoPlayer != null) {
            videoPlayer.releasePlayer(false);
            videoPlayer = null;
        }
        super.onDestroy();
    }
}
