# TV Home theme audit

Date: 2026-12-26. Scope: `Theme.java` and every screen that draws with it (Home, channel browser,
channel search, app menus, settings), the wallpaper and the ambient glow. Target: 1920x1080 at
320 dpi (960x540 dp), D-pad only, viewed from about 3 m.

## Summary

The 19 built-in palettes are sound on their own: `text` is 5.6:1 or better and `textSecondary` 3.4:1
or better on every background and card. The problems came from what is layered on top of them:

- **Custom accents on the light themes** (High). `Theme.legible()` only checked 3:1 against
  `backgroundTop`. On Catppuccin Latte and Mono Light, 21 of the 24 accent choices ended under 3:1
  against `backgroundBottom` (2.6 to 3.2:1). The focus ring was too faint on the lower rows, and
  accent text was around 3:1.
- **The ambient glow** (High). It sits right behind the shelf text. At the High setting
  `textSecondary` fell to 1.6 to 2.7:1 on all 19 themes, and Medium already failed on Everforest,
  Solarized and Latte. On the light themes the glow darkened the page.
- **Custom wallpapers** (High). Nothing kept text readable on a bright picture. Dim can be set to
  Off, and even at the default 40 % a white area leaves white text at 2.8:1 and secondary text at
  1.3:1. `~/tv-debloat/home-custom-wp.png` shows the blue kicker on a red wallpaper.
- **Accent used as small text, and tinted fills** (Medium). Kickers, chevrons and status lines used
  the raw accent: 3.4:1 on Airtel Red cards, 3.1:1 on Solarized. Tile titles on the Live TV,
  Favourites and channel gradients fell to 3.1:1 (Everforest), and accent-tinted chips and focused
  rows to 3.3:1.
- **10-foot readability** (Medium). Live UI had 11 sp labels, under DESIGN.md's own 12 sp floor.
  Settings, menus and the search field drew their focus ring at 1.5 dp, and three scrolling
  containers ignored Reduced motion.

All 3 High and 8 Medium findings are fixed, and 10 of the 14 Low ones. The fixes keep the existing
look. Midnight, the default theme, changes only in text size and ring thickness. Every other change
applies only where a pair fell under its target:

- `accentFor`: custom accents are lifted or darkened until they reach 3:1.
- `accentText`: accent used as small text reaches 4.5:1.
- `liveFill`, `accentFill`, `hueFill`: tile gradients move towards `surface` under titles.
- `tint`: chip and focused-row fills keep their text readable.
- `GlowView.readableAlpha`: the glow is capped per colour so the shelf text stays readable.
- `Wallpaper.legibleDim`: bright pictures get a dim floor.

After the fix, every pair in the tables below meets its target for all 19 themes and all
13 accent choices (the theme default plus 12 overrides).

## Method

The contrast numbers come from a Python port of `Theme.java`. It parses the palettes from the source
and copies the derivations exactly: float32 `blend` with Java `Math.round`, `Color.luminance` with
the sRGB EOTF, the `legible()` loop with its float step accumulation, and `readableOn`. It then
applies every `SettingsDialog.ACCENTS` override through `Theme.current`. "Before" figures use the
code as found in commit `4cfed5c`, and "after" figures use the code now. Contrast is WCAG 2.x.

Targets:

| What | Target |
|---|---|
| `text`, and any small text | 4.5:1 |
| `textSecondary` and large text (24 sp, or 18.7 sp bold) | 3:1 |
| Focus ring | 3:1 against what it borders and against the background |
| UI parts such as toggle tracks and chevrons | 3:1 |
| Hairlines | Decorative, no target |

Screenshots reviewed: `final-home`, `sett1`, `chk-sett2`, `chk-wp-fixed`, `theme-page`,
`r4-appearance`, `home-custom-wp`, `r2-browser` and `ux3-home-tips`. A live screencap was black
because CloudStream was playing.

## Findings

Line numbers are from the code as found (commit `4cfed5c`).

