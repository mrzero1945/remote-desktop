#pragma once

#include "protocol.h"

#include <array>
#include <atomic>
#include <cstdint>
#include <deque>
#include <functional>
#include <memory>
#include <mutex>
#include <thread>
#include <unordered_map>
#include <vector>

#include <boost/asio.hpp>
#include <boost/asio/steady_timer.hpp>

struct ClientInfo {
    boost::asio::ip::udp::endpoint endpoint;
    uint32_t last_sequence = 0;
    uint64_t last_heartbeat_us = 0;
    bool connected = false;
    char session_key[32] = {};
    int fec_level = 0; // parity fragments per FEC block requested by this client
    bool audio_enabled = false;
    bool encryption_enabled = false;
    uint64_t last_audio_arq_us = 0;

    // RTT analysis: timestamps of server-originated HEARTBEAT_PING packets that
    // still await their HEARTBEAT_PONG echo, and the ring of measured RTT
    // samples (microseconds) used for min/avg/max reporting.
    std::deque<uint64_t> outstanding_ping_us;
    std::deque<uint64_t> rtt_samples_us;
};

/**
 * Connectionless, best-effort transport on top of Boost.Asio UDP.
 *
 * Video access units exceed the 1400-byte UDP datagram limit, so each frame
 * is sliced into MAX_PAYLOAD_SIZE fragments that the client reassembles from
 * the PacketHeader (frame_id/fragment_index/total_fragments/checksum).
 * Because UDP drops and reorders packets:
 *   - the client requests lost fragments via FRAGMENT_RETRANSMIT_REQ, served
 *     from a bounded send-history ring,
 *   - SPS/PPS are carried in-band on IDR keyframes (x264 repeat-headers=1);
 *     an IDR is forced on handshake, keyframe request and loss recovery.
 * Incoming packets are handled on the io_context thread; outgoing datagrams
 * use thread-safe raw sendto() so the encoder thread never serialises with
 * control traffic through a userspace lock.
 */
class UdpServer {
public:
    UdpServer();
    ~UdpServer();

    bool start(int port = Protocol::DEFAULT_PORT);
    void stop();

    void broadcast_frame(const uint8_t* data, size_t length,
                         uint32_t frame_id);

    // Send one raw PCM frame to every client that negotiated audio. No
    // fragmentation: 5 ms stereo S16LE frames (960 bytes) fit in one MTU.
    // Payloads are AES-256-GCM sealed for clients that negotiated encryption.
    void broadcast_audio(const uint8_t* data, size_t length);

    // Send one AUDIO_FRAME (optionally encrypted) to a single client. Also
    // used for AUDIO_RETRANSMIT_REQ replies; the payload is always cleartext
    // in memory and is sealed per client on the wire.
    void send_audio_frame(const ClientInfo& client, uint32_t audio_id,
                          const uint8_t* data, size_t length);

    using InputCallback = std::function<void(const ClientInfo&, Protocol::PacketType,
        const uint8_t* payload, size_t len)>;
    void set_input_callback(InputCallback cb) { m_input_callback = std::move(cb); }

    int client_count() const { return m_client_count.load(); }

    // Incremented on a new client handshake and accepted KEYFRAME_REQ. The
    // encode loop compares it to force an immediate IDR and to send a frame
    // even when the desktop content is unchanged.
    uint64_t keyframe_request_epoch() const {
        return m_keyframe_epoch.load(std::memory_order_acquire);
    }

private:
    void start_receive();
    void handle_packet(const uint8_t* data, size_t length,
                       const boost::asio::ip::udp::endpoint& from);
    void handle_retransmit(const uint8_t* payload, size_t payload_len,
                           const boost::asio::ip::udp::endpoint& from);
    void send_datagram(const boost::asio::ip::udp::endpoint& dest,
                       const uint8_t* data, size_t len);
    void send_datagram(const boost::asio::ip::udp::endpoint& dest,
                       const std::vector<uint8_t>& data) {
        send_datagram(dest, data.data(), data.size());
    }

    void start_ping_timer();
    void send_pings();
    void on_pong(ClientInfo& client, uint64_t pong_timestamp_us, uint64_t now_us);

    boost::asio::io_context m_io;
    boost::asio::steady_timer m_ping_timer{m_io};
    std::unique_ptr<boost::asio::ip::udp::socket> m_socket;
    boost::asio::ip::udp::endpoint m_recv_sender;
    std::array<uint8_t, Protocol::MAX_PACKET_SIZE> m_recv_buf{};
    std::thread m_io_thread;
    std::atomic<bool> m_running{false};
    std::atomic<int> m_client_count{0};

    std::mutex m_client_mutex;
    std::unordered_map<uint64_t, ClientInfo> m_clients;

    struct HistoryPacket {
        boost::asio::ip::udp::endpoint endpoint;
        uint32_t frame_id;
        uint16_t fragment_index;
        std::vector<uint8_t> data;
        uint64_t ts_us;
    };
    std::mutex m_history_mutex;
    std::deque<HistoryPacket> m_packet_history;
    static constexpr size_t HISTORY_CAP = 4000;

    struct AudioGroupFrame {
        uint32_t id;
        std::vector<uint8_t> data;
    };
    // Filled by the audio capture thread; four frames -> one parity packet.
    std::vector<AudioGroupFrame> m_audio_group;

    struct AudioHistoryPacket {
        uint32_t id;
        std::vector<uint8_t> data;
        uint64_t ts_us;
    };
    std::mutex m_audio_history_mutex;
    std::deque<AudioHistoryPacket> m_audio_history;
    static constexpr size_t AUDIO_HISTORY_CAP = 400; // ~2 s at 200 fps

    std::atomic<uint32_t> m_sequence{0};
    std::atomic<uint32_t> m_audio_sequence{0};
    std::atomic<uint64_t> m_keyframe_epoch{0};
    uint64_t m_last_keyframe_req_us = 0;
    uint64_t m_last_retransmit_us = 0;

    InputCallback m_input_callback;
};