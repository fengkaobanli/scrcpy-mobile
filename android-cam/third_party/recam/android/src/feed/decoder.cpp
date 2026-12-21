#include "decoder.hpp"
#include "h264.hpp"
#include "flv.hpp"

#include <media/NdkMediaCodec.h>
#include <media/NdkMediaExtractor.h>
#include <media/NdkMediaFormat.h>

#include <algorithm>
#include <dlfcn.h>
#include <errno.h>
#include <time.h>
#include <vector>
#include <cstdlib>
#include <fcntl.h>
#include <poll.h>
#include <string.h>
#include <unistd.h>

#include <KittyUtils.hpp>

namespace recam {

namespace {

constexpr int32_t kColorYuv420Planar           = 19;
constexpr int32_t kColorYuv420PackedPlanar     = 20;
constexpr int32_t kColorYuv420SemiPlanar       = 21;
constexpr int32_t kColorYuv420PackedSemiPlanar = 39;

// libbinder_ndk exports these, but the NDK sysroot has no header for them.
void start_binder_threadpool_once()
{
    static bool done = false;
    if (done) return;
    done = true;

    void* lib = dlopen("libbinder_ndk.so", RTLD_NOW);
    if (!lib) {
        KITTY_LOGE("decoder: libbinder_ndk.so is not loadable; MediaCodec will stall.");
        return;
    }
    auto setMax = reinterpret_cast<bool (*)(uint32_t)>(
        dlsym(lib, "ABinderProcess_setThreadPoolMaxThreadCount"));
    auto start = reinterpret_cast<void (*)()>(dlsym(lib, "ABinderProcess_startThreadPool"));
    if (!start) {
        KITTY_LOGE("decoder: ABinderProcess_startThreadPool missing; MediaCodec will stall.");
        return;
    }
    if (setMax) setMax(4);
    start();
}

// A stalled decoder must not turn a socket into an unbounded allocation.
// Raised to 24 MiB to accommodate 16 MiB single-frame payloads (e.g. 1080p RAW NV12 / All-Intra H.264).
const size_t kMaxBacklog = 24u * 1024 * 1024;

uint64_t mono_ns()
{
    struct timespec ts {};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<uint64_t>(ts.tv_sec) * 1000000000ull + static_cast<uint64_t>(ts.tv_nsec);
}

}  // namespace

struct VideoDecoder::Impl {
    int              fd       = -1;
    AMediaExtractor* ex       = nullptr;
    AMediaCodec*     codec    = nullptr;
    bool             inputEos = false;

    std::vector<uint8_t> frame;
    bool                 frameReady = false;
    bool                 formatSeen = false;
    bool                 formatReady = false;
    int32_t              outStride = 0, outSliceHeight = 0;
    int32_t              outColor = 0;
    int32_t              cropLeft = 0, cropTop = 0, cropRight = 0, cropBottom = 0;
    bool                 warnedOutput = false;
    bool                 warnedLayout = false;

    // Stream mode. sock >= 0 means input arrives over the wire, not from `ex`.
    int                  sock  = -1;
    bool                 ended = false;
    bool                 readClosed = false;
    uint64_t             eofNs = 0;
    int                  transport = 0; // 0 undecided, 1 Annex-B, 2 FLV/AVC, 3 SCAM v1
    bool                 flvHeader = false;
    unsigned             nalLengthBytes = 0;
    std::vector<uint8_t> buf;              // undecoded wire bytes
    size_t               bufHead = 0;      // logical read offset in buf (avoids per-packet memmove)
    std::vector<uint8_t> vps, sps, pps;    // HEVC VPS + H.264/HEVC SPS & PPS
    bool                 started = false;  // codec configured and running
    uint32_t             codecType = 0;    // 0=none, 1=H.264, 4=H.265
    int32_t              pendingWidth = 0; // width from SCAM header for HEVC configure
    int32_t              pendingHeight = 0;// height from SCAM header for HEVC configure
    bool                 waitingForIdr = false;
    uint32_t             streamCodec = 0;  // 0=none, 1=H.264, 2=JPEG, 3=RAW_NV12, 4=H.265
    bool                 sawJpeg = false;
    bool                 warnedJpeg = false;
    bool                 warnedRawSize = false;
    uint32_t             senderRotQuarters = 0;
    bool                 senderMirror = false;
    uint64_t             lastActivityNs = 0;
    int64_t              ptsUs   = 0;
    std::vector<uint8_t> au;               // slices of the picture being assembled
    std::vector<uint8_t> pktAu;            // reusable scratch buffer for SCAM H.264 packet assembly
    uint64_t qIn = 0, qOut = 0, qImg = 0, lastStatNs = 0;
    uint64_t wireBytesWindow = 0;
    uint64_t bitrateWindowStartNs = 0;
    uint32_t bitrateKbps = 0;
    bool     warnedFit = false;
    bool     warnedBacklog = false;