| ID | Sev | File:line | Issue | Fix | Status |
|---|---|---|---|---|---|
| H1 | High | Theme.java:162, 204-210 | A custom accent was made legible against `backgroundTop` only. On the two light themes 21 of 24 accent choices ended at 2.6 to 2.99:1 on `backgroundBottom`, so the ring was too faint on lower rows, and accent text was 2.6 to 3.2:1 (table D1, D2). White on Latte became a mid grey. | `Theme.accentFor()` moves the colour towards `text` until it reaches 3:1 on `backgroundTop`, `backgroundBottom` and `surface`. | Fixed |
| H2 | High | GlowView.java:46-53, 86-90, 149-153 | The ambient light's centre sits under the shelf title and detail. Worst-case glow colours (grey or white accent, V 0.8) at High took `textSecondary` to 1.6 to 2.7:1 on all 19 themes, and `text` under 4.5:1 on 12 of them. Medium already failed on Everforest (3.7 / 2.6), Solarized (2.8) and Latte (3.6 / 2.8). On light themes a V 0.5 glow darkened the page behind dark text (table F). | `readableAlpha()` caps each colour's paint alpha so the centre over `backgroundTop` keeps 4.5:1 and 3:1. Low (the default) is untouched; High keeps 41 to 100 %. On light themes the glow is a pale tint (S ≤ 0.4, V ≥ 0.85). | Fixed |
| H3 | High | Wallpaper.java:198-212; SettingsDialog.java:228 | Custom pictures and bright pattern blobs had no legibility floor. With Wallpaper dim at Off, white header and row titles over white areas were about 1:1. At the default 40 %, white areas left `text` at 2.8:1 and `textSecondary` at 1.3:1 (Midnight). Translucent cards over them dropped to 4.1 / 2.8 on Everforest (table G). | `legibleDim()` samples the picture at 32x18. It raises the dim, from the user's own value up to 90 %, until nine in ten points keep `text` at 4.5:1 and `textSecondary` at 3:1. On light themes it washes out a dark picture the same way. The thumbnails in the Wallpaper list stay at full strength. Settings explains the extra dim. | Fixed |
| M1 | Med | HomeActivity.java:505, 908, 1127; ChannelBrowser.java:495; SettingsDialog.java:304, 326, 460, 474, 550, 833, 1034, 1066, 1237 | Small text in the raw accent (kickers at 11 to 12 sp caps, CH prefix, chevrons, ticks, status lines). Contrast was 4.0 / 4.3 / 3.4 on Airtel Red (bgTop / bgBottom / surface), 3.1 on Solarized cards, 3.8 on Dracula cards and 4.1 on Latte bgBottom. Overrides went down to 2.6. | New token `accentText`: the accent moved towards `text` until 4.5:1 on both background ends and `surface`. Fills, rings and dots keep `accent`. It changes only on Airtel Red (`E40000` to `EC4D4D`), Nord, Dracula, Solarized (`268BD2` to `76B0D3`) and Latte. | Fixed |
| M2 | Med | Theme.java:206, 117 | Dark-theme overrides: ring and toggle track against `surface` were 2.7 to 2.9:1 (Nord, Dracula and Everforest with Blue), and these are the strokes on Settings, AppMenu and search rows. Solarized's own accent on its surface was 2.98:1. | `accentFor()` (see H1) also checks `surface`. The Solarized surface moved from `0B4252` to `0A4050`, a change you cannot see, which gives 3.06:1. | Fixed |
| M3 | Med | HomeActivity.java:147-150, 789; SettingsDialog.java:872, 885, 912, 1049-1052 | Tile titles on the Live TV, Favourites and favourite-channel gradients, where the title runs (t = 0.25 to 0.75): Everforest 3.1 / 3.8 / 3.6, Latte 4.1 / 3.8, Gruvbox 4.0, Graphite 4.3, Mocha 4.4. Everforest overrides went down to 3.6. The same formulas were copied three times. | `Theme.liveFill()`, `accentFill()` and `hueFill(hue)` move both gradient ends towards `surface` until the title reaches 4.5:1. Home, the Appearance preview and the theme cards all use them. The fills change only on those themes. | Fixed |
| M4 | Med | Theme.java:76; SettingsDialog.java:1325; AppMenu.java:324 | Accent-tinted fills: `accentSoft` (number badge, tips keys) gave `text` 4.0:1 on Everforest with its own accent and 3.3:1 with White. The focused Settings row gave 3.9 for `text` and 2.7 for `textSecondary`, and the focused AppMenu row 3.9. | `Theme.tint(base, colour, amount)` lowers the tint, in 2 % steps, until `text` is at 4.5:1 and `textSecondary` at 3:1. `accentSoft` and both focused rows use it. | Fixed |
| M5 | Med | ChannelGrid.java:374; HomeActivity.java:812, 861 | `textSecondary` on hued channel fills: the browser card's placeholder number was 2.4 to 2.9:1 on Nord, Dracula, Everforest and Solarized, and it shows on every card with logos off. Home's logo stand-in number was 2.2 to 2.9:1 and the "Channel" caption 2.7:1. | These use `text`, as Home's number tiles already did. | Fixed |
| M6 | Med | HomeActivity.java:505, 509, 535, 733, 756; ChannelBrowser.java:456; ChannelGrid.java:397; SettingsDialog.java:550, 670 | Live UI text at 11 sp (kickers, group labels, key caps, LIVE and count badges, channel number badge), under DESIGN.md's 12 sp floor. | Raised to 12 sp. All layouts were checked to still fit: badge heights, the 36 dp card caption and the header hints. | Fixed |
| M7 | Med | SettingsDialog.java:1326, 1333; AppMenu.java:326; ChannelSearch.java:340 | Settings rows and buttons, AppMenu rows and the search field drew their focus ring at 1.5 dp (3 px) with a 12 to 16 % tint and no zoom. It is weak from 3 m, and those rows had a ring/surface ratio of 2.7 with some accents. | 2 dp ring, as on tiles. The ring colour now always reaches 3:1 (H1, M2). | Fixed |
| M8 | Med | HomeActivity.java:580; SettingsDialog.java:529; AppMenu.java:245 | Reduced motion did not reach focus-driven smooth scrolling: the Live TV row's `RowScrollView`, the Settings page `ScrollView` and the AppMenu `ScrollView` still slid. | `setSmoothScrollingEnabled(!reducedMotion)`, as `HomeScrollView` and the tab strip already did. | Fixed |
| L1 | Low | HomeActivity.java:542, 833, 1268, 1393; ChannelBrowser.java:467; ChannelGrid.java:407; SettingsDialog.java:575, 716, 1061, 1134 | 12 to 13 sp body and hint lines (row details, key hints, captions, banner names, theme and accent names). | 14 sp. | Fixed |
| L2 | Low | HomeActivity.java:1287 | Section titles in `text` at 85 % were 4.3:1 on Latte's lower background. | Full `text` on light themes. Dark themes keep 85 %. | Fixed |
| L3 | Low | HomeActivity.java:464 | Sleep overlay caption: light themes' `textSecondary` on pure black was 3.2 to 3.3:1. | Light themes use `textSecondary` lightened halfway to white (7.8:1 or better). | Fixed; the overlay was removed in 2.1 |
| L4 | Low | AppMenu.java:334 | AppMenu kept its own panel formula (`bgTop`/`surface` 50 %). `Theme.panel` was unused. | AppMenu uses `theme.panel`. | Fixed |
| L5 | Low | HomeActivity.java:538; ChannelBrowser.java:463; ChannelGrid.java:403; SettingsDialog.java:301, 1016, 1114, 1332 | The Corner radius setting did not reach key caps (6 dp), the number badge (5), Settings move buttons (12), the accent focus ring (16) or wallpaper thumbnails (8). The theme card focus ring (18) was not concentric with its card (8 to 18). | `min(theme.cornerRadiusDp, n)`. The theme card ring uses card radius + 3. Pills (search field 28, theme pill 20, toggles 13) stay pills by convention. | Fixed (pills by design) |
| L6 | Low | SettingsDialog.java:66 | The Settings bottom margin was 20 dp, inside the 27 dp overscan band. A focused row could sit there. | 24 dp, as DESIGN.md specifies. | Fixed |
| L7 | Low | SettingsDialog.java:216, 281 | The Accent colour dot and the swatches showed the raw colour, not what the theme actually applies (darkened on light themes). | The dot shows `theme.accent`. Swatches show `accentFor(colour)`. | Fixed |
| L8 | Low | Theme.java:162 | An edited backup can store an accent with alpha, which gave a translucent ring. | `accentFor()` makes it opaque. | Fixed |
| L9 | Low | Theme.java:75; TileView.java:95 | Hairlines (`outline` = `text` at 14 %, tile edge at 8 %) are 1.2 to 1.6:1. On Mono Light, unfocused tiles and rows are white on white. | Not changed. The hairlines are decorative, tiles are identified by content and focus, and stronger edges would change the look. | Not fixed |
| L10 | Low | SettingsDialog.java:833, 874, 890, 1034, 1040 | The Appearance preview and theme cards use 10 to 11 sp text. | Not changed. They are pictures of Home at reduced scale, recorded as an exception in DESIGN.md. | Not fixed (by design) |
| L11 | Low | HomeActivity.java:1262-1268 | UI scale reaches Home's header, rows and tiles only. The channel-number card, browser, menus and Settings ignore it. | Not changed. `Prefs.uiScale` is documented as Home-only, and those screens are already 14 sp or larger. | Not fixed (by design) |
| L12 | Low | GlowView.java (new `readableAlpha`) | The glow cap is computed against `backgroundTop`, not the wallpaper under the shelf. On a custom picture at its legibility floor the two can add up. At the default (Low) glow the light is at most 14.5 %. | Not changed. A fix would need the wallpaper's colour under the shelf passed to GlowView. | Not fixed |
| L13 | Low | TileView.java:27 | The Javadoc said the ring sits "past a dark gap". The 2 dp gap shows the background, which is light on light themes. | Comment corrected. | Fixed |
| L14 | Low | DESIGN.md §2, §3, §5, §8 | Out of date: the theme table (old hex values, 11 of 19 themes), the 3 dp ring (the code draws 2 dp), a theme-switch crossfade that does not exist, and no rules for derived tokens. | Updated. | Fixed |

Counts: 3 High, 8 Medium and 14 Low. All High and Medium findings are fixed. Of the Low ones,
10 are fixed and 4 are left by design or as residual risk (L9 to L12).

Checked and found sound:

- Every built-in `text` and `textSecondary` pair (table B).
- `onAccent` and `onLive`, 4.6:1 or better everywhere.
- Theme changes reach every screen: each screen reads `Theme.current` when it opens, and Settings
  redraws itself and Home's window background on every change.
- The wallpaper cache key covers every colour the patterns use. It now also includes
  `textSecondary`, which the new legibility floor reads.
- No null risks in the theme paths (unknown ids fall back to Midnight).
- Every focusable view has a visible focus state.
- Safe margins: 48 dp at the sides and 24 dp top and bottom on every screen.

## Contrast tables

### A. Palettes and derived tokens (current code)

| Theme | bgTop | bgBottom | surface | raised | panel | accent | accentText | text | textSecondary | live | ring | radius |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| Midnight | `#101418` | `#000000` | `#1C2127` | `#2A2E34` | `#111417` | `#4F8CFF` | `#4F8CFF` | `#FFFFFF` | `#A8B0BA` | `#E50914` | `#FFFFFF` | 16 |
| OLED Black | `#000000` | `#000000` | `#1A1A1A` | `#282828` | `#101010` | `#FFFFFF` | `#FFFFFF` | `#FFFFFF` | `#9E9E9E` | `#E50914` | `#FFFFFF` | 12 |
| Airtel Red | `#1A0606` | `#000000` | `#221C1C` | `#2F2A2A` | `#141111` | `#E40000` | `#EC4D4D` (new) | `#FFFFFF` | `#BDB3B3` | `#E40000` | `#FFFFFF` | 12 |
| Catppuccin Mocha | `#1E1E2E` | `#11111B` | `#313244` | `#3A3C4F` | `#242534` | `#CBA6F7` | `#CBA6F7` | `#CDD6F4` | `#A6ADC8` | `#F38BA8` | `#CBA6F7` | 16 |
| Nord | `#2E3440` | `#242933` | `#434C5E` | `#4D5667` | `#373E4D` | `#88C0D0` | `#92C5D4` (new) | `#ECEFF4` | `#B8C0CE` | `#BF616A` | `#88C0D0` | 8 |
| Tokyo Night | `#1A1B26` | `#16161E` | `#292E42` | `#32374D` | `#212434` | `#7AA2F7` | `#7AA2F7` | `#C0CAF5` | `#A9B1D6` | `#F7768E` | `#7AA2F7` | 12 |
| Gruvbox Dark | `#282828` | `#1D2021` | `#3C3836` | `#47423D` | `#302E2E` | `#FABD2F` | `#FABD2F` | `#EBDBB2` | `#BDAE93` | `#FB4934` | `#FABD2F` | 4 |
| Rosé Pine | `#191724` | `#110F18` | `#2A273F` | `#35324A` | `#201D2F` | `#C4A7E7` | `#C4A7E7` | `#E0DEF4` | `#A6A2C0` | `#EB6F92` | `#C4A7E7` | 20 |
| Dracula | `#282A36` | `#21222C` | `#44475A` | `#4F5263` | `#363848` | `#BD93F9` | `#C9A7F8` (new) | `#F8F8F2` | `#B3B6CC` | `#FF5555` | `#BD93F9` | 12 |
| Everforest Dark | `#2D353B` | `#232A2E` | `#3D484D` | `#465053` | `#333C41` | `#A7C080` | `#A7C080` | `#D3C6AA` | `#9DA9A0` | `#E67E80` | `#A7C080` | 16 |
| Solarized Dark | `#002B36` | `#00212B` | `#0A4050` | `#184A58` | `#063441` | `#268BD2` | `#76B0D3` (new) | `#EEE8D5` | `#93A1A1` | `#DC322F` | `#268BD2` | 8 |
| Amoled Neon | `#08000F` | `#000000` | `#16121E` | `#24202C` | `#0D0B12` | `#00E5FF` | `#00E5FF` | `#FFFFFF` | `#A7A3B8` | `#FF2E88` | `#00E5FF` | 16 |
| Graphite | `#23262B` | `#0B0C0F` | `#2F333A` | `#3B3F46` | `#212329` | `#F5F5F7` | `#F5F5F7` | `#F7F7FA` | `#A9AEB8` | `#FF5A5F` | `#F5F5F7` | 16 |
| Ocean | `#072A3A` | `#03151F` | `#0D3B4F` | `#1A4659` | `#092C3C` | `#35D0BA` | `#35D0BA` | `#EAF7F8` | `#9BC5CD` | `#FF6B6B` | `#35D0BA` | 14 |
| Sunset | `#2A1024` | `#120714` | `#3D1A33` | `#49273E` | `#2C1227` | `#FF9E64` | `#FF9E64` | `#FFF1E6` | `#D3AEC0` | `#FF5C7A` | `#FF9E64` | 18 |
| Forest | `#0F1F17` | `#07120C` | `#183225` | `#253E31` | `#11251B` | `#7EE08A` | `#7EE08A` | `#EAF6EC` | `#9CBEAA` | `#FF7A6B` | `#7EE08A` | 14 |
| Royal | `#1A1038` | `#0D0820` | `#2A1E55` | `#362B5F` | `#1E1540` | `#F6C453` | `#F6C453` | `#F5F0FF` | `#B1A6D6` | `#FF6B8A` | `#F6C453` | 16 |
| Catppuccin Latte (light) | `#EFF1F5` | `#DCE0E8` | `#FFFFFF` | `#F4F4F6` | `#FAFAFC` | `#8839EF` | `#7C3DD4` (new) | `#4C4F69` | `#5C5F77` | `#D20F39` | `#8839EF` | 16 |
| Mono Light (light) | `#FFFFFF` | `#E9ECF1` | `#FFFFFF` | `#F1F1F1` | `#FCFCFD` | `#111111` | `#111111` | `#111111` | `#5B606B` | `#D62828` | `#111111` | 16 |

