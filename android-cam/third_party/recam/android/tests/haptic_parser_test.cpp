// Native unit tests for recam::HapticLogParser and SCMC v1 EVT_HAPTIC wire encoding.
#include "../src/feed/haptic_parser.hpp"

#include <cassert>
#include <cmath>
#include <cstdio>
#include <cstring>

using namespace recam;

static uint16_t read_be16(const uint8_t* p)
{
    return static_cast<uint16_t>((static_cast<uint16_t>(p[0]) << 8) | p[1]);
}

static uint32_t read_be32(const uint8_t* p)
{
    return (static_cast<uint32_t>(p[0]) << 24) |
           (static_cast<uint32_t>(p[1]) << 16) |
           (static_cast<uint32_t>(p[2]) << 8)  |
           static_cast<uint32_t>(p[3]);
}

static void test_amplitude_normalization()
{
    assert(std::fabs(normalize_aidl_amplitude(0.0) - 0.0) < 1e-6);
    assert(std::fabs(normalize_aidl_amplitude(-0.5) - 0.0) < 1e-6);
    assert(std::fabs(normalize_aidl_amplitude(0.313726) - 0.313726) < 1e-6);
    assert(std::fabs(normalize_aidl_amplitude(1.000000) - 1.0) < 1e-6);
    // ColorOS perform-effect encoding (1.0 + strength_ratio)
    assert(std::fabs(normalize_aidl_amplitude(1.333333) - 0.333333) < 1e-5);
    assert(std::fabs(normalize_aidl_amplitude(1.639167) - 0.639167) < 1e-5);
    assert(std::fabs(normalize_aidl_amplitude(2.000000) - 1.0) < 1e-5);
    assert(std::fabs(normalize_aidl_amplitude(3.5) - 1.0) < 1e-6);
}

static void test_ime_typing_single_transient_no_stop()
{
    HapticLogParser p;
    p.reset(1797794500000ull);

    auto ev = p.feed_line(
        "         1797794558.208  4164  6379 I VibratorManagerServiceExtImpl: vibrate is uid=10300, pid=9001, opPkg=com.tencent.wetype, effect=Mono{mEffect=Composed{segments=[Step{amplitude=0.6392157, duration=10}], repeat=-1}}, attributes=VibrationAttributes{mUsage=TOUCH, mAudioUsage= USAGE_UNKNOWN, mFlags=0}",
        1000);
    assert(!ev.has_value()); // Metadata alone never triggers an event.

    ev = p.feed_line("         1797794558.209  3395  3395 D aidl_vibrator: Vibrator set amplitude: 1.639167", 1001);
    assert(!ev.has_value());

    ev = p.feed_line("         1797794558.210  3395  3395 D aidl_vibrator: Vibrator perform effect 110", 1002);
    assert(ev.has_value());
    assert(ev->kind == HapticKind::Transient);
    assert(ev->usage == HapticUsage::Ime);
    assert(ev->duration_ms == 10u);
    assert(ev->effect_id == 110);
    assert(ev->intensity == 163u); // round(0.6392157 * 255) = 163
    assert(ev->sharpness >= 200u);

    // Trailing Vibrator off after transient must NOT emit STOP.
    ev = p.feed_line("         1797794558.243  3395  3395 D aidl_vibrator: Vibrator off", 1035);
    assert(!ev.has_value());
}

static void test_weak_touch_preserves_dynamic_range()
{
    HapticLogParser p;
    p.reset(0);

    assert(!p.feed_line(
        "I/VibratorManagerServiceExtImpl: vibrate is uid=0, pid=1, opPkg=root, effect=Mono{mEffect=Composed{segments=[Step{amplitude=0.15686275, duration=15}], repeat=-1}}, attributes=VibrationAttributes{mUsage=TOUCH, mAudioUsage= USAGE_UNKNOWN}",
        2000).has_value());
    assert(!p.feed_line("D/aidl_vibrator: Vibrator set amplitude: 1.333333", 2001).has_value());

    auto ev = p.feed_line("D/aidl_vibrator: Vibrator perform effect 2", 2002);
    assert(ev.has_value());
    assert(ev->kind == HapticKind::Transient);
    assert(ev->usage == HapticUsage::Touch);
    assert(ev->duration_ms == 15u);
    assert(ev->intensity == 40u); // 0.15686275 * 255 = 40, not saturated to 255
    assert(ev->effect_id == 2);

    // Prebaked without Step amplitude falls back to decoded aidl amplitude (1.666667 -> 0.666667 -> 170)
    assert(!p.feed_line(
        "I/VibratorManagerServiceExtImpl: vibrate is uid=0, pid=2, opPkg=root, effect=Mono{mEffect=Composed{segments=[Prebaked{effect=CLICK, strength=MEDIUM, fallback=false}], repeat=-1}}, attributes=VibrationAttributes{mUsage=TOUCH}",
        2200).has_value());
    assert(!p.feed_line("D/aidl_vibrator: Vibrator set amplitude: 1.666667", 2201).has_value());
    ev = p.feed_line("D/aidl_vibrator: Vibrator perform effect 1", 2202);
    assert(ev.has_value());
    assert(ev->intensity == 170u);
    assert(ev->effect_id == 1);
}