    size_t buf_size() const { return buf.size() - bufHead; }
    const uint8_t* buf_data() const { return buf.data() + bufHead; }
    void buf_consume(size_t n)
    {
        bufHead += n;
        if (bufHead >= buf.size()) {
            buf.clear();
            bufHead = 0;
        } else if ((bufHead >= 1024u * 1024u && bufHead * 2 >= buf.size()) ||
                   (bufHead >= 256u * 1024u && buf.size() > 8u * 1024u * 1024u)) {
            const size_t rem = buf.size() - bufHead;
            memmove(buf.data(), buf.data() + bufHead, rem);
            buf.resize(rem);
            bufHead = 0;
        }
    }
};

VideoDecoder::~VideoDecoder() { close(); }

bool VideoDecoder::open(const char* path)
{
    close();

    // Without a binder threadpool the Codec2 callback never lands and input stalls.
    start_binder_threadpool_once();

    Impl* d = new Impl();
    mImpl = d;

    d->fd = ::open(path, O_RDONLY | O_CLOEXEC);
    if (d->fd < 0) {
        KITTY_LOGE("decoder: cannot open %s", path);
        close();
        return false;
    }
    const off_t len = lseek(d->fd, 0, SEEK_END);
    lseek(d->fd, 0, SEEK_SET);

    d->ex = AMediaExtractor_new();
    if (AMediaExtractor_setDataSourceFd(d->ex, d->fd, 0, len) != AMEDIA_OK) {
        KITTY_LOGE("decoder: %s is not a container MediaExtractor can read", path);
        close();
        return false;
    }

    int           track = -1;
    AMediaFormat* fmt   = nullptr;
    const char*   mime  = nullptr;
    const size_t  n     = AMediaExtractor_getTrackCount(d->ex);
    for (size_t i = 0; i < n; i++) {
        AMediaFormat* f = AMediaExtractor_getTrackFormat(d->ex, i);
        const char* m = nullptr;
        AMediaFormat_getString(f, AMEDIAFORMAT_KEY_MIME, &m);
        if (m && strncmp(m, "video/", 6) == 0 && track < 0) {
            track = static_cast<int>(i);
            mime  = m;
            fmt   = f;
            continue;
        }
        AMediaFormat_delete(f);
    }
    if (track < 0) {
        KITTY_LOGE("decoder: %s has no video track", path);
        close();
        return false;
    }

    AMediaFormat_getInt32(fmt, AMEDIAFORMAT_KEY_WIDTH,  &mWidth);
    AMediaFormat_getInt32(fmt, AMEDIAFORMAT_KEY_HEIGHT, &mHeight);
    int32_t fps = 0;
    if (AMediaFormat_getInt32(fmt, AMEDIAFORMAT_KEY_FRAME_RATE, &fps) && fps > 0)
        mIntervalUs = 1000000 / fps;

    if (mWidth < 2 || mHeight < 2) {
        KITTY_LOGE("decoder: implausible track size %dx%d", mWidth, mHeight);
        AMediaFormat_delete(fmt);
        close();
        return false;
    }

    AMediaExtractor_selectTrack(d->ex, track);

    d->codec = AMediaCodec_createDecoderByType(mime);
    if (!d->codec) {
        KITTY_LOGE("decoder: no decoder for %s", mime);
        AMediaFormat_delete(fmt);
        close();
        return false;
    }
    if (AMediaCodec_configure(d->codec, fmt, nullptr, nullptr, 0) != AMEDIA_OK ||
        AMediaCodec_start(d->codec) != AMEDIA_OK) {
        KITTY_LOGE("decoder: configure/start failed for %s", mime);
        AMediaFormat_delete(fmt);
        close();
        return false;
    }
    KITTY_LOGI("decoder: %s, %s %dx%d, %lld us/frame", path, mime, mWidth, mHeight,
               static_cast<long long>(mIntervalUs));
    AMediaFormat_delete(fmt); // mime points into this format
    return true;
}

void VideoDecoder::close()
{
    if (!mImpl) return;
    release();
    Impl* d = mImpl;
    mImpl = nullptr;

    if (d->codec) {
        AMediaCodec_stop(d->codec);
        AMediaCodec_delete(d->codec);
    }
    if (d->ex) AMediaExtractor_delete(d->ex);
    if (d->fd >= 0)   ::close(d->fd);
    if (d->sock >= 0) ::close(d->sock);
    delete d;

    mWidth = mHeight = 0;
}

bool VideoDecoder::open_stream(int fd)
{
    close();
    start_binder_threadpool_once();

    Impl* d = new Impl();
    mImpl = d;
    d->sock = fd;

    // Non-blocking: the feeder drains whatever has arrived and moves on.
    const int fl = fcntl(fd, F_GETFL, 0);
    fcntl(fd, F_SETFL, (fl < 0 ? 0 : fl) | O_NONBLOCK);

    mIntervalUs = 33333;   // no VUI in most streams; the sender paces anyway
    const uint64_t now = mono_ns();
    d->lastActivityNs = now;
    d->bitrateWindowStartNs = now;
    d->lastStatNs = now;
    d->buf.reserve(2u * 1024 * 1024);
    KITTY_LOGI("decoder: reading SCAM v1 (H.264 / H.265 / RAW NV12 / JPEG), Annex-B, or FLV");
    return true;
}

bool VideoDecoder::stream_ended() const
{
    return mImpl && mImpl->sock >= 0 && mImpl->ended;
}

uint32_t VideoDecoder::stream_codec() const
{
    return mImpl ? mImpl->streamCodec : 0u;
}

bool VideoDecoder::saw_jpeg() const
{
    return mImpl && mImpl->sawJpeg;
}

uint64_t VideoDecoder::last_activity_ns() const
{
    return mImpl ? mImpl->lastActivityNs : 0ull;
}

uint32_t VideoDecoder::bitrate_kbps() const
{
    return mImpl ? mImpl->bitrateKbps : 0u;
}

void VideoDecoder::stop_media_codec()
{
    Impl* d = mImpl;
    if (!d) return;
    if (d->codec) {
        AMediaCodec_stop(d->codec);
        AMediaCodec_delete(d->codec);
        d->codec = nullptr;
    }
    d->started = false;
    d->inputEos = false;
    d->au.clear();
}

void VideoDecoder::reset_stream_codec()
{
    Impl* d = mImpl;
    if (!d) return;
    stop_media_codec();
    d->frameReady = false;
    d->formatSeen = false;
    d->formatReady = false;
    d->waitingForIdr = true;
}

// The SPS carries the geometry, so the codec can only start once one has arrived.
bool VideoDecoder::start_codec_from_csd()
{
    Impl* d = mImpl;
    if (d->sps.empty() || d->pps.empty()) return false;

    const h264::SpsInfo info = h264::parse_sps(d->sps.data(), d->sps.size());
    if (!info.ok) {
        KITTY_LOGE("decoder: the stream's SPS did not parse; dropping the connection");
        d->ended = true;
        return false;
    }
    mWidth  = info.width;
    mHeight = info.height;

    // csd-0 and csd-1 must carry their start codes; MediaCodec expects Annex-B.
    static const uint8_t kStart[4] = { 0, 0, 0, 1 };
    std::vector<uint8_t> csd0(kStart, kStart + 4), csd1(kStart, kStart + 4);
    csd0.insert(csd0.end(), d->sps.begin(), d->sps.end());
    csd1.insert(csd1.end(), d->pps.begin(), d->pps.end());

    auto configure_codec = [&](bool lowLatency) -> bool {
        AMediaFormat* fmt = AMediaFormat_new();
        AMediaFormat_setString(fmt, AMEDIAFORMAT_KEY_MIME, "video/avc");
        AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_WIDTH,  mWidth);
        AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_HEIGHT, mHeight);
        // Ensure input buffers can hold high-bitrate 1080p All-Intra IDR frames without dropping.
        const int32_t maxInput = std::max<int32_t>(mWidth * mHeight * 3 / 2, 4 * 1024 * 1024);
        AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_MAX_INPUT_SIZE, maxInput);
        AMediaFormat_setBuffer(fmt, "csd-0", csd0.data(), csd0.size());
        AMediaFormat_setBuffer(fmt, "csd-1", csd1.data(), csd1.size());
        if (lowLatency) {
            // Avoid Codec2 default 4~8 frame buffering on Snapdragon 8 Elite.
            AMediaFormat_setInt32(fmt, "low-latency", 1);
            AMediaFormat_setInt32(fmt, "priority", 0);
            AMediaFormat_setInt32(fmt, "operating-rate", 120);
        }

        AMediaCodec* mc = AMediaCodec_createDecoderByType("video/avc");
        const bool ok = mc &&
            AMediaCodec_configure(mc, fmt, nullptr, nullptr, 0) == AMEDIA_OK &&
            AMediaCodec_start(mc) == AMEDIA_OK;
        AMediaFormat_delete(fmt);
        if (ok) {
            d->codec = mc;
            return true;
        }
        if (mc) {
            AMediaCodec_delete(mc);
        }
        return false;
    };

    bool lowLatencyUsed = configure_codec(true);
    if (!lowLatencyUsed) {
        KITTY_LOGW("decoder: low-latency MediaCodec configure failed for %dx%d; falling back to standard config",
                   mWidth, mHeight);
        if (!configure_codec(false)) {
            KITTY_LOGE("decoder: could not start a decoder for the stream");
            d->ended = true;
            return false;
        }
    }

    d->started = true;
    d->codecType = 1;
    KITTY_LOGI("decoder: stream is video/avc %dx%d (low-latency=%s)",
               mWidth, mHeight, lowLatencyUsed ? "on" : "fallback");
    return true;
}

