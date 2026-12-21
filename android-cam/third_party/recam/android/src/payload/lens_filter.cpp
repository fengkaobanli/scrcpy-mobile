// Per-stream camera lens facing detection & runtime filtering inside cameraserver.
//
// Determines each Camera3OutputStream's lens facing (LENS_FACING_FRONT vs LENS_FACING_BACK)
// directly from Camera3Device::info() -> CameraMetadata -> ANDROID_LENS_FACING (0x80005),
// never hardcoding camera IDs.

#include "lens_filter.hpp"
#include "inlinehook.hpp"
#include "shmsource.hpp"
#include "../common/ring_access.hpp"

#include <android/log.h>
#include <dlfcn.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#define LOG_TAG "ReCam"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace recam {
namespace {

// Public camera_metadata_ro_entry_t LP64 ABI from system/media/camera.
struct MetadataRoEntry {
    size_t      index;
    uint32_t    tag;
    uint8_t     type;
    size_t      count;
    const void* data;
};
static_assert(sizeof(MetadataRoEntry) == 32 && offsetof(MetadataRoEntry, data) == 24,
              "camera_metadata_ro_entry_t ABI mismatch");

constexpr uint32_t kAndroidLensFacing        = 0x80005u;  // ANDROID_LENS_FACING
constexpr uint32_t kAndroidSensorOrientation = 0xE000Eu;  // ANDROID_SENSOR_ORIENTATION
constexpr uint8_t  kTypeByte                 = 0;         // TYPE_BYTE
constexpr uint8_t  kTypeInt32                = 1;         // TYPE_INT32

using DeviceInfoFn         = const void* (*)(const void* device);
using DeviceGetIdFn        = const void* (*)(const void* device);
using MetaGetAndLockFn     = const void* (*)(const void* cameraMetadata);
using MetaUnlockFn         = int (*)(const void* cameraMetadata, const void* rawMeta);
using FindRoEntryFn        = int (*)(const void* rawMeta, uint32_t tag, MetadataRoEntry* out);

using ConfigureStreamsFn   = int32_t (*)(void* device, int32_t opMode, const void* params, int64_t notify);
using FinishConfigFn       = int32_t (*)(void* stream, void* outAllocated);
using ConfigureQueueFn     = int32_t (*)(void* stream);
using DisconnectStreamFn   = int32_t (*)(void* stream, int64_t force);
using GetEndpointUsageFn   = int32_t (*)(void* stream, uint64_t* usageOut);
using HalConfigureStreamsFn = int32_t (*)(void* thiz, const void* sessionParams,
                                          void* streamList, const void* surfaceIds,
                                          int64_t logId);
using StreamCastFn         = void* (*)(void* cameraStream);
using StreamGetUsageFn     = uint64_t (*)(const void* camera3Stream);

struct CameraStreamHead {
    int32_t  streamType;
    uint32_t width;
    uint32_t height;
    int32_t  format;
};

struct CameraStreamConfigHead {
    uint32_t          numStreams;
    CameraStreamHead** streams;
    uint32_t          operationMode;
};

DeviceInfoFn     g_deviceInfo     = nullptr;
DeviceGetIdFn    g_deviceGetId    = nullptr;
MetaGetAndLockFn g_metaGetAndLock = nullptr;
MetaUnlockFn     g_metaUnlock     = nullptr;
FindRoEntryFn    g_findRoEntry    = nullptr;
StreamCastFn     g_streamCast     = nullptr;
StreamGetUsageFn g_streamGetUsage = nullptr;

InlineHook g_hookConfigureStreams;
InlineHook g_hookFinishConfig;
InlineHook g_hookConfigureQueue;
InlineHook g_hookDisconnectStream;
InlineHook g_hookGetEndpointUsage;
InlineHook g_hookHalConfigureStreams;

ConfigureStreamsFn    g_origConfigureStreams    = nullptr;
FinishConfigFn        g_origFinishConfig        = nullptr;
ConfigureQueueFn      g_origConfigureQueue      = nullptr;
DisconnectStreamFn    g_origDisconnectStream    = nullptr;
GetEndpointUsageFn    g_origGetEndpointUsage    = nullptr;
HalConfigureStreamsFn g_origHalConfigureStreams = nullptr;

uint64_t mono_ns()
{
    timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<uint64_t>(ts.tv_sec) * 1000000000ull + ts.tv_nsec;
}

uint64_t mono_ms()
{
    return mono_ns() / 1000000ull;
}

bool facing_matches_filter(uint32_t facing, uint32_t filterMode)
{
    if (facing == kLensFacingUnknown) return false;
    if (filterMode == kLensFilterFront) return facing == kLensFacingFront;
    if (filterMode == kLensFilterBack)  return facing == kLensFacingBack;
    return true;
}

uint32_t facing_to_camera_state(uint32_t facing)
{
    switch (facing) {
        case kLensFacingFront:    return kCameraStateFrontActive;
        case kLensFacingBack:     return kCameraStateBackActive;
        case kLensFacingExternal: return kCameraStateBackActive;
        default:                  return kCameraStateIdle;
    }
}

bool is_preview_like_format(int32_t format)
{
    return format == 0x22 || format == 0x23 || format == 0x11 ||
           format == 0x32315659 || format == 0x7fa30c06;
}

// Safely extract printable ASCII cameraId from libc++ LP64 std::string (for logging only).
void read_libcxx_string_safe(const void* strObj, char* out, size_t outCap)
{
    if (!out || outCap == 0) return;
    out[0] = '?';
    if (outCap > 1) out[1] = '\0';
    if (!strObj) return;

    const auto* raw = static_cast<const uint8_t*>(strObj);
    const uint8_t first = raw[0];
    const char* data = nullptr;
    size_t len = 0;

    if ((first & 1u) == 0) {
        // Short string optimization (SSO): len = first >> 1, chars at +1.
        len = first >> 1;
        data = reinterpret_cast<const char*>(raw + 1);
    } else {
        // Long string: [0]=cap|1, [8]=size, [16]=ptr.
        size_t sz = 0;
        const char* ptr = nullptr;
        memcpy(&sz, raw + 8, sizeof(sz));
        memcpy(&ptr, raw + 16, sizeof(ptr));
        if (!ptr || sz == 0 || sz > 32) return;
        len = sz;
        data = ptr;
    }

    if (len == 0 || len >= outCap) return;
    for (size_t i = 0; i < len; ++i) {
        const unsigned char ch = static_cast<unsigned char>(data[i]);
        if (ch < 0x20 || ch > 0x7E) return;
    }
    memcpy(out, data, len);
    out[len] = '\0';
}

uint32_t query_device_facing(const void* device, char* camIdOut, size_t camIdCap,
                             int32_t* sensorOriOut)
{
    if (camIdOut && camIdCap > 1) {
        camIdOut[0] = '?';
        camIdOut[1] = '\0';
    }
    if (sensorOriOut) *sensorOriOut = 90;
    if (!device || !g_deviceInfo || !g_metaGetAndLock || !g_metaUnlock || !g_findRoEntry)
        return kLensFacingUnknown;

    if (g_deviceGetId && camIdOut && camIdCap > 1) {
        const void* idStr = g_deviceGetId(device);
        read_libcxx_string_safe(idStr, camIdOut, camIdCap);
    }

    const void* metaObj = g_deviceInfo(device);
    if (!metaObj) return kLensFacingUnknown;

    const void* rawMeta = g_metaGetAndLock(metaObj);
    if (!rawMeta) return kLensFacingUnknown;

    MetadataRoEntry entry{};
    uint32_t facing = kLensFacingUnknown;
    if (g_findRoEntry(rawMeta, kAndroidLensFacing, &entry) == 0 &&
        entry.type == kTypeByte && entry.count >= 1 && entry.data) {
        uint8_t rawFacing = 0xFF;
        memcpy(&rawFacing, entry.data, 1);
        switch (rawFacing) {
            case 0: facing = kLensFacingFront;    break; // ANDROID_LENS_FACING_FRONT
            case 1: facing = kLensFacingBack;     break; // ANDROID_LENS_FACING_BACK
            case 2: facing = kLensFacingExternal; break; // ANDROID_LENS_FACING_EXTERNAL
            default: break;
        }
    }

    int32_t sensorOri = (facing == kLensFacingFront) ? 270 : 90;
    MetadataRoEntry oriEntry{};
    if (g_findRoEntry(rawMeta, kAndroidSensorOrientation, &oriEntry) == 0 &&
        oriEntry.type == kTypeInt32 && oriEntry.count >= 1 && oriEntry.data) {
        int32_t rawOri = 90;
        memcpy(&rawOri, oriEntry.data, sizeof(rawOri));
        if (rawOri == 0 || rawOri == 90 || rawOri == 180 || rawOri == 270) {
            sensorOri = rawOri;
        }
    }
    if (sensorOriOut) *sensorOriOut = sensorOri;

    g_metaUnlock(metaObj, rawMeta);
    return facing;
}

// --- per-thread active configuration scope (no C++ thread_local / TLS destructors) ---

struct ThreadConfigSlot {
    pid_t    tid;
    uint32_t depth;
    uint32_t facing;
    int32_t  sensorOrientation;
    char     camId[16];
};

constexpr size_t kMaxThreadSlots = 32;
ThreadConfigSlot g_threadSlots[kMaxThreadSlots]{};
uint32_t         g_threadAccess = 0;

void push_thread_config(pid_t tid, uint32_t facing, int32_t sensorOrientation, const char* camId,
                        uint32_t* prevFacing, int32_t* prevSensorOri, char prevCamId[16])
{
    *prevFacing = kLensFacingUnknown;
    *prevSensorOri = 90;
    prevCamId[0] = '\0';
    if (facing == kLensFacingUnknown) return;

    RingWrite guard(&g_threadAccess);
    if (!guard) return;

    ThreadConfigSlot* slot = nullptr;
    for (auto& s : g_threadSlots) {
        if (s.depth > 0 && s.tid == tid) { slot = &s; break; }
        if (s.depth == 0 && !slot) slot = &s;
    }
    if (!slot) return;

    if (slot->depth > 0) {
        *prevFacing = slot->facing;
        *prevSensorOri = slot->sensorOrientation;
        memcpy(prevCamId, slot->camId, sizeof(slot->camId));
    } else {
        slot->tid = tid;
    }
    slot->depth++;
    slot->facing = facing;
    slot->sensorOrientation = sensorOrientation;
    strncpy(slot->camId, camId ? camId : "?", sizeof(slot->camId) - 1);
    slot->camId[sizeof(slot->camId) - 1] = '\0';
}

void pop_thread_config(pid_t tid, uint32_t prevFacing, int32_t prevSensorOri, const char prevCamId[16])
{
    RingWrite guard(&g_threadAccess);
    if (!guard) return;

    for (auto& s : g_threadSlots) {
        if (s.depth > 0 && s.tid == tid) {
            s.depth--;
            if (s.depth > 0) {
                s.facing = prevFacing;
                s.sensorOrientation = prevSensorOri;
                memcpy(s.camId, prevCamId, sizeof(s.camId));
            } else {
                s.tid = 0;
                s.facing = kLensFacingUnknown;
                s.sensorOrientation = 90;
                s.camId[0] = '\0';
            }
            return;
        }
    }
}

bool read_thread_config(pid_t tid, uint32_t* facingOut, int32_t* sensorOriOut, char camIdOut[16])
{
    RingRead guard(&g_threadAccess);
    if (!guard) return false;
    for (const auto& s : g_threadSlots) {
        if (s.depth > 0 && s.tid == tid && s.facing != kLensFacingUnknown) {
            *facingOut = s.facing;
            *sensorOriOut = s.sensorOrientation;
            memcpy(camIdOut, s.camId, sizeof(s.camId));
            return true;
        }
    }
    return false;
}

// --- stream -> facing table (nonblocking, fixed size) ---

struct StreamFacingEntry {
    const void* stream;
    uint32_t    facing;
    int32_t     sensorOrientation;
    uint64_t    updatedNs;
    uint64_t    configuredMs;
    uint64_t    lastFrameMs;
    uint32_t    width;
    uint32_t    height;
    bool        hasFrame;
    bool        isPreviewFormat;
    char        camId[16];
};

constexpr size_t   kMaxStreams            = 64;
constexpr uint64_t kStreamActiveTimeoutMs = 1800ull;
constexpr uint64_t kFrameEvalIntervalMs   = 40ull;

StreamFacingEntry g_streams[kMaxStreams]{};
uint32_t          g_streamAccess     = 0;
uint64_t          g_lastStateEvalMs  = 0;
uint32_t          g_lastEvalFilter   = kLensFilterAll;
uint32_t          g_lastEvalEnabled  = 1;

void recompute_and_publish_camera_state(uint64_t nowMs)
{
    const bool subEnabled = shmsource_substitute_enabled();
    const uint32_t filterMode = shmsource_lens_filter();
    __atomic_store_n(&g_lastStateEvalMs, nowMs, __ATOMIC_RELEASE);
    __atomic_store_n(&g_lastEvalFilter, filterMode, __ATOMIC_RELEASE);
    __atomic_store_n(&g_lastEvalEnabled, subEnabled ? 1u : 0u, __ATOMIC_RELEASE);

    if (!subEnabled) {
        shmsource_update_camera_state(kCameraStateIdle, 0, 0, 0, 0);
        return;
    }

    uint32_t bestState = kCameraStateIdle;
    uint32_t bestStreams = 0;
    uint32_t bestW = 0;
    uint32_t bestH = 0;
    uint64_t bestActMs = 0;

    {
        RingRead guard(&g_streamAccess);
        if (!guard) return;

        // Pass 1: find the most recently active stream matching lensFilter to decide facing state.
        bool bestFromFrame = false;
        uint64_t winningMs = 0;
        for (const auto& e : g_streams) {
            if (!e.stream) continue;
            if (!facing_matches_filter(e.facing, filterMode)) continue;

            const bool frameLive = e.hasFrame && nowMs >= e.lastFrameMs &&
                                   (nowMs - e.lastFrameMs) <= kStreamActiveTimeoutMs;
            const bool cfgLive = !e.hasFrame && e.isPreviewFormat &&
                                 e.width >= 160 && e.height >= 120 &&
                                 nowMs >= e.configuredMs &&
                                 (nowMs - e.configuredMs) <= kStreamActiveTimeoutMs;
            if (!frameLive && !cfgLive) continue;

            const uint64_t actMs = frameLive ? e.lastFrameMs : e.configuredMs;
            const uint32_t st = facing_to_camera_state(e.facing);
            if (st == kCameraStateIdle) continue;

            // Prefer newer activity; break ties in favor of streams that have actually produced frames.
            if (bestState == kCameraStateIdle ||
                actMs > winningMs ||
                (actMs == winningMs && frameLive && !bestFromFrame)) {
                bestState = st;
                winningMs = actMs;
                bestFromFrame = frameLive;
            }
        }

        // Pass 2: aggregate active stream count and pick the primary preview target dimensions.
        if (bestState != kCameraStateIdle) {
            uint64_t bestPreviewArea = 0;
            uint64_t bestAnyArea = 0;
            uint32_t anyW = 0, anyH = 0;
            bool chosenFromFrame = false;

            for (const auto& e : g_streams) {
                if (!e.stream) continue;
                if (!facing_matches_filter(e.facing, filterMode)) continue;
                if (facing_to_camera_state(e.facing) != bestState) continue;

                const bool frameLive = e.hasFrame && nowMs >= e.lastFrameMs &&
                                       (nowMs - e.lastFrameMs) <= kStreamActiveTimeoutMs;
                const bool cfgLive = !e.hasFrame && e.isPreviewFormat &&
                                     e.width >= 160 && e.height >= 120 &&
                                     nowMs >= e.configuredMs &&
                                     (nowMs - e.configuredMs) <= kStreamActiveTimeoutMs;
                if (!frameLive && !cfgLive) continue;

                const uint64_t actMs = frameLive ? e.lastFrameMs : e.configuredMs;
                if (actMs > bestActMs) bestActMs = actMs;
                bestStreams++;

                if (e.width >= 160 && e.height >= 120) {
                    const uint64_t area = static_cast<uint64_t>(e.width) * static_cast<uint64_t>(e.height);
                    const bool previewSized = (e.width <= 2560 && e.height <= 2560);
                    if (previewSized) {
                        if ((frameLive && !chosenFromFrame) ||
                            (frameLive == chosenFromFrame && area > bestPreviewArea)) {
                            bestPreviewArea = area;
                            bestW = e.width;
                            bestH = e.height;
                            chosenFromFrame = frameLive;
                        }
                    } else if (area > bestAnyArea) {
                        bestAnyArea = area;
                        anyW = e.width;
                        anyH = e.height;
                    }
                }
            }

            if (bestW == 0 && anyW > 0) {
                bestW = anyW;
                bestH = anyH;
            }
        }
    }

    shmsource_update_camera_state(bestState, bestStreams, bestW, bestH, bestActMs);
}

void bind_stream_facing(const void* stream, uint32_t facing, int32_t sensorOrientation,
                        const char* camId, const char* via)
{
    if (!stream || facing == kLensFacingUnknown) return;

    bool isNewOrChanged = false;
    const uint64_t nowNs = mono_ns();
    const uint64_t nowMs = nowNs / 1000000ull;
    {
        RingWrite guard(&g_streamAccess);
        if (!guard) return;

        StreamFacingEntry* slot = nullptr;
        for (auto& e : g_streams) {
            if (e.stream == stream) { slot = &e; break; }
            if (!e.stream && !slot) slot = &e;
        }
        if (!slot) {
            slot = &g_streams[0];
            for (auto& e : g_streams) {
                if (e.updatedNs < slot->updatedNs) slot = &e;
            }
        }
        const bool sameStream = (slot->stream == stream);
        isNewOrChanged = (!sameStream || slot->facing != facing ||
                          slot->sensorOrientation != sensorOrientation);
        if (!sameStream) {
            memset(slot, 0, sizeof(*slot));
        }
        slot->stream = stream;
        slot->facing = facing;
        slot->sensorOrientation = sensorOrientation;
        slot->updatedNs = nowNs;
        slot->configuredMs = nowMs;
        strncpy(slot->camId, camId ? camId : "?", sizeof(slot->camId) - 1);
        slot->camId[sizeof(slot->camId) - 1] = '\0';
    }

    if (isNewOrChanged) {
        shmsource_record_lens_detected(facing);
        LOGI("lens: bound stream=%p -> cameraId=%s facing=%s sensorOri=%d (via %s)",
             stream, camId ? camId : "?", lens_facing_name(facing), sensorOrientation, via);
    }
}

void record_stream_hal_geometry(const void* stream, uint32_t width, uint32_t height,
                                bool previewFormat, uint64_t nowMs)
{
    if (!stream || width < 160 || height < 120) return;

    uint32_t threadFacing = kLensFacingUnknown;
    int32_t threadOri = 90;
    char threadCamId[16]{};
    const bool haveThreadCfg = read_thread_config(gettid(), &threadFacing, &threadOri, threadCamId);

    RingWrite guard(&g_streamAccess);
    if (!guard) return;

    StreamFacingEntry* slot = nullptr;
    for (auto& e : g_streams) {
        if (e.stream == stream) { slot = &e; break; }
        if (!e.stream && !slot) slot = &e;
    }
    if (!slot) {
        slot = &g_streams[0];
        for (auto& e : g_streams) {
            if (e.updatedNs < slot->updatedNs) slot = &e;
        }
    }
    if (slot->stream != stream) {
        if (!haveThreadCfg) return;
        memset(slot, 0, sizeof(*slot));
        slot->stream = stream;
        slot->facing = threadFacing;
        slot->sensorOrientation = threadOri;
        strncpy(slot->camId, threadCamId, sizeof(slot->camId) - 1);
        slot->camId[sizeof(slot->camId) - 1] = '\0';
    }
    slot->updatedNs = nowMs * 1000000ull;
    slot->configuredMs = nowMs;
    if (!slot->hasFrame || slot->width == 0 || slot->height == 0) {
        slot->width = width;
        slot->height = height;
    }
    if (previewFormat) {
        slot->isPreviewFormat = true;
    }
}

void unbind_stream(const void* stream)
{
    if (!stream) return;
    bool removed = false;
    {
        RingWrite guard(&g_streamAccess);
        if (!guard) return;
        for (auto& e : g_streams) {
            if (e.stream == stream) {
                memset(&e, 0, sizeof(e));
                e.sensorOrientation = 90;
                removed = true;
                break;
            }
        }
    }
    if (removed) {
        recompute_and_publish_camera_state(mono_ms());
    }
}

uint32_t lookup_stream_info(const void* stream, int32_t* sensorOriOut)
{
    if (sensorOriOut) *sensorOriOut = 90;
    if (!stream) return kLensFacingUnknown;
    RingRead guard(&g_streamAccess);
    if (!guard) return kLensFacingUnknown;
    for (const auto& e : g_streams) {
        if (e.stream == stream) {
            if (sensorOriOut) *sensorOriOut = e.sensorOrientation;
            return e.facing;
        }
    }
    return kLensFacingUnknown;
}

void bind_current_thread_stream(void* stream, const char* via)
{
    if (!stream) return;
    uint32_t facing = kLensFacingUnknown;
    int32_t sensorOri = 90;
    char camId[16]{};
    if (read_thread_config(gettid(), &facing, &sensorOri, camId)) {
        bind_stream_facing(stream, facing, sensorOri, camId, via);
    }
}

template <typename Fn>
bool install_optional_hook(const char* symName, uintptr_t replacement, InlineHook& hook, Fn& origOut)
{
    void* sym = dlsym(RTLD_DEFAULT, symName);
    if (!sym) {
        LOGW("lens: symbol not found: %s", symName);
        return false;
    }
    const HookResult r = hook_install(reinterpret_cast<uintptr_t>(sym),
                                      reinterpret_cast<void*>(replacement), &hook);
    if (r != HookResult::Ok) {
        LOGW("lens: hook_install(%s) failed: %s", symName, hook_result_str(r));
        return false;
    }
    if (!origOut) origOut = reinterpret_cast<Fn>(hook.trampoline);
    LOGI("lens: hooked %s at %p", symName, sym);
    return true;
}

}  // namespace

