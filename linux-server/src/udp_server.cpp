#include "udp_server.h"
#include "crypto.h"
#include "fec.h"

#include <cstdio>
#include <cstring>
#include <cerrno>
#include <chrono>
#include <algorithm>

#include <sys/socket.h>
#include <netinet/in.h>

using boost::asio::ip::udp;
using namespace std::chrono;

namespace {
// Stable socket identity (address:port) used to key m_clients.
uint64_t client_key(const udp::endpoint& ep) {
    return (((uint64_t)ep.address().to_v4().to_uint()) << 16) |
           (uint16_t)ep.port();
}
} // namespace

UdpServer::UdpServer() {}

UdpServer::~UdpServer() {
    stop();
}

bool UdpServer::start(int port) {
    try {
        m_socket = std::make_unique<udp::socket>(m_io);
        m_socket->open(udp::v4());

        boost::asio::socket_base::reuse_address reuse(true);
        m_socket->set_option(reuse);

        boost::asio::socket_base::receive_buffer_size rcvbuf(4 * 1024 * 1024);
        m_socket->set_option(rcvbuf);

        boost::asio::socket_base::send_buffer_size sndbuf(4 * 1024 * 1024);
        m_socket->set_option(sndbuf);

        // Mark video/control datagrams as interactive low-latency traffic
        // (DSCP AF41). Routers that honour DSCP will prioritise it over bulk
        // traffic; on the local host it also influences qdisc classification.
        int tos = 0xB8;
        setsockopt(m_socket->native_handle(), IPPROTO_IP, IP_TOS,
                   &tos, sizeof(tos));

        m_socket->bind(udp::endpoint(udp::v4(), (unsigned short)port));
    } catch (const std::exception& e) {
        fprintf(stderr, "[UdpServer] Cannot bind port %d: %s\n", port, e.what());
        return false;
    }

    m_running = true;
    start_receive();
    start_ping_timer();
    m_io_thread = std::thread([this] { m_io.run(); });

    printf("[UdpServer] Listening UDP on port %d\n", port);
    return true;
}

void UdpServer::stop() {
    if (!m_running.exchange(false)) return;

    {
        boost::system::error_code ec;
        m_ping_timer.cancel(ec);
    }

    // Stop the io thread first so no handler can touch the socket while it is
    // closed. Outgoing sendto() calls from the caller happen only before stop().
    m_io.stop();
    if (m_io_thread.joinable()) m_io_thread.join();
    if (m_socket) {
        boost::system::error_code ec;
        m_socket->close(ec);
    }
    m_socket.reset();
    m_client_count = 0;

    {
        std::lock_guard<std::mutex> lock(m_client_mutex);
        m_clients.clear();
    }
    {
        std::lock_guard<std::mutex> lock(m_history_mutex);
        m_packet_history.clear();
    }
    printf("[UdpServer] stopped\n");
}

void UdpServer::start_receive() {
    m_socket->async_receive_from(
        boost::asio::buffer(m_recv_buf), m_recv_sender,
        [this](const boost::system::error_code& ec, std::size_t bytes) {
            if (ec) {
                if (m_running) {
                    fprintf(stderr, "[UdpServer] receive_from: %s\n",
                            ec.message().c_str());
                    start_receive();
                }
                return;
            }
            if (bytes >= sizeof(Protocol::PacketHeader)) {
                handle_packet(m_recv_buf.data(), bytes, m_recv_sender);
            }
            start_receive();
        });
}

