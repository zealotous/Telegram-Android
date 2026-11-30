package org.telegram.messenger;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

public class InstaTestActivity extends Activity {

    private EditText input;
    private TextView status;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Log.d("InstaTest", "onCreate: savedInstanceState=" + savedInstanceState);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        input = new EditText(this);
        input.setHint("Paste Instagram reel URL");
        status = new TextView(this);
        status.setText("Ready");
        Button button = new Button(this);
        button.setText("Download");
        button.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                runDownload();
            }
        });
        layout.addView(input);
        layout.addView(status);
        layout.addView(button);
        setContentView(layout);
        String url = null;
        try {
            Intent intent = getIntent();
            url = intent.getDataString();
            if (url == null) {
                url = intent.getStringExtra("url");
            }
        } catch (Exception e) {
            Log.e("InstaTest", "intent error", e);
        }
        if (url != null) {
            Log.d("InstaTest", "launch url from intent: " + url);
            input.setText(url);
        }
        runDownload();
    }

    private void runDownload() {
        String url = input.getText().toString().trim();
        Log.d("InstaTest", "runDownload url=" + url);
        if (url.isEmpty()) {
            status.setText("EMPTY URL");
            return;
        }
        if (!InstagramDownloader.isInstagramMediaUrl(url)) {
            status.setText("INVALID URL: " + url);
            return;
        }
        status.setText("Resolving: " + url);
        InstagramDownloader.download(this, url, new InstagramDownloader.Callback() {
            @Override
            public void onResolved(int count) {
                Log.d("InstaTest", "onResolved count=" + count);
                runOnUiThread2("RESOLVED count=" + count);
            }

            @Override
            public void onError(String message) {
                Log.d("InstaTest", "onError message=" + message);
                runOnUiThread2("ERROR: " + message);
            }
        });
    }

    private void runOnUiThread2(final String text) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                status.setText(text);
            }
        });
    }
}
