// Android vibrator logcat parser and SCMC v1 EVT_HAPTIC wire encoder.
// Header-only types + pure C++ parser with no Android-only dependencies so it
// can be compiled identically into `recam` and native unit tests.
#pragma once

#include <stddef.h>
#include <stdint.h>

#include <deque>
#include <optional>
#include <string_view>

namespace recam {

static constexpr uint8_t  kScmcVersion        = 0x01;
static constexpr uint8_t  kScmcEvtHaptic      = 0x11;
static constexpr size_t   kScmcHeaderBytes    = 8;
static constexpr size_t   kScmcHapticPayload  = 12;
static constexpr size_t   kScmcHapticPacket   = kScmcHeaderBytes + kScmcHapticPayload; // 20 bytes

static constexpr uint16_t kHapticMaxDurationMs      = 5000u;
static constexpr uint16_t kHapticTransientMaxMs     = 35u;
static constexpr uint8_t  kHapticMinNonZeroIntensity = 20u; // ~0.08 floor so light ticks stay perceptible

enum class HapticKind : uint8_t {
    Stop       = 0x00,
    Transient  = 0x01,
    Continuous = 0x02,
};

enum class HapticUsage : uint8_t {
    Unknown      = 0x00,
    Touch        = 0x01,
    Ime          = 0x02,
    Notification = 0x03,
    Ringtone     = 0x04,
    Alarm        = 0x05,
    Media        = 0x06,
};

struct HapticEvent {
    HapticKind  kind        = HapticKind::Stop;
    uint8_t     intensity   = 0;     // 0..255 -> [0.0, 1.0]
    uint8_t     sharpness   = 0;     // 0..255 -> [0.0, 1.0]
    HapticUsage usage       = HapticUsage::Unknown;
    uint16_t    duration_ms = 0;     // 0..5000 ms
    int16_t     effect_id   = -1;    // -1 when not a preset effect
};

inline const char* haptic_kind_name(HapticKind k)
{
    switch (k) {
        case HapticKind::Transient:  return "transient";
        case HapticKind::Continuous: return "continuous";
        default:                     return "stop";
    }
}

inline const char* haptic_usage_name(HapticUsage u)
{
    switch (u) {
        case HapticUsage::Touch:        return "touch";
        case HapticUsage::Ime:          return "ime";
        case HapticUsage::Notification: return "notification";
        case HapticUsage::Ringtone:     return "ringtone";
        case HapticUsage::Alarm:        return "alarm";
        case HapticUsage::Media:        return "media";
        default:                        return "unknown";
    }
}

// Decodes aidl_vibrator `Vibrator set amplitude: <val>` into [0.0, 1.0].
// ColorOS/Oplus HAL encodes perform-effect strengths in (1.0, 2.0] as (1.0 + ratio),
// while continuous amplitudes stay in (0.0, 1.0].
double normalize_aidl_amplitude(double raw);

// Encodes a 20-byte big-endian SCMC v1 EVT_HAPTIC frame into dst[20].
void encode_haptic_event(uint8_t dst[kScmcHapticPacket], const HapticEvent& ev, uint32_t seq);

class HapticLogParser {
public:
    HapticLogParser() = default;

    // Resets all state. If minAcceptEpochMs > 0, lines carrying an epoch timestamp
    // strictly older than (minAcceptEpochMs - 50ms) are ignored to avoid replaying
    // historical buffer entries on monitor startup.
    void reset(uint64_t minAcceptEpochMs = 0);

    // Feeds one logcat line (supports `-v epoch`, `-v tag`, `-v brief`, `-v threadtime`).
    // Returns a HapticEvent only when an actual HAL trigger occurs (`perform effect`,
    // `on for timeoutMs`, or a matching `Vibrator off` for an active continuous vibration).
    std::optional<HapticEvent> feed_line(std::string_view line, uint64_t nowMonoMs);

    bool continuous_active() const { return mContinuousActive; }

private:
    struct PendingStep {
        double   amplitude = -1.0; // <0 means default amplitude
        uint32_t durationMs = 0;
    };

    struct MetaContext {
        HapticUsage             usage = HapticUsage::Unknown;
        bool                    isIme = false;
        int16_t                 effectId = -1;
        uint64_t                validUntilMs = 0;
        std::deque<PendingStep> steps;
    };

    void handle_manager_line(std::string_view msg, uint64_t nowMonoMs);
    std::optional<HapticEvent> handle_aidl_line(std::string_view msg, uint64_t nowMonoMs);

    bool is_duplicate_trigger(const HapticEvent& ev, uint64_t nowMonoMs) const;
    void record_emitted(const HapticEvent& ev, uint64_t nowMonoMs);

    static uint8_t to_u8_intensity(double norm);
    static uint8_t default_sharpness(HapticKind kind, HapticUsage usage, int16_t effectId);
    static double  default_intensity(HapticUsage usage);

    uint64_t    mMinAcceptEpochMs = 0;
    MetaContext mMeta{};

    double      mLastAidlAmp = -1.0;
    uint64_t    mLastAidlAmpMs = 0;

    bool        mContinuousActive = false;
    uint64_t    mContinuousStartMs = 0;
    uint64_t    mContinuousEndMs = 0;

    bool        mHasLastEmitted = false;
    HapticEvent mLastEmitted{};
    uint64_t    mLastEmittedMs = 0;
};

}  // namespace recam
