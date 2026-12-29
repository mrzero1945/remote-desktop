**English** | [Bahasa Indonesia](README.id.md)

# Tela

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="assets/preview/logo-on-dark.png">
  <img alt="Tela — Every screen, within reach." src="assets/preview/logo-light-bg.png" width="640">
</picture>

**Every screen, within reach.** Tela is a self-contained, cross-platform remote
screen, control, and audio system for Linux and Android. Share and control a
screen in either direction over the same lightweight UDP protocol:

| Host (share) | Viewer (control) |
|--------------|------------------|
| `linux-server/` — Linux X11 desktop | `android-viewer/` — Android phone or tablet |
| `android-server/` — Android phone or tablet | `linux-viewer/` — Linux desktop |

No cloud relay, account, or browser is required: a server captures and
H.264-encodes the screen, a viewer decodes and renders it with touch or
mouse/keyboard input, and an optional audio relay carries system sound.

**Stack:** C++17 (Boost.Asio, X11/FFmpeg) · Java (Android, MediaCodec) · UDP

---

## Features

- **Low-latency video over UDP** — X11 capture via `XShmGetImage`, fast
  BGRA→YUV conversion via `libyuv` (swscale fallback), encoded with FFmpeg
  `libx264` (ultrafast / zerolatency / baseline / VBV-constrained), decoded on
  Android with `MediaCodec` (or the SDL2 Linux viewer). Identical frames are
  skipped when the desktop is static and on-demand IDRs keep sync/recovery fast.
- **H.264 over a lossy link** — frames are sliced into ≤1400-byte fragments with
  per-fragment checksums, delivered over plain UDP. Recovery happens with
  **FEC** (Reed-Solomon parity blocks) first and **ARQ** (requested fragment
  retransmits) as fallback. SPS/PPS travel in-band on IDR frames; clients
  request an IDR when a frame cannot be recovered, so sync is fast without
  periodic keyframe bursts.
- **Zero-setup control** — the Android app works as a trackpad: single-finger
  drag moves the mouse, double-tap = left click, two-finger tap = right click,
  two-finger drag = scroll.
- **On-screen keyboard** — floating keyboard toggle that opens the system IME,
  plus hardware-keyboard forwarding (auto-Shift for uppercase letters).
- **More protocol support** — FEC / ARQ / GPU & audio / SSL toggles in the UI
  (`FEC`, `ARQ`, `GPU`, `AUD`, `SSL`). Audio is an optional server-side relay
  of the desktop's PulseAudio monitor (raw 48 kHz stereo PCM over UDP, one
  `AUDIO_FRAME` datagram per 5 ms); clients only listen and can opt in per
  handshake. Audio frames carry per-frame ids and use Reed-Solomon FEC
  (4 data frames + 1 parity per 20 ms block) with ARQ retransmission fallback;
  the Android playout buffer validates/filters PCM, conceals short gaps and
  matches the capture clock to avoid underruns and backlog.
- **Scanner** — finds servers on the LAN without typing the IP.
- **Linux viewer** — an optional SDL2 client (with a 5×7 bitmap-font RTT
  overlay and optional audio playback) to connect to either Linux or Android
  hosts straight from Linux.
- **Android as a server** — `android-server/` captures the phone screen via
  `MediaProjection` + `MediaCodec`, streams H.264/FEC/ARQ (optionally
  AES-GCM encrypted) over UDP to `linux-viewer` or `android-viewer`, and
  injects PC mouse/touch/keyboard input via an `AccessibilityService`
  (non-root, default) or optional root evdev + `input`. Audio relay is
  implemented with `AudioPlaybackCapture` on Android 10+ (48 kHz stereo PCM,
  FEC 4+1 + ARQ, per-client encryption) and runs in a foreground service with
  a persistent notification. Right click maps to Back, middle click to Home,
  and wheel to touch scroll.

## How it works

```
┌────────────┐   XTest/input    ┌─────────────┐   UDP :9876   ┌───────────┐
│   Desktop  │◄─────────────────│    server   │────────────────│  Android │
│  (X11) app │  mouse + keys    │ (C++/asio)  │  H.264 + FEC  │  viewer   │
└────────────┘                  └─────────────┘◄───────────────└───────────┘
    screen capture (XShm) ──────►  frame bytes   ┌─────────────┐
                                  (libx264) ─────►│ desktop-    │
                                                  │ viewer (SDL)│
                                                  └─────────────┘
```

1. The **server** captures the X11 root window (MIT-SHM), encodes it as H.264
   and slices each access unit into UDP fragments. It honours input packets
   from handshake-verified clients via `XTestFakeMotionEvent`/`ButtonEvent`/
   `KeyEvent`.
2. The **Android viewer** performs a UDP handshake, reassembles fragmented
   frames (FEC-first, ARQ-fallback), decodes with `MediaCodec`, converts
   YUV→ARGB and renders on a `SurfaceView` with a remote-cursor overlay. Touch
   and key events are mapped to XTest-compatible packets and sent back.
3. The **Linux viewer** is the same UDP protocol implemented as a minimal
   SDL2 + `libavcodec` client: it decodes all access units to keep the H.264
   reference chain valid, uploads only the newest decoded YUV frame directly to
   an SDL IYUV texture (no RGB conversion pass), runs without vsync blocking,
   and requests an IDR if a frame is lost.