### B. Text contrast (current code)

Targets: `text` 4.5, `textSecondary` 3.0; bold is below target. Only Solarized's surface changed
(`0B4252` to `0A4050`), so the figures before the fix were the same within 0.1.

| Theme | text/bgTop | text/bgBottom | text/surface | text/raised | text/panel | sec/bgTop | sec/bgBottom | sec/surface | sec/raised | sec/panel |
|---|---|---|---|---|---|---|---|---|---|---|
| Midnight | 18.5 | 21.0 | 16.2 | 13.6 | 18.5 | 8.4 | 9.6 | 7.4 | 6.2 | 8.4 |
| OLED Black | 21.0 | 21.0 | 17.4 | 14.7 | 19.0 | 7.8 | 7.8 | 6.5 | 5.5 | 7.1 |
| Airtel Red | 19.6 | 21.0 | 16.8 | 14.1 | 18.8 | 9.6 | 10.3 | 8.2 | 6.9 | 9.2 |
| Catppuccin Mocha | 11.3 | 13.0 | 8.7 | 7.5 | 10.5 | 7.4 | 8.4 | 5.6 | 4.9 | 6.8 |
| Nord | 10.8 | 12.7 | 7.5 | 6.4 | 9.3 | 6.8 | 8.0 | 4.7 | 4.0 | 5.9 |
| Tokyo Night | 10.6 | 11.1 | 8.3 | 7.3 | 9.5 | 8.1 | 8.5 | 6.4 | 5.6 | 7.3 |
| Gruvbox Dark | 10.7 | 12.0 | 8.5 | 7.2 | 9.8 | 6.8 | 7.5 | 5.3 | 4.6 | 6.2 |
| Rosé Pine | 13.4 | 14.4 | 10.9 | 9.3 | 12.5 | 7.2 | 7.7 | 5.9 | 5.0 | 6.7 |
| Dracula | 13.4 | 14.8 | 8.6 | 7.2 | 10.8 | 7.1 | 7.9 | 4.6 | 3.9 | 5.8 |
| Everforest Dark | 7.4 | 8.6 | 5.6 | 4.9 | 6.7 | 5.1 | 6.0 | 3.9 | 3.4 | 4.6 |
| Solarized Dark | 12.3 | 13.7 | 9.2 | 7.9 | 10.9 | 5.6 | 6.3 | 4.2 | 3.6 | 5.0 |
| Amoled Neon | 20.6 | 21.0 | 18.4 | 15.9 | 19.6 | 8.4 | 8.6 | 7.5 | 6.5 | 8.0 |
| Graphite | 14.2 | 18.3 | 11.9 | 9.9 | 14.7 | 6.8 | 8.8 | 5.7 | 4.8 | 7.1 |
| Ocean | 13.7 | 16.9 | 10.9 | 9.3 | 13.3 | 8.0 | 10.0 | 6.4 | 5.5 | 7.8 |
| Sunset | 15.8 | 17.8 | 13.6 | 11.5 | 15.5 | 8.8 | 9.9 | 7.6 | 6.4 | 8.7 |
| Forest | 15.4 | 17.2 | 12.4 | 10.4 | 14.5 | 8.4 | 9.4 | 6.8 | 5.7 | 7.9 |
| Royal | 16.0 | 17.5 | 13.3 | 11.3 | 15.2 | 7.9 | 8.7 | 6.6 | 5.6 | 7.5 |
| Catppuccin Latte (light) | 7.1 | 6.0 | 8.0 | 7.3 | 7.7 | 5.5 | 4.7 | 6.3 | 5.7 | 6.0 |
| Mono Light (light) | 18.9 | 15.9 | 18.9 | 16.7 | 18.4 | 6.3 | 5.3 | 6.3 | 5.6 | 6.2 |

### C. Accent, badges, ring, hairline and tile titles (built-in accents)

Targets: accent used as small text 4.5 (before: `accent`, after: `accentText`); onAccent/onLive 4.5; ring 3.0 against bgTop, bgBottom and surface; tile titles 4.5 (text over the Live TV / Favourites gradient where the title runs, t = 0.25 to 0.75 of the top-left to bottom-right gradient). The outline is decorative (no target).

