package dev.tvhome;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.UserManager;
import android.util.Log;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Timed jobs: a sleep timer that puts the box in standby (the TV follows over HDMI-CEC), spoken
 * reminders, and assistant requests run at a set time ("at 9 pm put on Sun News"). Kept in their
 * own SharedPreferences and armed with AlarmManager; ScheduleReceiver runs them and re-arms them
 * after a boot or an update, and the accessibility services re-arm them when TV Home starts.
 */
final class Scheduler {

    static final String SLEEP = "sleep", REMINDER = "reminder", REQUEST = "request";
    static final String ACTION_RUN = "dev.tvhome.action.RUN_SCHEDULED";
    private static final String TAG = "TVHome";
    /** The sleep timer warns this long before the box goes to sleep. */
    private static final long WARN_MS = 60000;
    /** A reminder or request found this late (the box was off) is dropped instead of run. */
    private static final long STALE_MS = 10 * 60000;
    private static final Pattern TIME = Pattern.compile("(\\d{1,2})(?:[:.](\\d{2}))?\\s*(am|pm|a\\.m\\.|p\\.m\\.)?");

    /** One timed job; at is wall-clock milliseconds. */
    static final class Job {
        final int id;
        final String kind;
        final long at;
        final String text;
        /** A sleep job whose one-minute warning was shown. */
        final boolean warned;

        Job(int id, String kind, long at, String text, boolean warned) {
            this.id = id;
            this.kind = kind;
            this.at = at;
            this.text = text;
            this.warned = warned;
        }
    }

    private Scheduler() {
    }

    /**
     * Wall-clock time for "21:30", "9:30 pm", "9pm" (the next one, today or tomorrow) or, when at
     * is empty, inMinutes from now; -1 when neither makes sense.
     */
    static long when(String at, int inMinutes, long now) {
        if (at == null || at.trim().isEmpty()) {
            return inMinutes > 0 && inMinutes <= 7 * 24 * 60 ? now + inMinutes * 60000L : -1;
        }
        Matcher m = TIME.matcher(at.trim().toLowerCase(Locale.ROOT));
        if (!m.matches()) {
            return -1;
        }
        int hour = Integer.parseInt(m.group(1));
        int minute = m.group(2) == null ? 0 : Integer.parseInt(m.group(2));
        String half = m.group(3);
        if (half != null) {
            if (hour < 1 || hour > 12) {
                return -1;
            }
            hour = hour % 12 + (half.startsWith("p") ? 12 : 0);
        }
        if (hour > 23 || minute > 59) {
            return -1;
        }
        Calendar time = Calendar.getInstance();
        time.setTimeInMillis(now);
        time.set(Calendar.HOUR_OF_DAY, hour);
        time.set(Calendar.MINUTE, minute);
        time.set(Calendar.SECOND, 0);
        time.set(Calendar.MILLISECOND, 0);
        if (time.getTimeInMillis() <= now) {
            time.add(Calendar.DAY_OF_MONTH, 1);
        }
        return time.getTimeInMillis();
    }

    /** Saves and arms a job; a new sleep job replaces the old one. */
    static synchronized Job add(Context c, String kind, long at, String text) {
        List<Job> jobs = load(c);
        if (SLEEP.equals(kind)) {
            for (int i = jobs.size() - 1; i >= 0; i--) {
                if (SLEEP.equals(jobs.get(i).kind)) {
                    disarm(c, jobs.remove(i).id);
                }
            }
        }
        SharedPreferences prefs = prefs(c);
        int id = prefs.getInt("next_id", 1);
        prefs.edit().putInt("next_id", id + 1).apply();
        Job job = new Job(id, kind, at, text == null ? "" : text.trim(), false);
        jobs.add(job);
        save(c, jobs);
        arm(c, job);
        return job;
    }

    /** Every pending job, soonest first. */
    static synchronized List<Job> list(Context c) {
        List<Job> jobs = load(c);
        jobs.sort((a, b) -> Long.compare(a.at, b.at));
        return jobs;
    }

    /** The pending sleep job, or null. */
    static Job sleepJob(Context c) {
        for (Job job : list(c)) {
            if (SLEEP.equals(job.kind)) {
                return job;
            }
        }
        return null;
    }

    /** Sets the sleep timer minutes from now, or cancels it with 0. */
    static void setSleep(Context c, int minutes) {
        if (minutes > 0) {
            add(c, SLEEP, System.currentTimeMillis() + minutes * 60000L, "");
        } else {
            Job job = sleepJob(c);
            if (job != null) {
                cancel(c, job.id);
            }
        }
    }

    static synchronized boolean cancel(Context c, int id) {
        List<Job> jobs = load(c);
        for (int i = 0; i < jobs.size(); i++) {
            if (jobs.get(i).id == id) {
                jobs.remove(i);
                save(c, jobs);
                disarm(c, id);
                return true;
            }
        }
        return false;
    }

    /** "Sleep at 23:30", "Reminder at 21:00: take the medicine", "At 21:00: put on Sun News". */
    static String describe(Job job) {
        String time = String.format(Locale.ROOT, "%tH:%<tM", job.at)
                + (job.at - System.currentTimeMillis() > 20 * 3600000L ? String.format(Locale.ROOT, " on %ta", job.at) : "");
        switch (job.kind) {
            case SLEEP:
                return "Sleep at " + time;
            case REMINDER:
                return "Reminder at " + time + ": " + job.text;
            default:
                return "At " + time + ": " + job.text;
        }
    }

    /** False when alarms may come minutes late: Android 12+ without the exact alarm permission. */
    static boolean exact(Context c) {
        return Build.VERSION.SDK_INT < 31 || c.getSystemService(AlarmManager.class).canScheduleExactAlarms();
    }