int32_t lens_filter_on_configure_streams(void* device, int32_t opMode, const void* sessionParams,
                                         int64_t notify, bool active)
{
    uint32_t facing = kLensFacingUnknown;
    uint32_t prevFacing = kLensFacingUnknown;
    int32_t sensorOri = 90;
    int32_t prevSensorOri = 90;
    char camId[16]{};
    char prevCamId[16]{};
    const pid_t tid = gettid();

    if (active && device) {
        facing = query_device_facing(device, camId, sizeof(camId), &sensorOri);
        if (facing != kLensFacingUnknown) {
            LOGI("lens: configureStreamsLocked dev=%p cameraId=%s facing=%s sensorOri=%d",
                 device, camId, lens_facing_name(facing), sensorOri);
            push_thread_config(tid, facing, sensorOri, camId, &prevFacing, &prevSensorOri, prevCamId);
        }
    }

    const int32_t rc = g_origConfigureStreams
        ? g_origConfigureStreams(device, opMode, sessionParams, notify)
        : 0;

    if (facing != kLensFacingUnknown) {
        pop_thread_config(tid, prevFacing, prevSensorOri, prevCamId);
    }
    return rc;
}

int32_t lens_filter_on_finish_configuration(void* stream, void* outAllocated, bool active)
{
    if (active && stream) {
        bind_current_thread_stream(stream, "finishConfiguration");
    }
    return g_origFinishConfig ? g_origFinishConfig(stream, outAllocated) : 0;
}

