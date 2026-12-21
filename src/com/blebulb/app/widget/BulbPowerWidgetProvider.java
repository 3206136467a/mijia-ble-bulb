package com.blebulb.app.widget;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.Context;
import android.content.Intent;
import android.widget.RemoteViews;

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
        Intent intent = new Intent(context, WidgetPowerService.class);
        intent.setAction(turnOn ? WidgetPowerService.ACTION_POWER_ON : WidgetPowerService.ACTION_POWER_OFF);
        intent.putExtra(WidgetPowerService.EXTRA_POWER, power);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (android.os.Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            return PendingIntent.getForegroundService(context, power, intent, flags);
        }
        return PendingIntent.getService(context, power, intent, flags);
    }
}