void UdpServer::handle_packet(const uint8_t* data, size_t length,
                              const udp::endpoint& from) {
    const auto* hdr = (const Protocol::PacketHeader*)data;

    if (hdr->magic != Protocol::MAGIC) return;

    uint32_t checksum = Protocol::compute_checksum(
        data + sizeof(Protocol::PacketHeader),
        length - sizeof(Protocol::PacketHeader));
    if (checksum != hdr->checksum) return;

    const uint8_t* payload = data + sizeof(Protocol::PacketHeader);
    size_t payload_len = length - sizeof(Protocol::PacketHeader);

    uint64_t key = client_key(from);

    switch (hdr->type) {
    case Protocol::PacketType::HANDSHAKE: {
        // Accept legacy 49-byte handshakes (pre audio/encryption negotiation).
        size_t min_hs = sizeof(Protocol::HandshakePayload) - 2;
        if (payload_len < min_hs) {
            fprintf(stderr, "[UdpServer] HANDSHAKE too short (%zu)\n", payload_len);
            return;
        }

        auto now = steady_clock::now();
        uint64_t now_us = duration_cast<microseconds>(
            now.time_since_epoch()).count();

        ClientInfo client;
        client.endpoint = from;
        client.last_sequence = hdr->sequence;
        client.last_heartbeat_us = now_us;
        client.connected = true;
        memcpy(client.session_key,
               ((const Protocol::HandshakePayload*)payload)->session_key, 32);
        if (payload_len >= sizeof(Protocol::HandshakePayload)) {
            const auto* hs = (const Protocol::HandshakePayload*)payload;
            client.fec_level = hs->fec_level;
            if (client.fec_level > Protocol::FEC_MAX_PARITY) {
                client.fec_level = Protocol::FEC_MAX_PARITY;
            }
            client.audio_enabled = hs->audio_enabled != 0;
            client.encryption_enabled = hs->encryption_enabled != 0;
        }

        {
            std::lock_guard<std::mutex> lock(m_client_mutex);
            auto it = m_clients.find(key);
            if (it == m_clients.end()) m_client_count++;
            m_clients[key] = client;
        }

        printf("[UdpServer] Client connected from %s (total: %d)\n",
               from.address().to_string().c_str(), m_client_count.load());
        printf("[UdpServer] Client flags fec=%d audio=%d ssl=%d\n",
               client.fec_level, client.audio_enabled ? 1 : 0,
               client.encryption_enabled ? 1 : 0);

        // Make the encode loop emit an IDR immediately for the new client.
        m_keyframe_epoch.fetch_add(1, std::memory_order_release);

        Protocol::PacketHeader ack = {};
        ack.magic = Protocol::MAGIC;
        ack.type = Protocol::PacketType::HANDSHAKE_ACK;
        ack.sequence = m_sequence++;
        ack.fragment_index = 0;
        ack.total_fragments = 1;
        ack.payload_length = 0;
        ack.checksum = 0;

        std::vector<uint8_t> msg(sizeof(ack));
        memcpy(msg.data(), &ack, sizeof(ack));
        send_datagram(from, std::move(msg));
        break;
    }

    case Protocol::PacketType::HEARTBEAT: {
        // Legacy ping (desktop-viewer): always echo the payload verbatim so
        // that client can measure RTT off its own timestamp.
        auto now = steady_clock::now();
        uint64_t now_us = duration_cast<microseconds>(
            now.time_since_epoch()).count();

        {
            std::lock_guard<std::mutex> lock(m_client_mutex);
            auto it = m_clients.find(key);
            if (it != m_clients.end()) {
                it->second.last_heartbeat_us = now_us;
                it->second.last_sequence = hdr->sequence;
            }
        }

        if (payload_len >= sizeof(Protocol::HeartbeatPayload)) {
            Protocol::PacketHeader hb = {};
            hb.magic = Protocol::MAGIC;
            hb.type = Protocol::PacketType::HEARTBEAT;
            hb.sequence = m_sequence++;
            hb.fragment_index = 0;
            hb.total_fragments = 1;
            hb.payload_length = (uint16_t)sizeof(Protocol::HeartbeatPayload);
            hb.checksum = Protocol::compute_checksum(
                payload, sizeof(Protocol::HeartbeatPayload));

            std::vector<uint8_t> msg(sizeof(hb) +
                                     sizeof(Protocol::HeartbeatPayload));
            memcpy(msg.data(), &hb, sizeof(hb));
            memcpy(msg.data() + sizeof(hb), payload,
                   sizeof(Protocol::HeartbeatPayload));
            send_datagram(from, std::move(msg));
        }
        break;
    }

    case Protocol::PacketType::HEARTBEAT_PING: {
        // New bidirectional ping (clients): echo the client's own
        // timestamp back as a HEARTBEAT_PONG so it can measure RTT.
        auto now = steady_clock::now();
        uint64_t now_us = duration_cast<microseconds>(
            now.time_since_epoch()).count();

        {
            std::lock_guard<std::mutex> lock(m_client_mutex);
            auto it = m_clients.find(key);
            if (it != m_clients.end()) {
                it->second.last_heartbeat_us = now_us;
                it->second.last_sequence = hdr->sequence;
            }
        }

        if (payload_len >= sizeof(Protocol::HeartbeatPayload)) {
            Protocol::PacketHeader pong = {};
            pong.magic = Protocol::MAGIC;
            pong.type = Protocol::PacketType::HEARTBEAT_PONG;
            pong.sequence = m_sequence++;
            pong.fragment_index = 0;
            pong.total_fragments = 1;
            pong.payload_length = (uint16_t)sizeof(Protocol::HeartbeatPayload);
            pong.checksum = Protocol::compute_checksum(
                payload, sizeof(Protocol::HeartbeatPayload));

            std::vector<uint8_t> msg(sizeof(pong) +
                                     sizeof(Protocol::HeartbeatPayload));
            memcpy(msg.data(), &pong, sizeof(pong));
            memcpy(msg.data() + sizeof(pong), payload,
                   sizeof(Protocol::HeartbeatPayload));
            send_datagram(from, std::move(msg));
        }
        break;
    }

    case Protocol::PacketType::HEARTBEAT_PONG: {
        // A PONG carrying one of our own ping timestamps completes the round
        // trip: measure the RTT and log the delay analysis.
        if (payload_len >= sizeof(Protocol::HeartbeatPayload)) {
            Protocol::HeartbeatPayload hp;
            memcpy(&hp, payload, sizeof(hp));
            auto now = steady_clock::now();
            uint64_t now_us = duration_cast<microseconds>(
                now.time_since_epoch()).count();

            std::lock_guard<std::mutex> lock(m_client_mutex);
            auto it = m_clients.find(key);
            if (it == m_clients.end()) break;
            it->second.last_heartbeat_us = now_us;
            it->second.last_sequence = hdr->sequence;
            on_pong(it->second, hp.timestamp_us, now_us);
        }
        break;
    }

    case Protocol::PacketType::KEYBOARD_EVENT:
    case Protocol::PacketType::MOUSE_MOVE:
    case Protocol::PacketType::MOUSE_BUTTON:
    case Protocol::PacketType::MOUSE_SCROLL: {
        // Accept input only from endpoints that actually completed the
        // HANDSHAKE. Without this any host on the network could inject
        // keystrokes/clicks into our session.
        {
            std::lock_guard<std::mutex> lock(m_client_mutex);
            if (m_clients.find(key) == m_clients.end()) break;
        }
        ClientInfo client;
        client.endpoint = from;
        client.last_sequence = hdr->sequence;
        if (m_input_callback) {
            m_input_callback(client, hdr->type, payload, payload_len);
        }
        break;
    }

    case Protocol::PacketType::KEYFRAME_REQ: {
        auto now = steady_clock::now();
        uint64_t now_us = duration_cast<microseconds>(
            now.time_since_epoch()).count();
        // Coalesce bursts of requests but keep it fast enough for loss
        // recovery over WAN RTT (~100-150ms): 150ms instead of the old 1s.
        if (now_us - m_last_keyframe_req_us > 150000) {
            m_last_keyframe_req_us = now_us;
            m_keyframe_epoch.fetch_add(1, std::memory_order_release);
        }
        break;
    }

    case Protocol::PacketType::FRAGMENT_RETRANSMIT_REQ: {
        handle_retransmit(payload, payload_len, from);
        break;
    }

    case Protocol::PacketType::AUDIO_RETRANSMIT_REQ: {
        if (payload_len == 0 || payload_len % 4 != 0) break;
        ClientInfo client;
        bool allowed = false;
        auto now = steady_clock::now();
        uint64_t now_us = duration_cast<microseconds>(
            now.time_since_epoch()).count();
        {
            std::lock_guard<std::mutex> lock(m_client_mutex);
            auto it = m_clients.find(key);
            if (it != m_clients.end() && it->second.connected
                    && it->second.audio_enabled
                    && now_us - it->second.last_audio_arq_us >= 20000) {
                it->second.last_audio_arq_us = now_us;
                client = it->second;
                allowed = true;
            }
        }
        if (!allowed) break;

        size_t n = std::min(payload_len / 4, (size_t)16);
        for (size_t r = 0; r < n; r++) {
            uint32_t id;
            memcpy(&id, payload + r * 4, 4);
            std::vector<uint8_t> copy;
            {
                std::lock_guard<std::mutex> lock(m_audio_history_mutex);
                for (auto it = m_audio_history.rbegin();
                     it != m_audio_history.rend(); ++it) {
                    if (it->id == id && now_us - it->ts_us < 6000000) {
                        copy = it->data;
                        break;
                    }
                }
            }
            if (!copy.empty()) {
                send_audio_frame(client, id, copy.data(), copy.size());
            }
        }
        break;
    }

    case Protocol::PacketType::DISCONNECT: {
        std::lock_guard<std::mutex> lock(m_client_mutex);
        auto it = m_clients.find(key);
        if (it != m_clients.end()) {
            m_clients.erase(it);
            if (m_client_count > 0) m_client_count--;
            printf("[UdpServer] Client disconnected from %s (total: %d)\n",
                   from.address().to_string().c_str(), m_client_count.load());
        }
        break;
    }

    default:
        break;
    }
}

