# TV Home: design spec

Target: 1920×1080 @ 320 dpi = **960×540 dp**, D-pad only, 2 GB RAM, weak Mali-class GPU, plain framework Views.
Design in dp at 960×540 ([Android TV layouts](https://developer.android.com/design/ui/tv/guides/styles/layouts)).

## 1. Layout grid

| Item | Value | Why |
|---|---|---|
| Safe margins | **48 dp** left/right, **24 dp** top/bottom | Android TV: 5% = 48/27 dp ([layouts](https://developer.android.com/design/ui/tv/guides/styles/layouts)). tvOS: 80/60 pt at 1080p = 40/30 dp ([HIG Layout](https://developer.apple.com/design/human-interface-guidelines/layout)) |
| Content width | 864 dp | 960 − 2×48 |
| Banner tile | **160×90 dp**, radius **12 dp** | 160×90 dp is the Android TV banner size (320×180 px xhdpi, [banner spec](https://developer.android.com/design/ui/tv/guides/system/tv-app-icon-guidelines)), so unfocused tiles map 1:1 to pixels on this box |
| Columns | **5 × 160 + 4 × 16 gap = 864 dp** | Fits the safe width exactly. Scaled 1.1, a tile grows 8 dp per side, leaving 8 dp to its neighbour |
| Header | y 24→64 (40 dp) | Clock and date on the left, network status on the right |
| Top shelf | y 64→136 (72 dp) | Name and meta of the focused item |
| Row block | title 20 + gap 8 + tile 90 + gap 28 = **146 dp** | tvOS asks for extra spacing around titled rows. Focus scale adds 4.5 dp top and bottom |
| Row keyline | the focused row's title sits at **y = 152** | Header and shelf stay fixed. Content scrolls under a viewport that starts at y = 136 |
| Bleed | horizontal rows run past the right margin to the screen edge (`clipToPadding=false`) | "Allow partial display of offscreen elements" ([layouts](https://developer.android.com/design/ui/tv/guides/styles/layouts)) |

```
y=24   48│ 21:45  Thu 26 Dec                         ● Ethernet │48
y=64     │ Sun TV HD                                  (glow ↖)    │
         │ Channel 101 · Live                                     │
y=152    │ Live TV                                                │
y=180    │ [LIVE TV][ GUIDE ][  101  ][  102  ][  103  ][ 10…  ──▶ bleed
y=298    │ Favourites                                             │
y=326    │ [       ][       ][       ][       ][       ]          │
y=444    │ All apps                                               │
y=472    │ [       ][       ][  bottom fade scrim, 56 dp ]        │
```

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
| Theme switch | none: Home recreates when Settings closes; Settings redraws itself and Home's window background at once | – |

Reduced motion (`Prefs.reducedMotion`) turns off every zoom, fade, slide and focus-driven smooth scroll (`setSmoothScrollingEnabled(false)` on every `ScrollView` and `HorizontalScrollView`).

Never move focus without user input ([HIG Focus](https://developer.apple.com/design/human-interface-guidelines/focus-and-selection)).

## 4. Typography

Stock Android 14 ships **variable Roboto**. The families available are `sans-serif`, `sans-serif-thin`, `-light`, `-medium`, `-black`, `sans-serif-condensed` (`-light`, `-medium`), `sans-serif-smallcaps`, `serif`, `monospace`, `casual` and `cursive`. On API 28+, `Typeface.create(Typeface.SANS_SERIF, 600, false)` gives any weight. **Google Sans is not part of AOSP.** It appears only on Google-built Google TV images, and `Typeface.create("google-sans", …)` falls back to Roboto without warning. To check for it, look for its file in `SystemFonts.getAvailableFonts()` (API 29), but don't depend on it. Android TV's default typeface is Roboto ([typography](https://developer.android.com/design/ui/tv/guides/styles/typography)). tvOS body text is 29 pt at 1080p (≈ 14.5 dp) with a 23 pt minimum (≈ 11.5 dp), and Apple advises against light weights at small sizes ([HIG Typography](https://developer.apple.com/design/human-interface-guidelines/typography)).

| Role | sp | Weight | Colour | Ref (tv-m3) |
|---|---|---|---|---|
| Clock | 34 | 300 light, `setFontFeatureSettings("tnum")` | text | ≈ displaySmall 36 |
| Date / greeting | 14 | 500 | textSecondary | titleSmall |
| Shelf title | 28 | 500 | text | headlineMedium 28 |
| Shelf meta | 14 | 400 | textSecondary | bodyMedium |
| Row title | 16 | 500, letterSpacing 0.02 | text at 85% (100% on light themes) | titleMedium 16/500 |
| Tile label | 14 (min 12) | 500 | text | labelLarge |
| Channel number | 24 | 700, tnum | text | headlineSmall |
| Channel name | 14 | 500 | text | – |
| LIVE badge, counts, kickers, key caps | 12 | 500–700, CAPS, letterSpacing 0.08–0.16 | onLive / accentText / text | labelSmall |
| Details, hints, captions | 14 | 400–500 | textSecondary | bodyMedium |

Use weights below 300 only at 28 sp and above. Minimums: **12 sp** for caps labels and badges, **14 sp** for any sentence (details, hints, captions). Tile text scales with the tile and the UI scale setting but stays at 12 sp or more. The miniatures in Settings (Appearance preview, theme cards) are pictures of Home and may go to 10 sp.

## 5. Colour tokens

Each theme stores `backgroundTop`, `backgroundBottom`, `surface`, `accent`, `text`, `textSecondary`, `live`, the corner radius and `focusRing`. The rice palettes come from their official sources: [Catppuccin](https://github.com/catppuccin/palette), [Rosé Pine](https://github.com/rose-pine/palette), [Tokyo Night](https://github.com/folke/tokyonight.nvim), [Gruvbox](https://github.com/morhetz/gruvbox), [Everforest](https://github.com/sainnhe/everforest/blob/master/palette.md), [Nord](https://www.nordtheme.com/docs/colors-and-palettes), [Dracula](https://draculatheme.com/contribute) and [Solarized](https://ethanschoonover.com/solarized/), with tile surfaces and secondary text lifted where the original is too close to the background. Current hex values and every contrast ratio for all 19 themes and all accent overrides are in [THEME_AUDIT.md](THEME_AUDIT.md), tables A to G.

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
6. **Idle dim** (tvOS: "after a period of inactivity, out-of-focus content dims", [HIG Images](https://developer.apple.com/design/human-interface-guidelines/images)): after 30 s with no key press, fade unfocused rows to 0.4 and raise the glow. Any key restores them in 150 ms.
7. **Theme picker with live preview** using a flavour + accent model, as in Catppuccin ports:
   - Swatch cards render a miniature home: background, three tiles and the ring.
   - The second step picks an accent from the theme's own palette.
8. **Customisation options**, stored in `SharedPreferences`, in the spirit of Projectivy's per-row styles and wallpaper brightness/blur controls and ATV Launcher Pro's 7 tile layouts and per-row backgrounds ([Projectivy](https://play.google.com/store/apps/details?id=com.spocky.projengmenu), [ATV Launcher Pro](https://play.google.com/store/apps/details?id=ca.dstudio.atvlauncher.pro)):
   - Corner radius: 0, 8, 12, 16 or 24.
   - Focus style: ring, glass, halo or lift-only.
   - 4, 5 or 6 columns.
   - 12 h or 24 h clock.
   - Glow on or off.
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
- Banners:
  - Load with `getDrawableForDensity(id, DENSITY_XXHIGH)` so the larger asset is used when present.
  - Render once to the focused size: 176×99 dp = 352×198 px, about 280 KB in ARGB_8888, about 8 MB for 30 apps.
  - Reject "banners" with an aspect ratio below 1.4, since square ones blur when cropped (CleanYourTV `isBannerShaped`).
  - Free the cache in `onTrimMemory(TRIM_MEMORY_RUNNING_CRITICAL)` and above.
- Grid: `LinearLayout` rows of 5, or the framework's `android.widget.GridLayout` (not AndroidX), are fine for about 60 items. Build them once and rebuild only on package changes.
- Focus memory: override `addFocusables` on each row. When `!hasFocus()` and the direction is up or down, add only the last-focused child.
- Clock: update from an `ACTION_TIME_TICK` receiver, not a one-second `Handler`.

## 8. Do / Don't

**Do**
- Keep text and tiles inside the 48/24 dp safe area. Let the background, glow and bleeding rows reach the screen edge.
- Give every focus ring at least 3:1 contrast against the background, text at least 4.5:1 and secondary text at least 3:1, on every theme and accent (THEME_AUDIT.md). Draw with the derived tokens in §5 rather than mixing colours in screen code.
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
