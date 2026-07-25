package com.atlassupra.glassesmediasync;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.graphics.Typeface;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

public final class MainActivity extends Activity {
    private static final int REQ = 7001;
    private EditText endpoint;
    private EditText token;
    private EditText filters;
    private TextView status;
    private SharedPreferences prefs;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences("sync", MODE_PRIVATE);
        setContentView(buildUi());
        endpoint.setText(prefs.getString("endpoint", "http://192.168.1.100:8765/upload"));
        token.setText(prefs.getString("token", ""));
        filters.setText(prefs.getString("filters", ""));
        requestPermissionsIfNeeded();
    }

    private ScrollView buildUi() {
        int p = Math.round(20 * getResources().getDisplayMetrics().density);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(p, p, p, p);

        TextView title = new TextView(this);
        title.setText("Glasses Media Sync");
        title.setTextSize(26);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        root.addView(title);

        TextView info = new TextView(this);
        info.setText("Uploads newly imported photos and videos from this phone to the Windows receiver on the same private network.");
        info.setTextSize(15);
        root.addView(info);

        endpoint = field(root, "Receiver URL", "http://PC-IP:8765/upload");
        token = field(root, "Shared token", "Same token shown by the Windows receiver");
        filters = field(root, "Optional path filters", "Meta View, Ray-Ban, Oakley");

        Button save = button(root, "Save settings");
        save.setOnClickListener(v -> save());

        Button start = button(root, "Start automatic monitoring");
        start.setOnClickListener(v -> start(false));

        Button latest = button(root, "Upload latest matching media now");
        latest.setOnClickListener(v -> start(true));

        Button stop = button(root, "Stop monitoring");
        stop.setOnClickListener(v -> {
            Intent i = new Intent(this, MediaSyncService.class).setAction(MediaSyncService.STOP);
            startService(i);
            status.setText("Status: stopped");
        });

        status = new TextView(this);
        status.setText("Status: ready");
        status.setTextSize(15);
        root.addView(status);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(root);
        return scroll;
    }

    private EditText field(LinearLayout root, String label, String hint) {
        TextView l = new TextView(this);
        l.setText(label);
        l.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        root.addView(l);
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setSingleLine(true);
        root.addView(e, new LinearLayout.LayoutParams(-1, -2));
        return e;
    }

    private Button button(LinearLayout root, String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        root.addView(b, new LinearLayout.LayoutParams(-1, -2));
        return b;
    }

    private boolean save() {
        String e = endpoint.getText().toString().trim();
        String t = token.getText().toString().trim();
        if (!(e.startsWith("http://") || e.startsWith("https://"))) {
            status.setText("Status: invalid receiver URL");
            return false;
        }
        if (t.length() < 8) {
            status.setText("Status: token must be at least 8 characters");
            return false;
        }
        prefs.edit().putString("endpoint", e).putString("token", t)
                .putString("filters", filters.getText().toString().trim()).apply();
        status.setText("Status: settings saved");
        return true;
    }

    private void start(boolean latest) {
        if (!hasPermission()) {
            requestPermissionsIfNeeded();
            Toast.makeText(this, "Grant photo and video access first", Toast.LENGTH_LONG).show();
            return;
        }
        if (!save()) return;
        Intent i = new Intent(this, MediaSyncService.class)
                .setAction(latest ? MediaSyncService.UPLOAD_LATEST : MediaSyncService.START);
        startForegroundService(i);
        status.setText(latest ? "Status: uploading latest media" : "Status: monitoring active");
    }

    private boolean hasPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            return checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED
                    || checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED;
        }
        return checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestPermissionsIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{Manifest.permission.READ_MEDIA_IMAGES,
                    Manifest.permission.READ_MEDIA_VIDEO,
                    Manifest.permission.POST_NOTIFICATIONS}, REQ);
        } else {
            requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE}, REQ);
        }
    }
}