void UdpServer::handle_retransmit(const uint8_t* payload, size_t payload_len,
                                  const udp::endpoint& from) {
    auto now = steady_clock::now();
    uint64_t now_us = duration_cast<microseconds>(
        now.time_since_epoch()).count();
    if (now_us - m_last_retransmit_us < 20000) return;
    m_last_retransmit_us = now_us;

    if (payload_len == 0 || payload_len % 6 != 0) return;
    size_t n = std::min(payload_len / 6, (size_t)200);

    bool enc = false;
    {
        std::lock_guard<std::mutex> lock(m_client_mutex);
        auto it = m_clients.find(client_key(from));
        if (it != m_clients.end()) enc = it->second.encryption_enabled;
    }

    std::lock_guard<std::mutex> lock(m_history_mutex);
    size_t requeued = 0;
    for (size_t r = 0; r < n && requeued < 40; r++) {
        uint32_t fid;
        uint16_t fidx;
        memcpy(&fid, payload + r * 6, 4);
        memcpy(&fidx, payload + r * 6 + 4, 2);
        for (auto& h : m_packet_history) {
            if (h.frame_id == fid && h.fragment_index == fidx &&
                now_us - h.ts_us < 6000000) {
                if (h.data.size() >= sizeof(Protocol::PacketHeader)) {
                    std::vector<uint8_t> pkt = h.data;
                    if (enc) {
                        const Protocol::PacketHeader* hdr =
                            reinterpret_cast<const Protocol::PacketHeader*>(
                                h.data.data());
                        std::vector<uint8_t> sealed = crypto::seal(
                            h.data.data() + sizeof(Protocol::PacketHeader),
                            hdr->payload_length);
                        if (sealed.empty()) continue; // never leak plaintext
                        Protocol::PacketHeader nh = *hdr;
                        nh.magic = Protocol::MAGIC_ENCRYPTED;
                        nh.payload_length = (uint16_t)sealed.size();
                        pkt.assign(sizeof(nh) + sealed.size(), 0);
                        memcpy(pkt.data(), &nh, sizeof(nh));
                        memcpy(pkt.data() + sizeof(nh), sealed.data(),
                               sealed.size());
                    }
                    send_datagram(from, std::move(pkt));
                } else {
                    send_datagram(from, h.data);
                }
                requeued++;
                break;
            }
        }
    }
    if (requeued) {
        fprintf(stderr, "[UdpServer] retransmitted %zu fragments\n", requeued);
    }
}

