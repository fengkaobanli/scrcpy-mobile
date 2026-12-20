// FrameSource backed by the shared frame ring.

#include "shmsource.hpp"
#include "blit.hpp"

#include <android/log.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <time.h>
#include <unistd.h>

#include "../common/shmframe.hpp"
#include "../common/ring_access.hpp"

#define LOG_TAG "ReCam"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace recam {

namespace {

int      g_fd   = -1;
uint8_t* g_base = nullptr;
uint64_t g_size = 0;

ShmHeader* header() { return reinterpret_cast<ShmHeader*>(g_base); }

uint64_t now_ns()
{
    struct timespec ts {};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<uint64_t>(ts.tv_sec) * 1000000000ull + static_cast<uint64_t>(ts.tv_nsec);
}

int memfd_create_compat(const char* name, unsigned flags)
{
#ifdef SYS_memfd_create
    return static_cast<int>(syscall(SYS_memfd_create, name, flags));
#else
    (void)name; (void)flags;
    return -1;
#endif
}

// Claim a free lane for w x h. Two HAL threads can race; the loser retries next frame.
ShmLane* claim_lane(ShmHeader* h, uint32_t w, uint32_t h_)
{
    for (uint32_t i = 0; i < kShmLanes; i++) {
        ShmLane& l = h->lane[i];
        RingWrite access(&l.access);
        if (!access || l.reqWidth) continue;
        __atomic_store_n(&l.reqWidth, w, __ATOMIC_RELEASE);
        l.reqHeight = h_;
        __atomic_store_n(&l.reqNs, now_ns(), __ATOMIC_RELEASE);
        LOGI("shm: lane %u now asking for %ux%u", i, w, h_);
        return &l;
    }
    return nullptr;
}

class ShmSource final : public FrameSource {
public:
    const char* name() const override { return "shm"; }

    bool fill(const FrameTarget& t) override
    {
        if (!g_base || !t.valid()) return false;
        ShmHeader* h = header();

        const uint32_t w = static_cast<uint32_t>(t.width);
        const uint32_t hh = static_cast<uint32_t>(t.height);

        for (uint32_t i = 0; i < kShmLanes; ++i) {
            ShmLane& lane = h->lane[i];
            RingRead access(&lane.access);
            if (access && lane.reqWidth == w && lane.reqHeight == hh)
                return fill_lane(t, h, &lane);
        }
        claim_lane(h, w, hh);
        return false; // a new geometry must be served before it can be copied
    }

private:
    bool fill_lane(const FrameTarget& t, ShmHeader* h, ShmLane* l)
    {
        // Keeps the lane alive; the feeder retires any lane nobody has asked about.
        __atomic_store_n(&l->reqNs, now_ns(), __ATOMIC_RELEASE);

        RingFrame frame(*l);
        if (!frame.seq) return false;
        const uint64_t stamp = l->slotNs[frame.slot];
        const uint64_t now = now_ns();
        if (now > stamp && now - stamp > kFrameStaleNs) return false;

        if (!lane_configured(*l)) return false;

        const uint64_t off = static_cast<uint64_t>(l->dataOffset) +
                             static_cast<uint64_t>(frame.slot) * l->bufBytes;
        if (off + l->bufBytes > g_size) return false;

        // Compute exact sensor-aligned rotation + horizontal mirror in camera buffer coordinates.
        // Baseline incoming frames match standard back-camera sensorOrientation = 90 deg CW.
        const int32_t rotOv = __atomic_load_n(&h->rotationOverride, __ATOMIC_ACQUIRE);
        const uint32_t senderRotQ = __atomic_load_n(&h->senderRotationQuarters, __ATOMIC_ACQUIRE) & 3u;
        const int32_t extraRotDeg = (rotOv < 0)
            ? static_cast<int32_t>(senderRotQ * 90u)
            : (((rotOv % 360) + 360) % 360);
        const int32_t sensorOri = (((t.sensorOrientation % 360) + 360) % 360);
        const int32_t totalRotDeg = (((extraRotDeg + 90 - sensorOri) % 360) + 360) % 360;
        const int rotQuarters = (totalRotDeg / 90) & 3;

        const bool userMirror = __atomic_load_n(&h->mirrorHorizontal, __ATOMIC_ACQUIRE) != 0;
        const bool senderMirror = __atomic_load_n(&h->senderMirror, __ATOMIC_ACQUIRE) != 0;
        const bool mirrorScreenH = userMirror ^ senderMirror;
        const bool flipY = mirrorScreenH && (sensorOri == 90 || sensorOri == 270);
        const bool flipX = mirrorScreenH && (sensorOri == 0 || sensorOri == 180);

        if (!blit_i420_transformed(g_base + off, l->width, l->height, t, rotQuarters, flipX, flipY))
            return false;
        __atomic_add_fetch(&h->consumed, 1, __ATOMIC_RELAXED);
        return true;
    }

};

ShmSource g_source;

}  // namespace

