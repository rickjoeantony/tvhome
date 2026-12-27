package dev.tvhome;

import android.app.Activity;
import android.content.Context;
import android.graphics.PorterDuff;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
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
import java.util.List;
import java.util.function.Consumer;

/**
 * The channel browser's Search tab: a themed search field that opens the system TV keyboard
 * (the default leanback IME chosen in Android settings), with live matches shown as the same
 * logo cards as the rest of the channel grid: Airtel's first, then every enabled IPTV source's,
 * each tagged with its source. Typing filters as you go; Search/Done or DOWN
 * moves into the cards, where OK watches and holding OK toggles a favourite. UP from the first
 * row returns to the field, and BACK with the keyboard closed clears the query, then leaves.
 */
final class ChannelSearch {

    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    private static final int MAX_QUERY = 24;
    /** IPTV matches shown at most: a short query can match thousands in a big playlist. */
    private static final int MAX_IPTV = 500;

    private final Activity activity;
    private final Theme theme;
    private final Consumer<Channel> onTune;
    private final Consumer<Channel> onToggleFavourite;
    private final Runnable onTabs;
    private final Consumer<String> onSubtitle;
    private final float dp;

    final LinearLayout root;
    private LinearLayout pill;
    private ImageView icon;
    private EditText edit;
    private final ChannelGrid grid;
    private final TextView emptyView;
    private final List<Channel> results = new ArrayList<>();

    /** Query currently reflected in the results, without surrounding spaces. */
    private String query = "";