void UdpServer::broadcast_frame(const uint8_t* data, size_t length,
                                uint32_t frame_id) {
    if (length == 0) return;
    // x264 repeats SPS/PPS in-band on every IDR (repeat-headers=1), so no
    // per-frame SPS/PPS prepend is needed here: P-frames stay smaller and
    // clients can reliably detect keyframes by the presence of SPS/IDR NALs.
    const uint8_t* src = data;
    size_t total = length;

    std::vector<ClientInfo> targets;
    {
        std::lock_guard<std::mutex> lock(m_client_mutex);
        for (auto& [k, c] : m_clients) {
            if (c.connected) targets.push_back(c);
        }
    }
    if (targets.empty()) return;

    uint64_t now_us = duration_cast<microseconds>(
        steady_clock::now().time_since_epoch()).count();
    size_t n_frags = (total + Protocol::MAX_PAYLOAD_SIZE - 1)
                     / Protocol::MAX_PAYLOAD_SIZE;
    if (n_frags > Protocol::MAX_TOTAL_FRAGMENTS) {
        // No client can reassemble a frame this large: sending it would
        // waste bandwidth and the client would drop it wholesale anyway.
        fprintf(stderr,
                "[UdpServer] frame %u too large: %zu fragments (%zu bytes), "
                "skipping (max %d)\n",
                frame_id, n_frags, total, Protocol::MAX_TOTAL_FRAGMENTS);
        return;
    }
    uint16_t total_frags = (uint16_t)n_frags;

    bool any_encrypted = false;
    for (auto& c : targets) {
        if (c.encryption_enabled) { any_encrypted = true; break; }
    }

    // Each data fragment is built once and stored once in the shared history
    // ring (retransmits are looked up by frame/fragment, independent of the
    // endpoint), then sent to every connected client. Only encrypted clients
    // pay for a per-client AES-GCM seal.
    for (size_t frag = 0; frag < total_frags; frag++) {
        size_t offset = (size_t)frag * Protocol::MAX_PAYLOAD_SIZE;
        size_t chunk = std::min((size_t)Protocol::MAX_PAYLOAD_SIZE,
                                total - offset);

        Protocol::PacketHeader hdr = {};
        hdr.magic = Protocol::MAGIC;
        hdr.type = Protocol::PacketType::VIDEO_FRAME;
        hdr.sequence = m_sequence++;
        hdr.frame_id = frame_id;
        hdr.fragment_index = (uint16_t)frag;
        hdr.total_fragments = total_frags;
        hdr.payload_length = (uint16_t)chunk;
        hdr.checksum = Protocol::compute_checksum(src + offset, chunk);

        std::vector<uint8_t> clear_pkt(sizeof(hdr) + chunk);
        memcpy(clear_pkt.data(), &hdr, sizeof(hdr));
        memcpy(clear_pkt.data() + sizeof(hdr), src + offset, chunk);

        for (auto& client : targets) {
            if (client.encryption_enabled) {
                std::vector<uint8_t> sealed = crypto::seal(src + offset, chunk);
                if (sealed.empty()) {
                    fprintf(stderr,
                            "[UdpServer] seal failed frame=%u frag=%zu\n",
                            frame_id, frag);
                    continue;
                }
                Protocol::PacketHeader ehdr = hdr;
                ehdr.magic = Protocol::MAGIC_ENCRYPTED;
                ehdr.payload_length = (uint16_t)sealed.size();
                std::vector<uint8_t> sealed_pkt(sizeof(ehdr) + sealed.size());
                memcpy(sealed_pkt.data(), &ehdr, sizeof(ehdr));
                memcpy(sealed_pkt.data() + sizeof(ehdr), sealed.data(),
                       sealed.size());
                send_datagram(client.endpoint, sealed_pkt);
            } else {
                send_datagram(client.endpoint, clear_pkt);
            }
        }

        // History stores the *cleartext* packet so retransmits can be
        // re-sealed per client; only the copy on the wire is encrypted.
        {
            std::lock_guard<std::mutex> lock(m_history_mutex);
            if (m_packet_history.size() >= HISTORY_CAP) {
                m_packet_history.pop_front();
            }
            m_packet_history.push_back({targets[0].endpoint, frame_id,
                                        (uint16_t)frag, std::move(clear_pkt),
                                        now_us});
        }
        (void)any_encrypted;
    }

    // FEC: generate parity once for all clients at the highest requested
    // fec_level and send each client only the rows it asked for. Fragments
    // are passed directly from the contiguous frame buffer (runts bounded by
    // data_len) instead of copying the whole frame into a padded matrix. The
    // parity vector is trimmed to the longest data fragment in the block, so
    // small frames don't pay a full 1400-byte parity packet per row.
    int max_fec = 0;
    for (auto& client : targets) max_fec = std::max(max_fec, client.fec_level);
    if (max_fec > 0) {
        int nb = (total_frags + Protocol::FEC_BLOCK_DATA - 1)
                 / Protocol::FEC_BLOCK_DATA;
        for (int b = 0; b < nb; b++) {
            int kb = std::min(Protocol::FEC_BLOCK_DATA,
                              (int)total_frags - b * Protocol::FEC_BLOCK_DATA);
            const uint8_t* ptrs[Protocol::FEC_BLOCK_DATA] = {};
            int lens[Protocol::FEC_BLOCK_DATA] = {};
            size_t padded_len = 0;
            for (int c = 0; c < kb; c++) {
                size_t off = (size_t)(b * Protocol::FEC_BLOCK_DATA + c)
                             * Protocol::MAX_PAYLOAD_SIZE;
                ptrs[c] = src + off;
                size_t rem = total - off;
                lens[c] = (int)std::min((size_t)Protocol::MAX_PAYLOAD_SIZE, rem);
                if ((size_t)lens[c] > padded_len) padded_len = (size_t)lens[c];
            }
            if (padded_len == 0) continue;

            std::vector<std::vector<uint8_t>> parity;
            Fec::encode_block(kb, max_fec, ptrs, lens, padded_len, parity);

            for (int r = 0; r < max_fec; r++) {
                uint32_t parity_checksum = Protocol::compute_checksum(
                    parity[(size_t)r].data(), parity[(size_t)r].size());
                for (auto& client : targets) {
                    if (client.fec_level <= r) continue;

                    Protocol::FecPacketHeader fh = {};
                    fh.magic = Protocol::MAGIC;
                    fh.type = Protocol::PacketType::VIDEO_FEC_PARITY;
                    fh.sequence = m_sequence++;
                    fh.frame_id = frame_id;
                    fh.block_index = (uint16_t)b;
                    fh.block_data = (uint16_t)kb;
                    fh.parity_index = (uint16_t)r;
                    fh.parity_count =
                        (uint16_t)std::min(max_fec, client.fec_level);
                    fh.payload_length = (uint16_t)parity[(size_t)r].size();
                    fh.frame_data_length = (uint32_t)total;
                    fh.checksum = parity_checksum;

                    if (client.encryption_enabled) {
                        std::vector<uint8_t> sealed = crypto::seal(
                            parity[(size_t)r].data(),
                            parity[(size_t)r].size());
                        if (sealed.empty()) {
                            fprintf(stderr,
                                    "[UdpServer] seal failed "
                                    "frame=%u parity=%d\n",
                                    frame_id, r);
                            continue;
                        }
                        fh.magic = Protocol::MAGIC_ENCRYPTED;
                        fh.payload_length = (uint16_t)sealed.size();
                        std::vector<uint8_t> epkt(sizeof(fh) + sealed.size());
                        memcpy(epkt.data(), &fh, sizeof(fh));
                        memcpy(epkt.data() + sizeof(fh), sealed.data(),
                               sealed.size());
                        send_datagram(client.endpoint, epkt);
                    } else {
                        std::vector<uint8_t> pkt(
                            sizeof(fh) + parity[(size_t)r].size());
                        memcpy(pkt.data(), &fh, sizeof(fh));
                        memcpy(pkt.data() + sizeof(fh),
                               parity[(size_t)r].data(),
                               parity[(size_t)r].size());
                        send_datagram(client.endpoint, pkt);
                    }
                }
            }
        }
    }
    (void)any_encrypted;
}

