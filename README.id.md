[English](README.md) | **Bahasa Indonesia**

# Tela

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="assets/preview/logo-on-dark.png">
  <img alt="Tela — Every screen, within reach." src="assets/preview/logo-light-bg.png" width="640">
</picture>

**Every screen, within reach.** — *Setiap layar, dalam jangkauan.* Tela adalah
sistem streaming layar, kontrol, dan audio lintas platform yang mandiri untuk
Linux dan Android. Bagikan dan kendalikan layar ke dua arah melalui protokol UDP
ringan yang sama:

| Host (berbagi) | Viewer (kontrol) |
|----------------|------------------|
| `linux-server/` — desktop Linux X11 | `android-viewer/` — ponsel atau tablet Android |
| `android-server/` — ponsel atau tablet Android | `linux-viewer/` — desktop Linux |

Tidak perlu relay cloud, akun, atau browser: server menangkap dan mengodekan
layar dalam H.264, viewer mendekode dan menampilkannya dengan kontrol sentuh
atau mouse/keyboard, dan relay audio opsional membawa suara sistem.

**Stack:** C++17 (Boost.Asio, X11/FFmpeg) · Java (Android, MediaCodec) · UDP

---

## Fitur

- **Video latensi rendah melalui UDP** — penangkapan X11 via `XShmGetImage`,
  konversi BGRA→YUV cepat via `libyuv` (fallback swscale), dikodekan dengan
  FFmpeg `libx264` (ultrafast / zerolatency / baseline / VBV-constrained),
  didekode di Android dengan `MediaCodec` (atau viewer Linux SDL2). Frame yang
  identik dilewati saat desktop statis dan IDR sesuai permintaan menjaga
  sinkronisasi/pemulihan tetap cepat.
- **H.264 melalui tautan lossy** — frame dipecah menjadi fragmen ≤1400 byte
  dengan checksum per fragmen, dikirim melalui UDP biasa. Pemulihan dilakukan
  dengan **FEC** (blok paritas Reed-Solomon) terlebih dahulu dan **ARQ**
  (permintaan kirim ulang fragmen) sebagai fallback. SPS/PPS dikirim in-band
  pada frame IDR; klien meminta IDR saat frame tidak dapat dipulihkan, sehingga
  sinkronisasi cepat tanpa ledakan keyframe berkala.
- **Kontrol tanpa penyiapan** — aplikasi Android bekerja sebagai trackpad:
  seret satu jari menggerakkan mouse, ketuk dua kali = klik kiri, ketuk dua jari
  = klik kanan, seret dua jari = gulir.
- **Keyboard di layar** — tombol keyboard mengambang membuka IME sistem, plus
  penerusan keyboard fisik (Shift otomatis untuk huruf kapital).
- **Dukungan protokol lainnya** — toggle FEC / ARQ / GPU & audio / SSL di UI
  (`FEC`, `ARQ`, `GPU`, `AUD`, `SSL`). Audio adalah relay opsional di sisi server
  dari monitor PulseAudio desktop (PCM stereo 48 kHz mentah melalui UDP, satu
  datagram `AUDIO_FRAME` per 5 ms); klien hanya mendengarkan dan dapat memilih
  ikut per handshake. Frame audio membawa id per frame dan menggunakan FEC
  Reed-Solomon (4 frame data + 1 paritas per blok 20 ms) dengan fallback
  pengiriman ulang ARQ; buffer playout Android memvalidasi/menyaring PCM,
  menutupi celah pendek, dan mencocokkan jam penangkapan untuk menghindari
  underrun dan backlog.
- **Pemindai** — menemukan server di LAN tanpa mengetik IP.
- **Viewer Linux** — klien SDL2 opsional (dengan overlay RTT font bitmap 5×7
  dan pemutaran audio opsional) untuk terhubung ke host Linux atau Android
  langsung dari Linux.
