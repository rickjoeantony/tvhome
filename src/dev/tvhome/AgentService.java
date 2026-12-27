package dev.tvhome;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Display;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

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
 * ASSIST first; this catches it if it reaches the key filter).
 *
 * Enable over adb, keeping HomeKeyService:
 *   settings put secure enabled_accessibility_services dev.tvhome/.HomeKeyService:dev.tvhome/.AgentService
 */
public class AgentService extends AccessibilityService {

    private static final String ASSISTANT = "dev.tvhome.AssistantActivity";
    /** dumpUi stops listing nodes past this many characters, leaving room in a tool result. */
    private static final int MAX_DUMP_CHARS = 5500;
    private static final int MAX_LABEL = 80;
    /** Nodes findText looks through; more than a dump lists, with the same numbering. */
    private static final int FIND_NODES = 400;

    private static volatile AgentService instance;

    private volatile String foregroundPackage = "";
    private volatile String foregroundClass = "";
    /** Whether a package/class from a window event is an activity; dialogs, IMEs and overlays aren't. */
    private final Map<String, Boolean> activities = new HashMap<>();
    /** The last dump's nodes: a node id is an index here, valid until the next dump. */
    private List<AccessibilityNodeInfo> nodes = new ArrayList<>();
    private AgentOverlay overlay;
    private AssistantBubble bubble;

    /** Null when the service is not enabled. */
    static AgentService instance() {
        return instance;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        overlay = new AgentOverlay(this);
        bubble = new AssistantBubble(this);
        instance = this;
        refreshBubble();
    }