int32_t lens_filter_on_configure_queue(void* stream, bool active)
{
    if (active && stream) {
        bind_current_thread_stream(stream, "configureQueueLocked");
    }
    return g_origConfigureQueue ? g_origConfigureQueue(stream) : 0;
}

int32_t lens_filter_on_disconnect_stream(void* stream, int64_t force, bool active)
{
    const int32_t rc = g_origDisconnectStream ? g_origDisconnectStream(stream, force) : 0;
    if (active && stream) {
        unbind_stream(stream);
    }
    return rc;
}

int32_t lens_filter_on_get_endpoint_usage(void* stream, uint64_t* usageOut, bool active)
{
    const int32_t rc = g_origGetEndpointUsage ? g_origGetEndpointUsage(stream, usageOut) : 0;
    if (active && rc == 0 && usageOut) {
        const uint64_t u = *usageOut;
        // Request CPU-accessible linear buffers for GPU_TEXTURE / HW_COMPOSER preview streams
        // (excluding DRM PROTECTED and VIDEO_ENCODER) so Qualcomm CamX / Gralloc negotiates
        // standard linear YUV instead of vendor-private UBWC compression (e.g. SD 8 Elite).
        constexpr uint64_t kPreviewMask   = 0x00000900ull; // GPU_TEXTURE (0x100) | HW_COMPOSER (0x800)
        constexpr uint64_t kExcludeMask   = 0x00014000ull; // PROTECTED (0x4000) | VIDEO_ENCODER (0x10000)
        constexpr uint64_t kSwReadWrite   = 0x00000033ull; // SW_READ_OFTEN (0x3) | SW_WRITE_OFTEN (0x30)
        if ((u & kPreviewMask) != 0 && (u & kExcludeMask) == 0 && (u & kSwReadWrite) != kSwReadWrite) {
            *usageOut = u | kSwReadWrite;
        }
    }
    return rc;
}

