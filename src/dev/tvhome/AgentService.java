package dev.tvhome;

import android.accessibilityservice.AccessibilityService;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.Display;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * The assistant's eyes and hands on other apps' screens: AgentTools reads the active window as a
 * numbered list of nodes, acts on them by number, sends system keys and takes screenshots here.
 * It is separate from HomeKeyService so screen access can be turned off without losing the Home
 * button. It also opens the assistant from the remote's voice key: SEARCH from the IR layouts,
 * BUTTON_14 from the Airtel IR layout, and ASSIST from the BT remote (the role normally catches
 * ASSIST first; this catches it if it reaches the key filter). In Airtel's live player, BACK held
 * down tunes the channel watched before (airtelPlayerKey).
 *
 * Enable over adb, keeping HomeKeyService:
 *   settings put secure enabled_accessibility_services dev.tvhome/.HomeKeyService:dev.tvhome/.AgentService
 */
public class AgentService extends AccessibilityService {

    /** click() results. */
    static final int GONE = 0, CLICKED = 1, PRESSED_OK = 2, REFUSED = 3;

    private static final String ASSISTANT = "dev.tvhome.AssistantActivity";
    /** dumpUi stops listing nodes past this many characters, leaving room in a tool result. */
    private static final int MAX_DUMP_CHARS = 5500;
    private static final int MAX_LABEL = 80;
    /** Nodes findText looks through; more than a dump lists. */
    private static final int FIND_NODES = 400;
    /** A walk gives up after this many nodes, this deep or this long: web pages and EPG grids are huge. */
    private static final int MAX_VISITS = 3000;
    private static final int MAX_DEPTH = 80;
    private static final long WALK_MS = 1500;
    /** Key capture in Settings ends this long after its first key, however the page was left. */
    private static final long CAPTURE_MS = 15000;
    /** Airtel's live player, where BACK held recalls the channel before (airtelPlayerKey). */
    private static final String AIRTEL_PLAYER = "tv.airtel.xstream.ui.player.LinearPlayerActivity";
    /** BACK let go after this long in Airtel's player recalls the channel before; sooner, it is BACK. */
    private static final long LONG_BACK_MS = 600;
    /**
     * Airtel's own number entry (Lo.n in its app) tunes 3000 ms after the last digit's release,
     * or at once on the digit that reaches its server's maxLcnLength, 3 unless configured otherwise.
     */
    private static final long AIRTEL_ENTRY_MS = 3000;
    private static final int AIRTEL_DIGITS = 3;
    /** CH+/- presses this close together are one zap: Airtel's zap banner tunes once they stop. */
    private static final long AIRTEL_ZAP_MS = 1500;
    /** How far back the first look at usage events goes for the activity in front. */
    private static final long RESUMED_LOOKBACK_MS = 24 * 60 * 60 * 1000L;

    private static volatile AgentService instance;
    /** The assistant keys, cached: every remote key in every app waits for onKeyEvent on the main thread. */
    private static volatile int primaryKey;
    private static volatile int secondaryKey;

    private volatile String foregroundPackage = "";
    private volatile String foregroundClass = "";
    /** Whether a package/class from a window event is an activity; dialogs, IMEs and overlays aren't. */
    private final Map<String, Boolean> activities = new HashMap<>();
    /** The last dump's nodes: a node id is an index here; findText appends the nodes it finds. */
    private List<AccessibilityNodeInfo> nodes = new ArrayList<>();
    /** What each listed node showed when listed; a list reusing the view for another item changes it. */
    private List<String> prints = new ArrayList<>();
    private AgentOverlay overlay;
    private AssistantBubble bubble;
    private long captureSince;
    private boolean swallowBackUp;
    private final Handler handler = new Handler(Looper.getMainLooper());
    /** The down time of the BACK press taken in Airtel's player, else -1. */
    private long airtelBackDown = -1;
    /** Digits typed in Airtel's player, or the channel CH+/- went to, until they settle into TuneHistory. */
    private final StringBuilder airtelDigits = new StringBuilder();
    private String airtelZap;
    private final Runnable airtelSettle = this::airtelSettle;
    /** The activity in front by usage events (inAirtelPlayer), and the time of the last event read. */
    private String resumedPackage = "";
    private String resumedClass = "";
    private long eventsReadTo;
    /** Held here: SharedPreferences keeps its listeners weakly. */
    private final SharedPreferences.OnSharedPreferenceChangeListener keysChanged = (prefs, key) -> {
        if (key == null || key.startsWith("assist_")) {
            loadKeys();
        }
    };

    /** Null when the service is not enabled. */
    static AgentService instance() {
        return instance;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        if (bubble != null) {
            bubble.release(); // bound again on the same instance
        }
        if (overlay != null) {
            overlay.release();
        }
        overlay = new AgentOverlay(this);
        bubble = new AssistantBubble(this);
        instance = this;
        loadKeys();
        getSharedPreferences("assistant", MODE_PRIVATE).registerOnSharedPreferenceChangeListener(keysChanged);
        refreshBubble();
        Scheduler.rearm(this);
        VoiceInput.restoreMuteIfNeeded(this); // the process died while the mic had the TV muted
        if (AirtelTv.isAirtelBox(this)) {
            new Thread(this::inAirtelPlayer, "usage").start(); // the long first read, off the key path
        }
    }

