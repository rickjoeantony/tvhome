package dev.tvhome;

import android.content.Context;
import android.graphics.Color;

import java.util.List;

/**
 * Colours and shape for every TV Home screen, chosen by the user and kept across restarts (Prefs).
 *
 * The rice themes follow their published palettes, with tile surfaces and secondary text lifted a
 * little where the original is too close to the background to read across a room. Each theme also
 * derives the shared surface tokens screens draw with (raised cards, hairlines, soft accent fills),
 * so Settings, search, menus and Home stay one visual system when the palette changes.
 */
final class Theme {

    final String id;
    final String name;
    /** Background gradient, top to bottom. */
    final int backgroundTop;
    final int backgroundBottom;
    /** Tile fill, unfocused. */
    final int surface;
    /** Slightly lifted card/row fill; derived. */
    final int raised;
    /** Hairline border for cards and rows on surface; derived from text at 14%. */
    final int outline;
    final int accent;
    /**
     * Accent for small text (kickers, status lines, chevrons): accent moved towards text until it
     * reads at 4.5:1 on the background and on surface. Fills and rings keep accent.
     */
    final int accentText;
    /** Accent mixed into surface (18%, less where text would not read), for chips and soft highlights. */
    final int accentSoft;
    /** Text that reads on accent and on live fills. */
    final int onAccent;
    final int onLive;
    /** The lighter band behind channel and app art. */
    final int logoBand;
    /** Neutral chip / key fill on surface. */
    final int mutedFill;
    /** Opaque panel behind menus and dialogs above the background. */
    final int panel;
    final int text;
    final int textSecondary;
    /** The LIVE badge and Live TV tile. */
    final int live;
    final int cornerRadiusDp;
    /** Stroke around the focused tile or row. */
    final int focusRing;
    /** Translucent accent, for a halo or shadow behind the focused tile. */
    final int glow;
    /** True for the opt-in light palettes. */
    final boolean light;

    Theme(String id, String name, int backgroundTop, int backgroundBottom, int surface, int accent,
            int text, int textSecondary, int live, int cornerRadiusDp) {
        this(id, name, backgroundTop, backgroundBottom, surface, accent, text, textSecondary, live,
                cornerRadiusDp, text);
    }

    Theme(String id, String name, int backgroundTop, int backgroundBottom, int surface, int accent,
            int text, int textSecondary, int live, int cornerRadiusDp, int focusRing) {
        this.id = id;
        this.name = name;
        this.backgroundTop = backgroundTop;
        this.backgroundBottom = backgroundBottom;
        this.surface = surface;
        this.accent = accent;
        this.text = text;
        this.textSecondary = textSecondary;
        this.live = live;
        this.cornerRadiusDp = cornerRadiusDp;
        this.focusRing = focusRing;
        this.glow = (accent & 0x00FFFFFF) | 0x80000000;
        this.light = Color.luminance(backgroundTop) > 0.5;
        this.raised = blend(surface, text, 0.06f);
        this.outline = 0x24000000 | (text & 0xFFFFFF);
        this.accentSoft = tint(surface, accent, 0.18f);
        this.logoBand = blend(surface, text, 0.08f);
        this.mutedFill = blend(surface, text, 0.10f);
        this.panel = blend(backgroundBottom, surface, light ? 0.85f : 0.60f);
        this.onAccent = readableOn(accent);
        this.onLive = readableOn(live);
        this.accentText = towardsText(accent, 4.5);
    }

    private static final Theme MIDNIGHT = new Theme("midnight", "Midnight",
            0xFF101418, 0xFF000000, 0xFF1C2127, 0xFF4F8CFF, 0xFFFFFFFF, 0xFFA8B0BA, 0xFFE50914, 16);