    ChannelSearch(Activity activity, Theme theme, Consumer<Channel> onTune,
            Consumer<Channel> onToggleFavourite, Runnable onTabs, Consumer<String> onSubtitle) {
        this.activity = activity;
        this.theme = theme;
        this.onTune = onTune;
        this.onToggleFavourite = onToggleFavourite;
        this.onTabs = onTabs;
        this.onSubtitle = onSubtitle;
        dp = activity.getResources().getDisplayMetrics().density;

        root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(0, px(2), 0, px(4));

        root.addView(pillHolder(), new LinearLayout.LayoutParams(MATCH, WRAP));

        FrameLayout resultsFrame = new FrameLayout(activity);
        grid = new ChannelGrid(activity, onTune, onToggleFavourite);
        grid.setShowSources(true);
        resultsFrame.addView(grid, new FrameLayout.LayoutParams(MATCH, MATCH));

        emptyView = new TextView(activity);
        emptyView.setTextSize(15);
        emptyView.setTextColor(theme.textSecondary);
        // Near the top, so the message stays visible above the floating system TV keyboard.
        emptyView.setGravity(Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        emptyView.setPadding(px(48), px(24), px(48), 0);
        emptyView.setLineSpacing(px(3), 1f);
        emptyView.setFocusable(false);
        resultsFrame.addView(emptyView, new FrameLayout.LayoutParams(MATCH, MATCH));

        LinearLayout.LayoutParams resultsParams = new LinearLayout.LayoutParams(MATCH, 0, 1);
        resultsParams.topMargin = px(4);
        resultsParams.bottomMargin = px(8);
        root.addView(resultsFrame, resultsParams);
        update();
    }

    // --- Query -----------------------------------------------------------------------------------

    boolean hasQuery() {
        return !query.isEmpty();
    }

    void clearQuery() {
        if (!edit.getText().toString().isEmpty()) {
            edit.setText("");
        }
    }

    /** Count line for the browser header under "Channels". */
    String subtitle() {
        if (query.isEmpty()) {
            return "Search  ·  type a channel name or number";
        }
        int count = results.size();
        if (count == 0) {
            return "Search  ·  no matches for “" + query + "”";
        }
        return "Search  ·  " + count + (count == 1 ? " match" : " matches") + " for “" + query + "”";
    }

    /** Re-enters the Search tab: rebuilds matches for the current query. */
    void activate() {
        update();
    }

    /** Leaves the Search tab: closes the keyboard if it is still up. */
    void deactivate() {
        hideKeyboard();
    }

    /** Rebuilds the matches for the current query and refreshes the grid and empty message. */
    private void update() {
        boolean gridHadFocus = grid.hasFocus();
        results.clear();
        results.addAll(ChannelStore.search(activity, query));
        if (!query.isEmpty()) {
            List<IptvChannel> iptv = IptvStore.search(activity, query);
            for (int i = 0; i < Math.min(iptv.size(), MAX_IPTV); i++) {
                results.add(new Channel(iptv.get(i)));
            }
        }
        grid.setChannels(results, 0);
        if (query.isEmpty()) {
            emptyView.setText("Search " + total() + " channels by name or number.\n"
                    + "Start typing on the TV keyboard.");
        } else if (results.isEmpty()) {
            emptyView.setText("No channels match “" + query + "”.\nTry a shorter name or a channel number.");
        }
        boolean hasResults = !results.isEmpty();
        emptyView.setVisibility(hasResults ? View.GONE : View.VISIBLE);
        grid.setVisibility(hasResults ? View.VISIBLE : View.GONE);
        if (!hasResults && gridHadFocus) {
            focusEdit();
        }
        onSubtitle.accept(subtitle());
    }

    /** Airtel's channels and every enabled IPTV source's loaded ones. */
    private int total() {
        int total = ChannelStore.all(activity).size();
        for (IptvSource source : IptvStore.sources(activity)) {
            if (source.enabled) {
                total += IptvStore.channels(activity, source.id).size();
            }
        }
        return total;
    }

    /** Redraws the favourite stars after they change. */
    void refresh() {
        grid.refreshFavourites();
    }

    private void applyQuery(String text) {
        String next = text == null ? "" : text.trim();
        if (next.equals(query)) {
            return;
        }
        query = next;
        update();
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

    private void focusResults() {
        if (results.isEmpty()) {
            return;
        }
        if (!grid.focusCurrent()) {
            grid.post(grid::focusCurrent);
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

    /** Search/Done on the keyboard: close the keyboard and move to the first result card. */
    private void submit() {
        if (results.isEmpty()) {
            return;
        }
        hideKeyboard();
        focusResults();
    }

    // --- Search pill -----------------------------------------------------------------------------

    /** A compact pill like the system search field: a magnifier, the query, an accent ring on focus. */
    private View pillHolder() {
        FrameLayout holder = new FrameLayout(activity);
        holder.setPadding(px(48), px(8), px(48), px(4));
        // Centred over the grid, like the system search bar.


        pill = new LinearLayout(activity);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setBackground(pillBackground(false));

        icon = new ImageView(activity);
        icon.setImageResource(R.drawable.ic_search);
        icon.setColorFilter(theme.textSecondary, PorterDuff.Mode.SRC_IN);
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(px(24), px(24));
        iconParams.leftMargin = px(22);
        iconParams.rightMargin = px(12);
        pill.addView(icon, iconParams);

        edit = new EditText(activity);
        edit.setBackground(null);
        edit.setPadding(0, 0, 0, 0);
        edit.setSingleLine(true);
        edit.setTextSize(19);
        edit.setTextColor(theme.text);
        edit.setHint("Search channels by name or number");
        edit.setHintTextColor(theme.textSecondary);
        edit.setTypeface(MEDIUM);
        edit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        edit.setImeOptions(EditorInfo.IME_ACTION_SEARCH | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | EditorInfo.IME_FLAG_NO_FULLSCREEN);
        edit.setFilters(new InputFilter[]{new InputFilter.LengthFilter(MAX_QUERY)});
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
                    if (!results.isEmpty()) {
                        hideKeyboard();
                        focusResults();
                    }
                    return true;
                case KeyEvent.KEYCODE_DPAD_UP:
                    hideKeyboard();
                    onTabs.run();
                    return true;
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

        int width = Math.min(px(600), activity.getResources().getDisplayMetrics().widthPixels - px(96));
        FrameLayout.LayoutParams pillParams = new FrameLayout.LayoutParams(width, px(56));
        pillParams.gravity = Gravity.CENTER_HORIZONTAL;
        holder.addView(pill, pillParams);
        return holder;
    }

    /** Fill lifts slightly and gains a thin focus ring while the field is focused. */
    private GradientDrawable pillBackground(boolean focused) {
        GradientDrawable background = rounded(Theme.blend(theme.surface, theme.text,
                focused ? 0.10f : 0.08f), 28);
        background.setStroke(px(focused ? 2 : 1), focused ? theme.focusRing : theme.outline);
        return background;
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