    /** Arms every saved job again, dropping the ones that were due while the box was off. */
    static synchronized void rearm(Context c) {
        if (!c.getSystemService(UserManager.class).isUserUnlocked()) {
            return; // direct boot: BOOT_COMPLETED comes once storage is open
        }
        long now = System.currentTimeMillis();
        List<Job> kept = new ArrayList<>();
        for (Job job : load(c)) {
            // A sleep timer that ran out while the box was off or rebooting must not turn it off now.
            boolean stale = SLEEP.equals(job.kind) ? job.at < now - 5000 : job.at < now - STALE_MS;
            if (stale) {
                disarm(c, job.id);
            } else {
                kept.add(job);
                arm(c, job);
            }
        }
        save(c, kept);
    }

    /** Runs a job whose alarm went off; ScheduleReceiver calls it on the main thread. */
    static void fire(Context c, int id, BroadcastReceiver.PendingResult done) {
        Job job = null;
        boolean warning = false;
        synchronized (Scheduler.class) {
            List<Job> jobs = load(c);
            for (int i = 0; i < jobs.size(); i++) {
                if (jobs.get(i).id == id) {
                    job = jobs.get(i);
                    if (SLEEP.equals(job.kind) && !job.warned && job.at - System.currentTimeMillis() > 5000) {
                        warning = true; // the minute's notice; the alarm comes again at job.at
                        job = new Job(job.id, job.kind, job.at, job.text, true);
                        jobs.set(i, job);
                        save(c, jobs);
                        arm(c, job);
                    } else {
                        cancel(c, id);
                    }
                    break;
                }
            }
        }
        if (job == null) {
            done.finish();
            return;
        }
        boolean awake = c.getSystemService(PowerManager.class).isInteractive();
        if (warning) {
            if (awake) {
                tell(c, "Turning off in a minute. Ask me to cancel the sleep timer to keep watching.");
            }
            done.finish();
        } else if (SLEEP.equals(job.kind)) {
            if (awake) {
                new Thread(() -> {
                    sleepNow(c);
                    done.finish();
                }, "sleep-timer").start();
            } else {
                done.finish();
            }
        } else {
            if (!awake) {
                Log.i(TAG, "Skipped a scheduled " + job.kind + ": the TV was off");
            } else if (REMINDER.equals(job.kind)) {
                tell(c, "Reminder: " + job.text);
            } else {
                AgentLoop.get(c).run(job.text, new AssistantActivity.Relay(c.getApplicationContext(), job.text));
            }
            done.finish();
        }
    }

    /** Standby, as the remote's power key does: local ADB's SLEEP key, else the lock screen action. */
    private static void sleepNow(Context c) {
        try {
            if (LocalAdb.available(c) && LocalAdb.shell(c, "input keyevent KEYCODE_SLEEP", 5000).exitCode <= 0) {
                return;
            }
        } catch (IOException e) {
            // try the accessibility services
        }
        new Handler(Looper.getMainLooper()).post(() -> {
            AgentService agent = AgentService.instance();
            if ((agent == null || !agent.global("lock_screen")) && !HomeKeyService.lockScreen()) {
                Log.w(TAG, "Sleep timer: no way to put the box to sleep");
            }
        });
    }

    /** Shows text on the status card (a Toast without screen control) and speaks it. Main thread. */
    private static void tell(Context c, String text) {
        AgentService service = AgentService.instance();
        AgentOverlay overlay = service != null ? service.overlay() : null;
        if (overlay != null) {
            overlay.begin(null);
            overlay.reply(text, Math.max(15000, AgentPrefs.replyHoldMs(c, text)));
        } else {
            Toast.makeText(c, text, Toast.LENGTH_LONG).show();
        }
        if (AgentPrefs.speakReplies(c)) {
            AgentLoop.get(c).speak(text);
        }
    }

    private static void arm(Context c, Job job) {
        long when = SLEEP.equals(job.kind) && !job.warned && job.at - WARN_MS > System.currentTimeMillis() + 5000
                ? job.at - WARN_MS : job.at;
        AlarmManager alarms = c.getSystemService(AlarmManager.class);
        PendingIntent intent = pending(c, job.id);
        try {
            if (exact(c)) {
                alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, when, intent);
            } else {
                alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, when, intent); // may run minutes late
            }
        } catch (SecurityException e) {
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, when, intent);
        }
    }

    private static void disarm(Context c, int id) {
        c.getSystemService(AlarmManager.class).cancel(pending(c, id));
    }

    private static PendingIntent pending(Context c, int id) {
        Intent intent = new Intent(c, ScheduleReceiver.class).setAction(ACTION_RUN).putExtra("id", id);
        return PendingIntent.getBroadcast(c, id, intent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static List<Job> load(Context c) {
        List<Job> jobs = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(prefs(c).getString("jobs", "[]"));
            for (int i = 0; i < array.length(); i++) {
                JSONObject o = array.getJSONObject(i);
                jobs.add(new Job(o.getInt("id"), o.getString("kind"), o.getLong("at"), o.optString("text"),
                        o.optBoolean("warned")));
            }
        } catch (JSONException e) {
            Log.w(TAG, "Scheduled jobs unreadable, dropped", e);
        }
        return jobs;
    }

    private static void save(Context c, List<Job> jobs) {
        JSONArray array = new JSONArray();
        try {
            for (Job job : jobs) {
                array.put(new JSONObject().put("id", job.id).put("kind", job.kind).put("at", job.at)
                        .put("text", job.text).put("warned", job.warned));
            }
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        prefs(c).edit().putString("jobs", array.toString()).apply();
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("schedule", Context.MODE_PRIVATE);
    }
}