- **Android sebagai server** — `android-server/` menangkap layar ponsel via
  `MediaProjection` + `MediaCodec`, melakukan streaming H.264/FEC/ARQ (opsional
  terenkripsi AES-GCM) melalui UDP ke `linux-viewer` atau `android-viewer`, dan
  menyuntikkan input mouse/sentuh/keyboard PC via `AccessibilityService`
  (non-root, default) atau root evdev + `input` opsional. Relay audio
  diimplementasikan dengan `AudioPlaybackCapture` di Android 10+ (PCM stereo
  48 kHz, FEC 4+1 + ARQ, enkripsi per klien) dan berjalan di foreground service
  dengan notifikasi persisten. Klik kanan dipetakan ke Back, klik tengah ke
  Home, dan roda mouse ke gulir sentuh.

## Cara kerja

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

1. **Server** menangkap jendela root X11 (MIT-SHM), mengodekannya sebagai H.264
   dan memotong setiap access unit menjadi fragmen UDP. Server mematuhi paket
   input dari klien yang terverifikasi handshake melalui
   `XTestFakeMotionEvent`/`ButtonEvent`/`KeyEvent`.
2. **Viewer Android** melakukan handshake UDP, menyusun ulang frame yang
   terfragmentasi (FEC-first, ARQ-fallback), mendekode dengan `MediaCodec`,
   mengonversi YUV→ARGB dan merender di `SurfaceView` dengan overlay kursor
   jarak jauh. Event sentuh dan tombol dipetakan ke paket kompatibel XTest dan
   dikirim balik.
3. **Viewer Linux** adalah protokol UDP yang sama yang diimplementasikan sebagai
   klien minimal SDL2 + `libavcodec`: mendekode semua access unit agar rantai
   referensi H.264 tetap valid, mengunggah hanya frame YUV terbaru yang
   didekode langsung ke tekstur SDL IYUV (tanpa tahap konversi RGB), berjalan
   tanpa vsync blocking, dan meminta IDR jika frame hilang.
4. Peran dapat dibalik dengan **`android-server/`**: menangkap layar ponsel
   dengan `MediaProjection` + `MediaCodec`, mengirim video/audio melalui
   protokol UDP yang sama ke viewer mana pun, dan menyuntikkan input yang
   diterima dari viewer melalui layanan aksesibilitas Android (default) atau
   root evdev opsional.

Format wire didokumentasikan di
[`linux-server/src/protocol.h`](linux-server/src/protocol.h) (header paket
21 byte, magic `0x5244`, checksum per fragmen, tipe paket).

## Struktur repositori

| Path             | Tujuan                                                                  |
|------------------|-------------------------------------------------------------------------|
| `linux-server/`  | Server UDP C++: penangkapan X11, encoder H.264, relay audio, transport UDP (FEC+ARQ+AES-GCM), penangan input XTest |
| `android-viewer/`| Viewer Android (Java): UDP + penyusunan ulang, dekode `MediaCodec` (CPU/GPU), pemutaran audio, UI sentuh/keyboard |
| `android-server/`| Server Android (Java): penangkapan layar MediaProjection, encoder H.264, relay audio AudioPlaybackCapture, video/audio UDP FEC/ARQ/AES-GCM, injeksi input aksesibilitas/root |
| `linux-viewer/`  | Klien minimal SDL2 + `libavcodec` yang berbicara protokol wire yang sama  |
| `assets/`        | Kit merek Tela: ikon SVG, lockup logo, palet, social card, preview ([detail](assets/README.md)) |

Identifier teknis yang ada (`remote_desktop_server`, `desktop_viewer`, ID paket
Android, konstanta protokol, dan variabel lingkungan `REMOTE_DESKTOP_*`)
dipertahankan agar kompatibel dengan wire protocol dan pembaruan.

## Kebutuhan

- **Server & viewer (Linux):** CMake ≥ 3.16, kompiler C++17, pkg-config, Boost
  (`boost/asio`), pustaka pengembangan FFmpeg (`libavcodec`, `libavutil`; server
  juga membutuhkan `libavformat`, `libswscale`), dan OpenSSL untuk server.
  Server juga membutuhkan pustaka pengembangan X11 (`x11`, `xext`, `xfixes`,
  `xtst`) dan PulseAudio untuk relay audio opsional; `libyuv-dev` opsional
  (terdeteksi otomatis, digunakan untuk konversi BGRA→I420 yang lebih cepat
  jika tersedia). Viewer juga membutuhkan **SDL2**.