static void test_continuous_notification_and_waveform_with_stop()
{
    HapticLogParser p;
    p.reset(0);

    // Waveform: 50ms pause, 150ms on, 100ms pause, 200ms on
    assert(!p.feed_line(
        "I/VibratorManagerServiceExtImpl: vibrate is uid=0, pid=3, opPkg=com.tencent.mm, effect=Mono{mEffect=Composed{segments=[Step{amplitude=0.0, duration=50}, Step{amplitude=-1.0, duration=150}, Step{amplitude=0.0, duration=100}, Step{amplitude=-1.0, duration=200}], repeat=-1}}, attributes=VibrationAttributes{mUsage=NOTIFICATION}",
        3000).has_value());

    auto ev1 = p.feed_line("D/aidl_vibrator: Vibrator on for timeoutMs: 150", 3052);
    assert(ev1.has_value());
    assert(ev1->kind == HapticKind::Continuous);
    assert(ev1->usage == HapticUsage::Notification);
    assert(ev1->duration_ms == 150u);
    assert(ev1->effect_id == -1);
    assert(ev1->sharpness <= 140u);
    assert(p.continuous_active());

    // Post-on set amplitude does not emit an extra event
    assert(!p.feed_line("D/aidl_vibrator: Vibrator set amplitude: 1.000000", 3054).has_value());

    // Off emits STOP once
    auto stop1 = p.feed_line("D/aidl_vibrator: Vibrator off", 3201);
    assert(stop1.has_value());
    assert(stop1->kind == HapticKind::Stop);
    assert(!p.continuous_active());

    // Duplicate off emits nothing
    assert(!p.feed_line("D/aidl_vibrator: Vibrator off", 3205).has_value());

    // Second segment of waveform still inherits NOTIFICATION usage
    auto ev2 = p.feed_line("D/aidl_vibrator: Vibrator on for timeoutMs: 200", 3302);
    assert(ev2.has_value());
    assert(ev2->kind == HapticKind::Continuous);
    assert(ev2->usage == HapticUsage::Notification);
    assert(ev2->duration_ms == 200u);

    // Early cancel emits STOP immediately
    auto stop2 = p.feed_line("D/aidl_vibrator: Vibrator off", 3360);
    assert(stop2.has_value());
    assert(stop2->kind == HapticKind::Stop);
}

static void test_stale_off_ignored_and_duration_clamped()
{
    HapticLogParser p;
    p.reset(0);

    auto ev = p.feed_line("D/aidl_vibrator: Vibrator on for timeoutMs: 12000", 4000);
    assert(ev.has_value());
    assert(ev->kind == HapticKind::Continuous);
    assert(ev->duration_ms == kHapticMaxDurationMs); // clamped to 5000ms

    // Very late Vibrator off well after duration + grace window is ignored
    assert(!p.feed_line("D/aidl_vibrator: Vibrator off", 10000).has_value());
}

static void test_debounce_vs_rapid_typing()
{
    HapticLogParser p;
    p.reset(0);

    // Same-ms duplicate line is deduplicated
    auto a = p.feed_line("D/aidl_vibrator: Vibrator perform effect 110", 5000);
    assert(a.has_value());
    auto dup = p.feed_line("D/aidl_vibrator: Vibrator perform effect 110", 5005);
    assert(!dup.has_value());

    // Rapid 50ms keystrokes MUST all be delivered
    for (int i = 1; i <= 5; ++i) {
        auto key = p.feed_line("D/aidl_vibrator: Vibrator perform effect 110", 5000ull + static_cast<uint64_t>(i) * 50ull);
        assert(key.has_value());
        assert(key->kind == HapticKind::Transient);
    }
}

static void test_epoch_history_filter_and_wire_encoding()
{
    HapticLogParser p;
    p.reset(1797794558200ull);

    // Old entry from 2 seconds before monitor start is ignored
    assert(!p.feed_line("         1797794556.100  3395  3395 D aidl_vibrator: Vibrator perform effect 2", 6000).has_value());
    // Fresh entry is accepted
    auto ev = p.feed_line("         1797794558.250  3395  3395 D aidl_vibrator: Vibrator perform effect 2", 6050);
    assert(ev.has_value());

    uint8_t pkt[kScmcHapticPacket]{};
    encode_haptic_event(pkt, *ev, 42u);
    assert(std::memcmp(pkt, "SCMC", 4) == 0);
    assert(pkt[4] == 0x01);
    assert(pkt[5] == 0x11);
    assert(read_be16(pkt + 6) == 12u);
    assert(pkt[8] == static_cast<uint8_t>(HapticKind::Transient));
    assert(pkt[9] == ev->intensity);
    assert(pkt[10] == ev->sharpness);
    assert(pkt[11] == static_cast<uint8_t>(ev->usage));
    assert(read_be16(pkt + 12) == ev->duration_ms);
    assert(static_cast<int16_t>(read_be16(pkt + 14)) == 2);
    assert(read_be32(pkt + 16) == 42u);

    HapticEvent stopEv{};
    stopEv.kind = HapticKind::Stop;
    stopEv.intensity = 99; // encoder forces 0 on Stop
    stopEv.duration_ms = 500; // encoder forces 0 on Stop
    stopEv.effect_id = 7; // encoder forces -1 on Stop
    encode_haptic_event(pkt, stopEv, 43u);
    assert(pkt[8] == 0x00);
    assert(pkt[9] == 0x00);
    assert(pkt[10] == 0x00);
    assert(read_be16(pkt + 12) == 0u);
    assert(read_be16(pkt + 14) == 0xFFFFu);
    assert(read_be32(pkt + 16) == 43u);
}

int main()
{
    test_amplitude_normalization();
    test_ime_typing_single_transient_no_stop();
    test_weak_touch_preserves_dynamic_range();
    test_continuous_notification_and_waveform_with_stop();
    test_stale_off_ignored_and_duration_clamped();
    test_debounce_vs_rapid_typing();
    test_epoch_history_filter_and_wire_encoding();
    std::printf("ALL HAPTIC PARSER TESTS PASSED (7/7)\n");
    return 0;
}