bool VideoDecoder::start_hevc_codec_from_csd()
{
    Impl* d = mImpl;
    if (d->vps.empty() || d->sps.empty() || d->pps.empty()) return false;

    mWidth  = (d->pendingWidth >= 2 && d->pendingWidth <= 16384) ? d->pendingWidth : 1280;
    mHeight = (d->pendingHeight >= 2 && d->pendingHeight <= 16384) ? d->pendingHeight : 720;

    // Android MediaCodec for video/hevc expects VPS + SPS + PPS concatenated into a single csd-0.
    static const uint8_t kStart[4] = { 0, 0, 0, 1 };
    std::vector<uint8_t> csd0;
    csd0.reserve(12 + d->vps.size() + d->sps.size() + d->pps.size());
    csd0.insert(csd0.end(), kStart, kStart + 4);
    csd0.insert(csd0.end(), d->vps.begin(), d->vps.end());
    csd0.insert(csd0.end(), kStart, kStart + 4);
    csd0.insert(csd0.end(), d->sps.begin(), d->sps.end());
    csd0.insert(csd0.end(), kStart, kStart + 4);
    csd0.insert(csd0.end(), d->pps.begin(), d->pps.end());

    auto configure_hevc = [&](const char* codecName, bool lowLatency) -> bool {
        AMediaFormat* fmt = AMediaFormat_new();
        AMediaFormat_setString(fmt, AMEDIAFORMAT_KEY_MIME, "video/hevc");
        AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_WIDTH,  mWidth);
        AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_HEIGHT, mHeight);
        const int32_t maxInput = std::max<int32_t>(mWidth * mHeight * 3 / 2, 4 * 1024 * 1024);
        AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_MAX_INPUT_SIZE, maxInput);
        AMediaFormat_setBuffer(fmt, "csd-0", csd0.data(), csd0.size());
        if (lowLatency) {
            AMediaFormat_setInt32(fmt, "low-latency", 1);
            AMediaFormat_setInt32(fmt, "priority", 0);
            AMediaFormat_setInt32(fmt, "operating-rate", 120);
        }

        AMediaCodec* mc = codecName
            ? AMediaCodec_createCodecByName(codecName)
            : AMediaCodec_createDecoderByType("video/hevc");
        const bool ok = mc &&
            AMediaCodec_configure(mc, fmt, nullptr, nullptr, 0) == AMEDIA_OK &&
            AMediaCodec_start(mc) == AMEDIA_OK;
        AMediaFormat_delete(fmt);
        if (ok) {
            d->codec = mc;
            return true;
        }
        if (mc) {
            AMediaCodec_delete(mc);
        }
        return false;
    };

    const char* chosen = nullptr;
    bool lowLatencyUsed = false;
    if (configure_hevc("c2.qti.hevc.decoder.low_latency", true)) {
        chosen = "c2.qti.hevc.decoder.low_latency";
        lowLatencyUsed = true;
    } else if (configure_hevc("c2.qti.hevc.decoder.low_latency", false)) {
        chosen = "c2.qti.hevc.decoder.low_latency";
        lowLatencyUsed = false;
    } else if (configure_hevc(nullptr, true)) {
        chosen = "video/hevc(default)";
        lowLatencyUsed = true;
    } else if (configure_hevc(nullptr, false)) {
        chosen = "video/hevc(default)";
        lowLatencyUsed = false;
    } else {
        KITTY_LOGE("decoder: could not start any video/hevc decoder for %dx%d", mWidth, mHeight);
        d->ended = true;
        return false;
    }

    d->started = true;
    d->codecType = 4;
    KITTY_LOGI("decoder: stream is video/hevc %dx%d via %s (low-latency=%s, csd0=%zuB)",
               mWidth, mHeight, chosen, lowLatencyUsed ? "on" : "fallback", csd0.size());
    return true;
}

// Hand the assembled picture to the codec as one input buffer.
bool VideoDecoder::queue_au()
{
    Impl* d = mImpl;
    if (d->au.empty()) return true;

    const ssize_t in = AMediaCodec_dequeueInputBuffer(d->codec, 0);
    if (in < 0) return false;

    size_t cap = 0;
    uint8_t* dst = AMediaCodec_getInputBuffer(d->codec, in, &cap);
    if (!dst || cap < d->au.size()) {
        // Dropping it silently would stall the decoder with no visible cause.
        if (!d->warnedFit) {
            d->warnedFit = true;
            KITTY_LOGE("decoder: a %zu-byte picture does not fit a %zu-byte input buffer",
                       d->au.size(), cap);
        }
        AMediaCodec_queueInputBuffer(d->codec, in, 0, 0, d->ptsUs, 0);
        d->ended = true; // a missing reference picture invalidates subsequent AUs
        return false;
    } else {
        memcpy(dst, d->au.data(), d->au.size());
        const auto rc = AMediaCodec_queueInputBuffer(d->codec, in, 0, d->au.size(), d->ptsUs, 0);
        if (rc != AMEDIA_OK) {
            KITTY_LOGE("decoder: queue input failed (%d); closing stream", rc);
            d->ended = true;
            return false;
        }
        d->qIn++;
    }

    d->ptsUs += mIntervalUs;
    d->au.clear();
    return true;
}