int32_t lens_filter_on_hal_configure_streams(void* thiz, const void* sessionParams,
                                             void* streamListRaw, const void* surfaceIds,
                                             int64_t logId, bool active)
{
    constexpr int32_t  kFmtImplDef    = 0x22;
    constexpr int32_t  kFmtYuv420888  = 0x23;
    constexpr uint64_t kPreviewMask   = 0x00000900ull; // GPU_TEXTURE | HW_COMPOSER
    constexpr uint64_t kExcludeMask   = 0x00014000ull; // PROTECTED | VIDEO_ENCODER

    CameraStreamHead* patched[16]{};
    uint32_t patchedCount = 0;
    struct ConfiguredPreview {
        void*    c3s;
        uint32_t w;
        uint32_t h;
    };
    ConfiguredPreview previews[16]{};
    uint32_t previewCount = 0;

    if (active && streamListRaw && g_streamCast && g_streamGetUsage) {
        auto* cfg = static_cast<CameraStreamConfigHead*>(streamListRaw);
        const uint32_t n = cfg->numStreams;
        if (cfg->streams && n > 0 && n <= 32) {
            for (uint32_t i = 0; i < n; ++i) {
                CameraStreamHead* s = cfg->streams[i];
                if (!s) continue;
                if (s->streamType != 0) continue;
                if (s->width < 160 || s->height < 120) continue;

                void* c3s = g_streamCast(s);
                if (c3s && is_preview_like_format(s->format) && previewCount < 16) {
                    previews[previewCount++] = { c3s, s->width, s->height };
                }

                if (s->format != kFmtImplDef || patchedCount >= 16) continue;
                const uint64_t usage = c3s ? g_streamGetUsage(c3s) : 0;
                if ((usage & kPreviewMask) != 0 && (usage & kExcludeMask) == 0) {
                    s->format = kFmtYuv420888;
                    patched[patchedCount++] = s;
                    LOGI("lens: negotiate linear preview format stream=%p %ux%u 0x22->0x23 usage=0x%llx",
                         s, s->width, s->height, static_cast<unsigned long long>(usage));
                }
            }
        }
    }

    int32_t rc = g_origHalConfigureStreams
        ? g_origHalConfigureStreams(thiz, sessionParams, streamListRaw, surfaceIds, logId)
        : 0;

    if (rc != 0 && patchedCount > 0 && g_origHalConfigureStreams) {
        LOGW("lens: HAL rejected 0x23 linear negotiation (rc=%d), restoring 0x22 and retrying", rc);
        for (uint32_t i = 0; i < patchedCount; ++i) {
            patched[i]->format = kFmtImplDef;
        }
        rc = g_origHalConfigureStreams(thiz, sessionParams, streamListRaw, surfaceIds, logId);
    }

    if (active && rc == 0 && previewCount > 0) {
        const uint64_t nowMs = mono_ms();
        for (uint32_t i = 0; i < previewCount; ++i) {
            record_stream_hal_geometry(previews[i].c3s, previews[i].w, previews[i].h, true, nowMs);
        }
        recompute_and_publish_camera_state(nowMs);
    }
    return rc;
}

