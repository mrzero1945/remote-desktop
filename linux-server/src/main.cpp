#include "screen_capture.h"
#include "encoder.h"
#include "udp_server.h"
#include "input_handler.h"
#include "audio_capture.h"
#include "protocol.h"

#include <cstdio>
#include <cstring>
#include <cstdlib>
#include <chrono>
#include <signal.h>
#include <thread>
#include <atomic>
#include <vector>

static std::atomic<bool> g_running{true};

static void signal_handler(int sig) {
    (void)sig;
    g_running = false;
}

int main(int argc, char* argv[]) {
    int port = Protocol::DEFAULT_PORT;
    int fps = 60;
    int bitrate = 3000000;
    int audio_override = -1; // -1 = env/default, 0 = off, 1 = on

    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "-p") == 0 && i + 1 < argc) port = atoi(argv[++i]);
        else if (strcmp(argv[i], "-f") == 0 && i + 1 < argc) fps = atoi(argv[++i]);
        else if (strcmp(argv[i], "-b") == 0 && i + 1 < argc) bitrate = atoi(argv[++i]) * 1000;
        else if (strcmp(argv[i], "-a") == 0 || strcmp(argv[i], "--audio") == 0)
            audio_override = 1;
        else if (strcmp(argv[i], "--no-audio") == 0)
            audio_override = 0;
        else if (strcmp(argv[i], "-h") == 0) {
            printf("Usage: %s [-p port] [-f fps] [-b bitrate_kbps] "
                   "[-a|--audio] [--no-audio]\n", argv[0]);
            return 0;
        }
    }
    if (fps <= 0) fps = 60;

    bool audio_enabled = true;
    if (const char* env = std::getenv("REMOTE_DESKTOP_AUDIO")) {
        if (env[0] == '0' || env[0] == 'n' || env[0] == 'N')
            audio_enabled = false;
    }
    if (audio_override != -1) audio_enabled = (audio_override != 0);

    signal(SIGINT, signal_handler);
    signal(SIGTERM, signal_handler);

    setvbuf(stdout, nullptr, _IONBF, 0);
    setvbuf(stderr, nullptr, _IONBF, 0);

    printf("=== Tela Server ===\n");
    printf("Port: %d, FPS: %d, Bitrate: %d kbps, Audio relay: %s\n\n",
           port, fps, bitrate / 1000, audio_enabled ? "on" : "off");

    ScreenCapture capture;
    if (!capture.init()) {
        fprintf(stderr, "Failed to initialize screen capture\n");
        return 1;
    }

    Encoder encoder;
    if (!encoder.init(capture.width(), capture.height(), fps, bitrate)) {
        fprintf(stderr, "Failed to initialize encoder\n");
        return 1;
    }

    UdpServer server;
    if (!server.start(port)) {
        fprintf(stderr, "Failed to start UDP server\n");
        return 1;
    }

    encoder.set_frame_callback([&server](EncodedFrame&& ef) {
        server.broadcast_frame(ef.data.data(), ef.data.size(),
                              ef.frame_id);
    });

    // Optional raw-PCM relay (48 kHz stereo S16LE, 5 ms frames). When enabled
    // it runs for the whole server lifetime; broadcast_audio() itself drops
    // each frame when no connected client negotiated audio in its handshake.
    if (audio_enabled) {
        start_audio_capture([&server](const uint8_t* data, size_t len) {
            server.broadcast_audio(data, len);
        });
    } else {
        fprintf(stderr, "[Audio] disabled (video only)\n");
    }

    InputHandler input;
    if (!input.init()) {
        fprintf(stderr, "Failed to initialize input handler\n");
        return 1;
    }
    input.set_screen_dimensions(capture.width(), capture.height());

    server.set_input_callback([&input](const ClientInfo& client,
        Protocol::PacketType type, const uint8_t* payload, size_t len) {
        (void)client;

        switch (type) {
        case Protocol::PacketType::MOUSE_MOVE: {
            if (len >= sizeof(Protocol::MouseMovePayload)) {
                auto* p = (const Protocol::MouseMovePayload*)payload;
                input.handle_mouse_move(p->x, p->y);
            }
            break;
        }
        case Protocol::PacketType::MOUSE_BUTTON: {
            if (len >= sizeof(Protocol::MouseButtonPayload)) {
                auto* p = (const Protocol::MouseButtonPayload*)payload;
                input.handle_mouse_button(p->x, p->y, p->button, p->pressed);
            }
            break;
        }
        case Protocol::PacketType::MOUSE_SCROLL: {
            if (len >= sizeof(Protocol::MouseScrollPayload)) {
                auto* p = (const Protocol::MouseScrollPayload*)payload;
                input.handle_mouse_scroll(p->x, p->y, p->delta_x, p->delta_y);
            }
            break;
        }
        case Protocol::PacketType::KEYBOARD_EVENT: {
            if (len >= sizeof(Protocol::KeyboardEventPayload)) {
                auto* p = (const Protocol::KeyboardEventPayload*)payload;
                fprintf(stderr, "[Input] key event keysym=%u pressed=%d\n",
                        p->keysym, p->pressed ? 1 : 0);
                input.handle_keyboard(p->keysym, p->pressed);
            }
            break;
        }
        default:
            break;
        }
    });

    auto frame_interval = std::chrono::microseconds(1000000 / fps);
    auto last_stats = std::chrono::steady_clock::now();
    uint64_t stat_frames = 0;
    uint64_t stat_skipped = 0;
    uint64_t stat_capture_us = 0;
    uint64_t stat_encode_us = 0;
    uint64_t stat_max_capture_us = 0;
    uint64_t stat_max_encode_us = 0;

    // Last frame handed to the encoder. Comparing against it lets us skip the
    // expensive encode + network transmission when the desktop is unchanged
    // (a mostly-static VPS desktop would otherwise burn a full core encoding
    // identical frames at 60 fps). On-demand IDR requests always bypass it.
    std::vector<uint8_t> prev_frame;
    uint64_t seen_keyframe_epoch = server.keyframe_request_epoch();

    printf("[Main] Streaming... Press Ctrl+C to stop\n\n");

    while (g_running) {
        auto frame_start = std::chrono::steady_clock::now();

        if (server.client_count() == 0) {
            // Forget the snapshot so the first frame for a new client is
            // always encoded, and poll quickly so connection setup adds no
            // artificial latency.
            prev_frame.clear();
            seen_keyframe_epoch = server.keyframe_request_epoch();
            std::this_thread::sleep_for(std::chrono::milliseconds(2));
            continue;
        }

        auto frame = capture.capture();
        if (!frame.data) {
            fprintf(stderr, "[Main] Capture failed\n");
            std::this_thread::sleep_for(std::chrono::milliseconds(1));
            continue;
        }
        auto cap_done = std::chrono::steady_clock::now();

        uint64_t epoch = server.keyframe_request_epoch();
        bool epoch_request = (epoch != seen_keyframe_epoch);
        if (epoch_request) seen_keyframe_epoch = epoch;
        // prev_frame is cleared while no client is connected, so an empty
        // snapshot also marks the first frame for a new client: force an IDR
        // even if the handshake raced with the epoch read above.
        if (epoch_request || prev_frame.empty()) {
            encoder.request_keyframe();
            epoch_request = true;
        }

        size_t frame_bytes = (size_t)frame.stride * (size_t)frame.height;
        bool changed = (prev_frame.size() != frame_bytes);
        if (!changed) {
            changed = (memcmp(prev_frame.data(), frame.data, frame_bytes) != 0);
        }
        if (changed) {
            if (prev_frame.size() != frame_bytes) prev_frame.resize(frame_bytes);
            memcpy(prev_frame.data(), frame.data, frame_bytes);
        }

        if (!changed && !epoch_request) {
            // Static screen: no encoder/network work. Keep pacing so skipped
            // frames don't spin the CPU.
            stat_skipped++;
            auto elapsed = std::chrono::steady_clock::now() - frame_start;
            auto remaining = frame_interval - elapsed;
            if (remaining.count() > 0) {
                std::this_thread::sleep_for(remaining);
            }
            continue;
        }

        bool force_keyframe = epoch_request;
        encoder.encode(frame.data, frame.width, frame.height,
                      frame.stride);
        auto enc_done = std::chrono::steady_clock::now();

        // ---- per-frame timing stats --------------------------------------
        uint64_t cap_us = (uint64_t)std::chrono::duration_cast<
            std::chrono::microseconds>(cap_done - frame_start).count();
        uint64_t enc_us = (uint64_t)std::chrono::duration_cast<
            std::chrono::microseconds>(enc_done - cap_done).count();
        stat_frames++;
        stat_capture_us += cap_us;
        stat_encode_us += enc_us;
        stat_max_capture_us = std::max(stat_max_capture_us, cap_us);
        stat_max_encode_us = std::max(stat_max_encode_us, enc_us);

        // Flag individual stages that eat into the frame budget (>10ms each,
        // or >20ms for encode/network) so the cause of stalls is visible.
        if (cap_us > 10000) {
            fprintf(stderr,
                    "[Main] SLOW capture %llu us (frame interval %llu us)\n",
                    (unsigned long long)cap_us,
                    (unsigned long long)frame_interval.count());
        }
        if (enc_us > 20000) {
            fprintf(stderr,
                    "[Main] SLOW encode %llu us (keyframe=%d frames=%llu)\n",
                    (unsigned long long)enc_us, force_keyframe ? 1 : 0,
                    (unsigned long long)stat_frames);
        }

        auto now_stats = std::chrono::steady_clock::now();
        if (std::chrono::duration_cast<std::chrono::milliseconds>(
                now_stats - last_stats).count() >= 1000) {
            fprintf(stderr,
                    "[Main] cap_avg=%.1fus cap_max=%llu enc_avg=%.1fus "
                    "enc_max=%llu frames=%llu skipped=%llu (budget=%llu)\n",
                    stat_frames ? (double)stat_capture_us / stat_frames : 0.0,
                    (unsigned long long)stat_max_capture_us,
                    stat_frames ? (double)stat_encode_us / stat_frames : 0.0,
                    (unsigned long long)stat_max_encode_us,
                    (unsigned long long)stat_frames,
                    (unsigned long long)stat_skipped,
                    (unsigned long long)frame_interval.count());
            last_stats = now_stats;
            stat_frames = 0;
            stat_skipped = 0;
            stat_capture_us = 0;
            stat_encode_us = 0;
            stat_max_capture_us = 0;
            stat_max_encode_us = 0;
        }

        auto elapsed = std::chrono::steady_clock::now() - frame_start;
        auto remaining = frame_interval - elapsed;

        if (remaining.count() > 0) {
            std::this_thread::sleep_for(remaining);
        }
    }

    printf("\n[Main] Shutting down...\n");

    stop_audio_capture();
    server.stop();
    encoder.shutdown();
    input.shutdown();
    capture.shutdown();

    printf("[Main] Done.\n");
    return 0;
}