// Alternate nonblocking output drains with input submission to avoid backpressure.
bool VideoDecoder::pump_stream()
{
    Impl* d = mImpl;
    if (d->started) drain_available();

    constexpr size_t kReadChunk = 256u * 1024u;
    constexpr size_t kMaxReadPerPump = 4u * 1024u * 1024u;
    size_t totalRead = 0;
    while (totalRead < kMaxReadPerPump && !d->readClosed &&
           d->buf_size() + d->au.size() < kMaxBacklog) {
        if (d->bufHead > 0 && d->bufHead == d->buf.size()) {
            d->buf.clear();
            d->bufHead = 0;
        }
        const size_t prevSize = d->buf.size();
        d->buf.resize(prevSize + kReadChunk);
        const ssize_t n = ::read(d->sock, d->buf.data() + prevSize, kReadChunk);
        if (n > 0) {
            d->buf.resize(prevSize + static_cast<size_t>(n));
            totalRead += static_cast<size_t>(n);
            d->wireBytesWindow += static_cast<uint64_t>(n);
            continue;
        }
        d->buf.resize(prevSize);
        if (n == 0) { d->readClosed = true; d->eofNs = mono_ns(); break; }
        if (errno == EINTR) continue;
        if (errno != EAGAIN && errno != EWOULDBLOCK) {
            KITTY_LOGW("decoder: stream read: %s", strerror(errno));
            d->ended = true;
        }
        break;
    }

    const uint64_t readNowNs = mono_ns();
    if (d->bitrateWindowStartNs == 0) {
        d->bitrateWindowStartNs = readNowNs;
    } else {
        const uint64_t elapsedNs = readNowNs - d->bitrateWindowStartNs;
        const uint64_t minWindowNs = (d->bitrateKbps == 0) ? 500000000ull : 1000000000ull;
        if (elapsedNs >= minWindowNs) {
            d->bitrateKbps = static_cast<uint32_t>(
                (d->wireBytesWindow * 8000000ull) / elapsedNs);
            d->wireBytesWindow = 0;
            d->bitrateWindowStartNs = readNowNs;
        }
    }

    if (!d->transport && d->buf_size() >= 4) {
        const uint8_t* p = d->buf_data();
        if (!memcmp(p, "SCAM", 4)) {
            d->transport = 3;
            KITTY_LOGI("decoder: detected SCAM v1 stream transport");
        } else if (!memcmp(p, "FLV", 3)) {
            d->transport = 2;
        } else if (p[0] == 0) {
            d->transport = 1;
            d->streamCodec = 1;
        } else {
            KITTY_LOGE("decoder: unsupported transport (magic=0x%02x%02x%02x%02x)",
                       p[0], p[1], p[2], p[3]);
            d->ended = true;
        }
    }
    if (!d->ended && d->transport == 3) pump_scam();
    else if (!d->ended && d->transport == 2) pump_flv();
    else if (!d->ended && d->transport == 1) pump_annexb();
    if (d->ended) return d->frameReady;

    if (d->readClosed) {
        if (!d->started) {
            if (d->buf_size() == 0) d->ended = true;
            return d->frameReady;
        }
        if (d->buf_size() == 0 && d->au.empty() && !d->inputEos) {
            const ssize_t slot = AMediaCodec_dequeueInputBuffer(d->codec, 0);
            if (slot >= 0) {
                if (AMediaCodec_queueInputBuffer(d->codec, slot, 0, 0, d->ptsUs,
                        AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM) != AMEDIA_OK) d->ended = true;
                else d->inputEos = true;
            }
        }
        if (mono_ns() - d->eofNs > 2000000000ull) {
            KITTY_LOGW("decoder: output EOS timed out; closing stream");
            d->ended = true;
        }
    }

    // Do not discard reference pictures and then continue a dependent stream.
    if (d->buf_size() + d->au.size() > kMaxBacklog) {
        if (!d->warnedBacklog) {
            d->warnedBacklog = true;
            KITTY_LOGW("decoder: %zu bytes backed up; closing stream for a fresh connection",
                       d->buf_size() + d->au.size());
        }
        d->ended = true;
        return d->frameReady;
    }

    if (d->started) {
        drain_available();
    }

    const uint64_t nowNs = mono_ns();
    if ((d->started || d->streamCodec == 3) && nowNs - d->lastStatNs > 5ull * 1000 * 1000 * 1000) {
        d->lastStatNs = nowNs;
        const char* cname = (d->streamCodec == 1) ? "H.264"
            : (d->streamCodec == 4 ? "H.265"
            : (d->streamCodec == 3 ? "RAW_NV12"
            : (d->streamCodec == 2 ? "JPEG" : "NONE")));
        KITTY_LOGI("decoder: [%s %dx%d %u kbps] in=%llu out=%llu shown=%llu, %zu bytes queued",
                   cname, mWidth, mHeight, d->bitrateKbps,
                   static_cast<unsigned long long>(d->qIn),
                   static_cast<unsigned long long>(d->qOut),
                   static_cast<unsigned long long>(d->qImg), d->buf_size());
    }
    return d->frameReady;
}

void VideoDecoder::pump_annexb()
{
    Impl* d = mImpl;
    // Keep the tail: a start code may be split across two reads.
    size_t pos = 0, consumed = 0;
    const uint8_t* data = d->buf_data();
    const size_t avail = d->buf_size();
    h264::Nal nal;
    while (h264::next_nal(data, avail, &pos, &nal)) {
        if (pos >= avail && !d->readClosed) break;   // last NAL may be incomplete

        if (nal.type == h264::kNalSps) {
            const bool changed = d->sps.size() != nal.size ||
                (nal.size > 0 && memcmp(d->sps.data(), nal.data, nal.size) != 0);
            if (changed) {
                d->sps.assign(nal.data, nal.data + nal.size);
                if (d->started) {
                    KITTY_LOGI("decoder: Annex-B SPS changed; reinitializing MediaCodec");
                    reset_stream_codec();
                }
            }
        } else if (nal.type == h264::kNalPps) {
            const bool changed = d->pps.size() != nal.size ||
                (nal.size > 0 && memcmp(d->pps.data(), nal.data, nal.size) != 0);
            if (changed) {
                d->pps.assign(nal.data, nal.data + nal.size);
                if (d->started) {
                    KITTY_LOGI("decoder: Annex-B PPS changed; reinitializing MediaCodec");
                    reset_stream_codec();
                }
            }
        }

        if (!d->started && !start_codec_from_csd()) { consumed = pos; continue; }
        d->lastActivityNs = mono_ns();
        d->streamCodec = 1;

        // Sliced-thread encoders split one picture across several slice NALs.
        if (h264::is_vcl(nal.type) && h264::starts_picture(nal.data, nal.size) &&
            !d->au.empty()) {
            // Output buffers must be released before asking for more input slots.
            drain_available();
            if (!queue_au()) break;   // keep the complete AU and retry next poll
            drain_available();
        }

        // Parameter sets already went in as csd; re-sending them is harmless noise.
        if (nal.type != h264::kNalSps && nal.type != h264::kNalPps) {
            static const uint8_t kStart[4] = { 0, 0, 0, 1 };
            d->au.insert(d->au.end(), kStart, kStart + 4);
            d->au.insert(d->au.end(), nal.data, nal.data + nal.size);
        }

        consumed = pos;
    }

    if (consumed) {
        d->buf_consume(consumed);
    }

    if (d->readClosed && d->buf_size() == 0 && d->started && !d->au.empty()) {
        drain_available();
        queue_au();
    }
}

