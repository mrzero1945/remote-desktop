# Tela — Android Viewer

Android viewer for Tela servers in `../linux-server` and `../android-server`. It
connects over UDP, decodes the H.264 stream with `MediaCodec` (software decoder,
CPU or GPU YUV→RGB rendering), plays the optional PCM audio stream, and acts as
a touchpad / keyboard for the remote device.

## Build

```
cd android-viewer
./gradlew --offline assembleDebug
```

Output APK: `app/build/outputs/apk/debug/app-debug.apk`.

Requirements: Android Gradle Plugin 8.13, Gradle 8.13 wrapper, SDK
`compileSdk 36`, `minSdk 24`, `targetSdk 36`. Only dependency is
`androidx.appcompat:appcompat:1.6.1`.

Install on an attached device/emulator:

```
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Usage

1. Start the server on the desktop machine (see `../linux-server/README.md`).
2. Open the app, enter the server host and UDP port (default `9876`),
   and tap **CONNECT**. On handshake the viewer enters fullscreen
   automatically; tap **Exit FS** to bring back the toolbar and logs.
3. Use the floating keyboard button (⌨) to toggle the system keyboard.
   `FEC`, `ARQ`, `GPU`, `AUD` and `SSL` are negotiated (or applied) on the
   next reconnect; the current mode is shown by each toggle and a toast.
4. Audio is one-way (server→client) and uses raw 48 kHz stereo PCM with
   per-frame ids, Reed-Solomon FEC (4 data frames + 1 parity per 20 ms block),
   and ARQ retransmission fallback; the playout buffer validates/filters PCM,
   conceals short gaps and adapts the playback clock to avoid underruns and
   backlog. SSL encrypts server→client video, FEC and audio packets with
   AES-256-GCM.

## Features / gestures

- **Single-finger drag** — trackpad-style relative mouse movement (scroll
  factor `POINTER_SPEED = 3.0`). A cursor arrow is drawn on the video at
  the remote position.
- **Double-tap (one finger)** — left click.
- **Two-finger tap** — right click.
- **Two-finger drag** — scroll (vertical/horizontal wheel steps).
- **On-screen keyboard** — the floating ⌨ button toggles the system IME;
  text and key events are forwarded to the remote desktop; **BACK** hides it.
- **Hardware keyboard** — physical keys are forwarded as raw
  press/release events with automatic Shift injection for uppercase.
- **Fullscreen / immersive mode** — entered automatically after connecting
  and when tapping ⛶; **Exit FS** restores the toolbar. Video keeps its
  aspect ratio with black letterbox bars.

## Source layout

| File | Purpose |
|------|---------|
| `MainActivity.java` | Entry point: host/port UI, toggles, `UdpClient` + `VideoDecoder` lifecycle, keyboard handling and fullscreen state |
| `RemoteView.java` | `SurfaceView` that draws decoded frames (aspect-fit CPU Bitmap or GPU GLES) with a cursor/RTT overlay and translates gestures into input packets |
| `UdpClient.java` | UDP transport: handshake, sender/receiver threads, FEC-first/ARQ reassembly, heartbeat, encryption dispatch |
| `VideoDecoder.java` | MediaCodec (`video/avc`) software decoder in buffer mode, SPS/PPS handling, CPU/GPU YUV conversion, safe pipeline restart |
| `AudioReceiver.java` | Audio playout layer: per-frame reorder buffer, FEC block recovery, bounded ARQ requests and gap skipping |
| `AudioPlayer.java` | Raw 48 kHz stereo PCM playback with PCM sanity filtering, gap concealment/fade-in, bounded queue and adaptive playback-rate clock matching |
| `Crypto.java` | AES-256-GCM decryption of encrypted video/FEC/audio packets |
| `Fec.java` | Reed-Solomon GF(2^8) parity recovery mirroring `linux-server/src/fec.h` |
| `Keys.java` | Android `KeyEvent` → X11 keysym mapping incl. Shift logic |
| `Proto.java` | Java mirror of the wire protocol (headers, packet types, checksum, builders) |
| `UiLog.java` / `Watchdog.java` / `ServerScanner.java` | On-screen log buffer, ANR watchdog, LAN server scanner |

See `Protocol` class in `Proto.java` / the server's `protocol.h` for the
wire format (UDP, port `9876`, magic `0x5244`).