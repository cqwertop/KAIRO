package com.kairo.standalone;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/** Small JSON-over-HTTP helper. Blocking: call it from a background thread. */
final class Http {
    private Http() {
    }

    /** The server answered, but with an error status. */
    static final class HttpError extends IOException {
        final int code;
        final String body;

        HttpError(int code, String body) {
            super("HTTP " + code);
            this.code = code;
            this.body = body == null ? "" : body;
        }
    }

    static JSONObject json(String method, String url, Map<String, String> headers, JSONObject body, int timeoutMs)
            throws IOException {
        String text = text(method, url, headers, body == null ? null : body.toString(), timeoutMs);
        try {
            return new JSONObject(text);
        } catch (Exception e) {
            throw new IOException("The server sent an answer KAIRO couldn't read.");
        }
    }

    static String text(String method, String url, Map<String, String> headers, String body, int timeoutMs)
            throws IOException {
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            throw new IOException("Use a full http:// or https:// address.");
        }
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        try {
            connection.setRequestMethod(method);
            connection.setConnectTimeout(Math.min(timeoutMs, 15000));
            connection.setReadTimeout(timeoutMs);
            connection.setRequestProperty("Accept", "application/json");
            if (headers != null) {
                for (Map.Entry<String, String> header : headers.entrySet()) {
                    connection.setRequestProperty(header.getKey(), header.getValue());
                }
            }
            if (body != null) {
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json");
                try (OutputStream out = connection.getOutputStream()) {
                    out.write(body.getBytes(StandardCharsets.UTF_8));
                }
            }
            int status = connection.getResponseCode();
            InputStream stream = status < 400 ? connection.getInputStream() : connection.getErrorStream();
            String text = stream == null ? "" : readAll(stream);
            if (status < 200 || status >= 300) throw new HttpError(status, text);
            return text;
        } finally {
            connection.disconnect();
        }
    }

    private static String readAll(InputStream stream) throws IOException {
        try (InputStream in = stream) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int count;
            while ((count = in.read(buffer)) != -1) bytes.write(buffer, 0, count);
            return new String(bytes.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
