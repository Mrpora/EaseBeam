/*
 * EaseBeam external codec pack native bridge (M11).
 *
 * 输入：FIFO 中的 Matroska 分片（视频轨保持不变 + 单条待转码音轨，由主应用切片器生成）。
 * 输出：FIFO 中的 Matroska 流（视频 ES 原样直通 + 音频解码后重编码为 48k 立体声 AAC）。
 *
 * 这是 libVLC sout 的本方替代：只依赖 LGPL 构建的 FFmpeg 动态库（libavformat/libavcodec/
 * libavutil/libswresample），不启用 GPL/非自由组件。源码随仓库提供，解码包中的 .so 可被
 * 用户自行重新构建替换（LGPL 动态链接可替换）。
 */
#include <jni.h>
#include <android/log.h>
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdarg.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/audio_fifo.h>
#include <libavutil/channel_layout.h>
#include <libavutil/opt.h>
#include <libavutil/samplefmt.h>
#include <libswresample/swresample.h>

#define TAG "EaseBeamCodec"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)
#define MAX_AUDIO_OUT_SAMPLES (48000 * 4)
#define MAX_LOOPBACK_TOKEN_LEN 128

static atomic_uint g_session_gen = 0;
static atomic_uint g_stop_gen = 0;
static pthread_once_t g_ff_init_once = PTHREAD_ONCE_INIT;

static int64_t safe_sub_i64(int64_t a, int64_t b) {
    if (b > 0 && a < INT64_MIN + b) return INT64_MIN;
    if (b < 0 && a > INT64_MAX + b) return INT64_MAX;
    return a - b;
}

static int safe_add_i64(int64_t a, int64_t b, int64_t *out) {
    if ((b > 0 && a > INT64_MAX - b) || (b < 0 && a < INT64_MIN - b)) return 0;
    *out = a + b;
    return 1;
}

static int is_stopped(unsigned int my_gen) {
    unsigned int stop_gen = atomic_load_explicit(&g_stop_gen, memory_order_acquire);
    unsigned int cur_gen = atomic_load_explicit(&g_session_gen, memory_order_acquire);
    return (stop_gen >= my_gen) || (cur_gen != my_gen);
}