    // Rice themes ring the focused tile in their accent; the neutral ones keep a white ring.
    private static final List<Theme> ALL = List.of(
            MIDNIGHT,
            new Theme("oled", "OLED Black",
                    0xFF000000, 0xFF000000, 0xFF1A1A1A, 0xFFFFFFFF, 0xFFFFFFFF, 0xFF9E9E9E, 0xFFE50914, 12),
            new Theme("airtel-red", "Airtel Red",
                    0xFF1A0606, 0xFF000000, 0xFF221C1C, 0xFFE40000, 0xFFFFFFFF, 0xFFBDB3B3, 0xFFE40000, 12),
            new Theme("catppuccin-mocha", "Catppuccin Mocha",
                    0xFF1E1E2E, 0xFF11111B, 0xFF313244, 0xFFCBA6F7, 0xFFCDD6F4, 0xFFA6ADC8, 0xFFF38BA8, 16,
                    0xFFCBA6F7),
            new Theme("nord", "Nord",
                    0xFF2E3440, 0xFF242933, 0xFF434C5E, 0xFF88C0D0, 0xFFECEFF4, 0xFFB8C0CE, 0xFFBF616A, 8,
                    0xFF88C0D0),
            new Theme("tokyo-night", "Tokyo Night",
                    0xFF1A1B26, 0xFF16161E, 0xFF292E42, 0xFF7AA2F7, 0xFFC0CAF5, 0xFFA9B1D6, 0xFFF7768E, 12,
                    0xFF7AA2F7),
            new Theme("gruvbox-dark", "Gruvbox Dark",
                    0xFF282828, 0xFF1D2021, 0xFF3C3836, 0xFFFABD2F, 0xFFEBDBB2, 0xFFBDAE93, 0xFFFB4934, 4,
                    0xFFFABD2F),
            new Theme("rose-pine", "Rosé Pine",
                    0xFF191724, 0xFF110F18, 0xFF2A273F, 0xFFC4A7E7, 0xFFE0DEF4, 0xFFA6A2C0, 0xFFEB6F92, 20,
                    0xFFC4A7E7),
            new Theme("dracula", "Dracula",
                    0xFF282A36, 0xFF21222C, 0xFF44475A, 0xFFBD93F9, 0xFFF8F8F2, 0xFFB3B6CC, 0xFFFF5555, 12,
                    0xFFBD93F9),
            new Theme("everforest-dark", "Everforest Dark",
                    0xFF2D353B, 0xFF232A2E, 0xFF3D484D, 0xFFA7C080, 0xFFD3C6AA, 0xFF9DA9A0, 0xFFE67E80, 16,
                    0xFFA7C080),
            // base03 background; base2 text, as base0 is under 4.5:1 on a tile. The tile is a shade
            // under 0B4252 so the blue ring and toggles keep 3:1 on it.
            new Theme("solarized-dark", "Solarized Dark",
                    0xFF002B36, 0xFF00212B, 0xFF0A4050, 0xFF268BD2, 0xFFEEE8D5, 0xFF93A1A1, 0xFFDC322F, 8,
                    0xFF268BD2),
            new Theme("amoled-neon", "Amoled Neon",
                    0xFF08000F, 0xFF000000, 0xFF16121E, 0xFF00E5FF, 0xFFFFFFFF, 0xFFA7A3B8, 0xFFFF2E88, 16,
                    0xFF00E5FF),
            // Graphite: near-black with white accent, soft charcoal panels and a cooler cast.
            new Theme("graphite", "Graphite",
                    0xFF23262B, 0xFF0B0C0F, 0xFF2F333A, 0xFFF5F5F7, 0xFFF7F7FA, 0xFFA9AEB8, 0xFFFF5A5F, 16,
                    0xFFF5F5F7),
            new Theme("ocean", "Ocean",
                    0xFF072A3A, 0xFF03151F, 0xFF0D3B4F, 0xFF35D0BA, 0xFFEAF7F8, 0xFF9BC5CD, 0xFFFF6B6B, 14,
                    0xFF35D0BA),
            new Theme("sunset", "Sunset",
                    0xFF2A1024, 0xFF120714, 0xFF3D1A33, 0xFFFF9E64, 0xFFFFF1E6, 0xFFD3AEC0, 0xFFFF5C7A, 18,
                    0xFFFF9E64),
            new Theme("forest", "Forest",
                    0xFF0F1F17, 0xFF07120C, 0xFF183225, 0xFF7EE08A, 0xFFEAF6EC, 0xFF9CBEAA, 0xFFFF7A6B, 14,
                    0xFF7EE08A),
            new Theme("royal", "Royal",
                    0xFF1A1038, 0xFF0D0820, 0xFF2A1E55, 0xFFF6C453, 0xFFF5F0FF, 0xFFB1A6D6, 0xFFFF6B8A, 16,
                    0xFFF6C453),
            // Last and opt-in: white backgrounds glare on a TV (DESIGN.md).
            new Theme("catppuccin-latte", "Catppuccin Latte (light)",
                    0xFFEFF1F5, 0xFFDCE0E8, 0xFFFFFFFF, 0xFF8839EF, 0xFF4C4F69, 0xFF5C5F77, 0xFFD20F39, 16,
                    0xFF8839EF),
            // Pure monochrome: paper-white background, ink-black accent and generous corners.
            new Theme("mono-light", "Mono Light (light)",
                    0xFFFFFFFF, 0xFFE9ECF1, 0xFFFFFFFF, 0xFF111111, 0xFF111111, 0xFF5B606B, 0xFFD62828, 16,
                    0xFF111111));

    /** Every built-in theme, in picker order; the first is the default. */
    static List<Theme> all() {
        return ALL;
    }

    /** The picked theme with the user's accent, corner radius and panel transparency applied. */
    static Theme current(Context context) {
        Theme base = find(Prefs.themeId(context));
        int accent = Prefs.accentOverride(context);
        int radius = Prefs.cornerRadiusOverride(context);
        boolean translucent = Prefs.translucentPanels(context);
        if (accent == 0 && radius < 0 && !translucent) {
            return base;
        }
        // A custom accent also colours the ring, so it is moved towards text where it would not show.
        int ring = accent == 0 ? base.focusRing : base.accentFor(accent);
        // Translucent surfaces keep 80% opacity: the dimmed wallpaper shows through cards and rows
        // while text keeps its contrast. Derived raised/band/panel tokens build on this surface.
        int surface = translucent ? (base.surface & 0x00FFFFFF) | 0xCC000000 : base.surface;
        return new Theme(base.id, base.name, base.backgroundTop, base.backgroundBottom, surface,
                accent == 0 ? base.accent : ring, base.text, base.textSecondary, base.live,
                radius < 0 ? base.cornerRadiusDp : radius, ring);
    }

