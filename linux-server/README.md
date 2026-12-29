# Tela — Linux Server

Streams the local Linux X11 desktop (H.264) to Tela viewers on Android or Linux
over UDP, optionally relays the desktop's PulseAudio monitor as raw PCM, and
injects mouse/keyboard input received from the viewers via XTest.

## Requirements

- Linux with an X11 display
- CMake ≥ 3.16 and a C++17 compiler
- pkg-config
- Boost (only `boost/asio` is used)
- X11 development libraries: `x11`, `xext`, `xfixes`, `xtst`
- FFmpeg development libraries: `libavformat`, `libavcodec`, `libavutil`, `libswscale`
- PulseAudio development libraries for optional audio relay
- Optional: `libyuv` (`libyuv-dev`) for a much faster BGRA→I420 conversion
  (falls back to swscale when unavailable)

On Debian/Kali this roughly maps to:

```
sudo apt install cmake g++ pkg-config libboost-dev \
     libx11-dev libxext-dev libxfixes-dev libxtst-dev \
     libavformat-dev libavcodec-dev libavutil-dev libswscale-dev \
     libpulse-dev libssl-dev libyuv-dev
```

## Build

```
cmake -S . -B build
cmake --build build          # or: make -C build
```

Output binary: `build/remote_desktop_server`.

To wipe any stale build cache before rebuilding:

```
rm -rf build/CMakeCache.txt build/CMakeFiles build/Makefile build/cmake_install.cmake
```

## Usage

```
./build/remote_desktop_server [-p port] [-f fps] [-b bitrate_kbps]
                              [-a|--audio] [--no-audio]
```

| Option | Default | Description                       |
|--------|---------|-----------------------------------|
| `-p`   | `9876`  | UDP port to listen on             |
| `-f`   | `60`    | Capture/encode frame rate         |
| `-b`   | `3000`  | H.264 bitrate in kbit/s           |
| `-a`, `--audio` | env | Force the optional PCM audio relay on |
| `--no-audio` | env | Force the optional PCM audio relay off |
| `REMOTE_DESKTOP_AUDIO` env | on | Set to `0`/`no` to disable audio capture |
| `REMOTE_DESKTOP_AUDIO_SOURCE` env | default sink monitor | PulseAudio source name to record |

Example:

```
DISPLAY=:1 ./build/remote_desktop_server -p 9876
# headless server without PulseAudio:
DISPLAY=:1 ./build/remote_desktop_server -p 9876 --no-audio
```

## How it works

- **Screen capture** — `screen_capture` grabs the X11 root window via
  MIT-SHM (`XShmGetImage`) and exposes raw BGRA frames.
- **Encoding** — `encoder` converts BGRA → YUV420P (libyuv `ARGBToI420`
  when available, swscale fallback) and encodes with FFmpeg `libx264`
  (ultrafast, zerolatency, baseline, single slice thread, VBV-constrained
  bitrate). SPS/PPS repeat in-band on IDR frames only (`repeat-headers=1`);
  a long GOP (600 frames) is combined with on-demand IDRs on handshake,
  keyframe requests and loss recovery, so joining/repairing stays fast
  without periodic keyframe bursts.
- **Latency optimizations** — identical frames are skipped before encoding
  when the desktop is static; RTP-style media packets are marked DSCP AF41
  (`IP_TOS=0xB8`); the send path uses lock-free raw `sendto()` instead of
  serialising on a userspace mutex; FEC parity is generated once per frame
  at the highest client-requested level.
- **Transport** — `udp_server` (Boost.Asio for receive/control, UDP only)
  handles the handshake, heartbeats, keyframe/retransmit requests, slices
  each H.264 access unit into ≤1400-byte fragments and broadcasts to all
  clients. Clients recover lost fragments with Reed-Solomon FEC first and
  bounded ARQ retransmission second.
- **Optional audio relay** — when enabled, `audio_capture` records the default
  PulseAudio sink's monitor source in low-latency 5 ms fragments (using
  `REMOTE_DESKTOP_AUDIO_SOURCE` to override) and sends raw 48 kHz stereo
  S16LE PCM (960 bytes/frame) as `AUDIO_FRAME` datagrams. Frames are only
  sent to clients that negotiated `audio_enabled=1` in their handshake; no
  audio is sent from clients to the server. Each frame carries a per-audio
  frame id and every 4-frame (20 ms) block is protected by a Reed-Solomon
  `AUDIO_FEC_PARITY` frame; clients can request missed frame ids with
  `AUDIO_RETRANSMIT_REQ`, answered from a ~2 s audio history (bounded ARQ).
- **Input** — `input_handler` applies client mouse/keyboard packets to the
  X11 session via the XTest extension
  (`XTestFakeMotionEvent` / `ButtonEvent` / `KeyEvent`).

See `src/protocol.h` for the wire format (21-byte packet header, magic
`0x5244`, per-fragment checksum, packet types).

## Notes

- Video is delivered **UDP only**; there is no TCP fallback. Lost
  fragments are recovered by FEC parity blocks, with ARQ retransmission of
  specific fragments as fallback. SPS/PPS are carried in-band on IDR
  frames; clients request an IDR when a frame cannot be recovered.
- When the screen is unchanged no frame is encoded or transmitted; a
  keyframe request still forces an immediate IDR even on a static desktop.
- Audio capture can be disabled with `REMOTE_DESKTOP_AUDIO=0` or
  `--no-audio` (useful on a headless VPS without a PulseAudio daemon);
  `--audio` overrides the environment variable. The capture thread backs off
  exponentially when no PulseAudio server is reachable.
- Clients are tracked per endpoint; a client that stops sending heartbeats
  for 8 seconds is evicted so a crashed/disconnected phone does not keep the
  stream alive forever.
- Input packets (mouse/keyboard) are only honored from endpoints that have
  completed the handshake.
- The server streams only while at least one client is connected.
- Press `Ctrl+C` (SIGINT/SIGTERM) to stop cleanly.