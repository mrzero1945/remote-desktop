# Tela — Android Server

Android app that turns a phone into a Tela server. It captures the
phone screen with `MediaProjection`, encodes it as H.264 with `MediaCodec`,
streams it over UDP to the PC viewers (`linux-viewer` / `android-viewer`), and
injects mouse/keyboard input received from the PC back into Android.

Input injection works **without root** through an `AccessibilityService`
(default). Phones with root (tested with Magisk) can optionally enable the
**Root input** checkbox to use raw evdev touchscreen events plus Android's
`input` command. If root is requested but unavailable, the server automatically
falls back to the accessibility backend.

It speaks the same wire protocol as `../linux-server`: handshake/ACK,
fragmented `VIDEO_FRAME` packets, Reed-Solomon FEC parity blocks, fragment
ARQ retransmit history, heartbeats, optional AES-256-GCM (`ssl=1`), and input
events. Audio relay is implemented with `AudioPlaybackCapture` on Android 10+
(API 29+): raw 48 kHz stereo S16LE PCM, 5 ms frames, FEC 4+1 parity and ARQ
retransmission, with per-client encryption. On older Android versions the
server runs video-only and logs a notice.

## Requirements

- Android 7.0+ (`minSdk 24`), `compileSdk 36`, `targetSdk 36`
- Android Gradle Plugin 8.13 / Gradle 8.13 wrapper
- Only dependency is `androidx.appcompat:appcompat:1.6.1`
- **Non-root input:** enable the app's **Tela Server input** accessibility
  service (the app has an **ENABLE ACCESSIBILITY** button). Android 13+ may
  require *App info → Tela Server → Allow restricted settings* for sideloaded
  APKs before the service can be enabled.
- **Optional root input:** Magisk/su access (for raw evdev touch injection and
  `input keycombination` / special keys).
- **Audio relay:** Android 10+ (API 29+) and the `RECORD_AUDIO` permission
  (requested when the **Audio relay** checkbox is on).
- The foreground service is declared with type `mediaProjection` and shows a
  persistent notification; on Android 13+ the app requests
  `POST_NOTIFICATIONS`.

## Build

```bash
cd android-server
./gradlew --offline assembleDebug
```

Output APK: `app/build/outputs/apk/debug/app-debug.apk`.

Install on a connected device (or over ADB wireless):

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Usage

1. Make sure the phone and the PC viewer are on the same network (or reachable
   over UDP). Note the phone's IP shown in the app (`Local IP`).
2. Open **Tela Server** and set the UDP port (default `9876`), FPS (default `30`)
   and bitrate in kbps (default `4000`).
3. Enable input:
   - **Non-root (default):** tap **ENABLE ACCESSIBILITY**, enable
     **Tela Server input** under *Installed services* (or Accessibility →
     Installed apps), then return to the app. The status line shows
     `Accessibility: ON` and `Input: accessibility (non-root)`.
   - **Root (optional):** tick **Root input (evdev, requires root)** and approve
     the Magisk superuser prompt for `Tela Server`. The status line shows
     `Root: OK (uid 0)` and `Input: root (evdev)`.
4. Leave **Audio relay (system audio)** checked to stream phone audio on
   Android 10+ (grant `RECORD_AUDIO` when prompted), or uncheck it for
   video-only.
5. Tap **START SERVER** (the same button becomes **STOP SERVER** while
   running) and approve the system **Start now / Mulai** screen-capture prompt.
   A persistent **Tela Server** foreground notification appears in the
   notification shade with a **STOP** action.
6. Connect from the PC with the Linux viewer, for example:

   ```bash
   ./linux-viewer/build/desktop_viewer -h <phone-ip> -p 9876 -t 60 --audio
   ```

   or from the Android viewer (`../android-viewer`). Omit `--audio` to skip
   phone audio.
7. Tap **STOP SERVER** in the app or **STOP** on the notification to stop the
   foreground service.

The app keeps the screen awake while streaming and shows a persistent
notification with the foreground service. `FEC`, `ARQ`, `SSL` and `audio` are
negotiated per client from the client's handshake, just like `linux-server`;
multiple clients can connect simultaneously (each gets its own FEC level and
encryption mode).

### Screen rotation

The service follows display rotation changes live (portrait, landscape,
reverse portrait/landscape). When the display size or rotation changes, the
encoder is recreated and a fresh IDR (with SPS/PPS) is sent to connected
clients. The MediaProjection consent activity can reset rotation while it is
on screen on some devices, so starting the server in portrait and rotating
afterwards is recommended. Touch coordinates are mapped from logical display
coordinates to the touchscreen's raw evdev range for all four rotations in
root mode; accessibility gestures use logical display coordinates directly.

### PC input mapping

| PC input | Android action |
|----------|----------------|
| Left click / drag | Touch down / move / up at the cursor position |
| Right click | Back |
| Middle click | Home |
| Mouse wheel | Synthetic touch swipe/drag scroll at the cursor position |
| Printable keys | Text insertion (handles Shift + letters and shifted punctuation) |
| Backspace, Delete, Tab, Return | Delete backward / forward, focus next, IME enter |
| Escape | Back |
| Home / End / arrows | Move text cursor (Home/End/Left/Right) or line movement (Up/Down) |
| Page Up / Page Down | Swipe up / down in the focused window |
| Super/Home key from viewer | Home |

Because Android has no native right/middle click for most apps, right click is
mapped to Back and middle click to Home (the same convention used by scrcpy).

Input backends:

- **Accessibility (non-root, default):** touch taps, swipes, scrolls and drags
  use `AccessibilityService.dispatchGesture`; continuous drags use
  `StrokeDescription` `willContinue` / `continueStroke` on API 26+ with a path
  accumulation fallback on API 24–25 and a 500 ms keepalive. Text and editing
  use the focused editable node (`ACTION_SET_TEXT`, `ACTION_SET_SELECTION`,
  copy/cut/paste), and Back/Home/Recents use global accessibility actions.
  Ctrl+A/C/X/V and Alt+Tab / Alt+Left are supported. Some apps may restrict
  accessibility interaction with custom-drawn widgets.
- **Root (optional):** raw evdev multitouch protocol-B events are written to
  the touchscreen through a persistent root `cat` process; keys/text use
  `input` / `input keycombination` (Android 12+). If root is denied or
  unavailable the server logs a warning and falls back to accessibility.

## Limitations

- Audio relay requires Android 10+ (API 29+) and `RECORD_AUDIO`. Capture
  follows Android's `AudioPlaybackCapture` rules: only apps that allow playback
  capture are included, and protected/DRM or voice-call audio is excluded.
- Non-root input requires the accessibility service to be enabled; Android 13+
  sideloaded APKs may need *Allow restricted settings* in App info first.
  Accessibility gestures may not work over secure keyguard/system surfaces.
- The Android system shows a MediaProjection consent dialog every time the
  server is started (Android 14+ also uses a single-use capture token).
- Root mode is optional and device-specific (evdev touchscreen node/range is
  auto-detected); it was tested on Android 15 / SDK 35 with a 1224×2720 display
  and `/dev/input/event3` touchscreen (raw range 19583×43519).