void VideoDecoder::pump_scam()
{
    Impl* d = mImpl;
    constexpr size_t kScamHeaderSize = 20;
    constexpr uint32_t kMaxScamPayload = 16u * 1024 * 1024;
    constexpr uint8_t kCodecH264 = 0x01;
    constexpr uint8_t kCodecJpeg = 0x02;
    constexpr uint8_t kCodecRawNv12 = 0x03;
    constexpr uint8_t kCodecH265 = 0x04;
    constexpr uint8_t kCodecHeartbeat = 0x7F;

    if (!d->au.empty() && d->started) {
        drain_available();
        if (!queue_au()) return;
    }

    const uint8_t* const base = d->buf_data();
    const size_t avail = d->buf_size();
    size_t consumed = 0;

    // Coalesce multiple queued RAW NV12 frames so we only memcpy the newest frame.
    bool     hasLatestRaw = false;
    size_t   latestRawOffset = 0;
    uint32_t latestRawLen = 0;
    uint16_t latestRawW = 0;
    uint16_t latestRawH = 0;
    uint8_t  latestRawRotQ = 0;
    bool     latestRawMirror = false;

    while (avail - consumed >= kScamHeaderSize && !d->ended) {
        const uint8_t* hdr = base + consumed;
        if (memcmp(hdr, "SCAM", 4) != 0 || hdr[4] != 0x01) {
            KITTY_LOGE("decoder: invalid SCAM header (magic=%02x%02x%02x%02x ver=%u); closing",
                       hdr[0], hdr[1], hdr[2], hdr[3], hdr[4]);
            d->ended = true;
            break;
        }
        const uint8_t codec = hdr[5];
        const uint8_t flags = hdr[6];
        const uint8_t rotQ  = hdr[7] & 0x03u;
        const uint16_t pktW = (static_cast<uint16_t>(hdr[8]) << 8) | static_cast<uint16_t>(hdr[9]);
        const uint16_t pktH = (static_cast<uint16_t>(hdr[10]) << 8) | static_cast<uint16_t>(hdr[11]);
        const uint32_t payloadLen =
            (static_cast<uint32_t>(hdr[16]) << 24) |
            (static_cast<uint32_t>(hdr[17]) << 16) |
            (static_cast<uint32_t>(hdr[18]) << 8) |
            static_cast<uint32_t>(hdr[19]);
        if (payloadLen > kMaxScamPayload) {
            KITTY_LOGE("decoder: SCAM payload length %u exceeds 16 MiB limit; closing", payloadLen);
            d->ended = true;
            break;
        }
        if (avail - consumed < kScamHeaderSize + payloadLen) {
            break;  // Wait for rest of packet
        }

        const uint8_t* payload = hdr + kScamHeaderSize;
        d->lastActivityNs = mono_ns();

        if (codec == kCodecHeartbeat) {
            consumed += kScamHeaderSize + payloadLen;
            continue;
        }
        if (codec == kCodecJpeg) {
            d->streamCodec = 2;
            d->sawJpeg = true;
            if (!d->warnedJpeg) {
                d->warnedJpeg = true;
                KITTY_LOGW("decoder: received SCAM JPEG frame; please switch iOS sender to H.264 or RAW NV12 mode");
            }
            consumed += kScamHeaderSize + payloadLen;
            continue;
        }
        if (codec == kCodecRawNv12) {
            const bool validDims = pktW >= 2 && pktH >= 2 && ((pktW | pktH) & 1u) == 0;
            const uint64_t expectedLen = validDims
                ? (static_cast<uint64_t>(pktW) * static_cast<uint64_t>(pktH) * 3ull) / 2ull
                : 0ull;
            if (!validDims || static_cast<uint64_t>(payloadLen) != expectedLen) {
                if (!d->warnedRawSize) {
                    d->warnedRawSize = true;
                    KITTY_LOGW("decoder: invalid SCAM RAW NV12 packet (%ux%u, payload=%u, expected=%llu); skipping",
                               pktW, pktH, payloadLen, static_cast<unsigned long long>(expectedLen));
                }
                consumed += kScamHeaderSize + payloadLen;
                continue;
            }
            d->warnedRawSize = false;
            if (d->codec || d->started) {
                KITTY_LOGI("decoder: switching from MediaCodec to RAW NV12 zero-decode passthrough");
                stop_media_codec();
                d->vps.clear();
                d->sps.clear();
                d->pps.clear();
                d->codecType = 0;
                d->waitingForIdr = true;
            }
            if (d->streamCodec != 3 || mWidth != pktW || mHeight != pktH) {
                KITTY_LOGI("decoder: SCAM RAW NV12 zero-decode passthrough %ux%u (%u bytes/frame)",
                           pktW, pktH, payloadLen);
            }
            hasLatestRaw = true;
            latestRawOffset = consumed + kScamHeaderSize;
            latestRawLen = payloadLen;
            latestRawW = pktW;
            latestRawH = pktH;
            latestRawRotQ = rotQ;
            latestRawMirror = (flags & 0x04u) != 0;
            d->streamCodec = 3;
            d->sawJpeg = false;
            mWidth = pktW;
            mHeight = pktH;
            d->qIn++;
            d->qOut++;
            consumed += kScamHeaderSize + payloadLen;
            continue;
        }
        if (codec != kCodecH264 && codec != kCodecH265) {
            consumed += kScamHeaderSize + payloadLen;
            continue;
        }

        if (d->streamCodec == 3 || hasLatestRaw) {
            KITTY_LOGI("decoder: switching from RAW NV12 to %s MediaCodec",
                       codec == kCodecH265 ? "H.265" : "H.264");
            hasLatestRaw = false;
            d->frameReady = false;
            d->formatSeen = false;
            d->formatReady = false;
        }

        if (d->codecType != 0 && d->codecType != codec) {
            KITTY_LOGI("decoder: hot-switching MediaCodec %s -> %s",
                       d->codecType == 4 ? "H.265" : "H.264",
                       codec == kCodecH265 ? "H.265" : "H.264");
            reset_stream_codec();
            d->vps.clear();
            d->sps.clear();
            d->pps.clear();
            d->codecType = 0;
            d->pendingWidth = 0;
            d->pendingHeight = 0;
        }

        d->streamCodec = (codec == kCodecH265) ? 4u : 1u;
        d->sawJpeg = false;
        d->senderRotQuarters = rotQ;
        d->senderMirror = (flags & 0x04u) != 0;

        // Parse all Annex-B NAL units in this SCAM packet.
        bool hasIdr = false;
        bool hasVcl = false;
        d->pktAu.clear();
        size_t pos = 0;
        h264::Nal nal{};
        static const uint8_t kStart[4] = { 0, 0, 0, 1 };

        if (codec == kCodecH265) {
            if (pktW >= 2 && pktH >= 2) {
                if (d->started && d->codecType == 4 &&
                    (d->pendingWidth != pktW || d->pendingHeight != pktH)) {
                    KITTY_LOGI("decoder: SCAM HEVC resolution changed %dx%d -> %ux%u; reinitializing MediaCodec",
                               d->pendingWidth, d->pendingHeight, pktW, pktH);
                    reset_stream_codec();
                }
                d->pendingWidth = pktW;
                d->pendingHeight = pktH;
            }

            constexpr uint8_t kHevcVps = 32;
            constexpr uint8_t kHevcSps = 33;
            constexpr uint8_t kHevcPps = 34;

            while (h264::next_nal(payload, payloadLen, &pos, &nal)) {
                if (nal.size < 2) continue;
                const uint8_t hevcType = static_cast<uint8_t>((nal.data[0] >> 1) & 0x3Fu);
                if (hevcType == kHevcVps) {
                    const bool changed = d->vps.size() != nal.size ||
                        memcmp(d->vps.data(), nal.data, nal.size) != 0;
                    if (changed) {
                        d->vps.assign(nal.data, nal.data + nal.size);
                        if (d->started) {
                            KITTY_LOGI("decoder: SCAM HEVC VPS changed; reinitializing MediaCodec");
                            reset_stream_codec();
                        }
                    }
                } else if (hevcType == kHevcSps) {
                    const bool changed = d->sps.size() != nal.size ||
                        memcmp(d->sps.data(), nal.data, nal.size) != 0;
                    if (changed) {
                        d->sps.assign(nal.data, nal.data + nal.size);
                        if (d->started) {
                            KITTY_LOGI("decoder: SCAM HEVC SPS changed; reinitializing MediaCodec");
                            reset_stream_codec();
                        }
                    }
                } else if (hevcType == kHevcPps) {
                    const bool changed = d->pps.size() != nal.size ||
                        memcmp(d->pps.data(), nal.data, nal.size) != 0;
                    if (changed) {
                        d->pps.assign(nal.data, nal.data + nal.size);
                        if (d->started) {
                            KITTY_LOGI("decoder: SCAM HEVC PPS changed; reinitializing MediaCodec");
                            reset_stream_codec();
                        }
                    }
                } else {
                    if (hevcType >= 16 && hevcType <= 21) hasIdr = true;
                    if (hevcType <= 31) hasVcl = true;
                    d->pktAu.insert(d->pktAu.end(), kStart, kStart + 4);
                    d->pktAu.insert(d->pktAu.end(), nal.data, nal.data + nal.size);
                }
            }

            if (!d->started && !d->vps.empty() && !d->sps.empty() && !d->pps.empty()) {
                if (!start_hevc_codec_from_csd()) break;
            }
        } else {
            while (h264::next_nal(payload, payloadLen, &pos, &nal)) {
                if (nal.type == h264::kNalSps) {
                    const bool changed = d->sps.size() != nal.size ||
                        (nal.size > 0 && memcmp(d->sps.data(), nal.data, nal.size) != 0);
                    if (changed) {
                        d->sps.assign(nal.data, nal.data + nal.size);
                        if (d->started) {
                            KITTY_LOGI("decoder: SCAM SPS changed; reinitializing MediaCodec");
                            reset_stream_codec();
                        }
                    }
                } else if (nal.type == h264::kNalPps) {
                    const bool changed = d->pps.size() != nal.size ||
                        (nal.size > 0 && memcmp(d->pps.data(), nal.data, nal.size) != 0);
                    if (changed) {
                        d->pps.assign(nal.data, nal.data + nal.size);
                        if (d->started) {
                            KITTY_LOGI("decoder: SCAM PPS changed; reinitializing MediaCodec");
                            reset_stream_codec();
                        }
                    }
                } else {
                    if (nal.type == 5) hasIdr = true;
                    if (h264::is_vcl(nal.type)) hasVcl = true;
                    d->pktAu.insert(d->pktAu.end(), kStart, kStart + 4);
                    d->pktAu.insert(d->pktAu.end(), nal.data, nal.data + nal.size);
                }
            }

            if (!d->started && !d->sps.empty() && !d->pps.empty()) {
                if (!start_codec_from_csd()) break;
            }
        }

        if (d->started && hasVcl && !d->pktAu.empty()) {
            if (d->waitingForIdr) {
                if (!hasIdr) {
                    consumed += kScamHeaderSize + payloadLen;
                    continue;
                }
                d->waitingForIdr = false;
            }
            d->au.swap(d->pktAu);
            drain_available();
            if (!queue_au()) {
                // d->au holds the picture, so consume wire bytes and retry on next pump.
                consumed += kScamHeaderSize + payloadLen;
                break;
            }
            drain_available();
        }

        consumed += kScamHeaderSize + payloadLen;
    }

    if (hasLatestRaw) {
        d->streamCodec = 3;
        d->sawJpeg = false;
        d->senderRotQuarters = latestRawRotQ;
        d->senderMirror = latestRawMirror;
        mWidth = latestRawW;
        mHeight = latestRawH;
        d->outStride = latestRawW;
        d->outSliceHeight = latestRawH;
        d->outColor = kColorYuv420SemiPlanar;
        d->cropLeft = 0;
        d->cropTop = 0;
        d->cropRight = latestRawW - 1;
        d->cropBottom = latestRawH - 1;
        d->formatSeen = true;
        d->formatReady = true;
        d->frame.resize(latestRawLen);
        memcpy(d->frame.data(), base + latestRawOffset, latestRawLen);
        d->frameReady = true;
    }

    if (consumed) {
        d->buf_consume(consumed);
    }
}