bool shmsource_create(int* fdOut, uint64_t* sizeOut)
{
    if (g_base) { *fdOut = g_fd; *sizeOut = g_size; return true; }

    const uint64_t size = shm_total_bytes();

    g_fd = memfd_create_compat("recam_frames", 0);
    if (g_fd < 0) {
        LOGE("shm: memfd_create failed");
        return false;
    }
    if (ftruncate(g_fd, static_cast<off_t>(size)) != 0) {
        LOGE("shm: ftruncate(%llu) failed", static_cast<unsigned long long>(size));
        close(g_fd); g_fd = -1;
        return false;
    }

    void* p = mmap(nullptr, size, PROT_READ | PROT_WRITE, MAP_SHARED, g_fd, 0);
    if (p == MAP_FAILED) {
        LOGE("shm: mmap failed");
        close(g_fd); g_fd = -1;
        return false;
    }

    g_base = static_cast<uint8_t*>(p);
    g_size = size;
    memset(g_base, 0, kShmArenaBase);

    ShmHeader* h = header();
    h->magic             = kShmMagic;
    h->version           = kShmVersion;
    h->laneCount         = kShmLanes;
    h->lensFilter        = kLensFilterAll;
    h->allowColorbars    = 0;
    h->substituteEnabled = 1;
    h->rotationOverride  = -1;
    h->mirrorHorizontal  = 0;
    h->senderRotationQuarters = 0;
    h->senderMirror      = 0;

    // Assigned once here; the feeder never moves a lane, so a reader cannot be torn.
    for (uint32_t i = 0; i < kShmLanes; i++)
        h->lane[i].dataOffset = kShmArenaBase + i * lane_slice_bytes();

    LOGI("shm: ring ready - fd %d, %llu bytes, %u lanes x %u buffers of up to %ux%u",
         g_fd, static_cast<unsigned long long>(size), kShmLanes, kLaneBufs,
         kShmMaxWidth, kShmMaxHeight);

    *fdOut = g_fd;
    *sizeOut = size;
    return true;
}

void shmsource_destroy()
{
    if (g_base) {
        munmap(g_base, g_size);
        g_base = nullptr;
        g_size = 0;
    }
    if (g_fd >= 0) { close(g_fd); g_fd = -1; }
    LOGI("shm: retired frame ring released");
}

FrameSource* shmsource_get() { return g_base ? &g_source : nullptr; }

uint32_t shmsource_lens_filter()
{
    if (!g_base) return kLensFilterAll;
    return __atomic_load_n(&header()->lensFilter, __ATOMIC_ACQUIRE);
}

bool shmsource_allow_colorbars()
{
    if (!g_base) return false;
    return __atomic_load_n(&header()->allowColorbars, __ATOMIC_ACQUIRE) != 0;
}

bool shmsource_substitute_enabled()
{
    if (!g_base) return true;
    return __atomic_load_n(&header()->substituteEnabled, __ATOMIC_ACQUIRE) != 0;
}

bool shmsource_has_fresh_frame(uint32_t w, uint32_t h)
{
    if (!g_base || w < 2 || h < 2) return false;
    ShmHeader* hdr = header();
    const uint64_t now = now_ns();
    for (uint32_t i = 0; i < kShmLanes; ++i) {
        ShmLane& lane = hdr->lane[i];
        RingRead access(&lane.access);
        if (!access || lane.reqWidth != w || lane.reqHeight != h) continue;
        // Keep the lane alive so the feeder knows this geometry is active as soon as a stream starts.
        __atomic_store_n(&lane.reqNs, now, __ATOMIC_RELEASE);
        if (!lane_configured(lane)) return false;
        const uint64_t pub = __atomic_load_n(&lane.published, __ATOMIC_ACQUIRE);
        if (!pub) return false;
        const uint64_t stamp = __atomic_load_n(&lane.publishedNs, __ATOMIC_ACQUIRE);
        if (!stamp) return false;
        if (now > stamp && now - stamp > kFrameStaleNs) return false;
        return true;
    }
    claim_lane(hdr, w, h);
    return false;
}

void shmsource_record_lens_detected(uint32_t facing)
{
    if (!g_base) return;
    ShmHeader* hdr = header();
    if (facing == kLensFacingFront) {
        __atomic_add_fetch(&hdr->detectedFrontStreams, 1, __ATOMIC_RELAXED);
    } else if (facing == kLensFacingBack) {
        __atomic_add_fetch(&hdr->detectedBackStreams, 1, __ATOMIC_RELAXED);
    }
}

void shmsource_record_filtered_out()
{
    if (!g_base) return;
    __atomic_add_fetch(&header()->filteredOutFrames, 1, __ATOMIC_RELAXED);
}

void shmsource_update_camera_state(uint32_t state,
                                   uint32_t activeStreams,
                                   uint32_t targetWidth,
                                   uint32_t targetHeight,
                                   uint64_t lastActivityMs)
{
    if (!g_base) return;
    ShmHeader* hdr = header();

    if (state == kCameraStateIdle) {
        activeStreams = 0;
        targetWidth = 0;
        targetHeight = 0;
    }

    if (lastActivityMs > 0) {
        __atomic_store_n(&hdr->last_activity_ms, lastActivityMs, __ATOMIC_RELEASE);
    }

    const uint32_t prevState   = __atomic_load_n(&hdr->active_camera_state, __ATOMIC_RELAXED);
    const uint32_t prevStreams = __atomic_load_n(&hdr->active_streams, __ATOMIC_RELAXED);
    const uint32_t prevW       = __atomic_load_n(&hdr->target_width, __ATOMIC_RELAXED);
    const uint32_t prevH       = __atomic_load_n(&hdr->target_height, __ATOMIC_RELAXED);

    if (prevState != state || prevStreams != activeStreams || prevW != targetWidth || prevH != targetHeight) {
        __atomic_store_n(&hdr->target_width, targetWidth, __ATOMIC_RELEASE);
        __atomic_store_n(&hdr->target_height, targetHeight, __ATOMIC_RELEASE);
        __atomic_store_n(&hdr->active_streams, activeStreams, __ATOMIC_RELEASE);
        __atomic_store_n(&hdr->active_camera_state, state, __ATOMIC_RELEASE);
        const uint32_t seq = __atomic_add_fetch(&hdr->state_seq, 1u, __ATOMIC_RELEASE);
        LOGI("camstate: %s -> %s streams=%u target=%ux%u seq=%u",
             camera_state_name(prevState), camera_state_name(state),
             activeStreams, targetWidth, targetHeight, seq);
    }
}

}  // namespace recam