    @Override
    public void onDestroy() {
        if (instance == this) {
            instance = null;
        }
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
        if (SettingsDialog.capturingKey()) {
            // D-pad, OK, ENTER and BACK stay with Settings; other hardware keys are saved here so
            // global hotkeys (Netflix, YouTube, Guide, Live TV) are bound instead of launching.
            if (SettingsDialog.navigationKey(code)
                    || event.getDeviceId() == KeyCharacterMap.VIRTUAL_KEYBOARD) {
                return false;
            }
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                SettingsDialog.captureHardwareKey(code);
            }
            return true;
        }
        boolean voiceKey = AgentPrefs.isAssistantKey(this, code);
        // press_key's `input keyevent ...` comes from the virtual keyboard and goes to the app.
        if (!voiceKey || event.getDeviceId() == KeyCharacterMap.VIRTUAL_KEYBOARD) {
            return false;
        }
        if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
            openAssistant();
        }
        return true;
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

    /**
     * The active window as numbered lines, e.g.
     * `[12] Button "Play" id=play_btn {clickable,focusable,focused} @(840,600,1080,660)`, indented
     * by listed ancestors. Only visible nodes with text, a description, an app view id or an
     * action are listed. The ids stay valid for click, focus, setText and scroll until the next dump.
     */
    synchronized String dumpUi(int maxNodes) {
        StringBuilder body = new StringBuilder();
        if (!dump(maxNodes, body)) {
            return "No window content: the screen may be a video player, or still loading.";
        }
        StringBuilder out = new StringBuilder();
        int focused = -1;
        for (int i = 0; i < nodes.size() && focused < 0; i++) {
            if (nodes.get(i).isFocused()) {
                focused = i;
            }
        }
        out.append("Focused: ").append(focused >= 0 ? "[" + focused + "]" : "none listed").append('\n');
        String others = otherWindows();
        if (!others.isEmpty()) {
            out.append("Also on screen: ").append(others).append('\n');
        }
        out.append(body);
        if (nodes.size() >= maxNodes || body.length() >= MAX_DUMP_CHARS) {
            out.append("... more nodes not listed\n");
        }
        return out.toString();
    }

    /** Selects the node: ACTION_CLICK on it or its nearest clickable ancestor, else a tap on it. */
    boolean click(int nodeId) {
        AccessibilityNodeInfo node = node(nodeId);
        if (node == null) {
            return false;
        }
        return actOnAncestor(node, AccessibilityNodeInfo::isClickable, AccessibilityNodeInfo.ACTION_CLICK)
                || tap(node);
    }

    boolean focus(int nodeId) {
        return actOnAncestor(node(nodeId), AccessibilityNodeInfo::isFocusable,
                AccessibilityNodeInfo.ACTION_FOCUS);
    }

    /** Replaces an editable node's text; nodeId -1 means the focused text field. */
    boolean setText(int nodeId, String text) {
        AccessibilityNodeInfo node = nodeId >= 0 ? node(nodeId) : focusedInput();
        if (node == null || !node.isEditable()) {
            return false;
        }
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
    }

    /** The keyboard's Enter (search, go) on a text field; nodeId -1 means the focused one. API 30+. */
    boolean submit(int nodeId) {
        if (Build.VERSION.SDK_INT < 30) {
            return false;
        }
        AccessibilityNodeInfo node = nodeId >= 0 ? node(nodeId) : focusedInput();
        return node != null && node.performAction(
                AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId());
    }

    /** Scrolls the node's nearest scrollable ancestor; nodeId -1 means the list holding focus. */
    boolean scroll(int nodeId, boolean forward) {
        int action = forward ? AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                : AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD;
        Predicate<AccessibilityNodeInfo> scrollable = AccessibilityNodeInfo::isScrollable;
        if (nodeId >= 0) {
            return actOnAncestor(node(nodeId), scrollable, action);
        }
        AccessibilityNodeInfo root = activeRoot();
        if (root != null && actOnAncestor(root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT), scrollable, action)) {
            return true;
        }
        synchronized (this) {
            for (AccessibilityNodeInfo node : nodes) {
                if (node.isScrollable()) {
                    return node.performAction(action);
                }
            }
        }
        return false;
    }

    /**
     * The id of the visible node whose text or description best matches (case-insensitive: equal,
     * then starts with, then contains; selectable nodes first), or -1. Dumps again, so the ids from
     * the last dump keep their meaning while the screen is unchanged.
     */
    synchronized int findText(String text) {
        String wanted = text.trim().toLowerCase(Locale.ROOT);
        if (wanted.isEmpty() || !dump(FIND_NODES, null)) {
            return -1;
        }
        int best = -1;
        int bestScore = Integer.MAX_VALUE;
        for (int i = 0; i < nodes.size(); i++) {
            AccessibilityNodeInfo node = nodes.get(i);
            int match = Math.min(match(node.getText(), wanted), match(node.getContentDescription(), wanted));
            if (match == Integer.MAX_VALUE) {
                continue;
            }
            int score = match * 2 + (node.isClickable() || node.isFocusable() ? 0 : 1);
            if (score < bestScore) {
                best = i;
                bestScore = score;
            }
        }
        return best;
    }

    /**
     * back, home, recents, notifications, quick_settings, dpad_up/down/left/right/center (API 33),
     * play_pause (API 31). False for anything else or when the system refuses.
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

    /** Rebuilds nodes from the active window, adding a line per node to out unless it's null. */
    private boolean dump(int maxNodes, StringBuilder out) {
        nodes = new ArrayList<>();
        AccessibilityNodeInfo root = activeRoot();
        if (root == null) {
            return false;
        }
        walk(root, 0, maxNodes, out);
        return true;
    }

    private void walk(AccessibilityNodeInfo node, int depth, int maxNodes, StringBuilder out) {
        if (node == null || nodes.size() >= maxNodes || (out != null && out.length() >= MAX_DUMP_CHARS)
                || !node.isVisibleToUser()) {
            return;
        }
        boolean listed = worthListing(node);
        if (listed) {
            if (out != null) {
                for (int i = 0; i < Math.min(depth, 12); i++) {
                    out.append(' ');
                }
                out.append('[').append(nodes.size()).append("] ").append(describe(node)).append('\n');
            }
            nodes.add(node);
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            walk(node.getChild(i), listed ? depth + 1 : depth, maxNodes, out);
        }
    }

    private static boolean worthListing(AccessibilityNodeInfo node) {
        String id = node.getViewIdResourceName();
        return !TextUtils.isEmpty(node.getText()) || !TextUtils.isEmpty(node.getContentDescription())
                || node.isClickable() || node.isFocusable() || node.isScrollable() || node.isEditable()
                || node.isCheckable() || (id != null && !id.startsWith("android:"));
    }

    private static String describe(AccessibilityNodeInfo node) {
        CharSequence className = node.getClassName();
        String name = className == null ? "View" : className.toString();
        StringBuilder line = new StringBuilder(name.substring(name.lastIndexOf('.') + 1));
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
        flag(flags, node.isFocusable(), "focusable");
        flag(flags, node.isFocused(), "focused");
        flag(flags, node.isSelected(), "selected");
        flag(flags, node.isCheckable(), node.isChecked() ? "checked" : "unchecked");
        flag(flags, node.isEditable(), "editable");
        flag(flags, node.isScrollable(), "scrollable");
        flag(flags, !node.isEnabled(), "disabled");
        if (flags.length() > 0) {
            line.append(" {").append(flags).append('}');
        }
        Rect r = new Rect();
        node.getBoundsInScreen(r);
        line.append(" @(").append(r.left).append(',').append(r.top).append(',')
                .append(r.right).append(',').append(r.bottom).append(')');
        return line.toString();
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

    private AccessibilityNodeInfo focusedInput() {
        AccessibilityNodeInfo root = activeRoot();
        AccessibilityNodeInfo focus = root != null ? root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) : null;
        return focus != null && focus.isEditable() ? focus : null;
    }

    /** The node with this id from the last dump, refreshed; null if it's gone from the screen. */
    private synchronized AccessibilityNodeInfo node(int nodeId) {
        if (nodeId < 0 || nodeId >= nodes.size()) {
            return null;
        }
        AccessibilityNodeInfo node = nodes.get(nodeId);
        return node.refresh() ? node : null;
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

    private boolean tap(AccessibilityNodeInfo node) {
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        if (bounds.isEmpty()) {
            return false;
        }
        Path path = new Path();
        path.moveTo(bounds.exactCenterX(), bounds.exactCenterY());
        GestureDescription tap = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, 50))
                .build();
        return dispatchGesture(tap, null, null);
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