void VideoDecoder::pump_flv()
{
    Impl* d = mImpl;
    auto invalid = [&] {
        KITTY_LOGE("decoder: invalid or unsupported FLV/AVC stream; closing connection");
        d->ended = true;
    };
    auto discard = [&](size_t n) {
        d->buf_consume(n);
    };
    if (!d->au.empty()) {
        drain_available();
        if (!queue_au()) return; // retain the whole picture until input is available
    }
    if (!d->flvHeader) {
        size_t n = 0;
        const auto r = flv::header(d->buf_data(), d->buf_size(), n);
        if (r != flv::Result::Ready) {
            if (r == flv::Result::Invalid || d->readClosed) invalid();
            return;
        }
        discard(n);
        d->flvHeader = true;
    }
    while (d->buf_size() > 0 && !d->ended) {
        flv::Tag tag{};
        const auto r = flv::tag(d->buf_data(), d->buf_size(), tag);
        if (r != flv::Result::Ready) {
            if (r == flv::Result::Invalid || d->readClosed) invalid();
            return;
        }
        if (tag.type == 9) {
            const auto* p = tag.data;
            if (tag.size < 5 || (p[0] & 15) != 7 || (p[0] >> 4) < 1 ||
                (p[0] >> 4) > 2 || flv::be(p + 2, 3) != 0) { invalid(); return; }
            if (p[1] == 0) {
                std::vector<uint8_t> sps, pps;
                unsigned width = 0;
                if (!flv::config(p + 5, tag.size - 5, width, sps, pps) ||
                    (d->started && (sps != d->sps || pps != d->pps))) { invalid(); return; }
                d->sps = std::move(sps); d->pps = std::move(pps);
                d->nalLengthBytes = width;
                if (!d->started && !start_codec_from_csd()) { invalid(); return; }
            } else if (p[1] == 1) {
                if (!d->started || !flv::picture(p + 5, tag.size - 5, d->nalLengthBytes,
                                                 d->au)) { invalid(); return; }
            } else if (p[1] != 2 || tag.size != 5) { invalid(); return; }
        }
        discard(tag.bytes);
        if (!d->au.empty()) {
            drain_available();
            if (!queue_au()) return;
            drain_available();
        }
    }
}