bool lens_filter_install(uintptr_t onConfigureStreams,
                         uintptr_t onFinishConfiguration,
                         uintptr_t onConfigureQueue,
                         uintptr_t onDisconnectStream,
                         uintptr_t onGetEndpointUsage,
                         uintptr_t onHalConfigureStreams)
{
    if (!g_deviceInfo)
        g_deviceInfo = reinterpret_cast<DeviceInfoFn>(
            dlsym(RTLD_DEFAULT, "_ZNK7android13Camera3Device4infoEv"));
    if (!g_deviceGetId)
        g_deviceGetId = reinterpret_cast<DeviceGetIdFn>(
            dlsym(RTLD_DEFAULT, "_ZNK7android13Camera3Device5getIdEv"));
    if (!g_metaGetAndLock)
        g_metaGetAndLock = reinterpret_cast<MetaGetAndLockFn>(
            dlsym(RTLD_DEFAULT, "_ZNK7android14CameraMetadata10getAndLockEv"));
    if (!g_metaUnlock)
        g_metaUnlock = reinterpret_cast<MetaUnlockFn>(
            dlsym(RTLD_DEFAULT, "_ZNK7android14CameraMetadata6unlockEPK15camera_metadata"));
    if (!g_findRoEntry)
        g_findRoEntry = reinterpret_cast<FindRoEntryFn>(
            dlsym(RTLD_DEFAULT, "find_camera_metadata_ro_entry"));
    if (!g_streamCast)
        g_streamCast = reinterpret_cast<StreamCastFn>(
            dlsym(RTLD_DEFAULT, "_ZN7android7camera313Camera3Stream4castEPNS0_13camera_streamE"));
    if (!g_streamGetUsage)
        g_streamGetUsage = reinterpret_cast<StreamGetUsageFn>(
            dlsym(RTLD_DEFAULT, "_ZNK7android7camera313Camera3Stream8getUsageEv"));

    {
        RingWrite g1(&g_threadAccess);
        if (g1) memset(g_threadSlots, 0, sizeof(g_threadSlots));
        RingWrite g2(&g_streamAccess);
        if (g2) memset(g_streams, 0, sizeof(g_streams));
    }

    if (!g_deviceInfo || !g_metaGetAndLock || !g_metaUnlock || !g_findRoEntry) {
        LOGW("lens: metadata symbols unavailable (info=%p lock=%p unlock=%p find=%p); "
             "lens filtering disabled",
             reinterpret_cast<void*>(g_deviceInfo),
             reinterpret_cast<void*>(g_metaGetAndLock),
             reinterpret_cast<void*>(g_metaUnlock),
             reinterpret_cast<void*>(g_findRoEntry));
        return false;
    }

    const bool hCfg = install_optional_hook(
        "_ZN7android13Camera3Device22configureStreamsLockedEiRKNS_14CameraMetadataEb",
        onConfigureStreams, g_hookConfigureStreams, g_origConfigureStreams);

    bool hFin = install_optional_hook(
        "_ZN7android7camera313Camera3Stream19finishConfigurationEPb",
        onFinishConfiguration, g_hookFinishConfig, g_origFinishConfig);
    if (!hFin) {
        hFin = install_optional_hook(
            "_ZN7android7camera313Camera3Stream19finishConfigurationEv",
            onFinishConfiguration, g_hookFinishConfig, g_origFinishConfig);
    }

    const bool hQueue = install_optional_hook(
        "_ZN7android7camera319Camera3OutputStream20configureQueueLockedEv",
        onConfigureQueue, g_hookConfigureQueue, g_origConfigureQueue);

    install_optional_hook(
        "_ZN7android7camera319Camera3OutputStream16disconnectLockedEb",
        onDisconnectStream, g_hookDisconnectStream, g_origDisconnectStream);

    if (onGetEndpointUsage) {
        install_optional_hook(
            "_ZN7android7camera319Camera3OutputStream16getEndpointUsageEPm",
            onGetEndpointUsage, g_hookGetEndpointUsage, g_origGetEndpointUsage);
    }

    if (onHalConfigureStreams && g_streamCast && g_streamGetUsage) {
        install_optional_hook(
            "_ZN7android17AidlCamera3Device16AidlHalInterface16configureStreamsEPK15camera_metadataPNS_7camera327camera_stream_configurationERKNSt3__16vectorIjNS8_9allocatorIjEEEEl",
            onHalConfigureStreams, g_hookHalConfigureStreams, g_origHalConfigureStreams);
    }

    const bool ok = hCfg && (hFin || hQueue);
    LOGI("lens: filter hooks installed=%u (configureStreams=%d finishConfig=%d configureQueue=%d disconnect=%d usage=%d halCfg=%d)",
         lens_filter_hook_count(), hCfg ? 1 : 0, hFin ? 1 : 0, hQueue ? 1 : 0,
         g_hookDisconnectStream.installed ? 1 : 0,
         g_hookGetEndpointUsage.installed ? 1 : 0,
         g_hookHalConfigureStreams.installed ? 1 : 0);
    return ok;
}

