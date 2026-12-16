package com.kairo.mobile;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognizerIntent;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;
import org.json.JSONArray;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

public class MainActivity extends Activity {
    private static final int SPEECH_REQUEST = 41;
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();
    private EditText endpoint;
    private EditText code;
    private EditText command;
    private TextView status;

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        endpoint = new EditText(this);
        endpoint.setSingleLine(true);
        endpoint.setHint("http://KAIRO-PC-VPN-IP:8765");
        endpoint.setText(getSharedPreferences("kairo_mobile", MODE_PRIVATE).getString("endpoint", ""));
        code = new EditText(this);
        code.setSingleLine(true);
        code.setHint("One-time pairing code");
        command = new EditText(this);
        command.setHint("Ask KAIRO anything...");
        status = new TextView(this);
        status.setTextColor(0xff3ee0ff);
        status.setTextSize(16);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(24, 32, 24, 24);
        root.setBackgroundColor(0xff050d16);
        root.addView(label("KAIRO MOBILE"));
        root.addView(endpoint, match());
        root.addView(code, match());
        root.addView(button("PAIR", v -> pair()));
        root.addView(status, match());
        root.addView(command, match());
        root.addView(button("ASK KAIRO", v -> sendCommand()));
        root.addView(button("SPEAK", v -> startSpeech()));
        root.addView(button("MUTE / UNMUTE", v -> post("/api/mute", new JSONObject(), result -> showStatus(result.optBoolean("muted") ? "Microphone muted" : "Microphone on"))));
        root.addView(button("STOP SPEAKING", v -> post("/api/stop", new JSONObject(), result -> showStatus("Stopped"))));
        setContentView(root);
        refreshStatus();
    }

    private TextView label(String text) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextColor(0xff3ee0ff);
        view.setTextSize(22);
        view.setPadding(0, 0, 0, 18);
        return view;
    }

    private LinearLayout.LayoutParams match() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private Button button(String text, android.view.View.OnClickListener action) {
        Button button = new Button(this);
        button.setText(text);
        button.setOnClickListener(action);
        return button;
    }

    private String baseUrl() {
        return endpoint.getText().toString().trim().replaceAll("/+$", "");
    }

    private void pair() {
        String base = baseUrl();
        getSharedPreferences("kairo_mobile", MODE_PRIVATE).edit().putString("endpoint", base).apply();
        JSONObject body = new JSONObject();
        try {
            body.put("code", code.getText().toString().trim().toUpperCase(Locale.ROOT));
        } catch (Exception e) {
            showStatus("Couldn't prepare pairing request.");
            return;
        }
        request(base + "/api/pair", "POST", body, null, result -> {
            getSharedPreferences("kairo_mobile", MODE_PRIVATE).edit().putString("token", result.optString("token")).apply();
            code.setText("");
            showStatus("Paired. KAIRO is ready.");
            refreshStatus();
            sendBroadcast(new Intent(this, KairoWidget.class).setAction("com.kairo.mobile.REFRESH"));
        });
    }

    private void sendCommand() {
        String text = command.getText().toString().trim();
        if (text.isEmpty()) return;
        JSONObject body = new JSONObject();
        try {
            body.put("text", text);
        } catch (Exception e) {
            showStatus("Couldn't prepare command.");
            return;
        }
        readEvents(0, earlier -> {
            long cursor = latestEventId(earlier);
            post("/api/command", body, result -> {
                command.setText("");
                showStatus("KAIRO is thinking...");
                pollReply(cursor, 0);
            });
        });
    }

    private long latestEventId(JSONArray events) {
        long latest = 0;
        for (int i = 0; i < events.length(); i++) {
            JSONObject event = events.optJSONObject(i);
            if (event != null) latest = Math.max(latest, event.optLong("id", 0));
        }
        return latest;
    }

    private void pollReply(long cursor, int attempts) {
        readEvents(cursor, events -> {
            long nextCursor = cursor;
            for (int i = 0; i < events.length(); i++) {
                JSONObject event = events.optJSONObject(i);
                if (event == null) continue;
                nextCursor = Math.max(nextCursor, event.optLong("id", cursor));
                if ("kairo".equals(event.optString("kind"))) {
                    showStatus(event.optString("text", "KAIRO replied."));
                    return;
                }
            }
            if (attempts >= 30) {
                showStatus("Sent. KAIRO's reply is not available in the activity feed.");
                return;
            }
            long next = nextCursor;
            new Handler(Looper.getMainLooper()).postDelayed(() -> pollReply(next, attempts + 1), 2000);
        });
    }

    private void readEvents(long after, Consumer<JSONArray> success) {
        String base = baseUrl();
        if (base.isEmpty()) {
            showStatus("Enter the KAIRO PC VPN address first.");
            return;
        }
        String token = getSharedPreferences("kairo_mobile", MODE_PRIVATE).getString("token", "");
        EXECUTOR.execute(() -> {
            try {
                HttpURLConnection connection = (HttpURLConnection) new URL(
                        base + "/api/events?after=" + after).openConnection();
                connection.setConnectTimeout(8000);
                connection.setReadTimeout(12000);
                connection.setRequestProperty("Authorization", "Bearer " + token);
                InputStream stream = connection.getInputStream();
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                byte[] buffer = new byte[4096];
                int count;
                while ((count = stream.read(buffer)) != -1) bytes.write(buffer, 0, count);
                JSONArray events = new JSONArray(new String(bytes.toByteArray(), StandardCharsets.UTF_8));
                connection.disconnect();
                runOnUiThread(() -> success.accept(events));
            } catch (Exception e) {
                runOnUiThread(() -> showStatus(e.getMessage() == null ? "Couldn't fetch KAIRO's reply." : e.getMessage()));
            }
        });
    }

    private void startSpeech() {
        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault());
        try {
            startActivityForResult(intent, SPEECH_REQUEST);
        } catch (android.content.ActivityNotFoundException e) {
            Toast.makeText(this, "Speech recognition isn't available on this phone.", Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == SPEECH_REQUEST && resultCode == RESULT_OK && data != null) {
            ArrayList<String> results = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
            if (results != null && !results.isEmpty()) {
                command.setText(results.get(0));
                sendCommand();
            }
        }
    }

    private void refreshStatus() {
        get("/api/state", result -> showStatus(result.optString("state", "Connected") + " · " + result.optString("ai", "KAIRO")));
    }

    private void post(String path, JSONObject body, Success success) {
        post(path, body, success, true);
    }

    private void post(String path, JSONObject body, Success success, boolean needsAuth) {
        request(baseUrl() + path, "POST", body,
                needsAuth ? getSharedPreferences("kairo_mobile", MODE_PRIVATE).getString("token", null) : null, success);
    }

    private void get(String path, Success success) {
        request(baseUrl() + path, "GET", null, getSharedPreferences("kairo_mobile", MODE_PRIVATE).getString("token", null), success);
    }

    private void request(String url, String method, JSONObject body, String token, Success success) {
        if (baseUrl().isEmpty()) {
            showStatus("Enter the KAIRO PC VPN address first.");
            return;
        }
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            showStatus("Use a full HTTP or HTTPS address.");
            return;
        }
        EXECUTOR.execute(() -> {
            try {
                HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
                connection.setRequestMethod(method);
                connection.setConnectTimeout(8000);
                connection.setReadTimeout(12000);
                connection.setRequestProperty("Accept", "application/json");
                if (token != null && !token.isEmpty()) connection.setRequestProperty("Authorization", "Bearer " + token);
                if (body != null) {
                    connection.setDoOutput(true);
                    connection.setRequestProperty("Content-Type", "application/json");
                    connection.setRequestProperty("X-Requested-By", "kairo-dashboard");
                    connection.getOutputStream().write(body.toString().getBytes(StandardCharsets.UTF_8));
                }
                int statusCode = connection.getResponseCode();
                InputStream stream = statusCode < 400 ? connection.getInputStream() : connection.getErrorStream();
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                byte[] buffer = new byte[4096];
                int count;
                while ((count = stream.read(buffer)) != -1) bytes.write(buffer, 0, count);
                JSONObject result = new JSONObject(new String(bytes.toByteArray(), StandardCharsets.UTF_8));
                connection.disconnect();
                if (statusCode < 200 || statusCode >= 300) throw new IllegalStateException(result.optString("error", "Request failed (" + statusCode + ")."));
                runOnUiThread(() -> success.accept(result));
            } catch (Exception e) {
                runOnUiThread(() -> showStatus(e.getMessage() == null ? "KAIRO is unreachable." : e.getMessage()));
            }
        });
    }

    private void showStatus(String text) {
        status.setText(text);
    }

    private interface Success {
        void accept(JSONObject result);
    }
}
