#pragma once

#include <atomic>
#include <cstdint>
#include <vector>
#include <functional>

struct EncodedFrame {
    std::vector<uint8_t> data;
    uint32_t frame_id;
    bool is_keyframe = false;
};

class Encoder {
public:
    Encoder();
    ~Encoder();

    bool init(int width, int height, int fps = 60, int bitrate = 8000000);
    void shutdown();

    // Safe to call from the network thread; encode() consumes the request
    // atomically on the next frame.
    void request_keyframe() {
        m_force_keyframe.store(true, std::memory_order_release);
    }

    using FrameCallback = std::function<void(EncodedFrame&&)>;
    void set_frame_callback(FrameCallback cb) { m_frame_callback = std::move(cb); }

    bool encode(const uint8_t* bgra_data, int width, int height,
                int stride);

private:
    void* m_codec_ctx = nullptr;
    void* m_sws_ctx = nullptr;
    void* m_packet = nullptr;
    void* m_frame_rgb = nullptr;
    int m_width = 0;
    int m_height = 0;
    uint32_t m_frame_counter = 0;
    std::atomic<bool> m_force_keyframe{false};
    FrameCallback m_frame_callback;
};