bool lens_filter_remove()
{
    bool ok = true;
    if (g_hookHalConfigureStreams.installed && hook_remove(&g_hookHalConfigureStreams) != HookResult::Ok) ok = false;
    if (g_hookGetEndpointUsage.installed && hook_remove(&g_hookGetEndpointUsage) != HookResult::Ok) ok = false;
    if (g_hookDisconnectStream.installed && hook_remove(&g_hookDisconnectStream) != HookResult::Ok) ok = false;
    if (g_hookConfigureQueue.installed && hook_remove(&g_hookConfigureQueue) != HookResult::Ok) ok = false;
    if (g_hookFinishConfig.installed && hook_remove(&g_hookFinishConfig) != HookResult::Ok) ok = false;
    if (g_hookConfigureStreams.installed && hook_remove(&g_hookConfigureStreams) != HookResult::Ok) ok = false;
    shmsource_update_camera_state(kCameraStateIdle, 0, 0, 0, 0);
    return ok;
}

uint32_t lens_filter_hook_count()
{
    uint32_t n = 0;
    if (g_hookConfigureStreams.installed)    n++;
    if (g_hookFinishConfig.installed)        n++;
    if (g_hookConfigureQueue.installed)      n++;
    if (g_hookDisconnectStream.installed)    n++;
    if (g_hookGetEndpointUsage.installed)    n++;
    if (g_hookHalConfigureStreams.installed) n++;
    return n;
}