| Theme | accent/bgTop | accent/bgBottom | accent/surface | accentText worst | onAccent/accent | onLive/live | ring/bgTop | ring/bgBottom | ring/surface | outline/surface | Favourites title before → after | Live title before → after |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| Midnight | 5.7 | 6.5 | 5.0 | 5.0 | 6.5 | 4.8 | 18.5 | 21.0 | 16.2 | 1.55 | 9.8 → 9.8 | 13.1 → 13.1 |
| OLED Black | 21.0 | 21.0 | 17.4 | 17.4 | 21.0 | 4.8 | 21.0 | 21.0 | 17.4 | 1.53 | 5.3 → 5.3 | 13.4 → 13.4 |
| Airtel Red | **4.0** | **4.3** | **3.4** | 4.6 | 4.9 | 4.9 | 19.6 | 21.0 | 16.8 | 1.55 | 13.1 → 13.1 | 13.3 → 13.3 |
| Catppuccin Mocha | 8.1 | 9.2 | 6.2 | 6.2 | 10.3 | 9.1 | 8.1 | 9.2 | 6.2 | 1.42 | **4.4** → 4.8 | 4.9 → 4.9 |
| Nord | 6.2 | 7.3 | **4.3** | 4.6 | 10.5 | 5.1 | 6.2 | 7.3 | 4.3 | 1.43 | **4.5** → 4.7 | 6.5 → 6.5 |
| Tokyo Night | 6.8 | 7.1 | 5.3 | 5.3 | 8.3 | 7.9 | 6.8 | 7.1 | 5.3 | 1.40 | 4.6 → 4.6 | 4.8 → 4.8 |
| Gruvbox Dark | 8.7 | 9.7 | 6.8 | 6.8 | 12.4 | 6.1 | 8.7 | 9.7 | 6.8 | 1.43 | **4.0** → 4.6 | 6.1 → 6.1 |
| Rosé Pine | 8.4 | 9.1 | 6.9 | 6.9 | 10.0 | 7.2 | 8.4 | 9.1 | 6.9 | 1.47 | 5.3 → 5.3 | 6.5 → 6.5 |
| Dracula | 5.9 | 6.5 | **3.8** | 4.5 | 8.7 | 6.7 | 5.9 | 6.5 | 3.8 | 1.47 | 5.6 → 5.6 | 6.8 → 6.8 |
| Everforest Dark | 6.2 | 7.3 | 4.7 | 4.7 | 10.5 | 7.7 | 6.2 | 7.3 | 4.7 | 1.33 | **3.1** → 4.7 | **3.8** → 4.6 |
| Solarized Dark | **4.1** | 4.6 | **3.1** | 4.8 | 5.7 | 4.6 | 4.1 | 4.6 | 3.1 | 1.44 | 6.4 → 6.4 | 8.6 → 8.7 |
| Amoled Neon | 13.4 | 13.7 | 12.0 | 12.0 | 13.7 | 6.0 | 13.4 | 13.7 | 12.0 | 1.50 | 7.3 → 7.3 | 11.6 → 11.6 |
| Graphite | 13.9 | 18.0 | 11.7 | 11.7 | 19.3 | 6.9 | 13.9 | 18.0 | 11.7 | 1.54 | **4.3** → 4.8 | 8.0 → 8.0 |
| Ocean | 7.8 | 9.6 | 6.2 | 6.2 | 10.9 | 7.6 | 7.8 | 9.6 | 6.2 | 1.50 | 5.6 → 5.6 | 7.6 → 7.6 |
| Sunset | 8.6 | 9.7 | 7.4 | 7.4 | 10.3 | 7.1 | 8.6 | 9.7 | 7.4 | 1.50 | 6.6 → 6.6 | 8.0 → 8.0 |
| Forest | 10.5 | 11.7 | 8.5 | 8.5 | 12.9 | 8.2 | 10.5 | 11.7 | 8.5 | 1.53 | 5.4 → 5.4 | 7.4 → 7.4 |
| Royal | 11.0 | 12.1 | 9.1 | 9.1 | 12.9 | 7.7 | 11.0 | 12.1 | 9.1 | 1.51 | 5.8 → 5.8 | 7.7 → 7.7 |
| Catppuccin Latte (light) | 4.8 | **4.1** | 5.4 | 4.6 | 5.4 | 5.4 | 4.8 | 4.1 | 5.4 | 1.24 | **4.1** → 4.8 | **3.8** → 4.8 |
| Mono Light (light) | 18.9 | 15.9 | 18.9 | 15.9 | 18.9 | 5.0 | 18.9 | 15.9 | 18.9 | 1.36 | 7.2 → 7.2 | 9.8 → 9.8 |

### D. Accent overrides (SettingsDialog ACCENTS through Theme.current)

Each cell is before → after. Before: `legible()` darkened/lifted the colour only until 3:1 on bgTop. After: `accentFor()` requires 3:1 on bgTop, bgBottom and surface, and small accent text uses `accentText` (4.5:1 on the same three).

**D1. Focus ring, worst of bgTop / bgBottom / surface (target 3.0)**

| Theme | Blue | Cyan | Teal | Green | Lime | Yellow | Orange | Red | Pink | Magenta | Violet | White |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| Midnight | 5.0 → 5.0 | 9.0 → 9.0 | 8.7 → 8.7 | 9.3 → 9.3 | 10.7 → 10.7 | 10.6 → 10.6 | 7.2 → 7.2 | 5.9 → 5.9 | 6.1 → 6.1 | 6.6 → 6.6 | 6.0 → 6.0 | 16.2 → 16.2 |
| OLED Black | 5.4 → 5.4 | 9.6 → 9.6 | 9.3 → 9.3 | 10.0 → 10.0 | 11.5 → 11.5 | 11.4 → 11.4 | 7.7 → 7.7 | 6.3 → 6.3 | 6.6 → 6.6 | 7.1 → 7.1 | 6.4 → 6.4 | 17.4 → 17.4 |
| Airtel Red | 5.2 → 5.2 | 9.3 → 9.3 | 9.0 → 9.0 | 9.6 → 9.6 | 11.1 → 11.1 | 11.0 → 11.0 | 7.4 → 7.4 | 6.1 → 6.1 | 6.3 → 6.3 | 6.8 → 6.8 | 6.2 → 6.2 | 16.8 → 16.8 |
| Catppuccin Mocha | 3.9 → 3.9 | 7.0 → 7.0 | 6.8 → 6.8 | 7.2 → 7.2 | 8.3 → 8.3 | 8.2 → 8.2 | 5.6 → 5.6 | 4.5 → 4.5 | 4.7 → 4.7 | 5.1 → 5.1 | 4.6 → 4.6 | 12.6 → 12.6 |
| Nord | **2.7** → 3.3 | 4.8 → 4.8 | 4.6 → 4.6 | 5.0 → 5.0 | 5.7 → 5.7 | 5.6 → 5.6 | 3.8 → 3.8 | 3.1 → 3.1 | 3.3 → 3.3 | 3.5 → 3.5 | 3.2 → 3.2 | 8.6 → 8.6 |
| Tokyo Night | 4.2 → 4.2 | 7.4 → 7.4 | 7.2 → 7.2 | 7.7 → 7.7 | 8.9 → 8.9 | 8.8 → 8.8 | 5.9 → 5.9 | 4.9 → 4.9 | 5.1 → 5.1 | 5.5 → 5.5 | 4.9 → 4.9 | 13.4 → 13.4 |
| Gruvbox Dark | 3.6 → 3.6 | 6.4 → 6.4 | 6.2 → 6.2 | 6.7 → 6.7 | 7.7 → 7.7 | 7.6 → 7.6 | 5.1 → 5.1 | 4.2 → 4.2 | 4.4 → 4.4 | 4.7 → 4.7 | 4.3 → 4.3 | 11.6 → 11.6 |
| Rosé Pine | 4.5 → 4.5 | 8.0 → 8.0 | 7.7 → 7.7 | 8.3 → 8.3 | 9.5 → 9.5 | 9.4 → 9.4 | 6.4 → 6.4 | 5.2 → 5.2 | 5.4 → 5.4 | 5.8 → 5.8 | 5.3 → 5.3 | 14.4 → 14.4 |
| Dracula | **2.8** → 3.2 | 5.1 → 5.1 | 4.9 → 4.9 | 5.3 → 5.3 | 6.1 → 6.1 | 6.0 → 6.0 | 4.0 → 4.0 | 3.3 → 3.3 | 3.5 → 3.5 | 3.7 → 3.7 | 3.4 → 3.4 | 9.2 → 9.2 |
| Everforest Dark | **2.9** → 3.1 | 5.2 → 5.2 | 5.1 → 5.1 | 5.4 → 5.4 | 6.2 → 6.2 | 6.1 → 6.1 | 4.2 → 4.2 | 3.4 → 3.4 | 3.6 → 3.6 | 3.8 → 3.8 | 3.5 → 3.5 | 9.4 → 9.4 |
| Solarized Dark | 3.4 → 3.5 | 6.1 → 6.2 | 5.9 → 6.1 | 6.3 → 6.5 | 7.3 → 7.5 | 7.2 → 7.4 | 4.8 → 5.0 | 4.0 → 4.1 | 4.1 → 4.3 | 4.5 → 4.6 | 4.0 → 4.1 | 11.0 → 11.3 |
| Amoled Neon | 5.7 → 5.7 | 10.2 → 10.2 | 9.9 → 9.9 | 10.6 → 10.6 | 12.2 → 12.2 | 12.0 → 12.0 | 8.1 → 8.1 | 6.7 → 6.7 | 7.0 → 7.0 | 7.5 → 7.5 | 6.8 → 6.8 | 18.4 → 18.4 |
| Graphite | 3.9 → 3.9 | 7.0 → 7.0 | 6.8 → 6.8 | 7.3 → 7.3 | 8.4 → 8.4 | 8.3 → 8.3 | 5.6 → 5.6 | 4.6 → 4.6 | 4.8 → 4.8 | 5.2 → 5.2 | 4.7 → 4.7 | 12.7 → 12.7 |
| Ocean | 3.7 → 3.7 | 6.6 → 6.6 | 6.4 → 6.4 | 6.9 → 6.9 | 7.9 → 7.9 | 7.8 → 7.8 | 5.3 → 5.3 | 4.3 → 4.3 | 4.5 → 4.5 | 4.9 → 4.9 | 4.4 → 4.4 | 12.0 → 12.0 |
| Sunset | 4.7 → 4.7 | 8.3 → 8.3 | 8.1 → 8.1 | 8.6 → 8.6 | 10.0 → 10.0 | 9.8 → 9.8 | 6.7 → 6.7 | 5.4 → 5.4 | 5.7 → 5.7 | 6.1 → 6.1 | 5.5 → 5.5 | 15.1 → 15.1 |
| Forest | 4.3 → 4.3 | 7.6 → 7.6 | 7.4 → 7.4 | 7.9 → 7.9 | 9.2 → 9.2 | 9.0 → 9.0 | 6.1 → 6.1 | 5.0 → 5.0 | 5.2 → 5.2 | 5.6 → 5.6 | 5.1 → 5.1 | 13.8 → 13.8 |
| Royal | 4.6 → 4.6 | 8.2 → 8.2 | 8.0 → 8.0 | 8.5 → 8.5 | 9.8 → 9.8 | 9.7 → 9.7 | 6.6 → 6.6 | 5.4 → 5.4 | 5.6 → 5.6 | 6.0 → 6.0 | 5.5 → 5.5 | 14.8 → 14.8 |
| Catppuccin Latte (light) | **2.6** → 3.1 | **2.7** → 3.2 | **2.8** → 3.2 | **2.7** → 3.1 | **2.9** → 3.5 | **2.9** → 3.5 | **2.8** → 3.1 | **2.6** → 3.2 | **2.7** → 3.1 | **2.6** → 3.3 | **2.8** → 3.1 | **2.8** → 3.6 |
| Mono Light (light) | **2.7** → 3.2 | **2.9** → 3.7 | **2.9** → 3.7 | **2.8** → 3.5 | 3.1 → 3.1 | 3.2 → 3.2 | **2.8** → 3.5 | **2.8** → 3.4 | **2.7** → 3.2 | 3.0 → 3.0 | **2.7** → 3.3 | **3.0** → 4.2 |