void VideoDecoder::rewind()
{
    Impl* d = mImpl;
    AMediaExtractor_seekTo(d->ex, 0, AMEDIAEXTRACTOR_SEEK_PREVIOUS_SYNC);
    AMediaCodec_flush(d->codec);
    d->inputEos = false;
}

// Feed one input buffer and copy one decoded output frame.
bool VideoDecoder::pump()
{
    Impl* d = mImpl;
    if (d->sock >= 0) return pump_stream();

    if (!d->inputEos) {
        const ssize_t in = AMediaCodec_dequeueInputBuffer(d->codec, 2000);
        if (in >= 0) {
            size_t cap = 0;
            uint8_t* buf = AMediaCodec_getInputBuffer(d->codec, in, &cap);
            const ssize_t got = buf ? AMediaExtractor_readSampleData(d->ex, buf, cap) : -1;
            if (got < 0) {
                // Loop the file rather than signalling EOS, which would need a restart.
                rewind();
                AMediaCodec_queueInputBuffer(d->codec, in, 0, 0, 0, 0);
            } else {
                AMediaCodec_queueInputBuffer(d->codec, in, 0, static_cast<size_t>(got),
                                             AMediaExtractor_getSampleTime(d->ex), 0);
                AMediaExtractor_advance(d->ex);
            }
        }
    }

    return drain_output("file");
}

bool VideoDecoder::update_output_format(const char* source)
{
    Impl* d = mImpl;
    AMediaFormat* fmt = AMediaCodec_getOutputFormat(d->codec);
    if (!fmt) return false;

    int32_t width = mWidth, height = mHeight, stride = 0, sliceHeight = 0, color = 0;
    AMediaFormat_getInt32(fmt, AMEDIAFORMAT_KEY_WIDTH, &width);
    AMediaFormat_getInt32(fmt, AMEDIAFORMAT_KEY_HEIGHT, &height);
    AMediaFormat_getInt32(fmt, AMEDIAFORMAT_KEY_STRIDE, &stride);
    AMediaFormat_getInt32(fmt, AMEDIAFORMAT_KEY_SLICE_HEIGHT, &sliceHeight);
    const bool haveColor = AMediaFormat_getInt32(fmt, AMEDIAFORMAT_KEY_COLOR_FORMAT, &color);

    if (stride <= 0) stride = width;
    if (sliceHeight <= 0) sliceHeight = height;

    int32_t left = 0, top = 0, right = width - 1, bottom = height - 1;
    int32_t cropLeft, cropTop, cropRight, cropBottom;
    if (AMediaFormat_getInt32(fmt, "crop-left", &cropLeft) &&
        AMediaFormat_getInt32(fmt, "crop-top", &cropTop) &&
        AMediaFormat_getInt32(fmt, "crop-right", &cropRight) &&
        AMediaFormat_getInt32(fmt, "crop-bottom", &cropBottom)) {
        left = cropLeft;
        top = cropTop;
        right = cropRight;
        bottom = cropBottom;
    } else {
        AMediaFormat_getRect(fmt, AMEDIAFORMAT_KEY_DISPLAY_CROP,
                             &left, &top, &right, &bottom);
    }

    d->outStride = stride;
    d->outSliceHeight = sliceHeight;
    d->outColor = color;
    d->cropLeft = left;
    d->cropTop = top;
    d->cropRight = right;
    d->cropBottom = bottom;

    const int32_t visibleWidth = right - left + 1;
    const int32_t visibleHeight = bottom - top + 1;
    d->formatSeen = true;
    d->formatReady = haveColor && width >= 2 && height >= 2 && stride >= width &&
                     sliceHeight >= height && stride % 2 == 0 &&
                     sliceHeight % 2 == 0 && left >= 0 && top >= 0 &&
                     right >= left && bottom >= top && right < stride &&
                     bottom < sliceHeight && visibleWidth % 2 == 0 &&
                     visibleHeight % 2 == 0 && left % 2 == 0 && top % 2 == 0;

    KITTY_LOGI("decoder: %s output color=%d coded=%dx%d stride=%d slice=%d crop=%d,%d-%d,%d",
               source, color, width, height, stride, sliceHeight,
               left, top, right, bottom);
    if (!d->formatReady)
        KITTY_LOGE("decoder: %s output layout is incomplete or invalid (%s)",
                   source, AMediaFormat_toString(fmt));

    AMediaFormat_delete(fmt);
    return d->formatReady;
}

bool VideoDecoder::copy_output_buffer(size_t outIndex, int32_t bufOffset, int32_t bufSize,
                                      uint32_t flags, const char* source)
{
    Impl* d = mImpl;
    size_t bytes = 0;
    uint8_t* data = AMediaCodec_getOutputBuffer(d->codec, outIndex, &bytes);
    const size_t offset = bufOffset >= 0 ? static_cast<size_t>(bufOffset) : bytes;
    const size_t size = bufSize > 0 ? static_cast<size_t>(bufSize) : 0;
    const bool validRange = data && offset <= bytes && size > 0 && size <= bytes - offset;
    if (validRange) {
        d->frame.resize(size);
        memcpy(d->frame.data(), data + offset, size);
        d->frameReady = true;
        return true;
    }
    if (!d->warnedOutput && !(flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM)) {
        d->warnedOutput = true;
        KITTY_LOGE("decoder: %s returned an invalid output range (%d+%d of %zu)",
                   source, bufOffset, bufSize, bytes);
    }
    return false;
}

