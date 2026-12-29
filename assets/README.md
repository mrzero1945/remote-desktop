# Tela brand

**Tela — Every screen, within reach.**

Tela is a cross-platform remote screen, control, and audio system for Linux
and Android. The name comes from *tela* — "screen" or "canvas" — and is short,
easy to pronounce across languages, and deliberately device-neutral.

## Mark

The app mark shows a landscape display and a portrait phone linked in the same
frame: cast arcs on the display represent screen streaming, while the waveform
on the phone represents audio. Together they cover the four roles in the
project — Linux server, Android server, Linux viewer, and Android viewer.

The identity uses deep navy surfaces with a cyan-to-blue accent, a bright sky
tagline, and clean geometric type. It is designed to read clearly at launcher
size and in a terminal-dark or light GitHub README.

## Palette

| Token | Hex | Use |
|-------|-----|-----|
| Navy 900 | `#0B1220` | Dark surfaces, social background |
| Navy 700 | `#1C2B47` | Icon tile gradient end, panels |
| Cyan 400 | `#22D3EE` | Accent gradient start, dark-theme highlights |
| Blue 500 | `#3B82F6` | Accent gradient end |
| Sky 300 | `#7DD3FC` | Tagline on dark surfaces |
| Cloud 100 | `#F1F5F9` | Primary wordmark on dark surfaces |
| Light accent start | `#06B6D4` | Accent start on light surfaces |
| Light accent end | `#2563EB` | Accent end on light surfaces |
| Light ink | `#0E1728` | Wordmark on light surfaces |
| Light tagline | `#0B7285` | Tagline on light surfaces |

The wordmark is set in **Lato Black (900)**; the tagline uses **Lato Semibold
(600)** with wide letter-spacing. Cantarell is the fallback family in the SVG
sources.

## Assets

| File | Purpose |
|------|---------|
| `tela-icon.svg` | Master app icon, 1024 × 1024 |
| `tela-logo.svg` | Horizontal lockup for dark surfaces |
| `tela-logo-light.svg` | Horizontal lockup for light surfaces |
| `tela-palette.svg` | Palette sheet |
| `tela-social.svg` | 1280 × 640 social preview source |
| `adaptive/foreground.svg` | Android adaptive-icon foreground (safe-zone artwork) |
| `adaptive/ic_launcher_round.svg` | Android round launcher icon source |
| `preview/` | PNG exports used by documentation, GitHub, and the Android apps |

The rendered previews in `preview/` are exported from the SVG sources with
Inkscape. The Android launcher bitmaps in `android-viewer/` and
`android-server/` are generated from `tela-icon.svg` and `adaptive/`.

## Usage

- Use the dark-surface lockup on navy/dark backgrounds and the light-surface
  lockup on white/light backgrounds. The README uses a `<picture>` element to
  switch automatically with the viewer's color scheme.
- Keep clear space around the mark of at least one-eighth of its width; do not
  stretch, rotate, outline, or recolor it outside the documented palette.
- For small placements (launcher, favicon, notification), use the icon tile
  rather than the full horizontal lockup.
