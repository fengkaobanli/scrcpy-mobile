#include "haptic_parser.hpp"

#include <algorithm>
#include <cctype>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <string>

namespace recam {

namespace {

constexpr uint64_t kAidlAmpMaxAgeMs      = 120ull;
constexpr uint64_t kDuplicateDebounceMs  = 12ull;
constexpr uint64_t kStopGraceAfterEndMs  = 150ull;
constexpr uint64_t kEpochReplayTolerance = 50ull;
constexpr size_t   kMaxPendingSteps      = 16;

void write_be16(uint8_t* dst, uint16_t v)
{
    dst[0] = static_cast<uint8_t>((v >> 8) & 0xFFu);
    dst[1] = static_cast<uint8_t>(v & 0xFFu);
}

void write_be32(uint8_t* dst, uint32_t v)
{
    dst[0] = static_cast<uint8_t>((v >> 24) & 0xFFu);
    dst[1] = static_cast<uint8_t>((v >> 16) & 0xFFu);
    dst[2] = static_cast<uint8_t>((v >> 8) & 0xFFu);
    dst[3] = static_cast<uint8_t>(v & 0xFFu);
}

std::string_view trim_sv(std::string_view sv)
{
    while (!sv.empty() && (sv.front() == ' ' || sv.front() == '\t' || sv.front() == '\r' || sv.front() == '\n')) {
        sv.remove_prefix(1);
    }
    while (!sv.empty() && (sv.back() == ' ' || sv.back() == '\t' || sv.back() == '\r' || sv.back() == '\n')) {
        sv.remove_suffix(1);
    }
    return sv;
}

bool contains_ci(std::string_view haystack, std::string_view needle)
{
    if (needle.empty() || haystack.size() < needle.size()) return false;
    for (size_t i = 0; i + needle.size() <= haystack.size(); ++i) {
        bool match = true;
        for (size_t j = 0; j < needle.size(); ++j) {
            const unsigned char a = static_cast<unsigned char>(haystack[i + j]);
            const unsigned char b = static_cast<unsigned char>(needle[j]);
            if (std::tolower(a) != std::tolower(b)) {
                match = false;
                break;
            }
        }
        if (match) return true;
    }
    return false;
}

bool is_ime_package(std::string_view pkg)
{
    static constexpr std::string_view kImeHints[] = {
        "wetype",
        "inputmethod",
        ".ime",
        "ime.",
        "gboard",
        "sogou",
        "baidu.input",
        "iflytek",
        "swiftkey",
        "qqpinyin",
        "latin",
        "keyboard",
    };
    for (const auto hint : kImeHints) {
        if (contains_ci(pkg, hint)) return true;
    }
    return false;
}

bool parse_double(std::string_view sv, double* out)
{
    sv = trim_sv(sv);
    if (sv.empty()) return false;
    char buf[64];
    const size_t n = std::min(sv.size(), sizeof(buf) - 1);
    std::memcpy(buf, sv.data(), n);
    buf[n] = '\0';
    char* end = nullptr;
    const double val = std::strtod(buf, &end);
    if (end == buf || !std::isfinite(val)) return false;
    *out = val;
    return true;
}

bool parse_int64(std::string_view sv, int64_t* out)
{
    sv = trim_sv(sv);
    if (sv.empty()) return false;
    char buf[64];
    const size_t n = std::min(sv.size(), sizeof(buf) - 1);
    std::memcpy(buf, sv.data(), n);
    buf[n] = '\0';
    char* end = nullptr;
    const long long val = std::strtoll(buf, &end, 10);
    if (end == buf) return false;
    *out = static_cast<int64_t>(val);
    return true;
}

// Extracts optional leading epoch timestamp from `-v epoch` lines, e.g.
// "         1797794558.210  3395  3395 D aidl_vibrator: ..."
bool extract_epoch_ms(std::string_view line, uint64_t* outEpochMs)
{
    size_t i = 0;
    while (i < line.size() && (line[i] == ' ' || line[i] == '\t')) ++i;
    if (i >= line.size() || !std::isdigit(static_cast<unsigned char>(line[i]))) return false;

    uint64_t secs = 0;
    size_t digits = 0;
    while (i < line.size() && std::isdigit(static_cast<unsigned char>(line[i]))) {
        secs = secs * 10ull + static_cast<uint64_t>(line[i] - '0');
        ++digits;
        ++i;
    }
    // Unix epoch in seconds is >= 9 digits (avoid confusing MM-DD threadtime dates).
    if (digits < 9 || i >= line.size() || line[i] != '.') return false;
    ++i;

    uint64_t ms = 0;
    size_t fracDigits = 0;
    while (i < line.size() && std::isdigit(static_cast<unsigned char>(line[i]))) {
        if (fracDigits < 3) {
            ms = ms * 10ull + static_cast<uint64_t>(line[i] - '0');
        }
        ++fracDigits;
        ++i;
    }
    if (fracDigits == 0) return false;
    while (fracDigits < 3) {
        ms *= 10ull;
        ++fracDigits;
    }
    *outEpochMs = secs * 1000ull + ms;
    return true;
}

HapticUsage parse_usage_token(std::string_view tok, bool isIme)
{
    tok = trim_sv(tok);
    if (tok == "TOUCH" || tok == "HARDWARE_FEEDBACK" ||
        tok == "ACCESSIBILITY" || tok == "PHYSICAL_EMULATION") {
        return isIme ? HapticUsage::Ime : HapticUsage::Touch;
    }
    if (tok == "NOTIFICATION" || tok == "COMMUNICATION_REQUEST") {
        return HapticUsage::Notification;
    }
    if (tok == "RINGTONE") {
        return HapticUsage::Ringtone;
    }
    if (tok == "ALARM") {
        return HapticUsage::Alarm;
    }
    if (tok == "MEDIA") {
        return HapticUsage::Media;
    }
    return isIme ? HapticUsage::Ime : HapticUsage::Unknown;
}

std::string_view extract_kv_token(std::string_view text, std::string_view key)
{
    const size_t pos = text.find(key);
    if (pos == std::string_view::npos) return {};
    size_t start = pos + key.size();
    while (start < text.size() && text[start] == ' ') ++start;
    size_t end = start;
    while (end < text.size() && text[end] != ',' && text[end] != '}' &&
           text[end] != ']' && text[end] != ' ' && text[end] != '\r' && text[end] != '\n') {
        ++end;
    }
    return text.substr(start, end - start);
}

// Finds `tag` followed by optional spaces and ':' and returns the trimmed message payload.
bool match_tag_message(std::string_view line, std::string_view tag, std::string_view* outMsg)
{
    size_t pos = line.find(tag);
    while (pos != std::string_view::npos) {
        const bool boundaryOk = (pos == 0) ||
            line[pos - 1] == ' ' || line[pos - 1] == '/' || line[pos - 1] == '\t';
        if (boundaryOk) {
            size_t after = pos + tag.size();
            while (after < line.size() && line[after] == ' ') ++after;
            // Support brief format `I/VibratorManagerServiceExtImpl( 4164): msg`
            if (after < line.size() && line[after] == '(') {
                const size_t closeParen = line.find(')', after);
                if (closeParen != std::string_view::npos) {
                    after = closeParen + 1;
                    while (after < line.size() && line[after] == ' ') ++after;
                }
            }
            if (after < line.size() && line[after] == ':') {
                *outMsg = trim_sv(line.substr(after + 1));
                return true;
            }
        }
        pos = line.find(tag, pos + 1);
    }
    return false;
}

}  // namespace

double normalize_aidl_amplitude(double raw)
{
    if (!std::isfinite(raw) || raw <= 0.0) return 0.0;
    if (raw > 1.001) {
        if (raw <= 2.001) {
            return std::clamp(raw - 1.0, 0.0, 1.0);
        }
        return 1.0;
    }
    return std::clamp(raw, 0.0, 1.0);
}

void encode_haptic_event(uint8_t dst[kScmcHapticPacket], const HapticEvent& ev, uint32_t seq)
{
    dst[0] = 'S';
    dst[1] = 'C';
    dst[2] = 'M';
    dst[3] = 'C';
    dst[4] = kScmcVersion;
    dst[5] = kScmcEvtHaptic;
    write_be16(dst + 6, static_cast<uint16_t>(kScmcHapticPayload));

    dst[8]  = static_cast<uint8_t>(ev.kind);
    dst[9]  = (ev.kind == HapticKind::Stop) ? 0u : ev.intensity;
    dst[10] = (ev.kind == HapticKind::Stop) ? 0u : ev.sharpness;
    dst[11] = static_cast<uint8_t>(ev.usage);

    const uint16_t clampedDur = (ev.kind == HapticKind::Stop)
        ? 0u
        : std::min<uint16_t>(ev.duration_ms, kHapticMaxDurationMs);
    write_be16(dst + 12, clampedDur);

    const uint16_t effWire = static_cast<uint16_t>(
        (ev.kind == HapticKind::Stop) ? static_cast<int16_t>(-1) : ev.effect_id);
    write_be16(dst + 14, effWire);
    write_be32(dst + 16, seq);
}

void HapticLogParser::reset(uint64_t minAcceptEpochMs)
{
    mMinAcceptEpochMs = minAcceptEpochMs;
    mMeta = MetaContext{};
    mLastAidlAmp = -1.0;
    mLastAidlAmpMs = 0;
    mContinuousActive = false;
    mContinuousStartMs = 0;
    mContinuousEndMs = 0;
    mHasLastEmitted = false;
    mLastEmitted = HapticEvent{};
    mLastEmittedMs = 0;
}

uint8_t HapticLogParser::to_u8_intensity(double norm)
{
    if (!std::isfinite(norm) || norm <= 0.0) return kHapticMinNonZeroIntensity;
    const double clamped = std::clamp(norm, 0.0, 1.0);
    const int scaled = static_cast<int>(std::lround(clamped * 255.0));
    return static_cast<uint8_t>(std::clamp(scaled, static_cast<int>(kHapticMinNonZeroIntensity), 255));
}

double HapticLogParser::default_intensity(HapticUsage usage)
{
    switch (usage) {
        case HapticUsage::Ime:
        case HapticUsage::Touch:
            return 0.65;
        case HapticUsage::Notification:
        case HapticUsage::Ringtone:
        case HapticUsage::Alarm:
            return 0.85;
        default:
            return 0.75;
    }
}

uint8_t HapticLogParser::default_sharpness(HapticKind kind, HapticUsage usage, int16_t effectId)
{
    if (kind == HapticKind::Stop) return 0u;
    if (kind == HapticKind::Transient) {
        switch (usage) {
            case HapticUsage::Ime:
                return 209u; // ~0.82 crisp typing tick
            case HapticUsage::Touch:
                return (effectId == 0) ? 204u : 191u; // ~0.80 / ~0.75
            case HapticUsage::Notification:
            case HapticUsage::Ringtone:
            case HapticUsage::Alarm:
                return 140u; // ~0.55
            case HapticUsage::Media:
                return 128u; // ~0.50
            default:
                return 184u; // ~0.72
        }
    }
    // Continuous vibration: softer resonance suitable for CoreHaptics continuous events.
    switch (usage) {
        case HapticUsage::Notification: return 107u; // ~0.42
        case HapticUsage::Ringtone:     return 115u; // ~0.45
        case HapticUsage::Alarm:        return 133u; // ~0.52
        case HapticUsage::Media:        return 97u;  // ~0.38
        case HapticUsage::Touch:
        case HapticUsage::Ime:          return 128u; // ~0.50
        default:                        return 115u; // ~0.45
    }
}

bool HapticLogParser::is_duplicate_trigger(const HapticEvent& ev, uint64_t nowMonoMs) const
{
    if (!mHasLastEmitted) return false;
    if (nowMonoMs < mLastEmittedMs || (nowMonoMs - mLastEmittedMs) > kDuplicateDebounceMs) {
        return false;
    }
    return ev.kind == mLastEmitted.kind &&
           ev.effect_id == mLastEmitted.effect_id &&
           ev.duration_ms == mLastEmitted.duration_ms;
}

void HapticLogParser::record_emitted(const HapticEvent& ev, uint64_t nowMonoMs)
{
    mHasLastEmitted = true;
    mLastEmitted = ev;
    mLastEmittedMs = nowMonoMs;
}

void HapticLogParser::handle_manager_line(std::string_view msg, uint64_t nowMonoMs)
{
    // ColorOS: "vibrate is uid=..., opPkg=..., effect=..., attributes=VibrationAttributes{mUsage=..., ...}"
    // AOSP fallback: lines containing "VibrationAttributes{" or "mUsage="
    if (msg.find("vibrate is ") == std::string_view::npos &&
        msg.find("mUsage=") == std::string_view::npos) {
        return;
    }

    MetaContext ctx{};
    const std::string_view pkg = extract_kv_token(msg, "opPkg=");
    ctx.isIme = !pkg.empty() && is_ime_package(pkg);

    const std::string_view usageTok = extract_kv_token(msg, "mUsage=");
    ctx.usage = parse_usage_token(usageTok, ctx.isIme);

    const std::string_view effTok = extract_kv_token(msg, "mEffectId=");
    int64_t parsedEff = -1;
    if (!effTok.empty() && parse_int64(effTok, &parsedEff) && parsedEff >= 0 && parsedEff <= 32767) {
        ctx.effectId = static_cast<int16_t>(parsedEff);
    }

    uint64_t totalDurationMs = 0;
    size_t searchPos = 0;
    while (searchPos < msg.size()) {
        const size_t stepPos = msg.find("Step{", searchPos);
        if (stepPos == std::string_view::npos) break;
        const size_t closePos = msg.find('}', stepPos);
        if (closePos == std::string_view::npos) break;

        const std::string_view body = msg.substr(stepPos + 5, closePos - (stepPos + 5));
        const std::string_view ampTok = extract_kv_token(body, "amplitude=");
        const std::string_view durTok = extract_kv_token(body, "duration=");
        double amp = -1.0;
        int64_t dur = 0;
        if (parse_double(ampTok, &amp) && parse_int64(durTok, &dur) && dur > 0) {
            totalDurationMs += static_cast<uint64_t>(std::min<int64_t>(dur, 30000));
            // Keep active steps (amplitude < 0 means default strength; amplitude > 0 is explicit).
            // Skip silent pause steps (amplitude == 0.0).
            if ((amp < 0.0 || amp > 0.0001) && ctx.steps.size() < kMaxPendingSteps) {
                PendingStep st{};
                st.amplitude = (amp > 0.0) ? std::clamp(amp, 0.0, 1.0) : -1.0;
                st.durationMs = static_cast<uint32_t>(std::min<int64_t>(dur, kHapticMaxDurationMs));
                ctx.steps.push_back(st);
            }
        }
        searchPos = closePos + 1;
    }

    const uint64_t ttlMs = std::clamp<uint64_t>(totalDurationMs + 300ull, 250ull, 10000ull);
    ctx.validUntilMs = nowMonoMs + ttlMs;
    mMeta = std::move(ctx);
}

std::optional<HapticEvent> HapticLogParser::handle_aidl_line(std::string_view msg, uint64_t nowMonoMs)
{
    static constexpr std::string_view kPrefixSetAmp   = "Vibrator set amplitude:";
    static constexpr std::string_view kPrefixPerform  = "Vibrator perform effect ";
    static constexpr std::string_view kPrefixOn       = "Vibrator on for timeoutMs:";
    static constexpr std::string_view kPrefixOff      = "Vibrator off";

    if (msg.rfind(kPrefixSetAmp, 0) == 0) {
        double rawAmp = 0.0;
        if (parse_double(msg.substr(kPrefixSetAmp.size()), &rawAmp)) {
            const double norm = normalize_aidl_amplitude(rawAmp);
            if (norm > 0.0) {
                mLastAidlAmp = norm;
                mLastAidlAmpMs = nowMonoMs;
            }
        }
        return std::nullopt;
    }

    if (msg.rfind(kPrefixPerform, 0) == 0) {
        int64_t rawEff = -1;
        if (!parse_int64(msg.substr(kPrefixPerform.size()), &rawEff)) {
            return std::nullopt;
        }
        const int16_t effectId = (rawEff >= 0 && rawEff <= 32767)
            ? static_cast<int16_t>(rawEff)
            : static_cast<int16_t>(-1);

        const bool metaValid = (mMeta.validUntilMs > 0 && nowMonoMs <= mMeta.validUntilMs);
        HapticUsage usage = metaValid ? mMeta.usage : HapticUsage::Touch;
        if (usage == HapticUsage::Unknown) usage = HapticUsage::Touch;

        uint16_t durationMs = (effectId == 0) ? 12u : 15u;
        double explicitStepAmp = -1.0;
        if (metaValid && !mMeta.steps.empty()) {
            const PendingStep st = mMeta.steps.front();
            mMeta.steps.pop_front();
            if (st.durationMs >= 1u && st.durationMs <= kHapticTransientMaxMs) {
                durationMs = static_cast<uint16_t>(st.durationMs);
            }
            if (st.amplitude > 0.0) {
                explicitStepAmp = st.amplitude;
            }
        }

        double intensityNorm = default_intensity(usage);
        if (explicitStepAmp > 0.0) {
            intensityNorm = explicitStepAmp;
        } else if (mLastAidlAmp > 0.0 && nowMonoMs >= mLastAidlAmpMs &&
                   (nowMonoMs - mLastAidlAmpMs) <= kAidlAmpMaxAgeMs) {
            intensityNorm = mLastAidlAmp;
        }

        HapticEvent ev{};
        ev.kind        = HapticKind::Transient;
        ev.intensity   = to_u8_intensity(intensityNorm);
        ev.sharpness   = default_sharpness(HapticKind::Transient, usage, effectId);
        ev.usage       = usage;
        ev.duration_ms = durationMs;
        ev.effect_id   = effectId;

        // A transient effect supersedes any prior continuous tracking without emitting a stale stop later.
        mContinuousActive = false;
        mLastAidlAmp = -1.0;

        if (is_duplicate_trigger(ev, nowMonoMs)) return std::nullopt;
        record_emitted(ev, nowMonoMs);
        return ev;
    }

    if (msg.rfind(kPrefixOn, 0) == 0) {
        int64_t rawMs = 0;
        if (!parse_int64(msg.substr(kPrefixOn.size()), &rawMs) || rawMs <= 0) {
            return std::nullopt;
        }
        const uint16_t durationMs = static_cast<uint16_t>(
            std::clamp<int64_t>(rawMs, 1, static_cast<int64_t>(kHapticMaxDurationMs)));

        const bool metaValid = (mMeta.validUntilMs > 0 && nowMonoMs <= mMeta.validUntilMs);
        HapticUsage usage = metaValid ? mMeta.usage : HapticUsage::Unknown;
        if (usage == HapticUsage::Unknown) {
            usage = (durationMs <= kHapticTransientMaxMs)
                ? HapticUsage::Touch
                : HapticUsage::Notification;
        }

        double explicitStepAmp = -1.0;
        if (metaValid && !mMeta.steps.empty()) {
            // Prefer exact duration match (important for multi-segment waveforms), else consume front.
            auto matchIt = mMeta.steps.begin();
            for (auto it = mMeta.steps.begin(); it != mMeta.steps.end(); ++it) {
                if (it->durationMs == durationMs) {
                    matchIt = it;
                    break;
                }
            }
            if (matchIt->amplitude > 0.0) {
                explicitStepAmp = matchIt->amplitude;
            }
            mMeta.steps.erase(matchIt);
        }

        double intensityNorm = default_intensity(usage);
        if (explicitStepAmp > 0.0) {
            intensityNorm = explicitStepAmp;
        } else if (mLastAidlAmp > 0.0 && nowMonoMs >= mLastAidlAmpMs &&
                   (nowMonoMs - mLastAidlAmpMs) <= kAidlAmpMaxAgeMs) {
            intensityNorm = mLastAidlAmp;
        }

        const HapticKind kind = (durationMs <= kHapticTransientMaxMs)
            ? HapticKind::Transient
            : HapticKind::Continuous;

        HapticEvent ev{};
        ev.kind        = kind;
        ev.intensity   = to_u8_intensity(intensityNorm);
        ev.sharpness   = default_sharpness(kind, usage, -1);
        ev.usage       = usage;
        ev.duration_ms = durationMs;
        ev.effect_id   = -1;
        mLastAidlAmp   = -1.0;

        if (is_duplicate_trigger(ev, nowMonoMs)) return std::nullopt;
        record_emitted(ev, nowMonoMs);

        if (kind == HapticKind::Continuous) {
            mContinuousActive = true;
            mContinuousStartMs = nowMonoMs;
            mContinuousEndMs = nowMonoMs + durationMs;
        } else {
            mContinuousActive = false;
        }
        return ev;
    }

    if (msg == kPrefixOff || msg.rfind("Vibrator off ", 0) == 0) {
        mLastAidlAmp = -1.0;
        if (!mContinuousActive) {
            return std::nullopt;
        }
        mContinuousActive = false;
        // Only emit STOP if this off corresponds to the active continuous vibration
        // (either early cancel or natural completion within a small grace window).
        if (nowMonoMs > mContinuousEndMs + kStopGraceAfterEndMs) {
            return std::nullopt;
        }
        HapticEvent ev{};
        ev.kind        = HapticKind::Stop;
        ev.intensity   = 0;
        ev.sharpness   = 0;
        ev.usage       = HapticUsage::Unknown;
        ev.duration_ms = 0;
        ev.effect_id   = -1;
        record_emitted(ev, nowMonoMs);
        return ev;
    }

    return std::nullopt;
}

std::optional<HapticEvent> HapticLogParser::feed_line(std::string_view line, uint64_t nowMonoMs)
{
    line = trim_sv(line);
    if (line.empty()) return std::nullopt;
    if (line.rfind("---------", 0) == 0) return std::nullopt;

    if (mMinAcceptEpochMs > 0) {
        uint64_t lineEpochMs = 0;
        if (extract_epoch_ms(line, &lineEpochMs) &&
            lineEpochMs + kEpochReplayTolerance < mMinAcceptEpochMs) {
            return std::nullopt;
        }
    }

    std::string_view msg;
    if (match_tag_message(line, "aidl_vibrator", &msg)) {
        return handle_aidl_line(msg, nowMonoMs);
    }
    if (match_tag_message(line, "VibratorManagerServiceExtImpl", &msg) ||
        match_tag_message(line, "VibratorManagerService", &msg)) {
        handle_manager_line(msg, nowMonoMs);
        return std::nullopt;
    }
    return std::nullopt;
}

}  // namespace recam