bool VideoDecoder::drain_output(const char* source, int64_t timeoutUs, bool* progressed)
{
    Impl* d = mImpl;
    AMediaCodecBufferInfo info{};
    if (progressed) *progressed = false;
    const ssize_t out = AMediaCodec_dequeueOutputBuffer(d->codec, &info, timeoutUs);
    if (out == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) {
        if (progressed) *progressed = true;
        d->frameReady = false; // an older frame has the old plane geometry
        update_output_format(source);
        return false;
    }
    if (out < 0) return false;
    if (progressed) *progressed = true;
    if (d->sock >= 0 && (info.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM)) d->ended = true;
    if (!d->formatSeen) update_output_format(source);

    const bool copied = copy_output_buffer(static_cast<size_t>(out), info.offset, info.size, info.flags, source);
    AMediaCodec_releaseOutputBuffer(d->codec, static_cast<size_t>(out), false);
    d->qOut++;
    return copied;
}

void VideoDecoder::drain_available()
{
    Impl* d = mImpl;
    if (!d || !d->codec) return;

    // Release superseded decoder frames without paying a multi-megabyte memcpy.
    // Only the newest ready output frame is copied into d->frame.
    ssize_t pendingOut = -1;
    AMediaCodecBufferInfo pendingInfo{};

    for (int i = 0; i < 64; ++i) {
        AMediaCodecBufferInfo info{};
        const ssize_t out = AMediaCodec_dequeueOutputBuffer(d->codec, &info, 0);
        if (out == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) {
            if (pendingOut >= 0) {
                AMediaCodec_releaseOutputBuffer(d->codec, static_cast<size_t>(pendingOut), false);
                d->qOut++;
                pendingOut = -1;
            }
            d->frameReady = false;
            update_output_format("stream");
            continue;
        }
        if (out < 0) break;

        if (pendingOut >= 0) {
            AMediaCodec_releaseOutputBuffer(d->codec, static_cast<size_t>(pendingOut), false);
            d->qOut++;
        }
        pendingOut = out;
        pendingInfo = info;
        if (d->sock >= 0 && (info.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM)) {
            d->ended = true;
        }
        if (!d->formatSeen) {
            update_output_format("stream");
        }
    }

    if (pendingOut >= 0) {
        copy_output_buffer(static_cast<size_t>(pendingOut), pendingInfo.offset, pendingInfo.size, pendingInfo.flags, "stream");
        AMediaCodec_releaseOutputBuffer(d->codec, static_cast<size_t>(pendingOut), false);
        d->qOut++;
    }
}

void VideoDecoder::wait_stream(int timeoutMs)
{
    if (!mImpl || mImpl->sock < 0) return;
    if (mImpl->readClosed) { usleep(static_cast<useconds_t>(timeoutMs * 1000)); return; }
    pollfd fd{mImpl->sock, POLLIN, 0};
    // MediaCodec's synchronous API has no pollable output fd. Recheck it within
    // timeoutMs even when the sender has no more bytes ready.
    poll(&fd, 1, timeoutMs);
}

bool VideoDecoder::describe_frame(SrcFrame* out)
{
    Impl* d = mImpl;
    if (!d->frameReady || !d->formatReady) return false;

    const int32_t width = d->cropRight - d->cropLeft + 1;
    const int32_t height = d->cropBottom - d->cropTop + 1;
    const int32_t stride = d->outStride;
    const int32_t sliceHeight = d->outSliceHeight;
    const size_t yBytes = static_cast<size_t>(stride) * sliceHeight;
    size_t required = 0;
    size_t cbOffset = 0, crOffset = 0;
    int32_t chromaStride = 0, chromaPixelStride = 0;

    if (d->outColor == kColorYuv420Planar ||
        d->outColor == kColorYuv420PackedPlanar) {
        chromaStride = stride / 2;
        chromaPixelStride = 1;
        const size_t chromaBytes = static_cast<size_t>(chromaStride) * (sliceHeight / 2);
        required = yBytes + chromaBytes * 2;
        const size_t cropOffset = static_cast<size_t>(d->cropTop / 2) * chromaStride +
                                  d->cropLeft / 2;
        cbOffset = yBytes + cropOffset;
        crOffset = yBytes + chromaBytes + cropOffset;
    } else if (d->outColor == kColorYuv420SemiPlanar ||
               d->outColor == kColorYuv420PackedSemiPlanar) {
        chromaStride = stride;
        chromaPixelStride = 2;
        required = yBytes + static_cast<size_t>(stride) * (sliceHeight / 2);
        const size_t cropOffset = static_cast<size_t>(d->cropTop / 2) * stride +
                                  d->cropLeft;
        cbOffset = yBytes + cropOffset;
        crOffset = cbOffset + 1;
    } else {
        if (!d->warnedLayout) {
            d->warnedLayout = true;
            KITTY_LOGE("decoder: unsupported bytebuffer color format %d", d->outColor);
        }
        return false;
    }

    if (d->frame.size() < required) {
        if (!d->warnedLayout) {
            d->warnedLayout = true;
            KITTY_LOGE("decoder: output frame is %zu bytes, layout needs %zu",
                       d->frame.size(), required);
        }
        return false;
    }

    const uint8_t* base = d->frame.data();
    out->width = width;
    out->height = height;
    out->y = { base + static_cast<size_t>(d->cropTop) * stride + d->cropLeft,
               stride, 1 };
    out->cb = { base + cbOffset, chromaStride, chromaPixelStride };
    out->cr = { base + crOffset, chromaStride, chromaPixelStride };

    d->qImg++;
    return true;
}

bool VideoDecoder::next(SrcFrame* out)
{
    if (!mImpl || !out) return false;
    Impl* d = mImpl;
    release();

    if (d->sock >= 0) {
        pump_stream();
    } else {
        // File playback retains the existing pacing and one-frame semantics.
        for (int i = 0; i < 64 && !d->frameReady; i++) pump();
    }
    return describe_frame(out);
}

void VideoDecoder::release()
{
    if (mImpl) mImpl->frameReady = false;
}

uint32_t VideoDecoder::sender_rotation_quarters() const
{
    return mImpl ? mImpl->senderRotQuarters : 0u;
}

bool VideoDecoder::sender_mirror() const
{
    return mImpl && mImpl->senderMirror;
}

}  // namespace recam