void UdpServer::send_audio_frame(const ClientInfo& client, uint32_t audio_id,
                                 const uint8_t* data, size_t length) {
    if (length == 0 || length > Protocol::MAX_PAYLOAD_SIZE) return;

    Protocol::PacketHeader hdr = {};
    hdr.magic = Protocol::MAGIC;
    hdr.type = Protocol::PacketType::AUDIO_FRAME;
    hdr.sequence = m_sequence++;
    hdr.frame_id = audio_id;
    hdr.payload_length = (uint16_t)length;
    hdr.checksum = Protocol::compute_checksum(data, length);

    std::vector<uint8_t> packet(sizeof(hdr) + length);
    memcpy(packet.data(), &hdr, sizeof(hdr));
    memcpy(packet.data() + sizeof(hdr), data, length);

    if (client.encryption_enabled) {
        std::vector<uint8_t> sealed = crypto::seal(data, length);
        if (sealed.empty()) {
            fprintf(stderr, "[UdpServer] seal failed (audio)\n");
            return;
        }
        hdr.magic = Protocol::MAGIC_ENCRYPTED;
        hdr.payload_length = (uint16_t)sealed.size();
        packet.assign(sizeof(hdr) + sealed.size(), 0);
        memcpy(packet.data(), &hdr, sizeof(hdr));
        memcpy(packet.data() + sizeof(hdr), sealed.data(), sealed.size());
    }
    send_datagram(client.endpoint, std::move(packet));
}