static int send_all_loopback(int fd, const uint8_t *buf, size_t size, unsigned int my_gen) {
    size_t done = 0;
    while (done < size) {
        if (is_stopped(my_gen)) return -1;
        struct pollfd pfd = { fd, POLLOUT, 0 };
        int pr = poll(&pfd, 1, 200);
        if (pr == 0) continue;
        if (pr < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        ssize_t n = send(fd, buf + done, size - done, MSG_NOSIGNAL);
        if (n < 0) {
            if (errno == EINTR || errno == EAGAIN) continue;
            return -1;
        }
        done += (size_t)n;
    }
    return 0;
}

static int send_loopback_token(int fd, const char *token, unsigned int my_gen) {
    size_t len = strlen(token);
    char line[MAX_LOOPBACK_TOKEN_LEN + 2];
    if (len == 0 || len > MAX_LOOPBACK_TOKEN_LEN) return -1;
    memcpy(line, token, len);
    line[len] = '\n';
    return send_all_loopback(fd, (const uint8_t *)line, len + 1, my_gen);
}

static void request_stop(void) {
    unsigned int target = atomic_load_explicit(&g_session_gen, memory_order_acquire);
    unsigned int prev = atomic_load_explicit(&g_stop_gen, memory_order_acquire);
    while (prev < target) {
        if (atomic_compare_exchange_weak_explicit(
                &g_stop_gen, &prev, target,
                memory_order_acq_rel, memory_order_acquire)) {
            break;
        }
    }
}

typedef struct FdIo {
    int fd;
    unsigned int gen;
} FdIo;

static int connect_loopback(int port, unsigned int my_gen) {
    if (port < 1 || port > 65535) {
        errno = EINVAL;
        return -1;
    }
    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_port = htons((uint16_t)port);
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    for (int i = 0; i < 100 && !is_stopped(my_gen); i++) {
        int fd = socket(AF_INET, SOCK_STREAM, 0);
        if (fd < 0) return -1;
        if (connect(fd, (struct sockaddr *)&addr, sizeof(addr)) == 0) return fd;
        int saved_errno = errno;
        close(fd);
        errno = saved_errno;
        usleep(50 * 1000);
    }
    return -1;
}

static int in_read_cb(void *opaque, uint8_t *buf, int size) {
    FdIo *io = (FdIo *)opaque;
    for (;;) {
        if (is_stopped(io->gen)) return AVERROR_EOF;
        struct pollfd pfd = { io->fd, POLLIN, 0 };
        int pr = poll(&pfd, 1, 200);
        if (pr == 0) continue;
        if (pr < 0) {
            if (errno == EINTR) continue;
            return AVERROR(errno);
        }
        ssize_t n = recv(io->fd, buf, size, 0);
        if (n < 0) {
            if (errno == EINTR || errno == EAGAIN) continue;
            if (is_stopped(io->gen)) return AVERROR_EOF;
            return AVERROR(errno);
        }
        if (n == 0) return AVERROR_EOF;
        return (int)n;
    }
}

static int out_write_cb(void *opaque, uint8_t *buf, int size) {
    FdIo *io = (FdIo *)opaque;
    int done = 0;
    while (done < size) {
        if (is_stopped(io->gen)) return AVERROR_EOF;
        struct pollfd pfd = { io->fd, POLLOUT, 0 };
        int pr = poll(&pfd, 1, 200);
        if (pr == 0) continue;
        if (pr < 0) {
            if (errno == EINTR) continue;
            return AVERROR(errno);
        }
        ssize_t n = send(io->fd, buf + done, size - done, MSG_NOSIGNAL);
        if (n < 0) {
            if (errno == EINTR || errno == EAGAIN) continue;
            return AVERROR(errno);
        }
        done += (int)n;
    }
    return size;
}

static void log_fferr(const char *what, int err) {
    char buf[256];
    av_strerror(err, buf, sizeof(buf));
    LOGE("%s failed: %d (%s)", what, err, buf);
}

static AVFrame *alloc_audio_frame(AVCodecContext *enc) {
    AVFrame *f = av_frame_alloc();
    if (!f) return NULL;
    f->format = enc->sample_fmt;
    f->sample_rate = enc->sample_rate;
    f->channel_layout = enc->channel_layout;
    f->nb_samples = enc->frame_size;
    if (av_frame_get_buffer(f, 0) < 0) {
        av_frame_free(&f);
        return NULL;
    }
    return f;
}

static int write_encoded_audio(AVFormatContext *ofmt, AVStream *out_audio,
                               AVCodecContext *enc, AVFrame *frame) {
    int ret = avcodec_send_frame(enc, frame);
    if (ret < 0) {
        log_fferr("avcodec_send_frame", ret);
        return ret;
    }
    AVPacket *pkt = av_packet_alloc();
    if (!pkt) return AVERROR(ENOMEM);
    for (;;) {
        ret = avcodec_receive_packet(enc, pkt);
        if (ret == AVERROR(EAGAIN) || ret == AVERROR_EOF) {
            av_packet_free(&pkt);
            return 0;
        }
        if (ret < 0) {
            log_fferr("avcodec_receive_packet(aac)", ret);
            av_packet_free(&pkt);
            return ret;
        }
        pkt->stream_index = out_audio->index;
        av_packet_rescale_ts(pkt, enc->time_base, out_audio->time_base);
        ret = av_interleaved_write_frame(ofmt, pkt);
        if (ret < 0) {
            log_fferr("av_interleaved_write_frame(audio)", ret);
            av_packet_free(&pkt);
            return ret;
        }
    }
}

static int drain_audio_decoder(AVCodecContext *dec, AVCodecContext *enc,
                               SwrContext **pswr, AVAudioFifo *fifo,
                               AVFrame *dec_frame, int64_t *next_pts,
                               AVFormatContext *ofmt, AVStream *out_audio,
                               int64_t ts_base_ms) {
    int ret;
    AVFrame *enc_frame = NULL;
    while ((ret = avcodec_receive_frame(dec, dec_frame)) >= 0) {
        if (!*pswr) {
            uint64_t in_layout = dec_frame->channel_layout
                ? dec_frame->channel_layout
                : av_get_default_channel_layout(dec_frame->channels);
            SwrContext *swr = swr_alloc_set_opts(NULL,
                AV_CH_LAYOUT_STEREO, AV_SAMPLE_FMT_FLTP, enc->sample_rate,
                (int64_t)in_layout, (enum AVSampleFormat)dec_frame->format, dec_frame->sample_rate,
                0, NULL);
            if (!swr || swr_init(swr) < 0) {
                LOGE("swr init failed (in_fmt=%d in_rate=%d in_ch=%d)",
                     dec_frame->format, dec_frame->sample_rate, dec_frame->channels);
                if (swr) swr_free(&swr);
                return AVERROR(EINVAL);
            }
            *pswr = swr;
        }
        if (*next_pts == AV_NOPTS_VALUE) {
            if (dec_frame->pts != AV_NOPTS_VALUE) {
                int64_t scaled = av_rescale_q(dec_frame->pts, dec->time_base, enc->time_base);
                int64_t base = av_rescale_q(ts_base_ms, (AVRational){ 1, 1000 }, enc->time_base);
                *next_pts = safe_sub_i64(scaled, base);
                if (*next_pts < 0) *next_pts = 0;
            } else {
                *next_pts = 0;
            }
        }
        int max_out = swr_get_out_samples(*pswr, dec_frame->nb_samples);
        if (max_out <= 0) continue;
        if (max_out > MAX_AUDIO_OUT_SAMPLES) {
            LOGE("swr_get_out_samples exceeded cap: %d", max_out);
            return AVERROR(EINVAL);
        }
        uint8_t **conv = NULL;
        int linesize = 0;
        ret = av_samples_alloc_array_and_samples(&conv, &linesize, 2, max_out,
                                                 AV_SAMPLE_FMT_FLTP, 0);
        if (ret < 0) return ret;
        int got = swr_convert(*pswr, conv, max_out,
                              (const uint8_t **)dec_frame->extended_data, dec_frame->nb_samples);
        if (got > 0) {
            ret = av_audio_fifo_write(fifo, (void **)conv, got);
            if (ret < got) {
                av_freep(&conv[0]);
                av_freep(&conv);
                return AVERROR(ENOMEM);
            }
        }
        av_freep(&conv[0]);
        av_freep(&conv);

        while (av_audio_fifo_size(fifo) >= enc->frame_size) {
            if (!enc_frame) {
                enc_frame = alloc_audio_frame(enc);
                if (!enc_frame) return AVERROR(ENOMEM);
            }
            ret = av_frame_make_writable(enc_frame);
            if (ret < 0) {
                av_frame_free(&enc_frame);
                return ret;
            }
            int n = av_audio_fifo_read(fifo, (void **)enc_frame->extended_data, enc->frame_size);
            if (n < enc->frame_size) break;
            enc_frame->pts = *next_pts;
            *next_pts += enc->frame_size;
            ret = write_encoded_audio(ofmt, out_audio, enc, enc_frame);
            if (ret < 0) {
                av_frame_free(&enc_frame);
                return ret;
            }
        }
    }
    if (enc_frame) av_frame_free(&enc_frame);
    if (ret != AVERROR(EAGAIN) && ret != AVERROR_EOF) return ret;
    return 0;
}

static int flush_audio_encoder(AVCodecContext *enc, AVFormatContext *ofmt, AVStream *out_audio) {
    int ret = write_encoded_audio(ofmt, out_audio, enc, NULL);
    if (ret < 0) return ret;
    return 0;
}

#define VIDEO_REORDER 8

static int emit_video_front(AVPacket **queue, int *count, AVFormatContext *ofmt) {
    AVPacket *front = queue[0];
    int64_t min_pts = front->pts;
    for (int i = 1; i < *count; i++) {
        int64_t p = queue[i]->pts;
        if (p != AV_NOPTS_VALUE && (min_pts == AV_NOPTS_VALUE || p < min_pts)) min_pts = p;
    }
    if (min_pts != AV_NOPTS_VALUE) {
        front->dts = min_pts;
        if (front->pts == AV_NOPTS_VALUE) front->pts = min_pts;
    }
    int ret = av_interleaved_write_frame(ofmt, front);
    av_packet_free(&front);
    for (int i = 1; i < *count; i++) queue[i - 1] = queue[i];
    (*count)--;
    queue[*count] = NULL;
    return ret;
}

static void ff_log_cb(void *avcl, int level, const char *fmt, va_list vl) {
    if (level > AV_LOG_WARNING) return;
    char line[512];
    vsnprintf(line, sizeof(line), fmt, vl);
    size_t n = strlen(line);
    while (n > 0 && (line[n - 1] == '\n' || line[n - 1] == '\r')) line[--n] = 0;
    if (n > 0) __android_log_print(level <= AV_LOG_ERROR ? ANDROID_LOG_ERROR : ANDROID_LOG_WARN,
                                   TAG, "ff: %s", line);
}

static void init_ff_globals(void) {
    signal(SIGPIPE, SIG_IGN);
    av_log_set_level(AV_LOG_WARNING);
    av_log_set_callback(ff_log_cb);
}

static int transcode_impl(int in_port, int out_port, const char *token, int allow_partial_streams) {
    unsigned int my_gen = atomic_fetch_add_explicit(&g_session_gen, 1, memory_order_acq_rel) + 1;
    pthread_once(&g_ff_init_once, init_ff_globals);

    int in_fd = connect_loopback(in_port, my_gen);
    if (in_fd < 0) {
        LOGE("connect input port %d failed errno=%d", in_port, errno);
        return -1;
    }
    if (token != NULL && send_loopback_token(in_fd, token, my_gen) != 0) {
        LOGE("send input token failed");
        close(in_fd);
        return -3;
    }
    int out_fd = connect_loopback(out_port, my_gen);
    if (out_fd < 0) {
        LOGE("connect output port %d failed errno=%d", out_port, errno);
        close(in_fd);
        return -2;
    }
    if (token != NULL && send_loopback_token(out_fd, token, my_gen) != 0) {
        LOGE("send output token failed");
        close(in_fd);
        close(out_fd);
        return -4;
    }

    int ret = 0;
    FdIo in_io = { in_fd, my_gen }, out_io = { out_fd, my_gen };
    uint8_t *in_buf = NULL, *out_buf = NULL;
    AVIOContext *in_avio = NULL, *out_avio = NULL;
    AVFormatContext *ifmt = NULL, *ofmt = NULL;
    AVCodecContext *dec = NULL, *enc = NULL;
    SwrContext *swr = NULL;
    AVAudioFifo *fifo = NULL;
    AVFrame *dec_frame = NULL;
    AVPacket *pkt = NULL;
    int in_video_idx = -1, in_audio_idx = -1, in_sub_idx = -1;
    int out_video_idx = -1, out_sub_idx = -1;
    int64_t next_audio_pts = AV_NOPTS_VALUE;
    int64_t ts_base_ms = 0;
    AVPacket *vqueue[VIDEO_REORDER + 1];
    int vqueue_n = 0;
    memset(vqueue, 0, sizeof(vqueue));

    in_buf = av_malloc(64 * 1024);
    out_buf = av_malloc(64 * 1024);
    if (!in_buf || !out_buf) { ret = AVERROR(ENOMEM); goto done; }

    in_avio = avio_alloc_context(in_buf, 64 * 1024, 0, &in_io, in_read_cb, NULL, NULL);
    if (!in_avio) { ret = AVERROR(ENOMEM); goto done; }
    in_avio->seekable = 0;
    in_buf = NULL;

    ifmt = avformat_alloc_context();
    if (!ifmt) { ret = AVERROR(ENOMEM); goto done; }
    ifmt->pb = in_avio;
    ifmt->flags |= AVFMT_FLAG_CUSTOM_IO;
    ret = avformat_open_input(&ifmt, "input", NULL, NULL);
    if (ret < 0) { log_fferr("avformat_open_input", ret); ifmt = NULL; goto done; }
    ret = avformat_find_stream_info(ifmt, NULL);
    if (ret < 0) { log_fferr("avformat_find_stream_info", ret); goto done; }

    if (ifmt->start_time != AV_NOPTS_VALUE) {
        ts_base_ms = av_rescale_q(ifmt->start_time, (AVRational){ 1, AV_TIME_BASE }, (AVRational){ 1, 1000 });
        if (ts_base_ms < 0 || ts_base_ms > 3600000LL * 24) ts_base_ms = 0;
    }
    LOGI("stream start_time=%lld us -> ts_base_ms=%lld",
         (long long)ifmt->start_time, (long long)ts_base_ms);

    in_video_idx = av_find_best_stream(ifmt, AVMEDIA_TYPE_VIDEO, -1, -1, NULL, 0);
    in_audio_idx = av_find_best_stream(ifmt, AVMEDIA_TYPE_AUDIO, -1, -1, NULL, 0);
    in_sub_idx = av_find_best_stream(ifmt, AVMEDIA_TYPE_SUBTITLE, -1, -1, NULL, 0);
    if (!allow_partial_streams && (in_video_idx < 0 || in_audio_idx < 0)) {
        LOGE("missing video/audio stream (v=%d a=%d)", in_video_idx, in_audio_idx);
        ret = AVERROR_STREAM_NOT_FOUND;
        goto done;
    }
    if (allow_partial_streams && in_video_idx < 0 && in_audio_idx < 0) {
        LOGE("no playable video or audio stream found");
        ret = AVERROR_STREAM_NOT_FOUND;
        goto done;
    }
    AVStream *in_video = (in_video_idx >= 0) ? ifmt->streams[in_video_idx] : NULL;
    AVStream *in_audio = (in_audio_idx >= 0) ? ifmt->streams[in_audio_idx] : NULL;
    LOGI("input video=%s %dx%d audio=%s ch=%d rate=%d sub=%s partial=%d",
         in_video ? avcodec_get_name(in_video->codecpar->codec_id) : "none",
         in_video ? in_video->codecpar->width : 0,
         in_video ? in_video->codecpar->height : 0,
         in_audio ? avcodec_get_name(in_audio->codecpar->codec_id) : "none",
         in_audio ? in_audio->codecpar->channels : 0,
         in_audio ? in_audio->codecpar->sample_rate : 0,
         in_sub_idx >= 0 ? avcodec_get_name(ifmt->streams[in_sub_idx]->codecpar->codec_id) : "none",
         allow_partial_streams);

    // ---- audio decoder / encoder (only when audio stream exists) ----
    if (in_audio != NULL) {
        const AVCodec *adec = avcodec_find_decoder(in_audio->codecpar->codec_id);
        if (!adec) {
            LOGE("no decoder for audio codec %d", (int)in_audio->codecpar->codec_id);
            ret = AVERROR_DECODER_NOT_FOUND;
            goto done;
        }
        dec = avcodec_alloc_context3(adec);
        if (!dec) { ret = AVERROR(ENOMEM); goto done; }
        ret = avcodec_parameters_to_context(dec, in_audio->codecpar);
        if (ret < 0) { log_fferr("avcodec_parameters_to_context", ret); goto done; }
        dec->pkt_timebase = in_audio->time_base;
        ret = avcodec_open2(dec, adec, NULL);
        if (ret < 0) { log_fferr("avcodec_open2(audio dec)", ret); goto done; }

        const AVCodec *aenc = avcodec_find_encoder(AV_CODEC_ID_AAC);
        if (!aenc) { LOGE("no aac encoder"); ret = AVERROR_ENCODER_NOT_FOUND; goto done; }
        enc = avcodec_alloc_context3(aenc);
        if (!enc) { ret = AVERROR(ENOMEM); goto done; }
        enc->sample_fmt = AV_SAMPLE_FMT_FLTP;
        enc->sample_rate = 48000;
        enc->channel_layout = AV_CH_LAYOUT_STEREO;
        enc->channels = 2;
        enc->bit_rate = 128000;
        enc->time_base = (AVRational){ 1, 48000 };
        ret = avcodec_open2(enc, aenc, NULL);
        if (ret < 0) { log_fferr("avcodec_open2(aac enc)", ret); goto done; }
    }

    // ---- output muxer ----
    out_avio = avio_alloc_context(out_buf, 64 * 1024, 1, &out_io, NULL, out_write_cb, NULL);
    if (!out_avio) { ret = AVERROR(ENOMEM); goto done; }
    out_avio->seekable = 0;
    out_buf = NULL;

    ret = avformat_alloc_output_context2(&ofmt, NULL, "matroska", NULL);
    if (ret < 0 || !ofmt) { log_fferr("avformat_alloc_output_context2", ret); ret = AVERROR_MUXER_NOT_FOUND; goto done; }
    ofmt->pb = out_avio;
    ofmt->flags |= AVFMT_FLAG_CUSTOM_IO;

    AVStream *on_video = NULL;
    if (in_video != NULL) {
        on_video = avformat_new_stream(ofmt, NULL);
        if (!on_video) { ret = AVERROR(ENOMEM); goto done; }
        out_video_idx = on_video->index;
        on_video->time_base = in_video->time_base;
        on_video->avg_frame_rate = in_video->avg_frame_rate;
        ret = avcodec_parameters_copy(on_video->codecpar, in_video->codecpar);
        if (ret < 0) { log_fferr("codecpar_copy(video)", ret); goto done; }
        on_video->codecpar->codec_tag = 0;
    }

    AVStream *on_audio = NULL;
    if (in_audio != NULL && enc != NULL) {
        on_audio = avformat_new_stream(ofmt, NULL);
        if (!on_audio) { ret = AVERROR(ENOMEM); goto done; }
        on_audio->time_base = (AVRational){ 1, 1000 };
        ret = avcodec_parameters_from_context(on_audio->codecpar, enc);
        if (ret < 0) { log_fferr("codecpar_from_context(aac)", ret); goto done; }
        on_audio->codecpar->codec_tag = 0;
    }

    // 内嵌字幕（PGS/SRT/ASS 等）原样透传：muxer 侧重建同 codec 字幕流，主循环复制包
    AVStream *on_sub = NULL;
    if (in_sub_idx >= 0) {
        AVStream *in_sub = ifmt->streams[in_sub_idx];
        on_sub = avformat_new_stream(ofmt, NULL);
        if (!on_sub) { ret = AVERROR(ENOMEM); goto done; }
        out_sub_idx = on_sub->index;
        on_sub->time_base = in_sub->time_base;
        ret = avcodec_parameters_copy(on_sub->codecpar, in_sub->codecpar);
        if (ret < 0) { log_fferr("codecpar_copy(subtitle)", ret); goto done; }
        on_sub->codecpar->codec_tag = 0;
    }

    // 输出时长：取自输入分片头 Info 的 Duration（整片时长），扣掉 ts_base_ms 得到本分片时长。
    // 下游 HiPlayer 在 Matroska Duration 缺失（<0）时不会渲染内嵌字幕轨（真机实测）。
    if (ifmt->duration != AV_NOPTS_VALUE && ifmt->duration > 0) {
        int64_t dur_us = safe_sub_i64(ifmt->duration, ts_base_ms * 1000LL);
        if (dur_us > 0) {
            ofmt->duration = dur_us;
            LOGI("output duration=%lld ms (input duration=%lld ms, ts_base_ms=%lld)",
                 (long long)(dur_us / 1000), (long long)(ifmt->duration / 1000), (long long)ts_base_ms);
        }
    }

    AVDictionary *mux_opts = NULL;
    av_dict_set(&mux_opts, "live", "1", 0);
    ret = avformat_write_header(ofmt, &mux_opts);
    av_dict_free(&mux_opts);
    if (ret < 0) { log_fferr("avformat_write_header", ret); goto done; }
    LOGI("header written, streaming");

    if (enc != NULL) {
        fifo = av_audio_fifo_alloc(AV_SAMPLE_FMT_FLTP, 2, enc->frame_size * 8);
        dec_frame = av_frame_alloc();
        if (!fifo || !dec_frame) { ret = AVERROR(ENOMEM); goto done; }
    }
    pkt = av_packet_alloc();
    if (!pkt) { ret = AVERROR(ENOMEM); goto done; }

    int64_t video_base = on_video ? av_rescale_q(ts_base_ms, (AVRational){ 1, 1000 }, on_video->time_base) : 0;
    int64_t sub_base = on_sub ? av_rescale_q(ts_base_ms, (AVRational){ 1, 1000 }, on_sub->time_base) : 0;

    // ---- main loop ----
    while (!is_stopped(my_gen)) {
        ret = av_read_frame(ifmt, pkt);
        if (ret < 0) {
            if (ret == AVERROR_EOF || is_stopped(my_gen)) { ret = 0; }
            else log_fferr("av_read_frame", ret);
            break;
        }
        if (on_video && pkt->stream_index == in_video_idx) {
            pkt->stream_index = out_video_idx;
            av_packet_rescale_ts(pkt, in_video->time_base, on_video->time_base);
            if (pkt->pts != AV_NOPTS_VALUE) pkt->pts = safe_sub_i64(pkt->pts, video_base);
            if (pkt->dts != AV_NOPTS_VALUE) pkt->dts = pkt->pts;
            AVPacket *vp = av_packet_alloc();
            if (!vp) { av_packet_unref(pkt); ret = AVERROR(ENOMEM); break; }
            av_packet_move_ref(vp, pkt);
            vqueue[vqueue_n++] = vp;
            if (vqueue_n == VIDEO_REORDER + 1) {
                ret = emit_video_front(vqueue, &vqueue_n, ofmt);
                if (ret < 0) { log_fferr("write video", ret); break; }
            }
        } else if (on_audio && dec && enc && pkt->stream_index == in_audio_idx) {
            ret = avcodec_send_packet(dec, pkt);
            av_packet_unref(pkt);
            if (ret < 0 && ret != AVERROR(EAGAIN)) { log_fferr("send_packet(audio)", ret); break; }
            ret = drain_audio_decoder(dec, enc, &swr, fifo, dec_frame, &next_audio_pts,
                                      ofmt, on_audio, ts_base_ms);
            if (ret < 0) break;
        } else if (in_sub_idx >= 0 && pkt->stream_index == in_sub_idx) {
            AVStream *in_sub = ifmt->streams[in_sub_idx];
            pkt->stream_index = out_sub_idx;
            if (pkt->pts != AV_NOPTS_VALUE || pkt->dts != AV_NOPTS_VALUE) {
                av_packet_rescale_ts(pkt, in_sub->time_base, on_sub->time_base);
                if (pkt->pts != AV_NOPTS_VALUE) pkt->pts = safe_sub_i64(pkt->pts, sub_base);
                if (pkt->dts != AV_NOPTS_VALUE) pkt->dts = safe_sub_i64(pkt->dts, sub_base);
                else pkt->dts = pkt->pts;
                if (pkt->pts == AV_NOPTS_VALUE) pkt->pts = pkt->dts;
                if (pkt->pts < 0) {
                    int64_t sub_end = 0;
                    if (pkt->duration > 0 && safe_add_i64(pkt->pts, pkt->duration, &sub_end) && sub_end > 0) {
                        pkt->duration = sub_end;
                        pkt->pts = 0;
                        pkt->dts = 0;
                    } else {
                        av_packet_unref(pkt);
                        continue;
                    }
                } else if (pkt->dts < 0) {
                    pkt->dts = 0;
                }
            }
            ret = av_interleaved_write_frame(ofmt, pkt);
            av_packet_unref(pkt);
            if (ret < 0) { log_fferr("write subtitle", ret); break; }
        } else {
            av_packet_unref(pkt);
        }
    }

    if (ret == 0 && !is_stopped(my_gen)) {
        while (vqueue_n > 0) {
            ret = emit_video_front(vqueue, &vqueue_n, ofmt);
            if (ret < 0) { log_fferr("write video(flush)", ret); break; }
        }
    }
    if (ret == 0 && dec && enc && on_audio && !is_stopped(my_gen)) {
        // flush decoder
        avcodec_send_packet(dec, NULL);
        ret = drain_audio_decoder(dec, enc, &swr, fifo, dec_frame, &next_audio_pts,
                                  ofmt, on_audio, ts_base_ms);
    }
    if (ret == 0 && enc && on_audio && !is_stopped(my_gen)) {
        ret = flush_audio_encoder(enc, ofmt, on_audio);
    }
    if (ret == 0 && !is_stopped(my_gen)) {
        ret = av_write_trailer(ofmt);
        if (ret < 0) log_fferr("av_write_trailer", ret);
    }
    LOGI("bridge finished ret=%d stop=%d gen=%u", ret, is_stopped(my_gen), my_gen);

done:
    for (int i = 0; i < vqueue_n; i++) av_packet_free(&vqueue[i]);
    if (dec) avcodec_free_context(&dec);
    if (enc) avcodec_free_context(&enc);
    if (swr) swr_free(&swr);
    if (fifo) av_audio_fifo_free(fifo);
    if (dec_frame) av_frame_free(&dec_frame);
    if (pkt) av_packet_free(&pkt);
    if (ofmt) avformat_free_context(ofmt);
    if (ifmt) avformat_close_input(&ifmt);
    if (in_avio) { av_freep(&in_avio->buffer); avio_context_free(&in_avio); }
    if (out_avio) { av_freep(&out_avio->buffer); avio_context_free(&out_avio); }
    if (in_buf) av_free(in_buf);
    if (out_buf) av_free(out_buf);
    if (in_fd >= 0) close(in_fd);
    if (out_fd >= 0) close(out_fd);
    return ret;
}

JNIEXPORT jstring JNICALL
Java_io_easebeam_codec_Bridge_version(JNIEnv *env, jclass clazz) {
    (void)clazz;
    return (*env)->NewStringUTF(env, "easebeam-codec-bridge/1 ffmpeg-4.4.5-lgpl");
}

JNIEXPORT jint JNICALL
Java_io_easebeam_codec_Bridge_transcode(JNIEnv *env, jclass clazz,
                                        jint in_port, jint out_port) {
    (void)env;
    (void)clazz;
    return transcode_impl(in_port, out_port, NULL, 0);
}

static int validate_and_copy_token(JNIEnv *env, jstring jtoken, char *token_buf) {
    if (jtoken == NULL) return 0;
    const char *raw = (*env)->GetStringUTFChars(env, jtoken, NULL);
    if (raw == NULL) return 0;
    size_t len = strlen(raw);
    int valid = (len > 0 && len <= MAX_LOOPBACK_TOKEN_LEN);
    for (size_t i = 0; valid && i < len; i++) {
        unsigned char ch = (unsigned char)raw[i];
        if (ch <= 0x20 || ch >= 0x7f || ch == '\r' || ch == '\n') {
            valid = 0;
        }
    }
    if (valid) {
        memcpy(token_buf, raw, len);
        token_buf[len] = '\0';
    }
    (*env)->ReleaseStringUTFChars(env, jtoken, raw);
    return valid;
}

JNIEXPORT jint JNICALL
Java_io_easebeam_codec_Bridge_transcodeWithToken(JNIEnv *env, jclass clazz,
                                                 jint in_port, jint out_port,
                                                 jstring jtoken) {
    (void)clazz;
    char token_buf[MAX_LOOPBACK_TOKEN_LEN + 1];
    if (!validate_and_copy_token(env, jtoken, token_buf)) return -5;
    return transcode_impl(in_port, out_port, token_buf, 0);
}

JNIEXPORT jint JNICALL
Java_io_easebeam_codec_Bridge_remuxToMkv(JNIEnv *env, jclass clazz,
                                         jint in_port, jint out_port,
                                         jstring jtoken) {
    (void)clazz;
    char token_buf[MAX_LOOPBACK_TOKEN_LEN + 1];
    if (!validate_and_copy_token(env, jtoken, token_buf)) return -5;
    return transcode_impl(in_port, out_port, token_buf, 1);
}

JNIEXPORT void JNICALL
Java_io_easebeam_codec_Bridge_stop(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    request_stop();
}

/* ---------------- Audio-only PCM decoder bridge (for ExoPlayer live & VOD) ---------------- */

typedef struct AudioDecCtx {
    AVCodecContext *dec;
    AVPacket *pkt;
    AVFrame *frame;
    SwrContext *swr;
    int in_fmt;
    int in_rate;
    uint64_t in_layout;
    int out_rate;
} AudioDecCtx;

static enum AVCodecID resolve_audio_codec_id(const char *name) {
    if (name == NULL) return AV_CODEC_ID_NONE;
    if (strcmp(name, "ac3") == 0) return AV_CODEC_ID_AC3;
    if (strcmp(name, "eac3") == 0) return AV_CODEC_ID_EAC3;
    if (strcmp(name, "dts") == 0 || strcmp(name, "dca") == 0) return AV_CODEC_ID_DTS;
    if (strcmp(name, "truehd") == 0) return AV_CODEC_ID_TRUEHD;
    if (strcmp(name, "mlp") == 0) return AV_CODEC_ID_MLP;
    if (strcmp(name, "opus") == 0) return AV_CODEC_ID_OPUS;
    if (strcmp(name, "flac") == 0) return AV_CODEC_ID_FLAC;
    if (strcmp(name, "mp2") == 0) return AV_CODEC_ID_MP2;
    if (strcmp(name, "alac") == 0) return AV_CODEC_ID_ALAC;
    if (strcmp(name, "vorbis") == 0) return AV_CODEC_ID_VORBIS;
    if (strcmp(name, "aac") == 0) return AV_CODEC_ID_AAC;
    if (strcmp(name, "mp1") == 0) return AV_CODEC_ID_MP1;
    if (strcmp(name, "mp3") == 0) return AV_CODEC_ID_MP3;
    if (strcmp(name, "wmav1") == 0) return AV_CODEC_ID_WMAV1;
    if (strcmp(name, "wmav2") == 0 || strcmp(name, "wma") == 0) return AV_CODEC_ID_WMAV2;
    if (strcmp(name, "wmapro") == 0) return AV_CODEC_ID_WMAPRO;
    if (strcmp(name, "wmalossless") == 0) return AV_CODEC_ID_WMALOSSLESS;
    if (strcmp(name, "ape") == 0) return AV_CODEC_ID_APE;
    if (strcmp(name, "wavpack") == 0) return AV_CODEC_ID_WAVPACK;
    if (strcmp(name, "tta") == 0) return AV_CODEC_ID_TTA;
    if (strcmp(name, "amrnb") == 0) return AV_CODEC_ID_AMR_NB;
    if (strcmp(name, "amrwb") == 0) return AV_CODEC_ID_AMR_WB;
    return AV_CODEC_ID_NONE;
}

static void free_audio_dec_ctx(AudioDecCtx *ctx) {
    if (!ctx) return;
    if (ctx->swr) swr_free(&ctx->swr);
    if (ctx->frame) av_frame_free(&ctx->frame);
    if (ctx->pkt) av_packet_free(&ctx->pkt);
    if (ctx->dec) avcodec_free_context(&ctx->dec);
    free(ctx);
}

static int ensure_audio_swr(AudioDecCtx *ctx, const AVFrame *frame) {
    int fmt = frame->format;
    int rate = frame->sample_rate > 0 ? frame->sample_rate : ctx->out_rate;
    uint64_t layout = frame->channel_layout;
    if (layout == 0) {
        layout = (uint64_t)av_get_default_channel_layout(frame->channels > 0 ? frame->channels : 2);
    }
    if (ctx->swr && ctx->in_fmt == fmt && ctx->in_rate == rate && ctx->in_layout == layout) {
        return 0;
    }
    if (ctx->swr) swr_free(&ctx->swr);
    ctx->swr = swr_alloc_set_opts(
        NULL,
        AV_CH_LAYOUT_STEREO,
        AV_SAMPLE_FMT_S16,
        ctx->out_rate,
        (int64_t)layout,
        (enum AVSampleFormat)fmt,
        rate,
        0,
        NULL
    );
    if (!ctx->swr) return AVERROR(ENOMEM);
    int ret = swr_init(ctx->swr);
    if (ret < 0) {
        swr_free(&ctx->swr);
        return ret;
    }
    ctx->in_fmt = fmt;
    ctx->in_rate = rate;
    ctx->in_layout = layout;
    return 0;
}

JNIEXPORT jlong JNICALL
Java_io_easebeam_codec_Bridge_audioOpen(JNIEnv *env, jclass clazz,
                                        jstring jcodec, jint sample_rate,
                                        jint channels, jbyteArray jextra) {
    (void)clazz;
    pthread_once(&g_ff_init_once, init_ff_globals);
    if (!jcodec) return 0;
    if (sample_rate < 0 || sample_rate > 384000) return 0;
    if (channels < 0 || channels > 16) return 0;

    const char *codec_name = (*env)->GetStringUTFChars(env, jcodec, NULL);
    if (!codec_name) return 0;
    enum AVCodecID cid = resolve_audio_codec_id(codec_name);
    (*env)->ReleaseStringUTFChars(env, jcodec, codec_name);
    if (cid == AV_CODEC_ID_NONE) return 0;

    const AVCodec *codec = avcodec_find_decoder(cid);
    if (!codec) return 0;

    AudioDecCtx *ctx = (AudioDecCtx *)calloc(1, sizeof(AudioDecCtx));
    if (!ctx) return 0;
    ctx->in_fmt = -1;
    ctx->out_rate = (sample_rate >= 8000 && sample_rate <= 192000) ? sample_rate : 48000;

    ctx->dec = avcodec_alloc_context3(codec);
    ctx->pkt = av_packet_alloc();
    ctx->frame = av_frame_alloc();
    if (!ctx->dec || !ctx->pkt || !ctx->frame) {
        free_audio_dec_ctx(ctx);
        return 0;
    }
    if (sample_rate > 0) ctx->dec->sample_rate = sample_rate;
    if (channels > 0) {
        ctx->dec->channels = channels;
        ctx->dec->channel_layout = (uint64_t)av_get_default_channel_layout(channels);
    }
    ctx->dec->request_sample_fmt = AV_SAMPLE_FMT_S16;

    if (jextra != NULL) {
        jsize extra_len = (*env)->GetArrayLength(env, jextra);
        if (extra_len > 0 && extra_len <= (1024 * 1024)) {
            ctx->dec->extradata = (uint8_t *)av_mallocz((size_t)extra_len + AV_INPUT_BUFFER_PADDING_SIZE);
            if (!ctx->dec->extradata) {
                free_audio_dec_ctx(ctx);
                return 0;
            }
            (*env)->GetByteArrayRegion(env, jextra, 0, extra_len, (jbyte *)ctx->dec->extradata);
            ctx->dec->extradata_size = (int)extra_len;
        }
    }

    int ret = avcodec_open2(ctx->dec, codec, NULL);
    if (ret < 0) {
        LOGE("audioOpen failed codec=%d ret=%d", (int)cid, ret);
        free_audio_dec_ctx(ctx);
        return 0;
    }
    return (jlong)(uintptr_t)ctx;
}

JNIEXPORT jbyteArray JNICALL
Java_io_easebeam_codec_Bridge_audioDecode(JNIEnv *env, jclass clazz,
                                          jlong handle, jbyteArray jdata,
                                          jint offset, jint length) {
    (void)clazz;
    AudioDecCtx *ctx = (AudioDecCtx *)(uintptr_t)handle;
    if (!ctx || !ctx->dec || !jdata) return NULL;
    if (offset < 0 || length < 0) return NULL;
    jsize arr_len = (*env)->GetArrayLength(env, jdata);
    if (offset > arr_len || length > arr_len - offset) return NULL;
    if (length == 0) {
        return (*env)->NewByteArray(env, 0);
    }

    av_packet_unref(ctx->pkt);
    if (av_new_packet(ctx->pkt, length) < 0) return NULL;
    (*env)->GetByteArrayRegion(env, jdata, offset, length, (jbyte *)ctx->pkt->data);

    int ret = avcodec_send_packet(ctx->dec, ctx->pkt);
    av_packet_unref(ctx->pkt);
    if (ret < 0 && ret != AVERROR(EAGAIN)) {
        return (*env)->NewByteArray(env, 0);
    }

    const size_t max_bytes = (size_t)MAX_AUDIO_OUT_SAMPLES * 4; /* stereo s16 */
    uint8_t *pcm_buf = NULL;
    size_t pcm_len = 0;
    size_t pcm_cap = 0;

    while (1) {
        av_frame_unref(ctx->frame);
        ret = avcodec_receive_frame(ctx->dec, ctx->frame);
        if (ret == AVERROR(EAGAIN) || ret == AVERROR_EOF) break;
        if (ret < 0) {
            free(pcm_buf);
            return (*env)->NewByteArray(env, 0);
        }
        if (ensure_audio_swr(ctx, ctx->frame) < 0) {
            free(pcm_buf);
            return NULL;
        }
        int out_samples = av_rescale_rnd(
            swr_get_delay(ctx->swr, ctx->in_rate) + ctx->frame->nb_samples,
            ctx->out_rate,
            ctx->in_rate,
            AV_ROUND_UP
        );
        if (out_samples <= 0) continue;
        if (out_samples > MAX_AUDIO_OUT_SAMPLES) out_samples = MAX_AUDIO_OUT_SAMPLES;
        size_t need = (size_t)out_samples * 4;
        if (pcm_len > max_bytes || need > max_bytes - pcm_len) break;
        if (pcm_len + need > pcm_cap) {
            size_t new_cap = pcm_cap == 0 ? (need > 16384 ? need : 16384) : pcm_cap * 2;
            while (new_cap < pcm_len + need) new_cap *= 2;
            if (new_cap > max_bytes) new_cap = max_bytes;
            uint8_t *tmp = (uint8_t *)realloc(pcm_buf, new_cap);
            if (!tmp) {
                free(pcm_buf);
                return NULL;
            }
            pcm_buf = tmp;
            pcm_cap = new_cap;
        }
        uint8_t *out_ptrs[1] = { pcm_buf + pcm_len };
        int converted = swr_convert(
            ctx->swr,
            out_ptrs,
            out_samples,
            (const uint8_t **)ctx->frame->extended_data,
            ctx->frame->nb_samples
        );
        if (converted > 0) {
            pcm_len += (size_t)converted * 4;
        }
    }

    jbyteArray out = (*env)->NewByteArray(env, (jsize)pcm_len);
    if (out && pcm_len > 0) {
        (*env)->SetByteArrayRegion(env, out, 0, (jsize)pcm_len, (const jbyte *)pcm_buf);
    }
    free(pcm_buf);
    return out;
}

JNIEXPORT void JNICALL
Java_io_easebeam_codec_Bridge_audioFlush(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    AudioDecCtx *ctx = (AudioDecCtx *)(uintptr_t)handle;
    if (!ctx || !ctx->dec) return;
    avcodec_flush_buffers(ctx->dec);
    if (ctx->swr) {
        swr_free(&ctx->swr);
        ctx->in_fmt = -1;
    }
}

JNIEXPORT jint JNICALL
Java_io_easebeam_codec_Bridge_audioGetSampleRate(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    AudioDecCtx *ctx = (AudioDecCtx *)(uintptr_t)handle;
    return ctx ? ctx->out_rate : 0;
}

JNIEXPORT jint JNICALL
Java_io_easebeam_codec_Bridge_audioGetChannels(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    AudioDecCtx *ctx = (AudioDecCtx *)(uintptr_t)handle;
    return ctx ? 2 : 0;
}

JNIEXPORT void JNICALL
Java_io_easebeam_codec_Bridge_audioClose(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env;
    (void)clazz;
    free_audio_dec_ctx((AudioDecCtx *)(uintptr_t)handle);
}
