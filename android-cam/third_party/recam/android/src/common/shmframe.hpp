// The shared frame ring between the feeder and the payload.

#pragma once

#include <stdint.h>
#include "frame_geometry.hpp"

namespace recam {

// "RECAMSHM" little-endian.
static const uint64_t kShmMagic   = 0x4D48534D41434552ULL;
static const uint32_t kShmVersion = 11;

// Active camera state reported by cameraserver payload hooks (for SCMC control channel).
static const uint32_t kCameraStateIdle        = 0;
static const uint32_t kCameraStateBackActive  = 1;
static const uint32_t kCameraStateFrontActive = 2;

// Stream codecs reported in ShmHeader::streamCodec.
static const uint32_t kStreamCodecNone    = 0;
static const uint32_t kStreamCodecH264    = 1;
static const uint32_t kStreamCodecJpeg    = 2;
static const uint32_t kStreamCodecRawNv12 = 3;
static const uint32_t kStreamCodecH265    = 4;

inline const char* camera_state_name(uint32_t state) {
    switch (state) {
        case kCameraStateBackActive:  return "BACK_ACTIVE";
        case kCameraStateFrontActive: return "FRONT_ACTIVE";
        default:                      return "IDLE";
    }
}

// Lens takeover filter modes written into ShmHeader::lensFilter for hot-switching.
static const uint32_t kLensFilterAll   = 0;
static const uint32_t kLensFilterFront = 1;
static const uint32_t kLensFilterBack  = 2;

// Detected camera lens facing (from ANDROID_LENS_FACING metadata).
static const uint32_t kLensFacingUnknown  = 0;
static const uint32_t kLensFacingFront    = 1;
static const uint32_t kLensFacingBack     = 2;
static const uint32_t kLensFacingExternal = 3;

inline const char* lens_filter_name(uint32_t mode) {
    switch (mode) {
        case kLensFilterFront: return "front";
        case kLensFilterBack:  return "back";
        default:               return "all";
    }
}

inline const char* lens_facing_name(uint32_t facing) {
    switch (facing) {
        case kLensFacingFront:    return "front";
        case kLensFacingBack:     return "back";
        case kLensFacingExternal: return "external";
        default:                  return "unknown";
    }
}

// Distinct camera buffer sizes served at once; a session rarely opens more.
static const uint32_t kShmLanes = 4;

// Readers pin slots; the producer never overwrites the current publication.
static const uint32_t kLaneBufs = 3;

// Page-aligned, so no lane buffer shares a page with the header.
static const uint32_t kShmArenaBase = 4096;

// Maximum stored frame. Larger camera outputs are scaled on consumption.
// The ring reserves 35.9 MiB regardless of requested camera size.
static const uint32_t kShmMaxWidth  = 1920;
static const uint32_t kShmMaxHeight = 1088;

// One lane per distinct size. The payload asks, the feeder carves and fills.
struct ShmLane {
    // Asked for by the payload. reqWidth 0 means the lane is free.
    volatile uint32_t reqWidth;
    volatile uint32_t reqHeight;
    volatile uint64_t reqNs;        // CLOCK_MONOTONIC; the feeder retires stale lanes

    // Answered by the feeder. Zero until the arena has been carved for this size.
    volatile uint32_t width;
    volatile uint32_t height;
    volatile uint32_t dataOffset;   // from the base of the mapping
    volatile uint32_t bufBytes;     // one buffer; the lane holds kLaneBufs of them
    volatile uint64_t published;    // the newest buffer is (published - 1) % kLaneBufs
    volatile uint64_t publishedNs;

    // Metadata is immutable while users hold shared access; exclusive access is
    // used only to claim/configure/retire a lane. Slot locks protect pixel copies.
    uint32_t access;
    uint32_t slots[kLaneBufs];
    uint64_t slotSeq[kLaneBufs];
    uint64_t slotNs[kLaneBufs];
};

struct ShmHeader {
    uint64_t magic;
    uint32_t version;
    uint32_t laneCount;

    // Activity counters summed across lanes.
    volatile uint64_t published;
    volatile uint64_t consumed;
    volatile uint64_t dropped;

    ShmLane lane[kShmLanes];

    uint64_t producerSkipped;  // all non-current slots pinned; last frame retained