void UdpServer::broadcast_audio(const uint8_t* data, size_t length) {
    if (length == 0 || length > Protocol::MAX_PAYLOAD_SIZE) return;

    std::vector<ClientInfo> targets;
    {
        std::lock_guard<std::mutex> lock(m_client_mutex);
        for (auto& [k, c] : m_clients) {
            if (c.connected && c.audio_enabled) targets.push_back(c);
        }
    }
    if (targets.empty()) {
        m_audio_group.clear();
        return;
    }

    // Per-audio-frame id (1-based) lets clients detect dropped/corrupt audio
    // frames, run FEC and request ARQ. The global sequence stays shared
    // across all packet types as before, so older clients keep working.
    uint32_t audio_id = m_audio_sequence.fetch_add(1,
            std::memory_order_relaxed) + 1;
    for (auto& client : targets) {
        send_audio_frame(client, audio_id, data, length);
    }

    {
        std::lock_guard<std::mutex> lock(m_audio_history_mutex);
        if (m_audio_history.size() >= AUDIO_HISTORY_CAP) {
            m_audio_history.pop_front();
        }
        auto now = steady_clock::now();
        uint64_t now_us = duration_cast<microseconds>(
            now.time_since_epoch()).count();
        m_audio_history.push_back(
            {audio_id, std::vector<uint8_t>(data, data + length), now_us});
    }

    int max_fec = 0;
    for (auto& client : targets) max_fec = std::max(max_fec, client.fec_level);
    if (max_fec <= 0 || length != Protocol::AUDIO_FRAME_BYTES) {
        m_audio_group.clear();
        return;
    }

    m_audio_group.push_back(
        {audio_id, std::vector<uint8_t>(data, data + length)});
    if ((int)m_audio_group.size() < Protocol::AUDIO_FEC_BLOCK_DATA) return;

    const int k = (int)m_audio_group.size();
    const int p = Protocol::AUDIO_FEC_PARITY;
    const uint8_t* ptrs[Protocol::AUDIO_FEC_BLOCK_DATA] = {};
    int lens[Protocol::AUDIO_FEC_BLOCK_DATA] = {};
    for (int c = 0; c < k; c++) {
        ptrs[c] = m_audio_group[(size_t)c].data.data();
        lens[c] = (int)m_audio_group[(size_t)c].data.size();
    }
    std::vector<std::vector<uint8_t>> parity;
    Fec::encode_block(k, p, ptrs, lens,
                      (size_t)Protocol::AUDIO_FRAME_BYTES, parity);

    uint32_t base_id = m_audio_group.front().id;
    for (int r = 0; r < p; r++) {
        uint32_t parity_checksum = Protocol::compute_checksum(
            parity[(size_t)r].data(), parity[(size_t)r].size());
        for (auto& client : targets) {
            if (client.fec_level <= 0) continue;

            Protocol::FecPacketHeader fh = {};
            fh.magic = Protocol::MAGIC;
            fh.type = Protocol::PacketType::AUDIO_FEC_PARITY;
            fh.sequence = m_sequence++;
            fh.frame_id = base_id;
            fh.block_index = 0;
            fh.block_data = (uint16_t)k;
            fh.parity_index = (uint16_t)r;
            fh.parity_count = (uint16_t)p;
            fh.payload_length = (uint16_t)parity[(size_t)r].size();
            fh.checksum = parity_checksum;
            fh.frame_data_length = 0;

            if (client.encryption_enabled) {
                std::vector<uint8_t> sealed = crypto::seal(
                    parity[(size_t)r].data(), parity[(size_t)r].size());
                if (sealed.empty()) {
                    fprintf(stderr, "[UdpServer] seal failed (audio fec)\n");
                    continue;
                }
                fh.magic = Protocol::MAGIC_ENCRYPTED;
                fh.payload_length = (uint16_t)sealed.size();
                std::vector<uint8_t> epkt(sizeof(fh) + sealed.size());
                memcpy(epkt.data(), &fh, sizeof(fh));
                memcpy(epkt.data() + sizeof(fh), sealed.data(), sealed.size());
                send_datagram(client.endpoint, std::move(epkt));
            } else {
                std::vector<uint8_t> pkt(
                    sizeof(fh) + parity[(size_t)r].size());
                memcpy(pkt.data(), &fh, sizeof(fh));
                memcpy(pkt.data() + sizeof(fh), parity[(size_t)r].data(),
                       parity[(size_t)r].size());
                send_datagram(client.endpoint, std::move(pkt));
            }
        }
    }
    m_audio_group.clear();
}

