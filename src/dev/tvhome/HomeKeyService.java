package dev.tvhome;

import android.accessibilityservice.AccessibilityService;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.UserManager;
import android.provider.Settings;
import android.view.accessibility.AccessibilityEvent;

/**
 * Makes the remote's Home button open TV Home.
 *
 * com.airtel.tv declares its HOME activity with priority 2, and Android only honours a user-chosen
 * default home among the highest-priority candidates, so `cmd package set-home-activity` can't pick a
 * sideloaded launcher. Airtel's app can't be disabled either: live TV runs inside it. Since Android 12
 * the window manager handles KEYCODE_HOME before accessibility key filters see it, and Airtel's app
 * sends no window events, so this service:
 * - opens TV Home on the "homekey" close-system-dialogs broadcast every Home press sends;
 * - opens TV Home once when it is bound at boot, over Airtel's home;
 * - re-arms Scheduler's alarms, as it is the first of TV Home to run after a boot or an update.
 * It is an accessibility service only because Android lets a bound accessibility service start
 * activities from the background; it asks for no events and reads nothing on screen.
 *
 * Nothing here is Airtel's: on another device (Google TV, a Mi Box) whose own launcher stays the
 * default home, a Home press lands on that launcher and TV Home comes back over it the same way.
 *
 * Enable over adb:
 *   settings put secure enabled_accessibility_services dev.tvhome/.HomeKeyService
 *   settings put secure accessibility_enabled 1
 */
public class HomeKeyService extends AccessibilityService {

    private static final long BOOT_WINDOW_MS = 5 * 60 * 1000;

    /** How long after a Home press to check that Airtel's home didn't land on top of ours. */
    private static final long RECHECK_MS = 600;

    private static volatile HomeKeyService instance;

    private final Handler handler = new Handler(Looper.getMainLooper());
    /** onDestroy can come without onServiceConnected, when accessibility is toggled during the bind. */
    private boolean registered;
    private final Runnable recheck = () -> {
        if (!HomeActivity.resumed) {
            openHome();
        }
    };

    private final BroadcastReceiver homeKey = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if ("homekey".equals(intent.getStringExtra("reason"))) {
                // The broadcast can arrive before or after the system starts Airtel's home, so open
                // ours now and again if Airtel's home ended up in front.
                openHome();
                handler.removeCallbacks(recheck);
                handler.postDelayed(recheck, RECHECK_MS);
            }
        }
    };

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            registerReceiver(homeKey, new IntentFilter(Intent.ACTION_CLOSE_SYSTEM_DIALOGS),
                    Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(homeKey, new IntentFilter(Intent.ACTION_CLOSE_SYSTEM_DIALOGS));
        }
        registered = true;
        instance = this;
        if (SystemClock.elapsedRealtime() < BOOT_WINDOW_MS && firstBindSinceBoot()) {
            openHome(); // bound at boot: Airtel's home is the system default
        }
        Scheduler.rearm(this);
    }

    @Override
    public void onDestroy() {
        if (instance == this) {
            instance = null;
        }
        handler.removeCallbacks(recheck);
        if (registered) {
            registered = false;
            unregisterReceiver(homeKey);
        }
        super.onDestroy();
    }

    /**
     * True the first time this boot; a rebind after the launcher process restarts (a crash, an
     * update) must not pull the user out of live TV.
     */
    private boolean firstBindSinceBoot() {
        // Not the wall clock: without a clock battery the box may boot at the same time every day.
        int boot = Settings.Global.getInt(getContentResolver(), Settings.Global.BOOT_COUNT, -1);
        if (!getSystemService(UserManager.class).isUserUnlocked()) {
            return true; // direct boot: no app storage yet, and certainly the first bind
        }
        SharedPreferences prefs = getSharedPreferences("home_key", MODE_PRIVATE);
        if (boot >= 0 && prefs.getInt("opened_boot", -1) == boot) {
            return false;
        }
        prefs.edit().putInt("opened_boot", boot).apply();
        return true;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
    }

    @Override
    public void onInterrupt() {
    }

    /** Puts the box to sleep, for Scheduler's sleep timer when local ADB is off; false if it can't. */
    static boolean lockScreen() {
        HomeKeyService service = instance;
        return service != null && android.os.Build.VERSION.SDK_INT >= 28
                && service.performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN);
    }

    private void openHome() {
        startActivity(new Intent(this, HomeActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }
}
