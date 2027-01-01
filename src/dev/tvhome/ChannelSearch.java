package dev.tvhome;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.PorterDuff;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * The channel browser's Search tab: a themed search field that opens the system TV keyboard
 * (the default leanback IME chosen in Android settings), over every channel it searches as the
 * same logo cards as the rest of the channel grid. It searches the source the browser shows; the
 * scope chips beside the field (RIGHT from the field) widen it to every usable source, the shown
 * source's channels first, and cards then name their source. Typing sorts rather than filters:
 * the matches come first, best first and the best one ringed, then the rest of the list dimmed,
 * and CH+ and CH- step through the matches. Search/Done or DOWN moves into the cards at the match, where OK watches and
 * holding OK picks the user's lists. UP from the first row returns to the field, and BACK in the
 * field (with the keyboard closed) clears the query.
 */
final class ChannelSearch {

    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    private static final int MAX_QUERY = 24;

    private final Activity activity;
    private final Theme theme;
    private final Runnable onTabs;
    private final Runnable onChanged;
    private final float dp;

    final LinearLayout root;
    private LinearLayout pill;
    private ImageView icon;
    private EditText edit;
    private LinearLayout scopes;
    private TextView scopeSource;
    private TextView scopeAll;
    private final ChannelGrid grid;
    private final LinearLayout emptyBox;
    private final TextView emptyView;
    private final TextView widenButton;
    /** Every channel searched, in order: the shown source's, then the other sources' when searching all. */
    private final List<Channel> scope = new ArrayList<>();
    /** What the grid shows: the query's matches first, best first, then the rest of scope in order. */
    private final List<Channel> all = new ArrayList<>();
    /** Where each channel (FavouriteLists.item) is in all. */
    private final Map<String, Integer> positions = new HashMap<>();
    /** Where the matches for the query are in all: 0 to their count, best first. */
    private final List<Integer> matches = new ArrayList<>();
    /** The match shown, an index into matches; -1 without one. */
    private int match = -1;
    /** Whether all holds channels of more than one source. */
    private boolean spans;

    /** Query currently reflected in the matches, without surrounding spaces. */
    private String query = "";
    /** The source the browser shows, or null for Airtel TV. */
    private IptvSource source;
    private String sourceName = "Airtel TV";
    /** Every usable source rather than only the one shown. */
    private boolean allSources;
    /** Whether there is a usable source besides the one shown. */
    private boolean otherSources;