void UdpServer::send_datagram(const udp::endpoint& dest,
                              const uint8_t* data, size_t len) {
    if (!m_socket || !m_running.load(std::memory_order_relaxed)) return;
    // Raw sendto() on a UDP socket is thread-safe, so the encoder thread can
    // send video while the io thread answers pings/ARQ without a userspace
    // mutex and without Boost.Asio's per-call overhead.
    ssize_t n = ::sendto(m_socket->native_handle(), data, len, 0,
                         dest.data(), (socklen_t)dest.size());
    if (n < 0) {
        int err = errno;
        if (err != EAGAIN && err != EWOULDBLOCK && err != ENOBUFS) {
            static std::atomic<uint64_t> last_log_ms{0};
            auto now_ms = duration_cast<milliseconds>(
                steady_clock::now().time_since_epoch()).count();
            uint64_t prev = last_log_ms.load(std::memory_order_relaxed);
            if ((uint64_t)now_ms - prev > 1000 &&
                last_log_ms.compare_exchange_strong(prev, (uint64_t)now_ms)) {
                fprintf(stderr, "[UdpServer] sendto failed: %s\n",
                        strerror(err));
            }
        }
    }
}

// ---------------------------------------------------------------------------
// RTT analysis: the server pings every connected client every 500 ms with a
// HEARTBEAT_PING carrying its own timestamp; the client echoes it back as a
// HEARTBEAT_PONG and the round-trip time is logged as a delay analysis line.
// ---------------------------------------------------------------------------