**D2. Accent as small text (kickers, chevrons, status lines), worst of bgTop / bgBottom / surface (target 4.5)**

| Theme | Blue | Cyan | Teal | Green | Lime | Yellow | Orange | Red | Pink | Magenta | Violet | White |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| Midnight | 5.0 → 5.0 | 9.0 → 9.0 | 8.7 → 8.7 | 9.3 → 9.3 | 10.7 → 10.7 | 10.6 → 10.6 | 7.2 → 7.2 | 5.9 → 5.9 | 6.1 → 6.1 | 6.6 → 6.6 | 6.0 → 6.0 | 16.2 → 16.2 |
| OLED Black | 5.4 → 5.4 | 9.6 → 9.6 | 9.3 → 9.3 | 10.0 → 10.0 | 11.5 → 11.5 | 11.4 → 11.4 | 7.7 → 7.7 | 6.3 → 6.3 | 6.6 → 6.6 | 7.1 → 7.1 | 6.4 → 6.4 | 17.4 → 17.4 |
| Airtel Red | 5.2 → 5.2 | 9.3 → 9.3 | 9.0 → 9.0 | 9.6 → 9.6 | 11.1 → 11.1 | 11.0 → 11.0 | 7.4 → 7.4 | 6.1 → 6.1 | 6.3 → 6.3 | 6.8 → 6.8 | 6.2 → 6.2 | 16.8 → 16.8 |
| Catppuccin Mocha | **3.9** → 4.6 | 7.0 → 7.0 | 6.8 → 6.8 | 7.2 → 7.2 | 8.3 → 8.3 | 8.2 → 8.2 | 5.6 → 5.6 | 4.5 → 4.5 | 4.7 → 4.7 | 5.1 → 5.1 | 4.6 → 4.6 | 12.6 → 12.6 |
| Nord | **2.7** → 4.7 | 4.8 → 4.8 | 4.6 → 4.6 | 5.0 → 5.0 | 5.7 → 5.7 | 5.6 → 5.6 | **3.8** → 4.6 | **3.1** → 4.8 | **3.3** → 4.9 | **3.5** → 4.7 | **3.2** → 4.6 | 8.6 → 8.6 |
| Tokyo Night | **4.2** → 4.8 | 7.4 → 7.4 | 7.2 → 7.2 | 7.7 → 7.7 | 8.9 → 8.9 | 8.8 → 8.8 | 5.9 → 5.9 | 4.9 → 4.9 | 5.1 → 5.1 | 5.5 → 5.5 | 4.9 → 4.9 | 13.4 → 13.4 |
| Gruvbox Dark | **3.6** → 4.6 | 6.4 → 6.4 | 6.2 → 6.2 | 6.7 → 6.7 | 7.7 → 7.7 | 7.6 → 7.6 | 5.1 → 5.1 | **4.2** → 4.7 | **4.4** → 4.6 | 4.7 → 4.7 | **4.3** → 4.6 | 11.6 → 11.6 |
| Rosé Pine | **4.5** → 4.9 | 8.0 → 8.0 | 7.7 → 7.7 | 8.3 → 8.3 | 9.5 → 9.5 | 9.4 → 9.4 | 6.4 → 6.4 | 5.2 → 5.2 | 5.4 → 5.4 | 5.8 → 5.8 | 5.3 → 5.3 | 14.4 → 14.4 |
| Dracula | **2.8** → 4.9 | 5.1 → 5.1 | 4.9 → 4.9 | 5.3 → 5.3 | 6.1 → 6.1 | 6.0 → 6.0 | **4.0** → 4.7 | **3.3** → 4.8 | **3.5** → 4.5 | **3.7** → 4.8 | **3.4** → 4.6 | 9.2 → 9.2 |
| Everforest Dark | **2.9** → 4.6 | 5.2 → 5.2 | 5.1 → 5.1 | 5.4 → 5.4 | 6.2 → 6.2 | 6.1 → 6.1 | **4.2** → 4.6 | **3.4** → 4.7 | **3.6** → 4.5 | **3.8** → 4.5 | **3.5** → 4.6 | 9.4 → 9.4 |
| Solarized Dark | **3.4** → 4.7 | 6.1 → 6.2 | 5.9 → 6.1 | 6.3 → 6.5 | 7.3 → 7.5 | 7.2 → 7.4 | 4.8 → 5.0 | **4.0** → 4.7 | **4.1** → 4.6 | **4.5** → 4.6 | **4.0** → 4.9 | 11.0 → 11.3 |
| Amoled Neon | 5.7 → 5.7 | 10.2 → 10.2 | 9.9 → 9.9 | 10.6 → 10.6 | 12.2 → 12.2 | 12.0 → 12.0 | 8.1 → 8.1 | 6.7 → 6.7 | 7.0 → 7.0 | 7.5 → 7.5 | 6.8 → 6.8 | 18.4 → 18.4 |
| Graphite | **3.9** → 5.0 | 7.0 → 7.0 | 6.8 → 6.8 | 7.3 → 7.3 | 8.4 → 8.4 | 8.3 → 8.3 | 5.6 → 5.6 | 4.6 → 4.6 | 4.8 → 4.8 | 5.2 → 5.2 | 4.7 → 4.7 | 12.7 → 12.7 |
| Ocean | **3.7** → 4.7 | 6.6 → 6.6 | 6.4 → 6.4 | 6.9 → 6.9 | 7.9 → 7.9 | 7.8 → 7.8 | 5.3 → 5.3 | **4.3** → 4.7 | 4.5 → 4.5 | 4.9 → 4.9 | **4.4** → 4.9 | 12.0 → 12.0 |
| Sunset | 4.7 → 4.7 | 8.3 → 8.3 | 8.1 → 8.1 | 8.6 → 8.6 | 10.0 → 10.0 | 9.8 → 9.8 | 6.7 → 6.7 | 5.4 → 5.4 | 5.7 → 5.7 | 6.1 → 6.1 | 5.5 → 5.5 | 15.1 → 15.1 |
| Forest | **4.3** → 4.8 | 7.6 → 7.6 | 7.4 → 7.4 | 7.9 → 7.9 | 9.2 → 9.2 | 9.0 → 9.0 | 6.1 → 6.1 | 5.0 → 5.0 | 5.2 → 5.2 | 5.6 → 5.6 | 5.1 → 5.1 | 13.8 → 13.8 |
| Royal | 4.6 → 4.6 | 8.2 → 8.2 | 8.0 → 8.0 | 8.5 → 8.5 | 9.8 → 9.8 | 9.7 → 9.7 | 6.6 → 6.6 | 5.4 → 5.4 | 5.6 → 5.6 | 6.0 → 6.0 | 5.5 → 5.5 | 14.8 → 14.8 |
| Catppuccin Latte (light) | **2.6** → 4.7 | **2.7** → 4.7 | **2.8** → 4.7 | **2.7** → 4.6 | **2.9** → 4.5 | **2.9** → 4.6 | **2.8** → 4.7 | **2.6** → 4.8 | **2.7** → 4.7 | **2.6** → 4.8 | **2.8** → 4.6 | **2.8** → 4.6 |
| Mono Light (light) | **2.7** → 5.3 | **2.9** → 5.0 | **2.9** → 5.0 | **2.8** → 4.9 | **3.1** → 5.1 | **3.2** → 5.3 | **2.8** → 4.8 | **2.8** → 4.6 | **2.7** → 5.3 | **3.0** → 5.1 | **2.7** → 4.6 | **3.0** → 4.8 |

**D3. Favourites tile title over the accent gradient (target 4.5) and onAccent on accent (after)**

