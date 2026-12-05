package org.telegram.messenger;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;

/** Stand-alone harness for the YouTube downloader (not part of the Telegram Light app). */
public class YoutubeTestActivity extends Activity {

    private static final String TAG = "YoutubeTest";
    private EditText input;
    private TextView status;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        final ScrollView scroll = new ScrollView(this);
        final LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(16), dp(24), dp(16), dp(24));
        scroll.addView(layout, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(scroll);

        final TextView title = new TextView(this);
        title.setText("YouTube downloader test");
        title.setTextSize(20);
        layout.addView(title);

        input = new EditText(this);
        input.setSingleLine(false);
        input.setText("https://youtu.be/fbvX3elSaaY?t=25");
        layout.addView(input, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final Button download = new Button(this);
        download.setText("Download");
        download.setOnClickListener(v -> runDownload());
        layout.addView(download);

        final Button resolve = new Button(this);
        resolve.setText("Resolve info");
        resolve.setOnClickListener(v -> {
            final String url = input.getText().toString().trim();
            setStatus("Resolving...");
            new Thread(() -> {
                final String info = YoutubeDownloader.resolveInfo(url);
                Log.d(TAG, "info " + info);
                setStatus(info);
            }).start();
        });
        layout.addView(resolve);

        final Button cached = new Button(this);
        cached.setText("Open cached");
        cached.setOnClickListener(v -> {
            final boolean opened = YoutubeDownloader.openCached(this, input.getText().toString().trim());
            setStatus(opened ? "Opened cached video" : "Nothing cached");
        });
        layout.addView(cached);

        status = new TextView(this);
        status.setText("Ready");
        status.setGravity(Gravity.START);
        status.setTextIsSelectable(true);
        layout.addView(status);

        String url = null;
        if (getIntent() != null) {
            url = getIntent().getStringExtra("url");
            if (url == null && getIntent().getDataString() != null) {
                url = getIntent().getDataString();
            }
        }
        if (url != null) {
            input.setText(url);
        }
    }

    private void runDownload() {
        final String url = input.getText().toString().trim();
        Log.d(TAG, "download " + url);
        setStatus("Resolving " + url);
        YoutubeDownloader.download(this, url, new YoutubeDownloader.Callback() {
            @Override
            public void onResolved(int count) {
                final File file = YoutubeDownloader.getCachedVideo(YoutubeTestActivity.this, url);
                final String text = count < 0 ? "Cached: " + (file == null ? "?" : file.getAbsolutePath()) : "Download finished: " + (file == null ? "?" : file.getAbsolutePath());
                Log.d(TAG, text);
                setStatus(text);
            }

            @Override
            public void onError(String message) {
                Log.d(TAG, "error " + message);
                setStatus("ERROR: " + message);
            }
        });
    }

    private void setStatus(String text) {
        runOnUiThread(() -> status.setText(text));
    }

    private int dp(float value) {
        return (int) (getResources().getDisplayMetrics().density * value + 0.5f);
    }
}
