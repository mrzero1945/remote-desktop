#include "encoder.h"
#include "protocol.h"
#include <cstring>
#include <cstdio>

#ifdef HAVE_LIBYUV
#include <libyuv/convert_from_argb.h>
#endif
extern "C" {
#include <libavcodec/avcodec.h>
#include <libavutil/imgutils.h>
#include <libavutil/opt.h>
#include <libswscale/swscale.h>
}

Encoder::Encoder() {}

Encoder::~Encoder() {
    shutdown();
}

bool Encoder::init(int width, int height, int fps, int bitrate) {
    m_width = width;
    m_height = height;

    const AVCodec* codec = avcodec_find_encoder_by_name("libx264");
    if (!codec) {
        codec = avcodec_find_encoder(AV_CODEC_ID_H264);
    }
    if (!codec) {
        fprintf(stderr, "[Encoder] H.264 encoder not found\n");
        return false;
    }

    AVCodecContext* ctx = avcodec_alloc_context3(codec);
    if (!ctx) {
        fprintf(stderr, "[Encoder] Cannot allocate codec context\n");
        return false;
    }

    ctx->codec_id = AV_CODEC_ID_H264;
    ctx->codec_type = AVMEDIA_TYPE_VIDEO;
    ctx->pix_fmt = AV_PIX_FMT_YUV420P;
    ctx->width = width;
    ctx->height = height;
    ctx->bit_rate = bitrate;
    // Constrain per-frame bursts with a small VBV buffer. Without VBV a
    // complex frame can spike both encode time and packet size, adding tens
    // of milliseconds of sender/codec latency exactly when motion peaks.
    ctx->rc_max_rate = bitrate;
    ctx->rc_buffer_size = bitrate / 2;
    ctx->time_base = {1, fps};
    ctx->framerate = {fps, 1};
    ctx->gop_size = Protocol::KEYFRAME_INTERVAL;
    ctx->max_b_frames = 0;
    // One sliced encoder thread: no frame-threading latency and no thread
    // contention on a 1-vCPU VPS. With tune=zerolatency and no B-frames x264
    // emits every frame immediately.
    ctx->thread_count = 1;
    ctx->thread_type = FF_THREAD_SLICE;
    ctx->flags |= AV_CODEC_FLAG_LOW_DELAY;
    ctx->flags2 |= AV_CODEC_FLAG2_FAST;

    // Both libyuv::ARGBToI420 and swscale's default BGRA->YUV420P path
    // produce limited-range BT.601 (SMPTE 170M) YUV. Advertise that matrix in
    // the SPS VUI so hardware decoders convert with the matching matrix; the
    // software decoders (Android VideoDecoder, desktop-viewer) follow it too.
    ctx->color_primaries = AVCOL_PRI_BT709;
    ctx->color_trc = AVCOL_TRC_BT709;
    ctx->colorspace = AVCOL_SPC_SMPTE170M;
    ctx->color_range = AVCOL_RANGE_MPEG;

    av_opt_set(ctx->priv_data, "preset", "ultrafast", 0);
    av_opt_set(ctx->priv_data, "tune", "zerolatency", 0);
    av_opt_set(ctx->priv_data, "profile", "baseline", 0);
    // Repeat SPS/PPS on IDR frames only. scenecut=0 keeps x264 from inserting
    // unrequested I-frame bursts; keyframes are forced on demand by clients.
    av_opt_set(ctx->priv_data, "x264opts",
               "repeat-headers=1:scenecut=0:rc-lookahead=0:sync-lookahead=0:"
               "bframes=0", 0);
    // AV_PICTURE_TYPE_I frames emitted on keyframe requests must be real IDR
    // frames (in-band SPS/PPS + reference reset), not just plain I-frames.
    av_opt_set_int(ctx->priv_data, "forced-idr", 1, 0);

    if (avcodec_open2(ctx, codec, nullptr) < 0) {
        fprintf(stderr, "[Encoder] Cannot open codec\n");
        avcodec_free_context(&ctx);
        return false;
    }

    m_codec_ctx = ctx;

    AVPacket* pkt = av_packet_alloc();
    m_packet = pkt;

    AVFrame* frame = av_frame_alloc();
    frame->format = AV_PIX_FMT_YUV420P;
    frame->width = width;
    frame->height = height;
    av_frame_get_buffer(frame, 32);
    m_frame_rgb = frame;

#ifndef HAVE_LIBYUV
    SwsContext* sws = sws_getContext(
        width, height, AV_PIX_FMT_BGRA,
        width, height, AV_PIX_FMT_YUV420P,
        SWS_FAST_BILINEAR, nullptr, nullptr, nullptr);
    if (!sws) {
        fprintf(stderr, "[Encoder] sws_getContext failed\n");
        return false;
    }
    m_sws_ctx = sws;
#endif

    printf("[Encoder] Initialized: %dx%d @ %d fps, %d kbps (%s)\n",
           width, height, fps, bitrate / 1000,
#ifdef HAVE_LIBYUV
           "libyuv ARGBToI420"
#else
           "swscale"
#endif
    );
    return true;
}