    /** The built-in theme with this id, without the user's overrides; the default for unknown ids. */
    static Theme find(String id) {
        for (Theme theme : ALL) {
            if (theme.id.equals(id)) {
                return theme;
            }
        }
        return MIDNIGHT;
    }

    static void setCurrent(Context context, String id) {
        Prefs.setThemeId(context, id);
    }

    /** The name shown: Airtel Red is Crimson off the Airtel box. */
    String label(Context context) {
        return id.equals("airtel-red") && !AirtelTv.isAirtelBox(context) ? "Crimson" : name;
    }

    /**
     * The colour on fill that reads best: the theme's text or darkest background, pure white or
     * pure black, whichever has the highest contrast. Pastel accents and reds (Catppuccin,
     * Gruvbox, Dracula...) want dark text; deep reds want light.
     */
    int readableOn(int fill) {
        int best = text;
        double most = contrast(text, fill);
        for (int candidate : new int[]{backgroundBottom, 0xFFFFFFFF, 0xFF000000}) {
            double value = contrast(candidate, fill);
            if (value > most) {
                most = value;
                best = candidate;
            }
        }
        return best;
    }

    /**
     * The accent a picked colour becomes on this theme: opaque, and moved towards text until it
     * shows at 3:1 on both ends of the background and on surface, as a focus ring must.
     */
    int accentFor(int colour) {
        return towardsText(colour | 0xFF000000, 3);
    }

    /** The Live TV tile's fill, top left to bottom right. */
    int[] liveFill() {
        return titled(blend(live, surface, 0.55f), blend(live, backgroundBottom, 0.85f));
    }

    /** The Favourites tile's accent fill, top left to bottom right. */
    int[] accentFill() {
        return titled(blend(accent, surface, 0.55f), blend(accent, backgroundBottom, 0.82f));
    }

    /**
     * base tinted with colour by amount, or by less where text would fall under 4.5:1 (secondary
     * text under 3:1) on it: the fill behind chips, badges and focused rows.
     */
    int tint(int base, int colour, float amount) {
        int result = blend(base, colour, amount);
        while (amount > 0 && (contrast(text, result) < 4.5 || contrast(textSecondary, result) < 3)) {
            amount -= 0.02f;
            result = blend(base, colour, Math.max(0, amount));
        }
        return result;
    }

    /** A channel tile's fill tinted with hue (its own colour), top left to bottom right. */
    int[] hueFill(int hue) {
        return titled(blend(surface, hue, 0.3f), blend(surface, hue, 0.1f));
    }

    /**
     * A tile gradient moved towards surface until text reads on it at 4.5:1 where a bottom-left
     * title runs, from a quarter to three quarters of the way along the gradient.
     */
    private int[] titled(int top, int bottom) {
        int[] colors = {top, bottom};
        for (float amount = 0.1f; amount <= 1f
                && Math.min(contrast(text, blend(colors[0], colors[1], 0.25f)),
                        contrast(text, blend(colors[0], colors[1], 0.75f))) < 4.5;
                amount += 0.1f) {
            colors[0] = blend(top, surface, amount);
            colors[1] = blend(bottom, surface, amount);
        }
        return colors;
    }

    /** colour moved towards text until it reaches ratio on both ends of the background and on surface. */
    private int towardsText(int colour, double ratio) {
        int result = colour;
        for (float amount = 0.1f; worstContrast(result) < ratio && amount <= 1f; amount += 0.1f) {
            result = blend(colour, text, amount);
        }
        return result;
    }

    private double worstContrast(int colour) {
        return Math.min(contrast(colour, surface),
                Math.min(contrast(colour, backgroundTop), contrast(colour, backgroundBottom)));
    }

    /** Mixes two colours; amount 0 gives from, 1 gives to. */
    static int blend(int from, int to, float amount) {
        return Color.argb(
                mix(Color.alpha(from), Color.alpha(to), amount),
                mix(Color.red(from), Color.red(to), amount),
                mix(Color.green(from), Color.green(to), amount),
                mix(Color.blue(from), Color.blue(to), amount));
    }

    private static int mix(int from, int to, float amount) {
        return Math.round(from + (to - from) * amount);
    }

    /** WCAG contrast ratio, 1 to 21; alpha is ignored. */
    static double contrast(int a, int b) {
        double la = Color.luminance(a);
        double lb = Color.luminance(b);
        return (Math.max(la, lb) + 0.05) / (Math.min(la, lb) + 0.05);
    }
}