| Theme | Blue | Cyan | Teal | Green | Lime | Yellow | Orange | Red | Pink | Magenta | Violet | White |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| Midnight | 9.8 → 9.8; on 6.5 | 7.3 → 7.3; on 11.6 | 7.4 → 7.4; on 11.3 | 7.1 → 7.1; on 12.1 | 6.5 → 6.5; on 13.9 | 6.6 → 6.6; on 13.7 | 8.3 → 8.3; on 9.3 | 9.2 → 9.2; on 7.6 | 9.1 → 9.1; on 7.9 | 8.6 → 8.6; on 8.5 | 9.0 → 9.0; on 7.7 | 5.0 → 5.0; on 21.0 |
| OLED Black | 10.3 → 10.3; on 6.5 | 7.7 → 7.7; on 11.6 | 7.8 → 7.8; on 11.3 | 7.4 → 7.4; on 12.1 | 6.8 → 6.8; on 13.9 | 6.9 → 6.9; on 13.7 | 8.6 → 8.6; on 9.3 | 9.6 → 9.6; on 7.6 | 9.3 → 9.3; on 7.9 | 9.0 → 9.0; on 8.5 | 9.4 → 9.4; on 7.7 | 5.3 → 5.3; on 21.0 |
| Airtel Red | 10.1 → 10.1; on 6.5 | 7.6 → 7.6; on 11.6 | 7.6 → 7.6; on 11.3 | 7.4 → 7.4; on 12.1 | 6.7 → 6.7; on 13.9 | 6.7 → 6.7; on 13.7 | 8.4 → 8.4; on 9.3 | 9.3 → 9.3; on 7.6 | 9.0 → 9.0; on 7.9 | 8.8 → 8.8; on 8.5 | 9.2 → 9.2; on 7.7 | 5.1 → 5.1; on 21.0 |
| Catppuccin Mocha | 5.6 → 5.6; on 6.5 | **4.3** → 4.6; on 11.6 | **4.4** → 4.7; on 11.3 | **4.2** → 4.5; on 12.1 | **3.9** → 4.5; on 13.9 | **3.9** → 4.6; on 13.7 | 4.8 → 4.8; on 9.3 | 5.4 → 5.4; on 7.6 | 5.2 → 5.2; on 7.9 | 5.0 → 5.0; on 8.5 | 5.2 → 5.2; on 7.7 | **2.9** → 5.0; on 21.0 |
| Nord | 5.6 → 5.1; on 8.1 | **4.3** → 4.6; on 11.6 | **4.4** → 4.6; on 11.3 | **4.2** → 4.7; on 12.1 | **3.9** → 4.7; on 13.9 | **3.9** → 4.5; on 13.7 | 4.9 → 4.9; on 9.3 | 5.4 → 5.4; on 7.6 | 5.3 → 5.3; on 7.9 | 5.1 → 5.1; on 8.5 | 5.2 → 5.2; on 7.7 | **3.0** → 4.7; on 21.0 |
| Tokyo Night | 5.1 → 5.1; on 6.5 | **3.9** → 4.6; on 11.6 | **3.9** → 4.6; on 11.3 | **3.8** → 4.9; on 12.1 | **3.5** → 4.5; on 13.9 | **3.5** → 4.6; on 13.7 | **4.4** → 4.7; on 9.3 | 4.9 → 4.9; on 7.6 | 4.7 → 4.7; on 7.9 | 4.6 → 4.6; on 8.5 | 4.7 → 4.7; on 7.7 | **2.7** → 4.7; on 21.0 |
| Gruvbox Dark | 5.6 → 5.6; on 6.5 | **4.2** → 4.5; on 11.6 | **4.3** → 4.6; on 11.3 | **4.1** → 4.8; on 12.1 | **3.7** → 4.8; on 13.9 | **3.8** → 4.7; on 13.7 | 4.7 → 4.7; on 9.3 | 5.2 → 5.2; on 7.6 | 5.1 → 5.1; on 7.9 | 4.9 → 4.9; on 8.5 | 5.1 → 5.1; on 7.7 | **2.9** → 4.9; on 21.0 |
| Rosé Pine | 6.6 → 6.6; on 6.5 | 5.0 → 5.0; on 11.6 | 5.1 → 5.1; on 11.3 | 4.9 → 4.9; on 12.1 | 4.5 → 4.5; on 13.9 | 4.6 → 4.6; on 13.7 | 5.7 → 5.7; on 9.3 | 6.3 → 6.3; on 7.6 | 6.1 → 6.1; on 7.9 | 5.8 → 5.8; on 8.5 | 6.1 → 6.1; on 7.7 | **3.4** → 4.8; on 21.0 |
| Dracula | 6.4 → 6.0; on 7.4 | 4.9 → 4.9; on 11.6 | 5.0 → 5.0; on 11.3 | 4.8 → 4.8; on 12.1 | **4.4** → 4.7; on 13.9 | **4.4** → 4.7; on 13.7 | 5.5 → 5.5; on 9.3 | 6.1 → 6.1; on 7.6 | 5.9 → 5.9; on 7.9 | 5.7 → 5.7; on 8.5 | 5.8 → 5.8; on 7.7 | **3.4** → 4.8; on 21.0 |
| Everforest Dark | **4.0** → 4.5; on 6.9 | **3.0** → 4.7; on 11.6 | **3.1** → 4.7; on 11.3 | **2.9** → 4.6; on 12.1 | **2.7** → 4.5; on 13.9 | **2.8** → 4.8; on 13.7 | **3.4** → 4.6; on 9.3 | **3.9** → 4.5; on 7.6 | **3.7** → 4.6; on 7.9 | **3.6** → 4.5; on 8.5 | **3.7** → 4.5; on 7.7 | **2.1** → 4.5; on 21.0 |
| Solarized Dark | 6.1 → 6.1; on 6.5 | **4.5** → 4.5; on 11.6 | 4.6 → 4.6; on 11.3 | **4.4** → 4.5; on 12.1 | **4.2** → 4.5; on 13.9 | **4.4** → 4.8; on 13.7 | 5.5 → 5.6; on 9.3 | 6.3 → 6.4; on 7.6 | 6.0 → 6.1; on 7.9 | 5.7 → 5.8; on 8.5 | 5.7 → 5.8; on 7.7 | **3.3** → 5.0; on 21.0 |
| Amoled Neon | 10.6 → 10.6; on 6.5 | 8.0 → 8.0; on 11.6 | 8.2 → 8.2; on 11.3 | 7.7 → 7.7; on 12.1 | 7.2 → 7.2; on 13.9 | 7.1 → 7.1; on 13.7 | 8.9 → 8.9; on 9.3 | 9.9 → 9.9; on 7.6 | 9.7 → 9.7; on 7.9 | 9.3 → 9.3; on 8.5 | 9.8 → 9.8; on 7.7 | 5.4 → 5.4; on 21.0 |
| Graphite | 7.8 → 7.8; on 6.5 | 5.9 → 5.9; on 11.6 | 6.0 → 6.0; on 11.3 | 5.7 → 5.7; on 12.1 | 5.3 → 5.3; on 13.9 | 5.3 → 5.3; on 13.7 | 6.6 → 6.6; on 9.3 | 7.4 → 7.4; on 7.6 | 7.3 → 7.3; on 7.9 | 7.0 → 7.0; on 8.5 | 7.2 → 7.2; on 7.7 | **4.1** → 4.9; on 21.0 |
| Ocean | 7.3 → 7.3; on 6.5 | 5.4 → 5.4; on 11.6 | 5.5 → 5.5; on 11.3 | 5.4 → 5.4; on 12.1 | 5.0 → 5.0; on 13.9 | 5.2 → 5.2; on 13.7 | 6.5 → 6.5; on 9.3 | 7.4 → 7.4; on 7.6 | 7.1 → 7.1; on 7.9 | 6.7 → 6.7; on 8.5 | 6.8 → 6.8; on 7.7 | **3.9** → 4.8; on 21.0 |
| Sunset | 8.4 → 8.4; on 6.5 | 6.5 → 6.5; on 11.6 | 6.6 → 6.6; on 11.3 | 6.4 → 6.4; on 12.1 | 5.7 → 5.7; on 13.9 | 5.7 → 5.7; on 13.7 | 6.9 → 6.9; on 9.3 | 7.6 → 7.6; on 7.6 | 7.4 → 7.4; on 7.9 | 7.1 → 7.1; on 8.5 | 7.5 → 7.5; on 7.7 | **4.3** → 4.8; on 21.0 |
| Forest | 7.8 → 7.8; on 6.5 | 5.8 → 5.8; on 11.6 | 5.8 → 5.8; on 11.3 | 5.6 → 5.6; on 12.1 | 5.2 → 5.2; on 13.9 | 5.3 → 5.3; on 13.7 | 6.7 → 6.7; on 9.3 | 7.6 → 7.6; on 7.6 | 7.4 → 7.4; on 7.9 | 7.0 → 7.0; on 8.5 | 7.2 → 7.2; on 7.7 | **4.0** → 5.0; on 21.0 |
| Royal | 8.0 → 8.0; on 6.5 | 6.2 → 6.2; on 11.6 | 6.3 → 6.3; on 11.3 | 6.1 → 6.1; on 12.1 | 5.6 → 5.6; on 13.9 | 5.7 → 5.7; on 13.7 | 7.0 → 7.0; on 9.3 | 7.7 → 7.7; on 7.6 | 7.4 → 7.4; on 7.9 | 7.1 → 7.1; on 8.5 | 7.4 → 7.4; on 7.7 | **4.2** → 4.8; on 21.0 |
| Catppuccin Latte (light) | 4.9 → 4.6; on 5.0 | 4.8 → 4.6; on 5.0 | 4.8 → 4.6; on 4.9 | 4.9 → 4.7; on 5.1 | 4.8 → 4.6; on 4.6 | 4.8 → 4.5; on 4.6 | 4.8 → 4.7; on 5.1 | 4.9 → 4.6; on 4.9 | 4.8 → 4.6; on 5.1 | 4.9 → 4.6; on 4.8 | 4.9 → 4.7; on 5.2 | 4.9 → 4.6; on 4.7 |
| Mono Light (light) | 12.0 → 11.5; on 5.5 | 11.7 → 10.9; on 4.8 | 11.8 → 11.0; on 4.8 | 12.0 → 11.1; on 5.0 | 11.8 → 11.8; on 5.7 | 11.6 → 11.6; on 5.6 | 11.8 → 11.2; on 5.1 | 11.8 → 11.2; on 5.3 | 11.9 → 11.4; on 5.5 | 11.6 → 11.6; on 5.8 | 12.1 → 11.6; on 5.4 | 11.9 → 10.9; on 5.0 |

