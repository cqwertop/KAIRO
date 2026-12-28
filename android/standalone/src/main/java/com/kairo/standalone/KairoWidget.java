package com.kairo.standalone;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.widget.RemoteViews;

/** Home-screen widget: open tasks at a glance, and a button that starts listening. */
public class KairoWidget extends AppWidgetProvider {
    @Override
    public void onUpdate(Context context, AppWidgetManager manager, int[] ids) {
        refresh(context);
    }

    static void refresh(Context context) {
        int open = Kairo.get(context).tasks.openCount();
        RemoteViews view = new RemoteViews(context.getPackageName(), R.layout.kairo_widget);
        view.setTextViewText(R.id.widget_status, open == 0 ? "Nothing on your list" : open == 1 ? "1 open task" : open + " open tasks");
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        view.setOnClickPendingIntent(R.id.widget_title, PendingIntent.getActivity(context, 0,
                new Intent(context, MainActivity.class), flags));
        view.setOnClickPendingIntent(R.id.widget_open, PendingIntent.getActivity(context, 1,
                new Intent(context, MainActivity.class).setAction(MainActivity.ACTION_SPEAK), flags));
        AppWidgetManager.getInstance(context).updateAppWidget(new ComponentName(context, KairoWidget.class), view);
    }
}