4. The roles can be reversed with **`android-server/`**: it captures the phone
   display with `MediaProjection` + `MediaCodec`, sends video/audio over the
   same UDP protocol to either viewer, and injects input received from the
   viewer through Android's accessibility service (default) or optional root
   evdev.

The wire format is documented in [`linux-server/src/protocol.h`](linux-server/src/protocol.h)
(21-byte packet header, magic `0x5244`, per-fragment checksum, packet types).

## Repository layout

| Path             | Purpose                                                                 |
|------------------|-------------------------------------------------------------------------|
| `linux-server/`  | C++ UDP server: X11 capture, H.264 encoder, audio relay, UDP transport (FEC+ARQ+AES-GCM), XTest input handler |
| `android-viewer/`| Android viewer (Java): UDP + reassembly, `MediaCodec` decode (CPU/GPU), audio playback, touch/keyboard UI |
| `android-server/`| Android server (Java): MediaProjection screen capture, H.264 encoder, AudioPlaybackCapture audio relay, UDP video/audio FEC/ARQ/AES-GCM, accessibility/root input injection |
| `linux-viewer/`  | Minimal SDL2 + `libavcodec` client that talks the same wire protocol      |
| `assets/`        | Tela brand kit: SVG app icon, logo lockups, palette, social card, previews ([details](assets/README.md)) |

Existing technical identifiers (`remote_desktop_server`, `desktop_viewer`,
Android package IDs, protocol constants, and `REMOTE_DESKTOP_*` environment
variables) are kept stable for wire compatibility and upgrades.

## Requirements

- **Server & viewer (Linux):** CMake ≥ 3.16, C++17 compiler, pkg-config, Boost
  (`boost/asio`), FFmpeg dev libraries (`libavcodec`, `libavutil`; the server
  also needs `libavformat`, `libswscale`), and OpenSSL for the server. The
  server additionally needs X11 dev libraries (`x11`, `xext`, `xfixes`, `xtst`)
  and PulseAudio dev libraries for the optional audio relay; `libyuv-dev` is
  optional (auto-detected, used for a faster BGRA→I420 conversion when
  present). The viewer additionally needs **SDL2**.
- **Android:** Android Gradle Plugin 8.13 / Gradle 8.13 wrapper, SDK
  `compileSdk 36`, `minSdk 24`, `targetSdk 36`. Only dependency is
  `androidx.appcompat:appcompat:1.6.1`. `android-server/` works without root
  using its accessibility service for input; optional root (tested with
  Magisk) enables evdev touch + `input` key injection. Audio relay on the
  Android server requires Android 10+ (API 29+) and the `RECORD_AUDIO`
  permission.

On Debian/Kali the server/viewer deps map to:

```bash
sudo apt install cmake g++ pkg-config libboost-dev \
     libx11-dev libxext-dev libxfixes-dev libxtst-dev \
     libavformat-dev libavcodec-dev libavutil-dev libswscale-dev libsdl2-dev \
     libpulse-dev libssl-dev libyuv-dev
```

## Build & run

### 1. Server (`linux-server/`)

```bash
cmake -S linux-server -B linux-server/build
cmake --build linux-server/build               # build/remote_desktop_server
DISPLAY=:1 ./linux-server/build/remote_desktop_server -p 9876   # default FPS 60, bitrate 3000 kbit/s
DISPLAY=:1 ./linux-server/build/remote_desktop_server -p 9876 --no-audio   # video only
```

On a headless VPS with TigerVNC on `:1`, point `XAUTHORITY` at the VNC user's
authority file and set `REMOTE_DESKTOP_AUDIO=0` or pass `--no-audio` when no
PulseAudio server is running. `--audio` / `-a` forces the relay on even if the
environment variable disables it.

See [`linux-server/README.md`](linux-server/README.md) for full details.

### 2. Android viewer (`android-viewer/`)

```bash
cd android-viewer
./gradlew --offline assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Open **Tela**, enter the server IP + UDP port (`9876`), and tap **CONNECT**.
The viewer locks to landscape and enters fullscreen automatically once the
server acknowledges the handshake; **Exit FS** restores the toolbar. See
[`android-viewer/README.md`](android-viewer/README.md) for the full
gesture/keyboard reference.

### 3. Linux viewer (`linux-viewer/`)

```bash
cmake -S linux-viewer -B linux-viewer/build
cmake --build linux-viewer/build               # build/desktop_viewer
./linux-viewer/build/desktop_viewer -h <server-ip> -p 9876 -t 60
# listen to the server's optional audio relay as well:
./linux-viewer/build/desktop_viewer -h <server-ip> -p 9876 -t 60 --audio
```

### 4. Android server (`android-server/`)

```bash
cd android-server
./gradlew --offline assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Open **Tela Server**, set UDP port/FPS/bitrate, enable the accessibility
service for non-root input (or tick **Root input** if the phone is rooted),
tap **START SERVER** (the button toggles to **STOP SERVER**), and approve the
MediaProjection prompt (plus `RECORD_AUDIO` when audio relay is on). Connect
from the PC with
`./linux-viewer/build/desktop_viewer -h <phone-ip> -p 9876 -t 60 --audio` (or
`android-viewer`) to see and control the phone screen and hear its audio. See
[`android-server/README.md`](android-server/README.md) for the input mapping,
rotation behaviour and limitations.

## License

[GPL-3.0](LICENSE)