**D4. Applied accent colour after the fix (`*` = changed from the picked colour)**

| Theme | Blue | Cyan | Teal | Green | Lime | Yellow | Orange | Red | Pink | Magenta | Violet | White |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| Midnight | `4F8CFF` | `22D3EE` | `2DD4BF` | `4ADE80` | `A3E635` | `FACC15` | `FB923C` | `F87171` | `F472B6` | `E879F9` | `A78BFA` | `FFFFFF` |
| OLED Black | `4F8CFF` | `22D3EE` | `2DD4BF` | `4ADE80` | `A3E635` | `FACC15` | `FB923C` | `F87171` | `F472B6` | `E879F9` | `A78BFA` | `FFFFFF` |
| Airtel Red | `4F8CFF` | `22D3EE` | `2DD4BF` | `4ADE80` | `A3E635` | `FACC15` | `FB923C` | `F87171` | `F472B6` | `E879F9` | `A78BFA` | `FFFFFF` |
| Catppuccin Mocha | `4F8CFF` | `22D3EE` | `2DD4BF` | `4ADE80` | `A3E635` | `FACC15` | `FB923C` | `F87171` | `F472B6` | `E879F9` | `A78BFA` | `FFFFFF` |
| Nord | `6EA0FD`* | `22D3EE` | `2DD4BF` | `4ADE80` | `A3E635` | `FACC15` | `FB923C` | `F87171` | `F472B6` | `E879F9` | `A78BFA` | `FFFFFF` |
| Tokyo Night | `4F8CFF` | `22D3EE` | `2DD4BF` | `4ADE80` | `A3E635` | `FACC15` | `FB923C` | `F87171` | `F472B6` | `E879F9` | `A78BFA` | `FFFFFF` |
| Gruvbox Dark | `4F8CFF` | `22D3EE` | `2DD4BF` | `4ADE80` | `A3E635` | `FACC15` | `FB923C` | `F87171` | `F472B6` | `E879F9` | `A78BFA` | `FFFFFF` |
| Rosé Pine | `4F8CFF` | `22D3EE` | `2DD4BF` | `4ADE80` | `A3E635` | `FACC15` | `FB923C` | `F87171` | `F472B6` | `E879F9` | `A78BFA` | `FFFFFF` |
| Dracula | `6097FE`* | `22D3EE` | `2DD4BF` | `4ADE80` | `A3E635` | `FACC15` | `FB923C` | `F87171` | `F472B6` | `E879F9` | `A78BFA` | `FFFFFF` |
| Everforest Dark | `5C92F7`* | `22D3EE` | `2DD4BF` | `4ADE80` | `A3E635` | `FACC15` | `FB923C` | `F87171` | `F472B6` | `E879F9` | `A78BFA` | `FFFFFF` |
| Solarized Dark | `4F8CFF` | `22D3EE` | `2DD4BF` | `4ADE80` | `A3E635` | `FACC15` | `FB923C` | `F87171` | `F472B6` | `E879F9` | `A78BFA` | `FFFFFF` |
| Amoled Neon | `4F8CFF` | `22D3EE` | `2DD4BF` | `4ADE80` | `A3E635` | `FACC15` | `FB923C` | `F87171` | `F472B6` | `E879F9` | `A78BFA` | `FFFFFF` |
| Graphite | `4F8CFF` | `22D3EE` | `2DD4BF` | `4ADE80` | `A3E635` | `FACC15` | `FB923C` | `F87171` | `F472B6` | `E879F9` | `A78BFA` | `FFFFFF` |
| Ocean | `4F8CFF` | `22D3EE` | `2DD4BF` | `4ADE80` | `A3E635` | `FACC15` | `FB923C` | `F87171` | `F472B6` | `E879F9` | `A78BFA` | `FFFFFF` |
| Sunset | `4F8CFF` | `22D3EE` | `2DD4BF` | `4ADE80` | `A3E635` | `FACC15` | `FB923C` | `F87171` | `F472B6` | `E879F9` | `A78BFA` | `FFFFFF` |
| Forest | `4F8CFF` | `22D3EE` | `2DD4BF` | `4ADE80` | `A3E635` | `FACC15` | `FB923C` | `F87171` | `F472B6` | `E879F9` | `A78BFA` | `FFFFFF` |
| Royal | `4F8CFF` | `22D3EE` | `2DD4BF` | `4ADE80` | `A3E635` | `FACC15` | `FB923C` | `F87171` | `F472B6` | `E879F9` | `A78BFA` | `FFFFFF` |
| Catppuccin Latte (light) | `4E7AD2`* | `3B849E`* | `40848B`* | `4B8872`* | `667C59`* | `807450`* | `A47153`* | `B3636E`* | `B16497`* | `9A64B1`* | `8373C0`* | `707287`* |
| Mono Light (light) | `4980E7`* | `1B8596`* | `228679`* | `338C54`* | `699127`* | `9D8113`* | `B56B2F`* | `CA5E5E`* | `C75F95`* | `BD64CB`* | `8973CB`* | `707070`* |

### E. Components: worst case over all 19 themes x 13 accents (theme default + 12 overrides)

Before is the code as found, after is the code now. Bold = below target.

| Pair | Target | Worst before | (where) | Worst after | (where) |
|---|---|---|---|---|---|
| text on mutedFill (selected tab, keycaps) | 4.5 | 4.5 | Everforest Dark / default | 4.5 | Everforest Dark / default |
| text on accentSoft (channel number badge, tips keys) | 4.5 | **3.3** | Everforest Dark / White | 4.5 | Everforest Dark / Blue |
| text on focused Settings row (surface + 12% accent) | 4.5 | **3.9** | Everforest Dark / White | 4.5 | Everforest Dark / default |
| textSecondary on focused Settings row | 3 | **2.7** | Everforest Dark / White | 3.1 | Everforest Dark / default |
| text on AppMenu focused row (panel + 16% accent) | 4.5 | **3.9** | Everforest Dark / White | 4.6 | Everforest Dark / Lime |
| text on AppMenu card | 4.5 | 6.4 | Everforest Dark / default | 6.7 | Everforest Dark / default |
| onAccent on accent (focused tab, star, toggle knob, count badge) | 4.5 | 4.9 | Airtel Red / default | 4.6 | Catppuccin Latte (light) / Lime |
| accent toggle track / chevron vs surface (UI, 3:1) | 3 | **2.7** | Nord / Blue | 3.1 | Solarized Dark / default |
| ring vs surface (Settings/AppMenu row stroke, inner side) | 3 | **2.7** | Nord / Blue | 3.1 | Solarized Dark / default |
| section title on bgBottom (85% text; light themes now 100%) | 4.5 | **4.3** | Catppuccin Latte (light) / default | 6.0 | Catppuccin Latte (light) / default |
| channel card placeholder number, 24 sp bold, on hued band (was textSecondary, now text) | 3 | **2.4** | Everforest Dark / default | 3.5 | Everforest Dark / default |
| favourite channel tile name on its hued fill | 4.5 | **3.6** | Everforest Dark / default | 4.5 | Everforest Dark / default |
| sleep overlay caption on black (removed in 2.1) | 4.5 | **3.3** | Mono Light (light) | 7.8 | OLED Black |