bool lens_filter_allows(const void* stream, uint32_t filterMode, uint32_t* outFacing,
                        int32_t* outSensorOrientation)
{
    int32_t sensorOri = 90;
    const uint32_t facing = lookup_stream_info(stream, &sensorOri);
    if (outFacing) *outFacing = facing;
    if (outSensorOrientation) *outSensorOrientation = sensorOri;

    if (filterMode == kLensFilterAll) return true;
    if (filterMode == kLensFilterFront) return facing == kLensFacingFront;
    if (filterMode == kLensFilterBack)  return facing == kLensFacingBack;
    return true;
}

void lens_filter_on_frame_activity(const void* stream, uint32_t width, uint32_t height)
{
    if (!stream || width < 160 || height < 120) return;

    const uint64_t nowMs = mono_ms();
    bool stateChanged = false;
    {
        RingWrite guard(&g_streamAccess);
        if (!guard) return;
        for (auto& e : g_streams) {
            if (e.stream == stream) {
                if (!e.hasFrame || e.width != width || e.height != height) {
                    stateChanged = true;
                }
                e.hasFrame = true;
                e.isPreviewFormat = true;
                e.width = width;
                e.height = height;
                e.lastFrameMs = nowMs;
                e.updatedNs = nowMs * 1000000ull;
                break;
            }
        }
    }

    const uint32_t curFilter = shmsource_lens_filter();
    const uint32_t curEnabled = shmsource_substitute_enabled() ? 1u : 0u;
    const uint64_t lastEval = __atomic_load_n(&g_lastStateEvalMs, __ATOMIC_ACQUIRE);
    const bool policyChanged =
        (curFilter != __atomic_load_n(&g_lastEvalFilter, __ATOMIC_ACQUIRE)) ||
        (curEnabled != __atomic_load_n(&g_lastEvalEnabled, __ATOMIC_ACQUIRE));

    if (stateChanged || policyChanged || nowMs < lastEval || (nowMs - lastEval) >= kFrameEvalIntervalMs) {
        recompute_and_publish_camera_state(nowMs);
    }
}

}  // namespace recam
