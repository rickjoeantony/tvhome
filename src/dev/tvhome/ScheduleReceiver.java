package dev.tvhome;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Runs Scheduler's jobs when their alarms go off, and arms them again after a boot or an update
 * of TV Home, both of which clear alarms. Not exported: only the system and TV Home reach it.
 */
public final class ScheduleReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (Scheduler.ACTION_RUN.equals(intent.getAction())) {
            Scheduler.fire(context, intent.getIntExtra("id", -1), goAsync());
        } else {
            Scheduler.rearm(context);
        }
    }
}