void UdpServer::start_ping_timer() {
    m_ping_timer.expires_after(milliseconds(500));
    m_ping_timer.async_wait([this](const boost::system::error_code& ec) {
        if (ec) return; // timer cancelled / io stopped
        send_pings();
        start_ping_timer();
    });
}

void UdpServer::send_pings() {
    if (!m_running) return;

    uint64_t now_us = duration_cast<microseconds>(
        steady_clock::now().time_since_epoch()).count();

    std::vector<ClientInfo> targets;
    {
        // Sweep stale clients at the same 500ms cadence as the pings. A
        // client that stops sending HEARTBEAT/PING/PONG for kClientTimeoutUs
        // is gone (network drop, app killed) and would otherwise accumulate
        // forever and keep the stream alive to dead endpoints.
        constexpr uint64_t kClientTimeoutUs = 8ULL * 1000 * 1000;
        std::lock_guard<std::mutex> lock(m_client_mutex);
        for (auto it = m_clients.begin(); it != m_clients.end();) {
            if (now_us - it->second.last_heartbeat_us > kClientTimeoutUs) {
                printf("[UdpServer] Client %s timed out (total: %zu)\n",
                       it->second.endpoint.address().to_string().c_str(),
                       m_clients.size() - 1);
                if (m_client_count > 0) m_client_count--;
                it = m_clients.erase(it);
            } else {
                if (it->second.connected) targets.push_back(it->second);
                ++it;
            }
        }
    }
    if (targets.empty()) return;

    for (auto& client : targets) {
        Protocol::HeartbeatPayload hp = {};
        hp.timestamp_us = now_us;

        Protocol::PacketHeader hdr = {};
        hdr.magic = Protocol::MAGIC;
        hdr.type = Protocol::PacketType::HEARTBEAT_PING;
        hdr.sequence = m_sequence++;
        hdr.fragment_index = 0;
        hdr.total_fragments = 1;
        hdr.payload_length = (uint16_t)sizeof(Protocol::HeartbeatPayload);
        hdr.checksum = Protocol::compute_checksum(
            (const uint8_t*)&hp, sizeof(hp));

        std::vector<uint8_t> msg(sizeof(hdr) + sizeof(hp));
        memcpy(msg.data(), &hdr, sizeof(hdr));
        memcpy(msg.data() + sizeof(hdr), &hp, sizeof(hp));
        send_datagram(client.endpoint, std::move(msg));

        std::lock_guard<std::mutex> lock(m_client_mutex);
        auto it = m_clients.find(client_key(client.endpoint));
        if (it == m_clients.end()) continue;
        auto& out = it->second.outstanding_ping_us;
        out.push_back(now_us);
        while (out.size() > 1 && now_us - out.front() > 3 * 1000 * 1000) {
            out.pop_front();
        }
        if (out.size() > 16) out.pop_front();
    }
}

void UdpServer::on_pong(ClientInfo& client, uint64_t pong_timestamp_us,
                        uint64_t now_us) {
    constexpr uint64_t kMaxRttUs = 3 * 1000 * 1000;
    constexpr size_t kMaxSamples = 128;

    auto& out = client.outstanding_ping_us;
    while (!out.empty() && now_us - out.front() > kMaxRttUs) out.pop_front();

    // Match the exact ping this PONG echoes. The previous heuristic ("any
    // outstanding ping younger than kMaxRttUs") always matched the OLDEST
    // outstanding ping, inflating every sample by the 500ms ping spacing and
    // reporting several-thousand-ms "RTT" on healthy links.
    auto it = std::find(out.begin(), out.end(), pong_timestamp_us);
    if (it == out.end()) return; // stale / duplicated PONG, ignore
    uint64_t sent_us = *it;
    out.erase(it);
    uint64_t rtt_us = now_us - sent_us;
    if (rtt_us == 0 || rtt_us >= kMaxRttUs) return;

    auto& samples = client.rtt_samples_us;
    samples.push_back(rtt_us);
    if (samples.size() > kMaxSamples) samples.pop_front();

    uint64_t sum = 0, mn = rtt_us, mx = rtt_us;
    for (uint64_t s : samples) {
        sum += s;
        mn = std::min(mn, s);
        mx = std::max(mx, s);
    }

    printf("[UdpServer] RTT from %s = %.2f ms (avg %.2f ms, min %.2f ms, "
           "max %.2f ms, samples=%zu)\n",
           client.endpoint.address().to_string().c_str(),
           rtt_us / 1000.0, (double)sum / samples.size() / 1000.0,
           mn / 1000.0, mx / 1000.0, samples.size());
}