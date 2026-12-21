package com.blebulb.app.widget;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.Context;
import android.content.Intent;
import android.widget.RemoteViews;

import com.blebulb.app.MainActivity;
import com.blebulb.app.R;

/** 两格宽的桌面开灯/关灯快捷入口。 */
public final class BulbPowerWidgetProvider extends AppWidgetProvider {
    @Override
    public void onUpdate(Context context, AppWidgetManager manager, int[] appWidgetIds) {
        for (int appWidgetId : appWidgetIds) {
            RemoteViews views = new RemoteViews(context.getPackageName(), R.layout.widget_bulb_power);
            views.setOnClickPendingIntent(R.id.widget_power_on, powerIntent(context, true));
            views.setOnClickPendingIntent(R.id.widget_power_off, powerIntent(context, false));
            manager.updateAppWidget(appWidgetId, views);
        }
    }

    private PendingIntent powerIntent(Context context, boolean turnOn) {
        int power = turnOn ? 1 : 0;
        Intent intent = new Intent(context, MainActivity.class);
        intent.setAction(turnOn ? "com.blebulb.app.widget.POWER_ON" : "com.blebulb.app.widget.POWER_OFF");
        intent.putExtra(MainActivity.EXTRA_WIDGET_POWER, power);
        intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (android.os.Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getActivity(context, power, intent, flags);
    }
}
