#include "../cli/commands.hpp"

// recam status - machine-readable state, for a UI to poll.

#include <fcntl.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#include <cstdio>

#include "target.hpp"
#include "../common/control.hpp"
#include "../common/shmframe.hpp"
#include "../feed/scmc_server.hpp"

namespace t = recam::target;

static bool read_haptic_sync_enabled()
{
    const int fd = open(recam::ScmcServer::kDefaultHapticControlFile, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return true;
    char buf[16]{};
    const ssize_t n = read(fd, buf, sizeof(buf) - 1);
    close(fd);
    if (n <= 0) return true;
    for (ssize_t i = 0; i < n; ++i) {
        if (buf[i] == ' ' || buf[i] == '\t' || buf[i] == '\r' || buf[i] == '\n') continue;
        return !(buf[i] == '0' || buf[i] == 'f' || buf[i] == 'F' || buf[i] == 'n' || buf[i] == 'N');
    }
    return true;
}

// Read-only and ptrace-free, so polling this can never disturb the camera.
static bool read_at(pid_t pid, uintptr_t addr, void* out, size_t len)
{
    char path[64];
    snprintf(path, sizeof(path), "/proc/%d/mem", pid);
    const int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;

    const ssize_t n = pread(fd, out, len, static_cast<off_t>(addr));
    close(fd);
    return n == static_cast<ssize_t>(len);
}

static bool read_ring(pid_t pid, uint32_t shmFd, recam::ShmHeader* out)
{
    char path[64];
    snprintf(path, sizeof(path), "/proc/%d/fd/%u", pid, shmFd);
    const int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;

    const ssize_t n = pread(fd, out, sizeof(*out), 0);
    close(fd);
    return n == static_cast<ssize_t>(sizeof(*out)) && out->magic == recam::kShmMagic && out->version == recam::kShmVersion;
}

static uint64_t now_ns()
{
    struct timespec ts {};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<uint64_t>(ts.tv_sec) * 1000000000ull + static_cast<uint64_t>(ts.tv_nsec);
}

static const char* yn(bool b) { return b ? "true" : "false"; }

int recam::cli::status()
{
    const uint64_t now = now_ns();
    const pid_t    pid = t::find(t::kProcName);

    printf("{\n");
    printf("  \"now_ns\": %llu,\n", static_cast<unsigned long long>(now));
    // Without root, an uninjected process looks the same as one we cannot see into.
    printf("  \"root\": %s,\n", yn(geteuid() == 0));
    printf("  \"cameraserver\": { \"running\": %s, \"pid\": %d },\n",
           yn(pid > 0), pid > 0 ? pid : 0);

    const pid_t feeder = t::find("recam", "feed");
    printf("  \"feeder\": { \"running\": %s, \"pid\": %d },\n",
           yn(feeder > 0), feeder > 0 ? feeder : 0);
    printf("  \"haptic_sync\": { \"enabled\": %s },\n", yn(read_haptic_sync_enabled()));

    recam::ControlBlock cb{};
    bool haveCb = false;
    uintptr_t ctrlAddr = 0;

    if (pid > 0) {
        ctrlAddr = t::find_control_block(pid);
        if (ctrlAddr && read_at(pid, ctrlAddr, &cb, sizeof(cb)))
            haveCb = (cb.magic == recam::kControlMagic);
    }

    printf("  \"payload\": {\n");
    printf("    \"injected\": %s,\n", yn(haveCb));
    if (haveCb) {
        printf("    \"control_version\": %u,\n", cb.version);
        printf("    \"speaks_version\": %u,\n", recam::kControlVersion);
        printf("    \"active\": %s,\n", yn(cb.active != 0));
        printf("    \"generation\": %u,\n", cb.generation);
        printf("    \"hooks_installed\": %u,\n", cb.hooks_installed);
        printf("    \"owner_pid\": %u,\n", cb.owner_pid);
        printf("    \"owner_base\": \"0x%llx\",\n",
               static_cast<unsigned long long>(cb.owner_base));
        printf("    \"control_addr\": \"0x%llx\"\n",
               static_cast<unsigned long long>(ctrlAddr));
    } else {
        printf("    \"active\": false\n");
    }
    printf("  },\n");

    recam::ShmHeader h{};
    const bool haveRing = haveCb && cb.shm_fd && read_ring(pid, cb.shm_fd, &h);

    // Re-sample: a live feeder can stamp a lane after the clock read at the top.
    const uint64_t nowAge = now_ns();

    printf("  \"ring\": {\n");
    printf("    \"present\": %s", yn(haveRing));
    if (haveRing) {
        printf(",\n    \"version\": %u,\n", h.version);
        printf("    \"speaks_version\": %u,\n", recam::kShmVersion);
        printf("    \"bytes\": %llu,\n", static_cast<unsigned long long>(cb.shm_size));
        printf("    \"lens_filter\": \"%s\",\n", recam::lens_filter_name(h.lensFilter));
        printf("    \"allow_colorbars\": %s,\n", yn(h.allowColorbars != 0));
        printf("    \"substitute_enabled\": %s,\n", yn(h.substituteEnabled != 0));
        printf("    \"rotation_override\": %d,\n", h.rotationOverride);
        printf("    \"mirror_horizontal\": %s,\n", yn(h.mirrorHorizontal != 0));
        printf("    \"sender_rotation_quarters\": %u,\n", h.senderRotationQuarters);
        printf("    \"sender_mirror\": %s,\n", yn(h.senderMirror != 0));
        printf("    \"detected_front_streams\": %llu,\n",
               static_cast<unsigned long long>(h.detectedFrontStreams));
        printf("    \"detected_back_streams\": %llu,\n",
               static_cast<unsigned long long>(h.detectedBackStreams));
        printf("    \"filtered_out_frames\": %llu,\n",
               static_cast<unsigned long long>(h.filteredOutFrames));
        const char* codecName = (h.streamCodec == recam::kStreamCodecH264) ? "H.264"
            : (h.streamCodec == recam::kStreamCodecJpeg ? "JPEG"
            : (h.streamCodec == recam::kStreamCodecRawNv12 ? "RAW NV12"
            : (h.streamCodec == recam::kStreamCodecH265 ? "H.265" : "NONE")));
        char safeIp[40]{};
        memcpy(safeIp, h.clientIp, sizeof(safeIp) - 1);
        safeIp[sizeof(safeIp) - 1] = '\0';
        printf("    \"camera_state\": { \"state\": \"%s\", \"code\": %u, \"active_streams\": %u, "
               "\"target_width\": %u, \"target_height\": %u, \"last_activity_ms\": %llu, \"state_seq\": %u },\n",
               recam::camera_state_name(h.active_camera_state), h.active_camera_state,
               h.active_streams, h.target_width, h.target_height,
               static_cast<unsigned long long>(h.last_activity_ms), h.state_seq);
        printf("    \"stream\": { \"connected\": %s, \"active\": %s, \"codec\": \"%s\", "
               "\"width\": %u, \"height\": %u, \"fps\": %.1f, \"bitrate_kbps\": %u, "
               "\"client_ip\": \"%s\", \"jpeg_warning\": %s },\n",
               yn(h.streamConnected != 0), yn(h.streamActive != 0), codecName,
               h.streamWidth, h.streamHeight,
               static_cast<double>(h.streamFpsX10) / 10.0,
               h.streamBitrateKbps,
               safeIp, yn(h.jpegWarning != 0));
        // Counters are cumulative; poll twice and difference them for a rate.
        printf("    \"published\": %llu,\n", static_cast<unsigned long long>(h.published));
        printf("    \"consumed\": %llu,\n", static_cast<unsigned long long>(h.consumed));
        printf("    \"dropped\": %llu,\n", static_cast<unsigned long long>(h.dropped));
        printf("    \"producer_skipped\": %llu,\n", static_cast<unsigned long long>(h.producerSkipped));
        printf("    \"lanes\": [");

        bool first = true;
        for (uint32_t i = 0; i < recam::kShmLanes; i++) {
            const recam::ShmLane& l = h.lane[i];
            if (!l.reqWidth && !l.width) continue;

            long long ageMs = -1;
            if (l.publishedNs)
                ageMs = (l.publishedNs >= nowAge)
                    ? 0 : static_cast<long long>((nowAge - l.publishedNs) / 1000000ull);

            const char* state = recam::lane_state(l, feeder > 0, nowAge);
            printf("%s\n      { \"index\": %u, \"req_width\": %u, \"req_height\": %u, "
                   "\"width\": %u, \"height\": %u, \"served\": %s, "
                   "\"published\": %llu, \"age_ms\": %lld, \"state\": \"%s\", \"scaled\": %s }",
                   first ? "" : ",", i, l.reqWidth, l.reqHeight, l.width, l.height,
                   yn(strcmp(state, "served") == 0),
                   static_cast<unsigned long long>(l.published), ageMs, state,
                   yn(recam::lane_configured(l) && (l.width != l.reqWidth || l.height != l.reqHeight)));
            first = false;
        }
        printf("%s]\n", first ? "" : "\n    ");
    } else {
        printf("\n");
    }
    printf("  }\n");
    printf("}\n");
    return 0;
}