### F. Ambient glow behind the shelf text

Worst case over every hue and grey the glow can take (after `glowable`), drawn at the mask's peak alpha over bgTop. Before: dark-theme clamp V 0.5 to 0.8 on every theme, no alpha cap. After: light themes use a pale tint (S at most 0.4, V at least 0.85) and every colour is capped to the paint alpha that keeps text 4.5:1 and textSecondary 3:1 (`GlowView.readableAlpha`). "kept" is the smallest share of the glow left after the cap.

| Theme | Low (30) before text/sec | Medium (60) before | High (100) before | High after text/sec | kept at Low / Med / High |
|---|---|---|---|---|---|
| Midnight | 13.5 / 6.2 | 9.0 / 4.1 | 5.2 / **2.4** | 6.6 / 3.0 | 100% / 100% / 82% |
| OLED Black | 16.7 / 6.2 | 11.2 / 4.2 | 6.1 / **2.3** | 8.1 / 3.0 | 100% / 100% / 76% |
| Airtel Red | 14.9 / 7.3 | 10.0 / 4.9 | 5.6 / **2.7** | 6.2 / 3.0 | 100% / 100% / 88% |
| Catppuccin Mocha | 8.1 / 5.3 | 5.5 / 3.6 | **3.3** / **2.1** | 4.6 / 3.0 | 100% / 100% / 71% |
| Nord | 7.7 / 4.9 | 5.5 / 3.4 | **3.6** / **2.3** | 4.8 / 3.0 | 100% / 100% / 71% |
| Tokyo Night | 7.5 / 5.8 | 5.1 / 3.9 | **3.0** / **2.3** | 4.5 / 3.4 | 100% / 100% / 65% |
| Gruvbox Dark | 7.6 / 4.8 | 5.2 / 3.3 | **3.3** / **2.1** | 4.8 / 3.0 | 100% / 100% / 65% |
| Rosé Pine | 9.7 / 5.2 | 6.4 / 3.4 | **3.8** / **2.1** | 5.6 / 3.0 | 100% / 100% / 65% |
| Dracula | 9.4 / 5.0 | 6.5 / 3.5 | **4.1** / **2.2** | 5.6 / 3.0 | 100% / 100% / 71% |
| Everforest Dark | 5.2 / 3.6 | **3.7** / **2.6** | **2.4** / **1.7** | 4.5 / 3.1 | 100% / 71% / 41% |
| Solarized Dark | 8.8 / 4.1 | 6.1 / **2.8** | **3.8** / **1.7** | 6.6 / 3.0 | 100% / 88% / 53% |
| Amoled Neon | 16.2 / 6.6 | 10.8 / 4.4 | 5.9 / **2.4** | 7.4 / 3.0 | 100% / 100% / 82% |
| Graphite | 10.0 / 4.8 | 6.9 / 3.3 | **4.2** / **2.0** | 6.2 / 3.0 | 100% / 100% / 65% |
| Ocean | 9.7 / 5.7 | 6.8 / 4.0 | **4.2** / **2.5** | 5.1 / 3.0 | 100% / 100% / 82% |
| Sunset | 11.6 / 6.4 | 7.7 / 4.3 | 4.6 / **2.5** | 5.4 / 3.0 | 100% / 100% / 82% |
| Forest | 11.1 / 6.1 | 7.4 / 4.1 | **4.5** / **2.4** | 5.5 / 3.0 | 100% / 100% / 82% |
| Royal | 11.8 / 5.8 | 7.8 / 3.9 | 4.6 / **2.3** | 6.1 / 3.0 | 100% / 100% / 76% |
| Catppuccin Latte (light) | 5.1 / 4.0 | **3.6** / **2.8** | **2.1** / **1.6** | 4.5 / 3.5 | 100% / 100% / 88% |
| Mono Light (light) | 13.7 / 4.6 | 9.5 / 3.2 | 5.4 / **1.8** | 11.1 / 3.7 | 100% / 100% / 100% |

### G. Custom wallpaper: dim needed for the theme's text (`Wallpaper.legibleDim`)

Dim a uniform picture needs before text reaches 4.5:1 and textSecondary 3:1 (the user's own dim is the floor; max 90). Before the fix the user's dim (default 40 for a new custom image, can be set to Off) was applied as is. Last columns: text on a translucent card (surface at 80%) over a white picture at the user's 40 % dim, before → after.

| Theme | white | light grey #C0C0C0 | red #C81E28 | sky #87CEEB | black | card text/sec over white @40 before → after |
|---|---|---|---|---|---|---|
| Midnight | 65 % | 55 % | 10 % | 55 % | 0 % | 11.6/5.3 → 14.0/6.4 |
| OLED Black | 70 % | 60 % | 25 % | 60 % | 0 % | 12.6/4.7 → 15.5/5.8 |
| Airtel Red | 65 % | 50 % | 5 % | 55 % | 0 % | 12.1/5.9 → 14.5/7.1 |
| Catppuccin Mocha | 70 % | 60 % | 15 % | 60 % | 0 % | 6.2/4.0 → 7.7/5.0 |
| Nord | 70 % | 60 % | 0 % | 60 % | 0 % | 5.6/3.5 → 6.8/4.3 |
| Tokyo Night | 75 % | 65 % | 20 % | 65 % | 0 % | 5.9/4.5 → 7.5/5.8 |
| Gruvbox Dark | 75 % | 65 % | 15 % | 65 % | 0 % | 6.0/3.8 → 7.7/4.9 |
| Rosé Pine | 75 % | 65 % | 20 % | 65 % | 0 % | 7.7/4.1 → 9.9/5.3 |
| Dracula | 75 % | 60 % | 5 % | 65 % | 0 % | 6.4/3.4 → 8.1/4.3 |
| Everforest Dark | 85 % | 75 % | 25 % | 75 % | 0 % | **4.1**/**2.8** → 5.6/3.8 |
| Solarized Dark | 80 % | 70 % | 25 % | 70 % | 0 % | 6.8/3.1 → 8.8/4.0 |
| Amoled Neon | 70 % | 60 % | 20 % | 60 % | 0 % | 13.5/5.5 → 16.4/6.7 |
| Graphite | 70 % | 60 % | 15 % | 60 % | 0 % | 8.6/4.1 → 10.7/5.1 |
| Ocean | 65 % | 55 % | 0 % | 55 % | 0 % | 8.0/4.7 → 9.5/5.6 |
| Sunset | 65 % | 55 % | 5 % | 55 % | 0 % | 9.8/5.5 → 11.7/6.5 |
| Forest | 70 % | 55 % | 5 % | 55 % | 0 % | 8.9/4.9 → 11.0/6.0 |
| Royal | 70 % | 60 % | 15 % | 60 % | 0 % | 9.6/4.7 → 11.9/5.9 |
| Catppuccin Latte (light) | 0 % | 10 % | 85 % | 0 % | 90 % | 7.8/6.1 → 7.8/6.1 |
| Mono Light (light) | 0 % | 0 % | 70 % | 0 % | 80 % | 18.6/6.2 → 18.6/6.2 |


## For other owners

- **Prefs (lead): no change needed.** `accentFor()` already handles a translucent accent from an
  edited backup. The extra wallpaper dim is applied at draw time, so the user's `wallpaperDim` is
  never rewritten.
- **HomeActivity (lead):** this task assigned it to theme, but AGENT_SPEC lists it under lead. The
  theme edits there are small:
  - `GlowView` now takes the theme.
  - The Live TV, Favourites and channel tiles use `Theme.liveFill`, `accentFill` and `hueFill`.
  - The Live TV row gets `setSmoothScrollingEnabled(motion)`.
  - `accentText` is used for the kicker and the CH prefix.
  - Text sizes changed, along with the sleep caption colour and the section title colour on light
    themes.
- **AssistantActivity and AgentOverlay (assistant, control):** to match the other screens, use:
  - `theme.panel` for the panel.
  - `theme.accentText`, not `theme.accent`, for any accent-coloured text such as an ASSISTANT
    kicker.
  - `theme.tint(theme.panel, theme.accent, 0.16f)` and a 2 dp `theme.focusRing` stroke for focused
    rows.
  - `theme.onAccent` on accent fills.
  - 12 sp or larger for labels and 14 sp or larger for body text.
  - `Math.min(theme.cornerRadiusDp, n)` for corners.
  - Honour `Prefs.reducedMotion` in every animator and scroller.

## Re-running the numbers

The generator was a throwaway Python script and is not in the repo. To reproduce the tables, port
these from `Theme.java`, as described under Method: `blend`, `contrast`, `readableOn`,
`towardsText`, `titled` and `tint`, plus `GlowView.readableAlpha` and `Wallpaper.legibleDim`.
