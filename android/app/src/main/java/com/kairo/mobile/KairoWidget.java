package com.kairo.mobile;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.util.Log;
import android.widget.RemoteViews;

import org.json.JSONObject;

import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class KairoWidget extends AppWidgetProvider {
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();

    @Override
    public void onUpdate(Context context, AppWidgetManager manager, int[] ids) {
        updateAll(context, manager);
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        super.onReceive(context, intent);
        if ("com.kairo.mobile.REFRESH".equals(intent.getAction())) {
            updateAll(context, AppWidgetManager.getInstance(context));
        }
    }

    private void updateAll(Context context, AppWidgetManager manager) {
        ComponentName component = new ComponentName(context, KairoWidget.class);
        int[] ids = manager.getAppWidgetIds(component);
        for (int id : ids) {
            RemoteViews view = new RemoteViews(context.getPackageName(), R.layout.kairo_widget);
            Intent open = new Intent(context, MainActivity.class);
            PendingIntent pending = PendingIntent.getActivity(context, 0, open,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            view.setOnClickPendingIntent(R.id.widget_open, pending);
            view.setOnClickPendingIntent(R.id.widget_title, pending);
            view.setTextViewText(R.id.widget_status, "Tap ASK to connect");
            manager.updateAppWidget(id, view);
        }
        EXECUTOR.execute(() -> fetchStatus(context, manager, ids));
    }

    private void fetchStatus(Context context, AppWidgetManager manager, int[] ids) {
        String base = context.getSharedPreferences("kairo_mobile", Context.MODE_PRIVATE).getString("endpoint", "");
        String token = context.getSharedPreferences("kairo_mobile", Context.MODE_PRIVATE).getString("token", "");
        if (base.isEmpty() || token.isEmpty()) return;
        try {
            HttpURLConnection connection = (HttpURLConnection) new URL(base + "/api/state").openConnection();
            connection.setConnectTimeout(7000);
            connection.setReadTimeout(7000);
            connection.setRequestProperty("Authorization", "Bearer " + token);
            InputStream stream = connection.getInputStream();
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int count;
            while ((count = stream.read(buffer)) != -1) bytes.write(buffer, 0, count);
            JSONObject state = new JSONObject(new String(bytes.toByteArray(), StandardCharsets.UTF_8));
            String text = state.optString("state", "connected") + " · " + state.optString("ai", "KAIRO");
            connection.disconnect();
            for (int id : ids) {
                RemoteViews view = new RemoteViews(context.getPackageName(), R.layout.kairo_widget);
                view.setTextViewText(R.id.widget_status, text);
                Intent open = new Intent(context, MainActivity.class);
                PendingIntent pending = PendingIntent.getActivity(context, 0, open,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                view.setOnClickPendingIntent(R.id.widget_open, pending);
                manager.updateAppWidget(id, view);
            }
        } catch (Exception e) {
            Log.w("KairoWidget", "Couldn't refresh KAIRO status.", e);
            for (int id : ids) {
                RemoteViews view = new RemoteViews(context.getPackageName(), R.layout.kairo_widget);
                view.setTextViewText(R.id.widget_status, "Offline · tap ASK");
                manager.updateAppWidget(id, view);
            }
        }
    }
}
