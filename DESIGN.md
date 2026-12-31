# TV Home: design spec

Target: 1920×1080 @ 320 dpi = **960×540 dp**, D-pad only, 2 GB RAM, weak Mali-class GPU, plain framework Views.
Design in dp at 960×540 ([Android TV layouts](https://developer.android.com/design/ui/tv/guides/styles/layouts)).

## 1. Layout grid

| Item | Value | Why |
|---|---|---|
| Safe margins | **48 dp** left/right, **24 dp** top/bottom | Android TV: 5% = 48/27 dp ([layouts](https://developer.android.com/design/ui/tv/guides/styles/layouts)). tvOS: 80/60 pt at 1080p = 40/30 dp ([HIG Layout](https://developer.apple.com/design/human-interface-guidelines/layout)) |
| Content width | 864 dp | 960 − 2×48 |
| Banner tile | **160×90 dp**, radius **12 dp** | 160×90 dp is the Android TV banner size (320×180 px xhdpi, [banner spec](https://developer.android.com/design/ui/tv/guides/system/tv-app-icon-guidelines)), so unfocused tiles map 1:1 to pixels on this box |
| Columns | **5 × 160 + 4 × 16 gap = 864 dp** | Fits the safe width exactly. Scaled 1.1, a tile grows 8 dp per side, leaving 8 dp to its neighbour. 6 or 7 columns (Tiles per row) shrink the tile; rows always fill 864 dp |
| Header | y 24 → about 106 (Large clock) or 97 | One row: the shelf (kind, title, detail of the focused item) on the left, then the clock, date and network status, then the 44 dp settings gear. The header clips nothing in its padding, so the gear's ring and glow reach into the right margin |
| Row block | title 16 sp + 4/14 dp padding (≈ 39) + tile 90 + gap 24 = **≈ 153 dp** | tvOS asks for extra spacing around titled rows. Focus scale adds 4.5 dp top and bottom |
| Chips row | chip 40 + gap 24 = **64 dp**, no title | The assistant's suggestions: short enough that Continue's tiles stay above the scrim |
| Viewport | the rows scroll under the fixed header; the column has 24 dp top padding for the first row's zoom, ring and glow | `HomeScrollView` keeps 40 dp above the focused row (its title) and 48 dp below it (ring and glow, clear of the scrim) |
| Bleed | horizontal rows run past the right margin to the screen edge (`clipToPadding=false`) | "Allow partial display of offscreen elements" ([layouts](https://developer.android.com/design/ui/tv/guides/styles/layouts)) |

```
y=24   48│ AIRTEL XSTREAM                              9:45 PM      │48
         │ Live TV                              Thursday, 26 Dec    │
         │ Watch now · Continue Sun TV HD       ● Ethernet     [⚙] │
y≈106    ├─ rows scroll under here ──────────────────────────────── │
y≈130    │ Live TV                                                  │
y≈169    │ [LIVE TV][ FAVS  ][ALL CH ][  755  ][  759  ][ 4…  ──▶ bleed
y≈283    │ (Ask)(Put on Sun TV HD)(What's on now?)(Play Tamil…  ──▶
y≈347    │ Continue                                                 │
y≈386    │ [Sun TV ][YouTube][  453  ][Netflix][Hotstar]            │
y≈500    │ My apps          [ bottom fade scrim, 56 dp ]            │
```

Sections, in the user's order (Settings > Home > Sections, each can be hidden or moved):

| Section | What it shows |
|---|---|
| Live TV | Live TV, which follows Settings > TV channels > Default source: on Airtel TV it resumes the last channel tuned from TV Home ("Watch now" until there is one); on an IPTV or provider source it resumes the last channel played from it, or says "Press OK to pick a channel" and opens the channel browser on it. Its kind line names the source. Then Favourites, All channels and the favourite channels; a favourite without a name shows "Channel N" and its source. One row that slides |
| Assistant suggestions | An Ask chip (opens the assistant listening), then 3 or 4 requests ("Put on" the first named favourite, "What's on now?", "Play Tamil songs on YouTube", "Sleep in 30 minutes"). OK opens `AssistantActivity` with a String extra `request`. Chips are tiles 40 dp tall, zoom capped at 1.05 |
| Continue | One row, newest first: channels tuned from TV Home (`Prefs.recentChannelTimes`) mixed with apps used from anywhere (`UsageStatsManager`, falling back to Home's own launch records). Airtel's own app is left out; its channels stand for it |
| My apps | Pinned apps. Empty, it shows one Add apps tile that lists apps to pin |
| All apps | Every launchable app not hidden, then a Hidden apps tile when any are hidden |

Rows with nothing to show are hidden rather than holding a placeholder.

Icon-only app tile: same 160×90 card, 40 dp icon centred, then 6 dp, then a 14 sp label, single line, ellipsized.

## 2. Focus spec

Reference values: tv-material3 `CardDefaults` uses focused scale **1.1**, a **3 dp** border, an 8 dp shape and no glow ([Card.kt](https://github.com/androidx/androidx/blob/androidx-main/tv/tv-material/src/main/java/androidx/tv/material3/Card.kt)). Its `SurfaceScaleTokens` are focus **300 ms**, unfocus **500 ms**, press **120 ms**, release **300 ms**, easing **cubic-bezier(0, 0, 0.2, 1)** ([tokens/SurfaceTokens.kt](https://github.com/androidx/androidx/blob/androidx-main/tv/tv-material/src/main/java/androidx/tv/material3/tokens/SurfaceTokens.kt)). The guidelines list scales of 1.025, 1.05 and 1.1, and glow from 2 to 32 dp tinted "according to image or brand colour" ([focus system](https://developer.android.com/design/ui/tv/guides/styles/focus-system)). FLauncher uses 1.1, 200 ms and a 10% black scrim on unfocused banners ([app_card.dart](https://gitlab.com/flauncher/flauncher/-/blob/master/lib/widgets/app_card.dart)). CleanYourTV uses 1.04 at 160 ms plus a spring-driven glass highlight ([source](https://github.com/Gathin23/cleanyourtv/tree/main/launcher)).

| Property | Value |
|---|---|
| Scale | **1.10** for 160×90 tiles (the Focus zoom setting: 1, 1.05, 1.10 or 1.15). 1.05 for the channel tabs. Settings and menu rows don't zoom |
| Pressed | 1.04 in 120 ms, back to 1.10 in 200 ms |
| Ring | **2 dp** stroke past a **2 dp** gap of background, radius = tile radius + gap (concentric). Colour = `focusRing`, at least 3:1 on both background ends and `surface` |
| Ring on rows, buttons, fields | **2 dp** stroke on the edge plus an accent `Theme.tint` fill (Settings, menus); the search field lifts its fill instead |
| Glow | 4 bands of 2 dp outside the ring (8 dp in all). Colour = dominant colour of the focused banner (fallback `accent`); alpha follows the Glow setting (`0x80 × strength / 60`) |
| Unfocused | No ring. Optional 10% black scrim via `ImageView.setColorFilter(0x1A000000, SRC_ATOP)` |
| Z-order | `setTranslationZ(1)` on focus. Never `bringToFront()`, which calls `requestLayout()` |

Draw the ring and glow **once**: only the focused tile draws them, in `TileView.onDrawForeground`, so unfocused tiles cost nothing extra.

## 3. Motion rules

```java
static final TimeInterpolator EASE = new PathInterpolator(0f, 0f, 0.2f, 1f);   // tv-material3 curve
static final TimeInterpolator GLIDE = t -> (float) (1 - Math.exp(-7 * t) * Math.cos(7 * t)); // ~4% overshoot spring
```

| Motion | Duration | Curve |
|---|---|---|
| Tile scale in / out | **200 / 250 ms** (tv-material3's 300/500 ms feels laggy when a key is held) | EASE |
| Highlight travel | 220 ms | GLIDE |
| Key repeat (`event.getRepeatCount() > 0`) | **≤ 90 ms** or snap; skip the shelf animation | linear |
| Shelf text swap | fade out and move 12 dp in 100 ms, fade in in 180 ms | EASE |
| Ambient glow colour | `ArgbEvaluator` over 360 ms; alpha dips to 0.35, then returns to 1 over 500 ms | EASE |
| Theme switch | none: Home recreates when Settings closes, on the tile or gear that had focus and without the slide-in; Settings redraws itself and Home's window background as soon as the wallpaper is drawn | – |
| First build | rows stay hidden until the first `loadHome` result (or 500 ms), then sections rise in 12 dp and fade in over 260 ms, 60 ms apart | EASE |

Reduced motion (`Prefs.reducedMotion`) turns off every zoom, fade, slide and focus-driven smooth scroll (`setSmoothScrollingEnabled(false)` on every `ScrollView` and `HorizontalScrollView`).

Never move focus without user input ([HIG Focus](https://developer.apple.com/design/human-interface-guidelines/focus-and-selection)).

## 4. Typography

Stock Android 14 ships **variable Roboto**. The families available are `sans-serif`, `sans-serif-thin`, `-light`, `-medium`, `-black`, `sans-serif-condensed` (`-light`, `-medium`), `sans-serif-smallcaps`, `serif`, `monospace`, `casual` and `cursive`. On API 28+, `Typeface.create(Typeface.SANS_SERIF, 600, false)` gives any weight. **Google Sans is not part of AOSP.** It appears only on Google-built Google TV images, and `Typeface.create("google-sans", …)` falls back to Roboto without warning. To check for it, look for its file in `SystemFonts.getAvailableFonts()` (API 29), but don't depend on it. Android TV's default typeface is Roboto ([typography](https://developer.android.com/design/ui/tv/guides/styles/typography)). tvOS body text is 29 pt at 1080p (≈ 14.5 dp) with a 23 pt minimum (≈ 11.5 dp), and Apple advises against light weights at small sizes ([HIG Typography](https://developer.apple.com/design/human-interface-guidelines/typography)).

| Role | sp | Weight | Colour | Ref (tv-m3) |
|---|---|---|---|---|
| Clock | 34 | 300 light, `setFontFeatureSettings("tnum")` | text | ≈ displaySmall 36 |
| Date / greeting | 14 | 500 | textSecondary | titleSmall |
| Shelf title | 28 | 500 | text | headlineMedium 28 |
| Shelf meta | 15 | 400 | textSecondary | bodyMedium |
| Suggestion chip | 15 | 500 | text | labelLarge |
| Idle clock / date | 96 / 20 | 300 light, tnum / 500 | text / textSecondary (light grey on light themes) | displayLarge |
| Row title | 16 | 500, letterSpacing 0.02 | text at 85% (100% on light themes) | titleMedium 16/500 |
| Tile label | 14 (min 12) | 500 | text | labelLarge |
| Channel number | 24 | 700, tnum | text | headlineSmall |
| Channel name | 14 | 500 | text | – |
| LIVE badge, counts, kickers, key caps | 12 | 500–700, CAPS, letterSpacing 0.08–0.16 | onLive / accentText / text | labelSmall |
| Details, hints, captions | 14 | 400–500 | textSecondary | bodyMedium |

Use weights below 300 only at 28 sp and above. Minimums: **12 sp** for caps labels and badges, **14 sp** for any sentence (details, hints, captions). Tile text scales with the tile and the UI scale setting but stays at 12 sp or more. The miniatures in Settings (Look & feel preview, theme cards) are pictures of Home and may go to 10 sp.

## 5. Colour tokens

Each theme stores `backgroundTop`, `backgroundBottom`, `surface`, `accent`, `text`, `textSecondary`, `live`, the corner radius and `focusRing`. The rice palettes come from their official sources: [Catppuccin](https://github.com/catppuccin/palette), [Rosé Pine](https://github.com/rose-pine/palette), [Tokyo Night](https://github.com/folke/tokyonight.nvim), [Gruvbox](https://github.com/morhetz/gruvbox), [Everforest](https://github.com/sainnhe/everforest/blob/master/palette.md), [Nord](https://www.nordtheme.com/docs/colors-and-palettes), [Dracula](https://draculatheme.com/contribute) and [Solarized](https://ethanschoonover.com/solarized/), with tile surfaces and secondary text lifted where the original is too close to the background.

Base pairs every theme must meet: `text` 4.5:1 and `textSecondary` 3:1 on both background ends, `surface`, `raised` and `panel`. The focus ring must reach 3:1 on both background ends.

Derived tokens (`Theme.java`) are computed, never stored. Use them rather than mixing colours in screen code:

| Token | Rule |
|---|---|
| `onAccent`, `onLive` | Whichever of `text`, `backgroundBottom`, white or black contrasts most with the fill |
| `accentText` | `accent` moved towards `text` until 4.5:1 on both background ends and `surface`. Use it for any accent-coloured **text**: kickers, CH prefix, chevrons, ticks, status lines. Fills, rings and dots keep `accent` |
| Custom accent (`accentFor`) | The picked colour, made opaque and moved towards `text` until 3:1 on both background ends and `surface`. It becomes both `accent` and `focusRing`. The swatches show this adjusted colour |
| `raised`, `logoBand`, `mutedFill` | `surface` mixed with `text` at 6 %, 8 % and 10 % |
| `outline` | `text` at 14 % (decorative hairline) |
| `panel` | `backgroundBottom` to `surface`, 60 % (85 % on light themes): menus and dialogs |
| `accentSoft`, `tint(base, colour, amount)` | `base` tinted with `colour`, less where `text` would fall under 4.5:1 or `textSecondary` under 3:1. Used for chips, badges and focused rows (Settings 12 %, menus 16 %) |
| `liveFill`, `accentFill`, `hueFill(hue)` | Tile gradients for Live TV, Favourites and channel tiles, moved towards `surface` until a bottom-left title reads at 4.5:1 |
| `glow` | `accent` at 50 % alpha, scaled by the Glow setting |

Screen rules built on the tokens:
- The bottom scrim fades from transparent to `backgroundBottom`.
- The ambient glow never takes the shelf text under 4.5:1 / 3:1 (`GlowView.readableAlpha`). On light themes it is a pale tint, so it brightens the page.
- Wallpapers get a legibility floor (`Wallpaper.legibleDim`). The dim rises past the user's setting, up to 90 %, until nine in ten points of the picture keep `text` at 4.5:1 and `textSecondary` at 3:1.
- Translucent panels keep `surface` at 80 %. With the floor above, text on them still meets its target.

Notes:
- `#E40000` for Airtel is an approximation, not an official brand spec.
- Dracula's comment colour `#6272A4` reaches only 2.5:1 on a tile, so it was lifted.
- Solarized's tile is `#0A4050`, a shade under `#0B4252`, so its blue ring and toggles keep 3:1 on it.
- Keep Latte opt-in. Google advises against white backgrounds on TV because they glare and draw more power ([colour on TV](https://developer.android.com/design/ui/tv/guides/foundations/color-on-tv)).
- Dither every gradient (`Paint.setDither(true)`) because TVs band ([colour on TV](https://developer.android.com/design/ui/tv/guides/foundations/color-on-tv)).

## 6. Signature ideas

1. **Top shelf and ambient glow** (CleanYourTV, `MainActivity.setAmbient`):
   - Render one 480×270 white `RadialGradient` mask once, centred at (0.28 w, 0.22 h) with radius 0.65 w and alpha stops 0x5C, 0x26, 0x00.
   - Stretch it full screen (`Gravity.FILL`) and recolour it with `setTint()` on each focus change. Nothing is redrawn or uploaded again.
   - Call `forceHasOverlappingRendering(false)` on it so fades stay cheap.
   - As built (`GlowView`):
     - The mask covers the top-left 75 × 60 % of the screen, with alpha stops 0x4A and 0x20 at Medium, scaled by the Glow setting.
     - It is recoloured through a colour filter.
     - Each colour's paint alpha is capped so the shelf text keeps 4.5:1, and 3:1 for secondary text, over `backgroundTop`.
2. **Dominant colour without AndroidX Palette** (CleanYourTV `AppAdapter.dominantColor`):
   - Draw the banner or icon into a 24×24 bitmap and run `getPixels`.
   - Skip pixels with alpha < 128, saturation < 0.3 or value < 0.25.
   - Sort hues into 12 bins of 30°, weighted by saturation × value. Average the RGB of the heaviest bin.
   - If the total weight is under 3%, return neutral `#6E6E73`.
   - For the glow, clamp value to 0.5–0.8.
   - Compute off the UI thread and cache by package plus `lastUpdateTime`.
3. **One floating highlight** in place of per-tile rings, in two styles:
   - *Ring*: 3 dp accent stroke plus a halo.
   - *Glass*: a white 24%→7% vertical fill, a 45% top specular, a 1.5 dp rim and a 12-ring stepped glow.
   - Both use `LAYER_TYPE_HARDWARE` and only translate, so the glow costs one draw, not one per frame.
4. **Uniform tiles for apps without banners**:
   - Fill the 16:9 card with a vertical gradient of the icon's dominant colour: top value ≤ 0.62, bottom = top × 0.6.
   - Shift hues between 42° and 70° to 36° so darkened yellow turns amber, not olive.
   - Place the icon and label on top. The grid then reads as one system, as on tvOS.
5. **Logo-less channel tiles**:
   - Show the channel number large in tabular digits, with the name below.
   - Tint each tile with a gradient whose hue comes from `name.hashCode()` (saturation and value fixed per theme), so channels are easy to tell apart.
   - Add a LIVE pill. Its dot pulses (alpha 1→0.4, 1.2 s) only on the focused tile.
6. **Idle dim** (tvOS: "after a period of inactivity, out-of-focus content dims", [HIG Images](https://developer.apple.com/design/human-interface-guidelines/images)): after 30 s with no key press, fade unfocused rows to 0.4 and raise the glow. Any key restores them in 150 ms. *Not built.* Built instead, off by default: the **idle clock** (Settings > Home > Idle clock). After 5, 10 or 30 minutes on Home with no key, Home dims under 85 % black with a 96 sp clock and the date, placed a little differently each time; the next key only wakes it.
7. **Theme picker with live preview** using a flavour + accent model, as in Catppuccin ports:
   - Swatch cards render a miniature home: background, three tiles and the ring.
   - The second step picks an accent from the theme's own palette.
8. **Customisation options**, stored in `SharedPreferences`, in the spirit of Projectivy's per-row styles and wallpaper brightness/blur controls and ATV Launcher Pro's 7 tile layouts and per-row backgrounds ([Projectivy](https://play.google.com/store/apps/details?id=com.spocky.projengmenu), [ATV Launcher Pro](https://play.google.com/store/apps/details?id=ca.dstudio.atvlauncher.pro)):
   - Corner radius: 0, 8, 12, 16 or 24.
   - Focus style: ring, glass, halo or lift-only. *Not built: ring and glow only.*
   - 5, 6 or 7 columns (as built).
   - 12 h or 24 h clock; Large, Compact or Hidden clock (as built).
   - Glow Off, Low, Medium or High (as built).
   - Wallpaper image: bake the dim into a 1280×720 bitmap rather than using an overlay View. As built, the bitmap is screen-sized, and bright pictures get extra dim so text stays readable (§5).

Wolf Launcher was not reviewed because its listing was unavailable.

## 7. Performance on this box

- During focus changes, animate only `scaleX`, `scaleY`, `translationX`, `translationY` and `alpha` through `ViewPropertyAnimator`. These are RenderNode properties, so changing them triggers no `onDraw` and no layout.
- Avoid `requestLayout` during focus changes:
  - Give the shelf `TextView`s fixed width and height, single line and ellipsize. Then `setText` only invalidates.
  - Never change padding, margins or text size on focus.
- Use `withLayer()` only when you animate alpha on a tile with several children. Scale alone doesn't need it.
- Set `setClipChildren(false)` and `setClipToPadding(false)` on every ancestor of a row, or scaled tiles get clipped.
- For rounded corners, use `clipToOutline` with a round-rect outline whose alpha is 0, which clips without a shadow. Avoid `clipPath`, which falls back to software rendering on some TV GPUs (CleanYourTV's MT5895 note).
- Glow and shadows:
  - Bake them into bitmaps once. `BlurMaskFilter` works when drawing into a software `Canvas(bitmap)`.
  - Never use `setShadowLayer` or elevation per tile, `RenderEffect` blur, or video/GIF wallpapers.
- Reduce overdraw:
  - Make the theme gradient the `windowBackground` and give the root view no background.
  - Opaque banners get no card background behind them.
  - Don't use `ScrollView` fading edges, which call `saveLayer` every frame. Use one static scrim View at the bottom instead.
- Off the main thread (as built): `HomeActivity.loadHome` runs on one background thread. It loads the channel list, the package scan, usage stats, Continue, My apps and All apps, and each app's art, then posts the lists back. Building tiles then decodes nothing. The main thread only looks channels up with `ChannelStore.peek`, which never queries; an empty channel list is kept 30 s before the provider is asked again.
- Banners (as built):
  - Loaded with `loadBanner` and drawn once into a bitmap when not one already. Each app's bitmap and glow colour are kept per package (`APP_ART`) across recreates, and dropped on that package's `PACKAGE_REPLACED` or `PACKAGE_CHANGED`.
  - Not resized to the focused size, and the system's own drawable cache is not bypassed with `getDrawableForDensity`.
  - "Banners" with an aspect ratio below 1.4 are rejected, since square ones blur when cropped (CleanYourTV `isBannerShaped`).
- Grid: `LinearLayout` rows. The package scan is shared and kept until a package broadcast or 5 minutes. Each resume compares the new lists with what is shown and rebuilds only a section that changed.
- Focus: rebuilt rows refocus the tile with the same tag. Home recreated after Settings refocuses the tile focused before. A section above the focus that changes height scrolls the focused tile back into view. The Home key from inside an app keeps the focus; pressed on Home, it goes back to the top row. *Not built:* per-row focus memory (override `addFocusables` on each row; when `!hasFocus()` and the direction is up or down, add only the last-focused child). UP and DOWN land on the nearest tile.
- Wallpaper: patterns and pictures are drawn once at screen size. In Settings they are drawn on a background thread, only for the latest change. The Look & feel preview scales the window's wallpaper rather than drawing another.
- Clock: `TextClock`, which ticks once a minute itself.

## 8. Do / Don't

**Do**
- Keep text and tiles inside the 48/24 dp safe area. Let the background, glow and bleeding rows reach the screen edge.
- Give every focus ring at least 3:1 contrast against the background, text at least 4.5:1 and secondary text at least 3:1, on every theme and accent. Draw with the derived tokens in §5 rather than mixing colours in screen code.
- Draw rings and glow only on the focused view, and use a single ambient glow View recoloured through its paint.
- Follow the Corner radius setting everywhere with `Math.min(theme.cornerRadiusDp, n)`. Only pill shapes (search field, theme pill, toggles) stay round.
- Shorten animations to 90 ms or less during key repeat.
- Test in the TV's Standard picture mode ([colour on TV](https://developer.android.com/design/ui/tv/guides/foundations/color-on-tv)).

**Don't**
- Use blur, `RenderEffect`, per-tile shadows, video or Lottie backgrounds, or `clipPath`.
- Call `bringToFront()`, change layout params or use wrap_content text that changes on focus.
- Use text below 12 sp (14 sp for sentences), or weights below 300 under 28 sp.
- Use raw `accent` for text, or `textSecondary` on tile gradients (`liveFill`, `accentFill`, `hueFill` only guarantee `text`).
- Default to a white background.
- Use 300/500 ms Material timings on key repeat.
- Move focus without user input.
- Show more than three stacked panels or rows' worth of chrome on screen, which overloads the viewer ([layouts](https://developer.android.com/design/ui/tv/guides/styles/layouts)).

## 9. Channel browser

Full-screen dialog over Home (`ChannelBrowser`, `ChannelSearch`, `ChannelGrid`), same safe margins, wallpaper and 56 dp bottom scrim.

| Item | Value |
|---|---|
| Header | 24 dp top padding. Left: a shelf like Home's naming what has focus: kicker 12 sp caps `accentText` (number and group, or the source), title 28 sp, detail 15 sp `textSecondary` (catch-up days, favourite hint, channel count, key hint). Fixed-size single lines, so a new focus only redraws them |
| On now panel | Right of the shelf, 300 dp wide, 24 dp gap: "On now" 12 sp caps, programme 17 sp, a 3 dp progress bar (`mutedFill` track, `accent` fill), then "25 min left · Next 21:30 Title" 14 sp. Looked up on one worker thread 350 ms after focus rests, 64 channels cached; hidden without a programme now. Typed digits take its place as "CH 75_" at 34 sp light |
| Tab row | 48 dp tall, 8 dp under the header. Source chip first ("Demo TV ▾", 40 dp, max 260 dp, `raised` fill with a 1 dp `outline`; focused: `accent` fill, `onAccent` text, zoom 1.05), a 1×24 dp divider, then the strip: Search (18 dp magnifier), the favourite lists in the user's order, Recent, a divider, All, the range tabs (`ChannelStore.RANGES`, Airtel only, shown when non-empty) and the groups (first 24 as chips, then "More groups ▾"). A list being moved shows as "‹ name ›" |
| Tab chips | 40 dp, 16 sp, 16 dp padding, 8 dp apart, max 260 dp, radius `min(theme, 20)`. Selected: `mutedFill` with an 18×3 dp `accent` bar 5 dp above the bottom. While the strip has focus the selected chip turns `accent` with `onAccent` text and zooms 1.05 (150 ms, 90 ms on key repeat). Only drawable states change: no layout pass |
| Search row | 52 dp pill field (radius 26, fill `surface`+`text` 8 %, 10 % and a 2 dp ring focused). Scope chips to its right, 44 dp, 16 sp, max 200 dp: "<source>" and "All sources"; the chosen one has a tick and `mutedFill`; hidden when no other usable source exists |
| Cards | 5 columns, **160×108 dp** (72 dp logo band over a 36 dp caption), 16 dp gaps, 22 dp of ring room above the first row. The band is `logoBand` tinted 20 % (12 % on light themes) with a hue from the name's hash. Caption: number pill 12 sp bold tnum on `accentSoft`, name 14 sp. Favourites get a 22 dp star badge; results from several sources get a 12 sp source tag |
| Monogram | A card without a logo shows the name's initials, 26 sp bold `text`: the first letters of the first two words, skipping HD, SD, UHD, 4K and TV ("Aurora News HD" is AN). A logo not in memory gets 400 ms to arrive before the initials show, so they don't flash. A nameless channel shows its number once |
| Empty state | Centred in the grid's area: 36 dp icon (`textSecondary`), 12 dp, title 20 sp, 6 dp, explanation 15 sp (max 600 dp, 3 lines), 20 dp, up to two buttons 44 dp tall (16 sp, 22 dp padding, `mutedFill` and a 1 dp `outline`; focused: 16 % accent tint and a 2 dp ring) |

Focus: the browser opens on the first card (or the empty list's first button). The tab strip is one focusable: LEFT/RIGHT move the selection, LEFT from the first tab reaches the source chip, DOWN enters the list. UP from the first card row lands on the selected tab, never the nearest chip. The grid wraps: LEFT/RIGHT run on across rows like a snake and round the ends, DOWN from the last row goes to the top row. Empty-state buttons go UP to the tabs and nowhere else. When a list loads or empties under focus, focus moves to the cards or the button before the old views go, so it never drops to the top.

Dial and search never filter: digits move focus to that number in the current tab's full list (or the next number up). Search sorts the whole scope: the matches first, best first, the best one ringed (a focus-style ring even while the field has focus), then every other channel at 45 % alpha (full alpha while focused); CH+/CH- step through matches. An empty query shows the usual order, nothing dimmed. With Auto-tune typed numbers on, the shelf counts down "Tuning in 3 s · BACK cancels".

Move mode (MENU on a card in a list's tab): the card lifts 10 dp and keeps its ring, the shelf kicker reads "Moving · 3 of 9"; LEFT/RIGHT move it one place, UP/DOWN one row, OK saves, BACK cancels. Hold OK on a card opens the lists checklist (outside a list's tab) or removes it (on a list's tab).

BACK, innermost first: a move, a typed number, the search query, then from the grid or search to the tab strip, then from the tabs the browser closes.

## 10. Settings

Full-screen dialog (`SettingsDialog`) with two panes inside the 48/24 dp margins.

| Item | Value |
|---|---|
| Rail | 216 dp wide, 24 dp gap to the panel. Heading block: "Settings" 24 sp over "TV Home <version>" 14 sp. Then one item per category, 48 dp tall, 4 dp apart, 17 sp medium, 16/12 dp padding: Look & feel, Home, TV channels, Assistant, System, Backup & about |
| Rail item states | Unselected: `textSecondary` on nothing. Selected (its page is on screen): `surface` fill, `text`. Focused: `Theme.tint(surface, accent, 12 %)` with a 2 dp `focusRing`. Radius `min(theme, 12)` |
| Page heading | Kicker 12 sp caps `accentText` (the breadcrumb, "TV channels  ›  SunNXT"), title 24 sp, hint 14 sp `textSecondary`, each one line; 14 dp to the panel |
| Panel | `surface`, radius `min(theme, 16)`, 1 dp `outline`, 8 dp padding that focused rows may draw into; it scrolls inside, without fading edges |
| Rows | **56 dp**, **68 dp** with a detail line, 82 dp with a 112×63 dp wallpaper thumbnail; 2 dp apart. Label 17 sp medium, detail 14 sp `textSecondary`, value at the right: "Value ›" opens a page, "‹ Normal ›" steps (15 sp, min 128 dp so the arrows line up), a tick marks a pick list's choice. Group labels 12 sp caps, 16 dp above (6 dp for the first) |
| Focused row | `Theme.tint(surface, accent, 12 %)` with a 2 dp `focusRing`, radius `min(theme, 12)`. Rows don't zoom |
| Grids | Theme: 2 columns of 124 dp cards. Accent colour: 4 columns of 86 dp swatches |

Keys: UP/DOWN on the rail switch category; the page is drawn 60 ms after the rail stops, so a held key draws only the last one. RIGHT or OK enters the panel on the row last focused there (else the page's own pick, such as the next sign-in step). LEFT at the panel's edge returns to the rail; on a value row a fresh LEFT at its first value does too, while a held LEFT stops there. BACK goes up a page, then to the rail, then closes. Focus memory is per page, by row label and then position, so a status line that comes and goes doesn't shift it; a page never moves focus without a key press. Settings reopen on the last category. The page fades in over 200 ms with a 12 dp rise, unless motion is reduced.