    // Runtime control fields (hot-switchable without ptrace or cameraserver restart).
    volatile uint32_t lensFilter;       // kLensFilterAll / Front / Back
    volatile uint32_t allowColorbars;   // 0 = idle passthrough to real camera, 1 = test bars fallback
    volatile uint32_t substituteEnabled;// 1 = enabled, 0 = force passthrough to physical camera
    volatile uint32_t jpegWarning;      // 1 = sender pushed JPEG which requires H.264 mode
    volatile uint64_t detectedFrontStreams;
    volatile uint64_t detectedBackStreams;
    volatile uint64_t filteredOutFrames;

    // Live stream telemetry published by recam feed (for UI status polling).
    volatile uint32_t streamConnected;  // 1 if a TCP sender is currently connected
    volatile uint32_t streamActive;     // 1 if fresh frames/heartbeats are actively arriving
    volatile uint32_t streamCodec;      // 0 = none, 1 = H.264, 2 = JPEG, 3 = RAW_NV12, 4 = H.265
    volatile uint32_t streamWidth;
    volatile uint32_t streamHeight;
    volatile uint32_t streamFpsX10;     // FPS * 10
    char              clientIp[40];     // NUL-terminated remote IPv4/IPv6 string

    // Hot-switchable orientation & mirror controls + SCAM sender metadata.
    volatile int32_t  rotationOverride;       // -1 = auto (use senderRotationQuarters), else 0/90/180/270
    volatile uint32_t mirrorHorizontal;       // 0/1 user horizontal mirror (XORed with senderMirror)
    volatile uint32_t senderRotationQuarters; // 0..3 from SCAM v1 header byte 7
    volatile uint32_t senderMirror;           // 0/1 from SCAM v1 header byte 6 bit 2
    volatile uint32_t streamBitrateKbps;      // Live wire bitrate in kbps

    // Real-time system camera state tracked by cameraserver payload hooks (respects lensFilter).
    volatile uint32_t active_camera_state; // 0 = IDLE, 1 = BACK_ACTIVE, 2 = FRONT_ACTIVE
    volatile uint32_t active_streams;      // active streams matching current lensFilter
    volatile uint32_t target_width;        // target width of active stream (0 when IDLE)
    volatile uint32_t target_height;       // target height of active stream (0 when IDLE)
    volatile uint64_t last_activity_ms;    // CLOCK_MONOTONIC ms of last matching stream config or frame
    volatile uint32_t state_seq;           // monotonically increasing update sequence
    volatile uint32_t _camera_state_pad;
};

static_assert(sizeof(ShmHeader) <= kShmArenaBase, "header exceeds reserved page");

inline bool lane_geometry(uint32_t w, uint32_t h, uint32_t& storedW, uint32_t& storedH) {
    return fit_frame(w, h, kShmMaxWidth, kShmMaxHeight, storedW, storedH);
}

inline bool lane_configured(const ShmLane& l) {
    uint32_t w, h;
    return lane_geometry(l.reqWidth, l.reqHeight, w, h) && l.width == w && l.height == h &&
           l.bufBytes == w * h * 3 / 2;
}

constexpr uint64_t kFrameStaleNs = 2500000000ull;
inline const char* lane_state(const ShmLane& l, bool feeder, uint64_t now) {
    uint32_t w, h;
    if (!lane_geometry(l.reqWidth, l.reqHeight, w, h)) return "unsupported_dimensions";
    if (!feeder) return "feeder_stopped";
    if (!lane_configured(l) || !l.published || !l.publishedNs) return "waiting_for_frame";
    if (now > l.publishedNs && now - l.publishedNs > kFrameStaleNs) return "stale_frame";
    return "served";
}

inline uint32_t lane_frame_bytes(uint32_t w, uint32_t h) { return w * h * 3 / 2; }

// Every lane gets the same slice, so an offset never moves under a reader.
inline uint32_t lane_slice_bytes()
{
    return kLaneBufs * lane_frame_bytes(kShmMaxWidth, kShmMaxHeight);
}

// Mostly untouched: a lane serving a small size dirties only its first few pages.
inline uint64_t shm_total_bytes()
{
    return kShmArenaBase + static_cast<uint64_t>(kShmLanes) * lane_slice_bytes();
}

}  // namespace recam