    @Override
    public void onDestroy() {
        if (instance == this) {
            instance = null;
        }
        handler.removeCallbacksAndMessages(null);
        getSharedPreferences("assistant", MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(keysChanged);
        if (bubble != null) {
            bubble.release();
        }
        if (overlay != null) {
            overlay.release();
        }
        super.onDestroy();
    }

    AgentOverlay overlay() {
        return overlay;
    }

    /** Re-checks whether the idle bubble belongs on screen (toggled in Settings or UI changed). */
    static void refreshBubble() {
        AgentService service = instance;
        if (service != null && service.bubble != null) {
            service.bubble.refresh();
        }
    }

    /** Opens the assistant panel, listening; used by the key filter and the bubble. */
    void openAssistant() {
        openAssistant(false);
    }

    /** liveFollowUp marks the automatic next listening turn of Live conversation mode. */
    void openAssistant(boolean liveFollowUp) {
        Intent intent = new Intent()
                .setComponent(new ComponentName(getPackageName(), ASSISTANT))
                .putExtra(AssistantActivity.EXTRA_VOICE, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (liveFollowUp) {
            intent.putExtra(AssistantActivity.EXTRA_LIVE, true);
        }
        try {
            startActivity(intent);
        } catch (ActivityNotFoundException e) {
            // an old build without the assistant
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            return;
        }
        CharSequence pkg = event.getPackageName();
        CharSequence cls = event.getClassName();
        if (pkg == null || cls == null || ASSISTANT.contentEquals(cls)) {
            return;
        }
        if (isActivity(pkg.toString(), cls.toString())) {
            foregroundPackage = pkg.toString();
            foregroundClass = cls.toString();
        }
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    protected boolean onKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        boolean typed = event.getDeviceId() == KeyCharacterMap.VIRTUAL_KEYBOARD;
        if (SettingsDialog.capturingKey() && HomeActivity.resumed) {
            if (captureSince == 0) {
                captureSince = SystemClock.uptimeMillis();
            }
            if (SystemClock.uptimeMillis() - captureSince < CAPTURE_MS) {
                // D-pad, OK, BACK, volume and power keep their jobs; other hardware keys are saved
                // here so global hotkeys (Netflix, YouTube, Guide, Live TV) are bound instead of launching.
                if (!bindableKey(code) || typed) {
                    return false;
                }
                if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                    SettingsDialog.captureHardwareKey(code);
                }
                return true;
            }
        } else {
            captureSince = 0;
        }
        if (code == KeyEvent.KEYCODE_BACK && !typed && backStopsReply(event)) {
            return true;
        }
        // Our own BACK (performGlobalAction) comes from the virtual keyboard, so it passes. Without
        // Airtel's player there is nothing to watch, and no usage events are read.
        if (!typed && AirtelTv.isAirtelBox(this) && airtelPlayerKey(event)) {
            return true;
        }
        // press_key's `input keyevent ...` comes from the virtual keyboard and goes to the app. A
        // navigation key is never the assistant's, whatever the saved binding says.
        if (typed || !bindableKey(code)) {
            return false;
        }
        int primary = primaryKey;
        int secondary = secondaryKey;
        if (primary != 0 ? code != primary : !AgentPrefs.isVoiceKey(code)) {
            if (secondary == 0 || code != secondary) {
                return false;
            }
        }
        if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
            openAssistant();
        }
        return true;
    }