void Encoder::shutdown() {
    if (m_codec_ctx) {
        AVCodecContext* ctx = (AVCodecContext*)m_codec_ctx;
        avcodec_free_context(&ctx);
        m_codec_ctx = nullptr;
    }
    if (m_packet) {
        av_packet_free((AVPacket**)&m_packet);
        m_packet = nullptr;
    }
    if (m_frame_rgb) {
        av_frame_free((AVFrame**)&m_frame_rgb);
        m_frame_rgb = nullptr;
    }
    if (m_sws_ctx) {
        sws_freeContext((SwsContext*)m_sws_ctx);
        m_sws_ctx = nullptr;
    }
}

bool Encoder::encode(const uint8_t* bgra_data, int width, int height,
                     int stride) {
    if (!m_codec_ctx) return false;

    AVCodecContext* ctx = (AVCodecContext*)m_codec_ctx;
    AVFrame* frame = (AVFrame*)m_frame_rgb;
    AVPacket* pkt = (AVPacket*)m_packet;

#ifdef HAVE_LIBYUV
    (void)width;
    (void)height;
    int conv = libyuv::ARGBToI420(
        bgra_data, stride,
        frame->data[0], frame->linesize[0],
        frame->data[1], frame->linesize[1],
        frame->data[2], frame->linesize[2],
        m_width, m_height);
    if (conv != 0) {
        // Extremely unlikely; keep the previous frame usable rather than
        // feeding garbage to the encoder.
        fprintf(stderr, "[Encoder] ARGBToI420 failed (%d)\n", conv);
    }
#else
    if (!m_sws_ctx) return false;
    SwsContext* sws = (SwsContext*)m_sws_ctx;
    const uint8_t* src_data[1] = { bgra_data };
    int src_linesize[1] = { stride };
    sws_scale(sws, src_data, src_linesize, 0, height,
              frame->data, frame->linesize);
    (void)width;
#endif

    bool is_keyframe = m_force_keyframe.exchange(false, std::memory_order_acq_rel);
    frame->pict_type = is_keyframe ? AV_PICTURE_TYPE_I : AV_PICTURE_TYPE_NONE;
    frame->pts = m_frame_counter++;

    int ret = avcodec_send_frame(ctx, frame);
    if (ret < 0) {
        fprintf(stderr, "[Encoder] Error sending frame\n");
        return false;
    }

    while (ret >= 0) {
        ret = avcodec_receive_packet(ctx, pkt);
        if (ret == AVERROR(EAGAIN)) break;
        if (ret == AVERROR_EOF) break;
        if (ret < 0) {
            fprintf(stderr, "[Encoder] Error receiving packet\n");
            return false;
        }

        EncodedFrame ef;
        ef.data.assign(pkt->data, pkt->data + pkt->size);
        ef.frame_id = m_frame_counter;
        ef.is_keyframe = (pkt->flags & AV_PKT_FLAG_KEY) != 0;

        if (m_frame_callback) {
            m_frame_callback(std::move(ef));
        }

        av_packet_unref(pkt);
    }

    return true;
}