    /** onChanged runs whenever the matches or the scope change, so the browser's header can follow. */
    ChannelSearch(Activity activity, Theme theme, Consumer<Channel> onTune,
            Consumer<Channel> onHold, Runnable onTabs, Runnable onChanged) {
        this.activity = activity;
        this.theme = theme;
        this.onTabs = onTabs;
        this.onChanged = onChanged;
        dp = activity.getResources().getDisplayMetrics().density;

        root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(0, px(2), 0, px(4));

        root.addView(fieldRow(), new LinearLayout.LayoutParams(MATCH, WRAP));

        FrameLayout resultsFrame = new FrameLayout(activity);
        grid = new ChannelGrid(activity, onTune, onHold);
        grid.setAbove(edit);
        resultsFrame.addView(grid, new FrameLayout.LayoutParams(MATCH, MATCH));

        emptyBox = new LinearLayout(activity);
        emptyBox.setOrientation(LinearLayout.VERTICAL);
        // Near the top, so the message stays visible above the floating system TV keyboard.
        emptyBox.setGravity(Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        emptyBox.setPadding(px(48), px(24), px(48), 0);
        emptyView = new TextView(activity);
        emptyView.setTextSize(15);
        emptyView.setTextColor(theme.textSecondary);
        emptyView.setGravity(Gravity.CENTER_HORIZONTAL);
        emptyView.setLineSpacing(px(3), 1f);
        emptyBox.addView(emptyView, new LinearLayout.LayoutParams(WRAP, WRAP));
        widenButton = new TextView(activity);
        widenButton.setText("Search all sources");
        widenButton.setTextSize(16);
        widenButton.setTextColor(theme.text);
        widenButton.setTypeface(MEDIUM);
        widenButton.setGravity(Gravity.CENTER);
        widenButton.setPadding(px(22), 0, px(22), 0);
        widenButton.setFocusable(true);
        widenButton.setClickable(true);
        widenButton.setDefaultFocusHighlightEnabled(false);
        widenButton.setBackground(chipBackground(false));
        widenButton.setOnClickListener(v -> setAllSources(true));
        widenButton.setOnKeyListener((v, keyCode, event) -> {
            if (event.getAction() != KeyEvent.ACTION_DOWN) {
                return false;
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                focusEdit();
                return true;
            }
            // Nothing beside or below it: LEFT and RIGHT would otherwise reach the tab row.
            return keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
                    || keyCode == KeyEvent.KEYCODE_DPAD_DOWN;
        });
        LinearLayout.LayoutParams widenParams = new LinearLayout.LayoutParams(WRAP, px(44));
        widenParams.topMargin = px(16);
        emptyBox.addView(widenButton, widenParams);
        resultsFrame.addView(emptyBox, new FrameLayout.LayoutParams(MATCH, MATCH));

        LinearLayout.LayoutParams resultsParams = new LinearLayout.LayoutParams(MATCH, 0, 1);
        resultsParams.topMargin = px(4);
        resultsParams.bottomMargin = px(8);
        root.addView(resultsFrame, resultsParams);
    }

    // --- Query and scope -------------------------------------------------------------------------

    boolean hasQuery() {
        return !query.isEmpty();
    }

    void clearQuery() {
        if (!edit.getText().toString().isEmpty()) {
            edit.setText("");
        }
    }

    /** BACK in the field clears the query; true if it did. */
    boolean clearQueryOnBack() {
        if (!edit.hasFocus() || !hasQuery()) {
            return false;
        }
        clearQuery();
        return true;
    }

    /** Follows the browser: searches this source (null for Airtel TV), named name, from the next activate(). */
    void setSource(IptvSource source, String name) {
        this.source = source;
        sourceName = name;
        scopeSource.setText(name);
    }

    /** What is searched: the shown source's name, or "All sources". */
    String scopeName() {
        return allSources && otherSources ? "All sources" : sourceName;
    }

    /** The header's detail line: what to type, or which match is shown. */
    String countLine() {
        if (query.isEmpty()) {
            return otherSources ? "Type a channel name or number  ·  RIGHT picks where to search"
                    : "Type a channel name or number";
        }
        int count = matches.size();
        if (count == 0) {
            return "No match for “" + query + "”"
                    + (otherSources && !allSources ? "  ·  RIGHT to search all sources" : "");
        }
        return "Match " + (match + 1) + " of " + count + " for “" + query + "”"
                + (count > 1 ? "  ·  CH+ and CH- for the others" : "");
    }

    /** "Match 2 of 5" when channel is the match shown, else null. */
    String matchLine(Channel channel) {
        if (match < 0 || indexOf(channel) != matches.get(match)) {
            return null;
        }
        return "Match " + (match + 1) + " of " + matches.size();
    }

    /** The focused card's channel, or null when focus isn't on the cards. */
    Channel focusedChannel() {
        return grid.hasFocus() ? grid.current() : null;
    }

    /** Whether the cards come from more than one source, so they and the header name theirs. */
    boolean spansSources() {
        return spans;
    }

    /** CH+ and CH-: the next or previous match, round the end; focus follows if it is on the cards. */
    void step(int delta) {
        if (matches.isEmpty()) {
            return;
        }
        match = Math.floorMod(match + delta, matches.size());
        grid.jump(matches.get(match));
        grid.setMarked(true);
        onChanged.run();
    }

    private int indexOf(Channel channel) {
        Integer at = channel == null ? null : positions.get(FavouriteLists.item(channel));
        return at == null ? -1 : at;
    }

    /** Re-enters the Search tab: rebuilds matches for the current query. */
    void activate() {
        update();
    }

    /** Leaves the Search tab: closes the keyboard if it is still up. */
    void deactivate() {
        hideKeyboard();
    }

    private void setAllSources(boolean all) {
        boolean fromButton = widenButton.hasFocus();
        if (fromButton) {
            scopeAll.requestFocus(); // before the button goes away, so focus doesn't fall to the top
        }
        allSources = all;
        update();
        if (fromButton) {
            grid.focusCurrent(); // the new channels, when there are any
        }
    }

    /**
     * Gathers every channel the scope searches, finds the query's matches among them and shows
     * them all, at the best match, else at the channel focused before (a list reloaded).
     */
    private void update() {
        boolean gridHadFocus = grid.hasFocus();
        Channel focused = grid.current();
        otherSources = countOtherSources();
        boolean everywhere = allSources && otherSources;
        scope.clear();
        if (source == null) {
            scope.addAll(ChannelStore.all(activity));
        } else {
            addIptv(source.id);
        }
        if (everywhere) {
            for (IptvSource candidate : IptvStore.sources(activity)) {
                if (ChannelBrowser.usable(activity, candidate) && (source == null || !candidate.id.equals(source.id))) {
                    addIptv(candidate.id);
                }
            }
            if (source != null) {
                scope.addAll(ChannelStore.all(activity));
            }
        }
        spans = ChannelBrowser.spansSources(scope);
        arrange();
        boolean hasChannels = !all.isEmpty();
        if (!hasChannels && gridHadFocus) {
            focusEdit(); // before the cards go, so focus doesn't fall to the top of the screen
        }
        grid.setShowSources(spans);
        grid.setChannels(all, match >= 0 ? matches.get(match) : Math.max(0, indexOf(focused)));
        grid.setDimmedFrom(query.isEmpty() ? -1 : matches.size());
        grid.setMarked(match >= 0);
        boolean none = source == null && !AirtelTv.isAirtelBox(activity); // no source at all yet
        if (!hasChannels) {
            emptyView.setText(none ? "Add a channel source to search its channels: Menu, then Add a TV provider"
                    + " or IPTV sources." : sourceName + " has no channels to search yet."
                    + (otherSources ? "\nSearch all sources, or pick another source with Menu." : ""));
        }
        edit.setHint(none ? "Search by name or number"
                : "Search " + (everywhere ? "all sources" : sourceName) + " by name or number");
        emptyBox.setVisibility(hasChannels ? View.GONE : View.VISIBLE);
        widenButton.setVisibility(!hasChannels && otherSources ? View.VISIBLE : View.GONE);
        grid.setVisibility(hasChannels ? View.VISIBLE : View.GONE);
        styleScopes();
        onChanged.run();
    }

    private void addIptv(String sourceId) {
        for (IptvChannel channel : IptvStore.channels(activity, sourceId)) {
            scope.add(new Channel(channel));
        }
    }

    /**
     * Fills all: the query's matches first, best first (the shown source's ranked on their own, so
     * a broad query can't crowd them out, then the other sources' and Airtel's when searching
     * everywhere), then every other channel of scope in its usual order, so the list stays whole.
     */
    private void arrange() {
        matches.clear();
        match = -1;
        all.clear();
        positions.clear();
        Map<String, Channel> inScope = new HashMap<>();
        for (Channel channel : scope) {
            inScope.putIfAbsent(FavouriteLists.item(channel), channel);
        }
        if (!query.isEmpty()) {
            for (Channel ranked : ranked()) {
                Channel channel = inScope.get(FavouriteLists.item(ranked));
                if (channel != null && positions.putIfAbsent(FavouriteLists.item(channel), all.size()) == null) {
                    matches.add(all.size());
                    all.add(channel);
                }
            }
            match = matches.isEmpty() ? -1 : 0;
        }
        for (Channel channel : scope) {
            if (positions.putIfAbsent(FavouriteLists.item(channel), all.size()) == null) {
                all.add(channel);
            }
        }
    }

    /** The query's matches, best first, from the stores' own ranking; may hold channels twice. */
    private List<Channel> ranked() {
        boolean everywhere = allSources && otherSources;
        List<Channel> ranked = new ArrayList<>();
        if (source == null) {
            ranked.addAll(ChannelStore.search(activity, query));
        } else {
            for (IptvChannel channel : IptvStore.search(activity, query, source.id)) {
                ranked.add(new Channel(channel));
            }
        }
        if (everywhere) {
            for (IptvChannel channel : IptvStore.search(activity, query)) {
                if (source == null || !channel.sourceId.equals(source.id)) {
                    ranked.add(new Channel(channel));
                }
            }
            if (source != null) {
                ranked.addAll(ChannelStore.search(activity, query));
            }
        }
        return ranked;
    }

    /** Usable sources besides the one shown: Airtel TV counts once it lists channels. */
    private boolean countOtherSources() {
        if (source != null && !ChannelStore.all(activity).isEmpty()) {
            return true;
        }
        for (IptvSource candidate : IptvStore.sources(activity)) {
            if (ChannelBrowser.usable(activity, candidate) && (source == null || !candidate.id.equals(source.id))) {
                return true;
            }
        }
        return false;
    }

    /** Redraws the stars after the user's lists change. */
    void refresh() {
        grid.refreshFavourites();
    }

    /** Puts the new query's matches at the top, the best one ringed, the rest dimmed after them. */
    private void applyQuery(String text) {
        String next = text == null ? "" : text.trim();
        if (next.equals(query)) {
            return;
        }
        query = next;
        arrange();
        grid.setChannels(all, 0);
        grid.setDimmedFrom(query.isEmpty() ? -1 : matches.size());
        grid.setMarked(match >= 0);
        onChanged.run();
    }

    // --- Focus and the system keyboard ----------------------------------------------------------

    /** DOWN from the tabs, or entering the Search tab: focus the field and open the TV keyboard. */
    void focusInitial() {
        focusEdit();
    }

    private void focusEdit() {
        if (!edit.requestFocus()) {
            edit.post(edit::requestFocus);
        }
        showKeyboard();
    }

    /** DOWN from the field or the scope chips: the cards at the match, else the empty message's button. */
    private void focusBelow() {
        if (!all.isEmpty()) {
            hideKeyboard();
            if (!grid.focusCurrent()) {
                grid.post(grid::focusCurrent);
            }
        } else if (widenButton.getVisibility() == View.VISIBLE) {
            hideKeyboard();
            widenButton.requestFocus();
        }
    }

    private void showKeyboard() {
        edit.postDelayed(() -> {
            if (!edit.hasFocus()) {
                return;
            }
            InputMethodManager imm = (InputMethodManager) activity.getSystemService(
                    Context.INPUT_METHOD_SERVICE);
            if (imm != null) {
                imm.showSoftInput(edit, InputMethodManager.SHOW_IMPLICIT);
            }
        }, 80);
    }

    private void hideKeyboard() {
        InputMethodManager imm = (InputMethodManager) activity.getSystemService(
                Context.INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.hideSoftInputFromWindow(edit.getWindowToken(), 0);
        }
    }

    /** Search/Done on the keyboard: close the keyboard and move to the match's card. */
    private void submit() {
        if (all.isEmpty()) {
            return;
        }
        focusBelow();
    }

    // --- Field and scope chips -------------------------------------------------------------------

    /** The pill like the system search field (a magnifier, the query, an accent ring on focus), then the scope chips. */
    private View fieldRow() {
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(px(48), px(8), px(48), px(4));
        row.setClipChildren(false);
        row.setClipToPadding(false);

        pill = new LinearLayout(activity);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setBackground(pillBackground(false));

        icon = new ImageView(activity);
        icon.setImageResource(R.drawable.ic_search);
        icon.setColorFilter(theme.textSecondary, PorterDuff.Mode.SRC_IN);
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(px(24), px(24));
        iconParams.leftMargin = px(20);
        iconParams.rightMargin = px(12);
        pill.addView(icon, iconParams);

        edit = new EditText(activity);
        edit.setBackground(null);
        edit.setPadding(0, 0, 0, 0);
        edit.setSingleLine(true);
        edit.setTextSize(18);
        edit.setTextColor(theme.text);
        edit.setHintTextColor(theme.textSecondary);
        edit.setTypeface(MEDIUM);
        edit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        edit.setImeOptions(EditorInfo.IME_ACTION_SEARCH | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | EditorInfo.IME_FLAG_NO_FULLSCREEN);
        edit.setFilters(new InputFilter[]{new InputFilter.LengthFilter(MAX_QUERY)});
        edit.setEllipsize(TextUtils.TruncateAt.END);
        edit.setShowSoftInputOnFocus(true);
        edit.setSelectAllOnFocus(false);
        edit.setHighlightColor(theme.accentSoft);
        edit.setIncludeFontPadding(false);
        edit.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        edit.setMinHeight(0);
        edit.setMinimumHeight(0);
        GradientDrawable cursor = rounded(theme.accent, 1);
        cursor.setSize(px(2), px(20));
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            edit.setTextCursorDrawable(cursor);
        }

        edit.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                applyQuery(s == null ? "" : s.toString());
            }
        });
        edit.setOnFocusChangeListener((v, hasFocus) -> {
            pill.setBackground(pillBackground(hasFocus));
            icon.setColorFilter(hasFocus ? theme.accent : theme.textSecondary, PorterDuff.Mode.SRC_IN);
            if (hasFocus) {
                showKeyboard();
            }
        });
        edit.setOnClickListener(v -> showKeyboard());
        edit.setOnEditorActionListener((v, actionId, event) -> {
            boolean enter = event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                    && event.getAction() == KeyEvent.ACTION_DOWN;
            if (enter || actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE
                    || actionId == EditorInfo.IME_ACTION_GO) {
                submit();
                return true;
            }
            return false;
        });
        edit.setOnKeyListener((v, keyCode, event) -> {
            if (event.getAction() != KeyEvent.ACTION_DOWN) {
                return false;
            }
            switch (keyCode) {
                case KeyEvent.KEYCODE_DPAD_DOWN:
                    focusBelow();
                    return true;
                case KeyEvent.KEYCODE_DPAD_UP:
                    hideKeyboard();
                    onTabs.run();
                    return true;
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    // Past the end of the text, on to the scope chips.
                    if (scopes.getVisibility() == View.VISIBLE && edit.getSelectionEnd() == edit.length()) {
                        hideKeyboard();
                        (allSources ? scopeAll : scopeSource).requestFocus();
                        return true;
                    }
                    return false;
                case KeyEvent.KEYCODE_DPAD_CENTER:
                    showKeyboard();
                    return true;
                default:
                    return false;
            }
        });
        LinearLayout.LayoutParams editParams = new LinearLayout.LayoutParams(0, WRAP, 1);
        editParams.rightMargin = px(20);
        pill.addView(edit, editParams);
        row.addView(pill, new LinearLayout.LayoutParams(0, px(52), 1));

        scopes = new LinearLayout(activity);
        scopes.setGravity(Gravity.CENTER_VERTICAL);
        scopes.setClipChildren(false);
        scopeSource = scopeChip(sourceName, false);
        scopeAll = scopeChip("All sources", true);
        scopes.addView(scopeSource, scopeParams(16));
        scopes.addView(scopeAll, scopeParams(8));
        row.addView(scopes, new LinearLayout.LayoutParams(WRAP, WRAP));
        return row;
    }

    /** A chip that picks where to search: OK picks it; UP goes to the tabs, DOWN to the matches. */
    private TextView scopeChip(String label, boolean all) {
        TextView chip = text(16, theme.textSecondary, MEDIUM);
        chip.setText(label);
        chip.setMaxWidth(px(200));
        chip.setGravity(Gravity.CENTER);
        chip.setPadding(px(18), 0, px(18), 0);
        chip.setFocusable(true);
        chip.setClickable(true);
        chip.setDefaultFocusHighlightEnabled(false);
        chip.setOnClickListener(v -> setAllSources(all));
        chip.setOnFocusChangeListener((v, hasFocus) -> colourScopes());
        chip.setOnKeyListener((v, keyCode, event) -> {
            if (event.getAction() != KeyEvent.ACTION_DOWN) {
                return false;
            }
            switch (keyCode) {
                case KeyEvent.KEYCODE_DPAD_UP:
                    onTabs.run();
                    return true;
                case KeyEvent.KEYCODE_DPAD_DOWN:
                    focusBelow();
                    return true;
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    return all; // the last chip: nothing further right
                default:
                    return false;
            }
        });
        return chip;
    }

    private LinearLayout.LayoutParams scopeParams(int leftMarginDp) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(WRAP, px(44));
        params.leftMargin = px(leftMarginDp);
        return params;
    }

    /** The chosen scope wears a tick and a soft fill; the focused chip gets the accent ring. */
    private void styleScopes() {
        scopes.setVisibility(otherSources ? View.VISIBLE : View.GONE);
        boolean all = allSources && otherSources;
        for (TextView chip : new TextView[]{scopeSource, scopeAll}) {
            boolean chosen = (chip == scopeAll) == all;
            String label = chip == scopeAll ? "All sources" : sourceName;
            chip.setText(chosen ? "✓  " + label : label);
            chip.setSelected(chosen);
            chip.setBackground(chipBackground(chosen));
            chip.setContentDescription((chip == scopeAll ? "Search all sources" : "Search " + sourceName)
                    + (chosen ? ", selected" : ""));
        }
        colourScopes();
    }

    /** Only the text colour follows focus, so moving between the chips needs no layout pass. */
    private void colourScopes() {
        for (TextView chip : new TextView[]{scopeSource, scopeAll}) {
            chip.setTextColor(chip.isSelected() || chip.isFocused() ? theme.text : theme.textSecondary);
        }
    }

    /** Fill lifts slightly and gains a thin focus ring while the field is focused. */
    private GradientDrawable pillBackground(boolean focused) {
        GradientDrawable background = rounded(Theme.blend(theme.surface, theme.text,
                focused ? 0.10f : 0.08f), 26);
        background.setStroke(px(focused ? 2 : 1), focused ? theme.focusRing : theme.outline);
        return background;
    }

    /** Scope chips and the widen button: a soft fill when chosen, the accent ring while focused. */
    private Drawable chipBackground(boolean chosen) {
        int radius = Math.min(theme.cornerRadiusDp, 22);
        GradientDrawable focused = rounded(theme.tint(theme.surface, theme.accent, 0.16f), radius);
        focused.setStroke(px(2), theme.focusRing);
        GradientDrawable normal = rounded(chosen ? theme.mutedFill : Color.TRANSPARENT, radius);
        normal.setStroke(px(1), theme.outline);
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_focused}, focused);
        states.addState(new int[0], normal);
        return states;
    }

    // --- Views -----------------------------------------------------------------------------------

    private TextView text(int sp, int colour, Typeface typeface) {
        TextView view = new TextView(activity);
        view.setTextSize(sp);
        view.setTextColor(colour);
        view.setTypeface(typeface);
        view.setSingleLine(true);
        view.setEllipsize(TextUtils.TruncateAt.END);
        return view;
    }

    private GradientDrawable rounded(int colour, int radiusDp) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(colour);
        drawable.setCornerRadius(px(radiusDp));
        return drawable;
    }

    private int px(int dps) {
        return Math.round(dps * dp);
    }
}