    /**
     * With the panel closed and no run working, the remote's BACK first stops a spoken reply (and a
     * pending Live conversation turn) instead of reaching the app. Its UP is swallowed too.
     */
    private boolean backStopsReply(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_UP) {
            boolean swallow = swallowBackUp;
            swallowBackUp = false;
            return swallow;
        }
        AgentLoop loop = AgentLoop.get(this);
        if (event.getRepeatCount() != 0 || AssistantActivity.showing() || loop.runningRequest() != null
                || !(loop.isSpeaking() || AssistantActivity.Relay.handoffPending())) {
            return false;
        }
        loop.stopSpeaking(); // also cancels the Live conversation handoff
        swallowBackUp = true;
        return true;
    }

    /**
     * Keys in Airtel's live player. BACK is taken: released after LONG_BACK_MS or more it tunes
     * the channel watched before Airtel's current one (TuneHistory), released sooner it is sent on
     * as a plain BACK, which Airtel acts on at release anyway. A key filter sees only the remote's
     * own DOWN and UP (the input dispatcher makes the repeats after it), so the hold is timed from
     * their times; a remote that repeats in hardware sends more DOWNs with the same down time.
     * Tuning waits for the release: started while BACK is down, the new player would get the rest
     * of the press, and this thread (TV Home's main one) could answer the UP too late to keep it.
     *
     * Digits and CH+/- are only watched, never taken, so TuneHistory knows Airtel's current
     * channel: a typed number once Airtel would tune it (and only if ChannelStore has it), a zap
     * as the next or previous number in ChannelStore's list, Airtel's channels by number, wrapping
     * at the ends as Airtel's zap banner does. Not seen: tunes from Airtel's guide, channel list
     * or home screen, CH+/- held down (its repeats come after the filter), and a zap list that
     * differs from the TV provider's. Everywhere but Airtel's player every key passes untouched.
     * True when the event was taken.
     */
    private boolean airtelPlayerKey(KeyEvent event) {
        int code = event.getKeyCode();
        if (code == KeyEvent.KEYCODE_BACK) {
            return airtelBack(event);
        }
        int digit = code >= KeyEvent.KEYCODE_0 && code <= KeyEvent.KEYCODE_9 ? code - KeyEvent.KEYCODE_0
                : code >= KeyEvent.KEYCODE_NUMPAD_0 && code <= KeyEvent.KEYCODE_NUMPAD_9
                ? code - KeyEvent.KEYCODE_NUMPAD_0 : -1;
        boolean zap = code == KeyEvent.KEYCODE_CHANNEL_UP || code == KeyEvent.KEYCODE_CHANNEL_DOWN;
        // Airtel reads digits on release and zaps on every press.
        int action = digit >= 0 ? KeyEvent.ACTION_UP : KeyEvent.ACTION_DOWN;
        if ((digit >= 0 || zap) && event.getAction() == action && !event.isCanceled() && inAirtelPlayer()) {
            if (!ChannelStore.loaded()) {
                ChannelStore.preload(this);
            } else if (digit >= 0) {
                typedInAirtel(digit);
            } else {
                zappedInAirtel(code == KeyEvent.KEYCODE_CHANNEL_UP ? 1 : -1);
            }
        }
        return false;
    }

    private boolean airtelBack(KeyEvent event) {
        boolean held = event.getDownTime() == airtelBackDown;
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            if (held) {
                return true; // the remote repeating it
            }
            airtelBackDown = -1;
            if (event.getRepeatCount() != 0 || !inAirtelPlayer()) {
                return false;
            }
            airtelBackDown = event.getDownTime();
            return true;
        }
        if (!held) {
            return false;
        }
        airtelBackDown = -1;
        if (event.isCanceled()) {
            return true;
        }
        if (event.getEventTime() - event.getDownTime() >= LONG_BACK_MS) {
            handler.post(this::recallFromAirtel); // once this UP is answered: tuning keeps the main thread busy
        } else {
            performGlobalAction(GLOBAL_ACTION_BACK);
        }
        return true;
    }

    /** BACK held in Airtel's player and let go: the channel watched before Airtel's current one, Airtel's or IPTV. */
    private void recallFromAirtel() {
        airtelSettle(); // a number or zap still settling is the current channel by now
        String current = TuneHistory.lastAirtel(this);
        String id = TuneHistory.before(this, current != null ? TuneHistory.airtelId(current) : null);
        if (id == null) {
            Toast.makeText(this, "No earlier channel to go back to", Toast.LENGTH_SHORT).show();
            return;
        }
        TuneHistory.play(this, id);
    }

    private void typedInAirtel(int digit) {
        if (airtelZap != null) {
            airtelSettle();
        }
        if (airtelDigits.length() < AIRTEL_DIGITS) {
            airtelDigits.append(digit);
        }
        handler.removeCallbacks(airtelSettle);
        handler.postDelayed(airtelSettle, airtelDigits.length() < AIRTEL_DIGITS ? AIRTEL_ENTRY_MS : 0);
    }

    private void zappedInAirtel(int delta) {
        if (airtelDigits.length() > 0) {
            airtelSettle();
        }
        String from = airtelZap != null ? airtelZap : TuneHistory.lastAirtel(this);
        List<Channel> channels = ChannelStore.all(this);
        for (int i = 0; from != null && i < channels.size(); i++) {
            if (channels.get(i).number.equals(from)) {
                airtelZap = channels.get(Math.floorMod(i + delta, channels.size())).number;
                handler.removeCallbacks(airtelSettle);
                handler.postDelayed(airtelSettle, AIRTEL_ZAP_MS);
                return;
            }
        }
    }

    /** Records the number typed or zapped to in Airtel's player; Airtel stays put on a number it doesn't have. */
    private void airtelSettle() {
        handler.removeCallbacks(airtelSettle);
        String number = airtelDigits.length() > 0 ? ChannelStore.normalize(airtelDigits.toString()) : airtelZap;
        airtelDigits.setLength(0);
        airtelZap = null;
        if (number != null && ChannelStore.peek(number) != null) {
            TuneHistory.addAirtel(this, number);
        }
    }

    /**
     * Whether Airtel's live player is the activity in front. Airtel's windows send no state
     * events, so this reads the system's activity-resumed usage events, only those since the last
     * look (GET_USAGE_STATS, granted in setup). Without that permission it stays false and
     * Airtel's keys are left alone.
     */
    private synchronized boolean inAirtelPlayer() {
        long now = System.currentTimeMillis();
        long from = eventsReadTo > 0 && eventsReadTo <= now ? eventsReadTo : now - RESUMED_LOOKBACK_MS;
        try {
            UsageEvents events = getSystemService(UsageStatsManager.class).queryEvents(from, now + 1);
            UsageEvents.Event event = new UsageEvents.Event();
            while (events != null && events.hasNextEvent()) {
                events.getNextEvent(event);
                if (event.getEventType() == UsageEvents.Event.ACTIVITY_RESUMED) {
                    resumedPackage = event.getPackageName();
                    resumedClass = event.getClassName();
                }
                eventsReadTo = event.getTimeStamp(); // read again next time: events reported late aren't missed
            }
        } catch (RuntimeException e) {
            return false;
        }
        return AirtelTv.PACKAGE.equals(resumedPackage) && AIRTEL_PLAYER.equals(resumedClass);
    }

    /** False for keys that must keep their own job: D-pad, OK, BACK, HOME, volume, power, menu, settings. */
    static boolean bindableKey(int code) {
        switch (code) {
            case KeyEvent.KEYCODE_BACK:
            case KeyEvent.KEYCODE_HOME:
            case KeyEvent.KEYCODE_ESCAPE:
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
            case KeyEvent.KEYCODE_VOLUME_UP:
            case KeyEvent.KEYCODE_VOLUME_DOWN:
            case KeyEvent.KEYCODE_VOLUME_MUTE:
            case KeyEvent.KEYCODE_POWER:
            case KeyEvent.KEYCODE_TV_POWER:
            case KeyEvent.KEYCODE_SLEEP:
            case KeyEvent.KEYCODE_WAKEUP:
            case KeyEvent.KEYCODE_SETTINGS:
            case KeyEvent.KEYCODE_MENU:
                return false;
            default:
                return code > 0;
        }
    }

    private void loadKeys() {
        primaryKey = AgentPrefs.primaryKey(this);
        secondaryKey = AgentPrefs.secondaryKey(this);
    }

    /** "package/.Activity" of the app in front, or just the package when it sent no activity event. */
    String foreground() {
        String pkg = foregroundPackage;
        String cls = foregroundClass;
        AccessibilityNodeInfo root = activeRoot();
        CharSequence rootPkg = root != null ? root.getPackageName() : null;
        if (rootPkg != null && !rootPkg.toString().equals(pkg)
                && !rootPkg.toString().equals(getPackageName())) {
            return rootPkg.toString(); // e.g. Airtel's live player, which sends no window events
        }
        if (pkg.isEmpty()) {
            return "unknown";
        }
        return pkg + "/" + (cls.startsWith(pkg + ".") ? cls.substring(pkg.length()) : cls);
    }

    /** Package of the window dumpUi reads, "" when there is none. */
    String screenPackage() {
        AccessibilityNodeInfo root = activeRoot();
        CharSequence pkg = root != null ? root.getPackageName() : null;
        return pkg == null ? "" : pkg.toString();
    }

    /**
     * The active window as numbered lines, e.g. `[12] Button "Play" id=play_btn {clickable,focused}`,
     * indented by listed ancestors, with bounds `@(l,t,r,b)` only when asked. Only visible nodes with
     * text, a description, an app view id or an action are listed. Ids work for click, focus, setText
     * and scroll until the next dump, and only while their node still shows the same thing.
     */
    String dumpUi(int maxNodes) {
        return dumpUi(maxNodes, false);
    }

    synchronized String dumpUi(int maxNodes, boolean bounds) {
        AccessibilityNodeInfo root = activeRoot();
        if (root == null) {
            return "No window content: the screen may be a video player, or still loading.";
        }
        StringBuilder body = new StringBuilder();
        Scan scan = new Scan(maxNodes, body, bounds);
        scan.walk(root, 0, 0);
        nodes = scan.found;
        prints = new ArrayList<>(nodes.size());
        for (AccessibilityNodeInfo node : nodes) {
            prints.add(print(node));
        }
        StringBuilder out = new StringBuilder();
        AccessibilityNodeInfo focus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        int index = focus == null ? -1 : nodes.indexOf(focus);
        out.append("Focused: ").append(focus == null ? "none"
                : (index >= 0 ? "[" + index + "] " : "(not listed) ") + brief(focus)).append('\n');
        String others = otherWindows();
        if (!others.isEmpty()) {
            out.append("Also on screen: ").append(others).append('\n');
        }
        out.append(body);
        if (scan.partial) {
            out.append("... screen too large: listing stopped early\n");
        } else if (nodes.size() >= maxNodes || body.length() >= MAX_DUMP_CHARS) {
            out.append("... more nodes not listed\n");
        }
        return out.toString();
    }

    /** `Card "Sun TV HD"` for what has input focus, or null. */
    String focusBrief() {
        AccessibilityNodeInfo focus = focusNode();
        return focus == null ? null : brief(focus);
    }

    /** Screen bounds of what has input focus, or null. */
    Rect focusBounds() {
        AccessibilityNodeInfo focus = focusNode();
        if (focus == null) {
            return null;
        }
        Rect bounds = new Rect();
        focus.getBoundsInScreen(bounds);
        return bounds;
    }

    /** `Card "Episode 3"` for a node id, or null when it is gone. */
    String label(int nodeId) {
        AccessibilityNodeInfo node = node(nodeId);
        return node == null ? null : brief(node);
    }

    /** Screen bounds of a node id, or null when it is gone. */
    Rect bounds(int nodeId) {
        AccessibilityNodeInfo node = node(nodeId);
        if (node == null) {
            return null;
        }
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        return bounds;
    }

    /**
     * Selects the node: ACTION_CLICK on it or its nearest clickable ancestor, else input focus on
     * it and the D-pad's OK (TV apps ignore touch). GONE, CLICKED, PRESSED_OK or REFUSED.
     */
    int click(int nodeId) {
        AccessibilityNodeInfo node = node(nodeId);
        if (node == null) {
            return GONE;
        }
        if (actOnAncestor(node, AccessibilityNodeInfo::isClickable, AccessibilityNodeInfo.ACTION_CLICK)) {
            return CLICKED;
        }
        return focusOn(node) && global("dpad_center") ? PRESSED_OK : REFUSED;
    }

    /** Moves input focus to the node or its nearest focusable ancestor; true once it has it. */
    boolean focus(int nodeId) {
        AccessibilityNodeInfo node = node(nodeId);
        return node != null && focusOn(node);
    }

    /** True when input focus is on the node, inside it or on a container holding it. */
    boolean hasFocus(int nodeId) {
        AccessibilityNodeInfo node = node(nodeId);
        AccessibilityNodeInfo focus = focusNode();
        if (node == null || focus == null) {
            return false;
        }
        for (AccessibilityNodeInfo n = node; n != null; n = n.getParent()) {
            if (n.equals(focus)) {
                return true;
            }
        }
        for (AccessibilityNodeInfo n = focus.getParent(); n != null; n = n.getParent()) {
            if (n.equals(node)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Replaces an editable node's text; nodeId -1 means the focused field, else the only visible
     * one. Returns what the field holds afterwards, or null when there is no such field or it
     * refused.
     */
    String setText(int nodeId, String text) {
        AccessibilityNodeInfo node = nodeId >= 0 ? node(nodeId) : inputField();
        if (node == null || !node.isEditable()) {
            return null;
        }
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            return null;
        }
        node.refresh();
        CharSequence now = node.getText();
        return now == null ? "" : now.toString();
    }

    /** True when setText(-1, ...) has a field to type into. */
    boolean hasInputField() {
        return inputField() != null;
    }

    /** The keyboard's Enter (search, go) on a text field; nodeId -1 as for setText. API 30+. */
    boolean submit(int nodeId) {
        if (Build.VERSION.SDK_INT < 30) {
            return false;
        }
        AccessibilityNodeInfo node = nodeId >= 0 ? node(nodeId) : inputField();
        return node != null && node.performAction(AccessibilityAction.ACTION_IME_ENTER.getId());
    }

    /**
     * Scrolls the node's nearest list that scrolls that way: up, down, left or right; nodeId -1
     * means the list holding focus, else the first scrollable list on screen now.
     */
    boolean scroll(int nodeId, String direction) {
        AccessibilityAction exact;
        switch (direction) {
            case "up":
                exact = AccessibilityAction.ACTION_SCROLL_UP;
                break;
            case "left":
                exact = AccessibilityAction.ACTION_SCROLL_LEFT;
                break;
            case "right":
                exact = AccessibilityAction.ACTION_SCROLL_RIGHT;
                break;
            default:
                exact = AccessibilityAction.ACTION_SCROLL_DOWN;
        }
        int fallback = direction.equals("up") || direction.equals("left")
                ? AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD : AccessibilityNodeInfo.ACTION_SCROLL_FORWARD;
        if (nodeId >= 0) {
            return scrollFrom(node(nodeId), exact, fallback);
        }
        if (scrollFrom(focusNode(), exact, fallback)) {
            return true;
        }
        AccessibilityNodeInfo root = activeRoot();
        if (root == null) {
            return false;
        }
        Scan scan = new Scan(FIND_NODES, null, false);
        scan.walk(root, 0, 0);
        for (AccessibilityNodeInfo node : scan.found) {
            if (node.isScrollable() && scrollFrom(node, exact, fallback)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The id of the visible node whose text or description best matches (case-insensitive: equal,
     * then starts with, then contains; selectable nodes first), or -1. Ids from the last dump keep
     * their meaning: a node not listed there gets a new id after them.
     */
    synchronized int findText(String text) {
        String wanted = text.trim().toLowerCase(Locale.ROOT);
        AccessibilityNodeInfo root = activeRoot();
        if (wanted.isEmpty() || root == null) {
            return -1;
        }
        Scan scan = new Scan(FIND_NODES, null, false);
        scan.walk(root, 0, 0);
        AccessibilityNodeInfo best = null;
        int bestScore = Integer.MAX_VALUE;
        for (AccessibilityNodeInfo node : scan.found) {
            int match = Math.min(match(node.getText(), wanted), match(node.getContentDescription(), wanted));
            if (match == Integer.MAX_VALUE) {
                continue;
            }
            int score = match * 2 + (node.isClickable() || node.isFocusable() ? 0 : 1);
            if (score < bestScore) {
                best = node;
                bestScore = score;
            }
        }
        if (best == null) {
            return -1;
        }
        String print = print(best);
        int index = nodes.indexOf(best);
        if (index >= 0 && prints.get(index).equals(print)) {
            return index;
        }
        nodes.add(best);
        prints.add(print);
        return nodes.size() - 1;
    }

    /**
     * back, home, recents, notifications, quick_settings, lock_screen (the box sleeps),
     * dpad_up/down/left/right/center (API 33), play_pause (API 31). False for anything else or
     * when the system refuses.
     */
    boolean global(String action) {
        int id;
        switch (action) {
            case "back":
                id = GLOBAL_ACTION_BACK;
                break;
            case "home":
                id = GLOBAL_ACTION_HOME;
                break;
            case "recents":
                id = GLOBAL_ACTION_RECENTS;
                break;
            case "notifications":
                id = GLOBAL_ACTION_NOTIFICATIONS;
                break;
            case "quick_settings":
                id = GLOBAL_ACTION_QUICK_SETTINGS;
                break;
            case "lock_screen":
                id = Build.VERSION.SDK_INT >= 28 ? GLOBAL_ACTION_LOCK_SCREEN : 0;
                break;
            case "dpad_up":
                id = Build.VERSION.SDK_INT >= 33 ? GLOBAL_ACTION_DPAD_UP : 0;
                break;
            case "dpad_down":
                id = Build.VERSION.SDK_INT >= 33 ? GLOBAL_ACTION_DPAD_DOWN : 0;
                break;
            case "dpad_left":
                id = Build.VERSION.SDK_INT >= 33 ? GLOBAL_ACTION_DPAD_LEFT : 0;
                break;
            case "dpad_right":
                id = Build.VERSION.SDK_INT >= 33 ? GLOBAL_ACTION_DPAD_RIGHT : 0;
                break;
            case "dpad_center":
                id = Build.VERSION.SDK_INT >= 33 ? GLOBAL_ACTION_DPAD_CENTER : 0;
                break;
            case "play_pause":
                id = Build.VERSION.SDK_INT >= 31 ? GLOBAL_ACTION_KEYCODE_HEADSETHOOK : 0;
                break;
            default:
                id = 0;
        }
        return id != 0 && performGlobalAction(id);
    }

    /** The screen as a software bitmap, or null (before API 30, protected video, or too soon after the last). */
    void screenshot(Consumer<Bitmap> done) {
        if (Build.VERSION.SDK_INT < 30) {
            done.accept(null);
            return;
        }
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, Runnable::run, new TakeScreenshotCallback() {
                @Override
                public void onSuccess(ScreenshotResult result) {
                    HardwareBuffer buffer = result.getHardwareBuffer();
                    Bitmap hardware = Bitmap.wrapHardwareBuffer(buffer, result.getColorSpace());
                    Bitmap copy = hardware != null ? hardware.copy(Bitmap.Config.ARGB_8888, false) : null;
                    if (hardware != null) {
                        hardware.recycle();
                    }
                    buffer.close();
                    done.accept(copy);
                }

                @Override
                public void onFailure(int errorCode) {
                    done.accept(null);
                }
            });
        } catch (RuntimeException e) {
            done.accept(null);
        }
    }

    /** One pass over a window's visible nodes, capped in count, characters, depth and time. */
    private static final class Scan {
        final ArrayList<AccessibilityNodeInfo> found = new ArrayList<>();
        private final int max;
        private final StringBuilder out;
        private final boolean bounds;
        private final long deadline = SystemClock.uptimeMillis() + WALK_MS;
        private int visits;
        boolean partial;

        Scan(int max, StringBuilder out, boolean bounds) {
            this.max = max;
            this.out = out;
            this.bounds = bounds;
        }

        void walk(AccessibilityNodeInfo node, int level, int indent) {
            if (node == null || partial || found.size() >= max || out != null && out.length() >= MAX_DUMP_CHARS) {
                return;
            }
            if (++visits > MAX_VISITS || level > MAX_DEPTH || SystemClock.uptimeMillis() > deadline) {
                partial = true;
                return;
            }
            if (!node.isVisibleToUser()) {
                return;
            }
            boolean listed = worthListing(node);
            if (listed) {
                if (out != null) {
                    for (int i = 0; i < Math.min(indent, 12); i++) {
                        out.append(' ');
                    }
                    out.append('[').append(found.size()).append("] ").append(describe(node, bounds)).append('\n');
                }
                found.add(node);
            }
            for (int i = 0; i < node.getChildCount(); i++) {
                walk(node.getChild(i), level + 1, listed ? indent + 1 : indent);
            }
        }
    }

    private static boolean worthListing(AccessibilityNodeInfo node) {
        String id = node.getViewIdResourceName();
        return !TextUtils.isEmpty(node.getText()) || !TextUtils.isEmpty(node.getContentDescription())
                || node.isClickable() || node.isFocusable() || node.isScrollable() || node.isEditable()
                || node.isCheckable() || (id != null && !id.startsWith("android:"));
    }

    private static String describe(AccessibilityNodeInfo node, boolean bounds) {
        StringBuilder line = new StringBuilder(shortClass(node));
        CharSequence text = node.getText();
        if (!TextUtils.isEmpty(text)) {
            line.append(" \"").append(label(text)).append('"');
        }
        CharSequence desc = node.getContentDescription();
        if (!TextUtils.isEmpty(desc) && !TextUtils.equals(desc, text)) {
            line.append(" desc=\"").append(label(desc)).append('"');
        }
        CharSequence hint = node.getHintText();
        if (node.isEditable() && !TextUtils.isEmpty(hint) && !TextUtils.equals(hint, text)) {
            line.append(" hint=\"").append(label(hint)).append('"');
        }
        String id = node.getViewIdResourceName();
        if (id != null) {
            line.append(" id=").append(id.substring(id.indexOf('/') + 1));
        }
        StringBuilder flags = new StringBuilder();
        flag(flags, node.isClickable(), "clickable");
        flag(flags, node.isFocusable() && !node.isClickable(), "focusable");
        flag(flags, node.isFocused(), "focused");
        flag(flags, node.isSelected(), "selected");
        flag(flags, node.isCheckable(), node.isChecked() ? "checked" : "unchecked");
        flag(flags, node.isEditable(), "editable");
        flag(flags, node.isScrollable(), "scrollable");
        flag(flags, !node.isEnabled(), "disabled");
        if (flags.length() > 0) {
            line.append(" {").append(flags).append('}');
        }
        if (bounds) {
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            line.append(" @(").append(r.left).append(',').append(r.top).append(',')
                    .append(r.right).append(',').append(r.bottom).append(')');
        }
        return line.toString();
    }

    /** Class and the first text on or just inside the node, e.g. `Card "Sun TV HD"`. */
    private static String brief(AccessibilityNodeInfo node) {
        CharSequence text = firstText(node, 3);
        return shortClass(node) + (text == null ? "" : " \"" + label(text) + "\"");
    }

    private static CharSequence firstText(AccessibilityNodeInfo node, int depth) {
        if (node == null) {
            return null;
        }
        if (!TextUtils.isEmpty(node.getText())) {
            return node.getText();
        }
        if (!TextUtils.isEmpty(node.getContentDescription())) {
            return node.getContentDescription();
        }
        for (int i = 0; depth > 0 && i < Math.min(node.getChildCount(), 8); i++) {
            CharSequence text = firstText(node.getChild(i), depth - 1);
            if (text != null) {
                return text;
            }
        }
        return null;
    }

    private static String shortClass(AccessibilityNodeInfo node) {
        CharSequence className = node.getClassName();
        String name = className == null ? "View" : className.toString();
        return name.substring(name.lastIndexOf('.') + 1);
    }

    /** What a node shows: the same view showing another list item prints differently. */
    private static String print(AccessibilityNodeInfo node) {
        return node.getClassName() + "|" + node.getText() + "|" + node.getContentDescription() + "|"
                + node.getViewIdResourceName();
    }

    private static void flag(StringBuilder flags, boolean on, String name) {
        if (on) {
            flags.append(flags.length() > 0 ? "," : "").append(name);
        }
    }

    /** One line, double quotes made single, at most MAX_LABEL characters. */
    private static String label(CharSequence text) {
        String line = text.toString().replace('\n', ' ').replace('"', '\'').trim();
        return line.length() <= MAX_LABEL ? line : line.substring(0, MAX_LABEL - 3) + "...";
    }

    /** 0 equal, 1 starts with, 2 contains, MAX_VALUE no match. */
    private static int match(CharSequence text, String wanted) {
        if (TextUtils.isEmpty(text)) {
            return Integer.MAX_VALUE;
        }
        String value = text.toString().trim().toLowerCase(Locale.ROOT);
        if (value.equals(wanted)) {
            return 0;
        }
        if (value.startsWith(wanted)) {
            return 1;
        }
        return value.contains(wanted) ? 2 : Integer.MAX_VALUE;
    }

    /** Non-active windows worth knowing about, e.g. "keyboard, Volume". Our own overlay is left out. */
    private String otherWindows() {
        StringBuilder others = new StringBuilder();
        for (AccessibilityWindowInfo window : getWindows()) {
            int type = window.getType();
            if (window.isActive() || type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) {
                continue;
            }
            CharSequence title = window.getTitle();
            String name = type == AccessibilityWindowInfo.TYPE_INPUT_METHOD ? "keyboard"
                    : !TextUtils.isEmpty(title) ? title.toString() : null;
            if (name != null) {
                others.append(others.length() > 0 ? ", " : "").append(name);
            }
        }
        return others.toString();
    }

    private AccessibilityNodeInfo activeRoot() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root != null) {
            return root;
        }
        for (AccessibilityWindowInfo window : getWindows()) { // topmost first
            if (window.getType() == AccessibilityWindowInfo.TYPE_APPLICATION) {
                root = window.getRoot();
                if (root != null) {
                    return root;
                }
            }
        }
        return null;
    }

    private AccessibilityNodeInfo focusNode() {
        AccessibilityNodeInfo root = activeRoot();
        return root != null ? root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) : null;
    }

    /** The focused text field, else the only editable node on screen (a TV search box often isn't focused). */
    private synchronized AccessibilityNodeInfo inputField() {
        AccessibilityNodeInfo focus = focusNode();
        if (focus != null && focus.isEditable()) {
            return focus;
        }
        AccessibilityNodeInfo root = activeRoot();
        if (root == null) {
            return null;
        }
        Scan scan = new Scan(FIND_NODES, null, false);
        scan.walk(root, 0, 0);
        AccessibilityNodeInfo only = null;
        for (AccessibilityNodeInfo node : scan.found) {
            if (node.isEditable()) {
                if (only != null) {
                    return null;
                }
                only = node;
            }
        }
        return only;
    }

    /**
     * The node with this id if it still shows what it showed when listed; if the list moved it or
     * reused its view, the one node on screen now that shows that; else null.
     */
    private synchronized AccessibilityNodeInfo node(int nodeId) {
        if (nodeId < 0 || nodeId >= nodes.size()) {
            return null;
        }
        AccessibilityNodeInfo node = nodes.get(nodeId);
        String was = prints.get(nodeId);
        if (node.refresh() && print(node).equals(was)) {
            return node;
        }
        AccessibilityNodeInfo root = activeRoot();
        if (root == null) {
            return null;
        }
        Scan scan = new Scan(FIND_NODES, null, false);
        scan.walk(root, 0, 0);
        AccessibilityNodeInfo found = null;
        for (AccessibilityNodeInfo candidate : scan.found) {
            if (print(candidate).equals(was)) {
                if (found != null) {
                    return null; // two items look the same: don't guess
                }
                found = candidate;
            }
        }
        if (found != null) {
            nodes.set(nodeId, found);
        }
        return found;
    }

    private static boolean actOnAncestor(AccessibilityNodeInfo node, Predicate<AccessibilityNodeInfo> test,
            int action) {
        for (AccessibilityNodeInfo n = node; n != null; n = n.getParent()) {
            if (test.test(n)) {
                return n.performAction(action);
            }
        }
        return false;
    }

    private static boolean focusOn(AccessibilityNodeInfo node) {
        for (AccessibilityNodeInfo n = node; n != null; n = n.getParent()) {
            if (n.isFocusable()) {
                return n.isFocused()
                        || n.performAction(AccessibilityNodeInfo.ACTION_FOCUS) && n.refresh() && n.isFocused();
            }
        }
        return false;
    }

    /**
     * Scrolls the nearest ancestor that offers this direction; one that offers no directions at all
     * gets forward or backward instead.
     */
    private static boolean scrollFrom(AccessibilityNodeInfo node, AccessibilityAction exact, int fallback) {
        AccessibilityNodeInfo plain = null;
        for (AccessibilityNodeInfo n = node; n != null; n = n.getParent()) {
            if (!n.isScrollable()) {
                continue;
            }
            List<AccessibilityAction> actions = n.getActionList();
            if (actions.contains(exact)) {
                return n.performAction(exact.getId());
            }
            if (plain == null && !actions.contains(AccessibilityAction.ACTION_SCROLL_UP)
                    && !actions.contains(AccessibilityAction.ACTION_SCROLL_DOWN)
                    && !actions.contains(AccessibilityAction.ACTION_SCROLL_LEFT)
                    && !actions.contains(AccessibilityAction.ACTION_SCROLL_RIGHT)) {
                plain = n;
            }
        }
        return plain != null && plain.performAction(fallback);
    }

    private boolean isActivity(String pkg, String cls) {
        String key = pkg + "/" + cls;
        Boolean known = activities.get(key);
        if (known == null) {
            try {
                getPackageManager().getActivityInfo(new ComponentName(pkg, cls), 0);
                known = true;
            } catch (PackageManager.NameNotFoundException e) {
                known = false;
            }
            activities.put(key, known);
        }
        return known;
    }
}