- **Android:** Android Gradle Plugin 8.13 / Gradle 8.13 wrapper, SDK
  `compileSdk 36`, `minSdk 24`, `targetSdk 36`. Satu-satunya dependensi adalah
  `androidx.appcompat:appcompat:1.6.1`. `android-server/` bekerja tanpa root
  menggunakan layanan aksesibilitas untuk input; root opsional (diuji dengan
  Magisk) memungkinkan sentuhan evdev + injeksi tombol `input`. Relay audio di
  server Android membutuhkan Android 10+ (API 29+) dan izin `RECORD_AUDIO`.

On Debian/Kali, dependensi server/viewer dapat dipasang dengan:

```bash
sudo apt install cmake g++ pkg-config libboost-dev \
     libx11-dev libxext-dev libxfixes-dev libxtst-dev \
     libavformat-dev libavcodec-dev libavutil-dev libswscale-dev libsdl2-dev \
     libpulse-dev libssl-dev libyuv-dev
```

## Build & jalankan

### 1. Server (`linux-server/`)

```bash
cmake -S linux-server -B linux-server/build
cmake --build linux-server/build               # build/remote_desktop_server
DISPLAY=:1 ./linux-server/build/remote_desktop_server -p 9876   # default FPS 60, bitrate 3000 kbit/s
DISPLAY=:1 ./linux-server/build/remote_desktop_server -p 9876 --no-audio   # video only
```

Pada VPS headless dengan TigerVNC di `:1`, arahkan `XAUTHORITY` ke file
otorisasi pengguna VNC dan setel `REMOTE_DESKTOP_AUDIO=0` atau berikan
`--no-audio` saat tidak ada server PulseAudio yang berjalan. `--audio` / `-a`
memaksa relay aktif meskipun variabel lingkungan menonaktifkannya.

Lihat [`linux-server/README.md`](linux-server/README.md) untuk detail lengkap.

### 2. Viewer Android (`android-viewer/`)

```bash
cd android-viewer
./gradlew --offline assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Buka **Tela**, masukkan IP server + port UDP (`9876`), lalu ketuk **CONNECT**.
Viewer mengunci ke orientasi lanskap dan otomatis masuk layar penuh setelah
server mengonfirmasi handshake; **Exit FS** mengembalikan toolbar. Lihat
[`android-viewer/README.md`](android-viewer/README.md) untuk referensi
gestur/keyboard lengkap.

### 3. Viewer Linux (`linux-viewer/`)

```bash
cmake -S linux-viewer -B linux-viewer/build
cmake --build linux-viewer/build               # build/desktop_viewer
./linux-viewer/build/desktop_viewer -h <server-ip> -p 9876 -t 60
# dengarkan juga relay audio opsional server:
./linux-viewer/build/desktop_viewer -h <server-ip> -p 9876 -t 60 --audio
```

### 4. Server Android (`android-server/`)

```bash
cd android-server
./gradlew --offline assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Buka **Tela Server**, atur port UDP/FPS/bitrate, aktifkan layanan aksesibilitas
untuk input non-root (atau centang **Root input** jika ponsel di-root), ketuk
**START SERVER** (tombol berubah menjadi **STOP SERVER**), dan setujui prompt
MediaProjection (serta `RECORD_AUDIO` saat relay audio aktif). Hubungkan dari
PC dengan
`./linux-viewer/build/desktop_viewer -h <phone-ip> -p 9876 -t 60 --audio` (atau
`android-viewer`) untuk melihat dan mengendalikan layar ponsel serta mendengar
audionya. Lihat [`android-server/README.md`](android-server/README.md) untuk
pemetaan input, perilaku rotasi, dan keterbatasan.

## Lisensi

[GPL-3.0](LICENSE)
