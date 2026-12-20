#include "../cli/commands.hpp"

// recam filter / recam clear - hot-updates shared ring control fields without ptrace.

#include <errno.h>
#include <fcntl.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>

#include <cstdio>
#include <cstdlib>

#include "target.hpp"
#include "../common/control.hpp"
#include "../common/shmframe.hpp"

namespace t = recam::target;

namespace {

bool read_control_readonly(pid_t pid, uintptr_t addr, recam::ControlBlock* out)
{
    char path[64];
    snprintf(path, sizeof(path), "/proc/%d/mem", pid);
    const int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    const ssize_t n = pread(fd, out, sizeof(*out), static_cast<off_t>(addr));
    close(fd);
    return n == static_cast<ssize_t>(sizeof(*out)) &&
           out->magic == recam::kControlMagic &&
           out->version == recam::kControlVersion;
}

struct MappedHeader {
    int fd = -1;
    recam::ShmHeader* header = nullptr;

    ~MappedHeader()
    {
        if (header) munmap(header, recam::kShmArenaBase);
        if (fd >= 0) close(fd);
    }
};

bool open_shm_header(MappedHeader* out)
{
    const pid_t pid = t::find(t::kProcName);
    if (pid <= 0) {
        fprintf(stderr, "recam: cameraserver is not running\n");
        return false;
    }
    const uintptr_t ctrlAddr = t::find_control_block(pid);
    if (!ctrlAddr) {
        fprintf(stderr, "recam: payload is not injected\n");
        return false;
    }
    recam::ControlBlock cb{};
    if (!read_control_readonly(pid, ctrlAddr, &cb) || !cb.active || !cb.shm_fd) {
        fprintf(stderr, "recam: payload is not active or ring unavailable\n");
        return false;
    }

    char shmPath[64];
    snprintf(shmPath, sizeof(shmPath), "/proc/%d/fd/%u", pid, cb.shm_fd);
    const int fd = open(shmPath, O_RDWR | O_CLOEXEC);
    if (fd < 0) {
        fprintf(stderr, "recam: open %s failed: %s\n", shmPath, strerror(errno));
        return false;
    }

    void* p = mmap(nullptr, recam::kShmArenaBase, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (p == MAP_FAILED) {
        fprintf(stderr, "recam: mmap ring header failed: %s\n", strerror(errno));
        close(fd);
        return false;
    }

    auto* h = static_cast<recam::ShmHeader*>(p);
    if (h->magic != recam::kShmMagic || h->version != recam::kShmVersion) {
        fprintf(stderr, "recam: ring version mismatch (got v%u, expected v%u)\n",
                h->version, recam::kShmVersion);
        munmap(p, recam::kShmArenaBase);
        close(fd);
        return false;
    }

    out->fd = fd;
    out->header = h;
    return true;
}

}  // namespace

int recam::cli::filter(int argc, char** argv)
{
    if (geteuid() != 0) {
        fprintf(stderr, "Must run as root.\n");
        return 1;
    }
    if (argc != 2) {
        fprintf(stderr, "Usage: recam filter <all|front|back>\n");
        return 2;
    }

    uint32_t mode = recam::kLensFilterAll;
    if (!strcmp(argv[1], "all")) {
        mode = recam::kLensFilterAll;
    } else if (!strcmp(argv[1], "front")) {
        mode = recam::kLensFilterFront;
    } else if (!strcmp(argv[1], "back")) {
        mode = recam::kLensFilterBack;
    } else {
        fprintf(stderr, "Invalid filter mode: %s (expected all, front, or back)\n", argv[1]);
        return 2;
    }

    MappedHeader mapped;
    if (!open_shm_header(&mapped)) return 1;

    __atomic_store_n(&mapped.header->lensFilter, mode, __ATOMIC_RELEASE);
    printf("{\"ok\": true, \"lens_filter\": \"%s\"}\n", recam::lens_filter_name(mode));
    return 0;
}

int recam::cli::enable(int argc, char** argv)
{
    if (geteuid() != 0) {
        fprintf(stderr, "Must run as root.\n");
        return 1;
    }
    if (argc != 2) {
        fprintf(stderr, "Usage: recam enable <0|1>\n");
        return 2;
    }

    uint32_t enabled = 1;
    if (!strcmp(argv[1], "1") || !strcmp(argv[1], "true") || !strcmp(argv[1], "on")) {
        enabled = 1;
    } else if (!strcmp(argv[1], "0") || !strcmp(argv[1], "false") || !strcmp(argv[1], "off")) {
        enabled = 0;
    } else {
        fprintf(stderr, "Invalid enable value: %s (expected 0 or 1)\n", argv[1]);
        return 2;
    }

    MappedHeader mapped;
    if (!open_shm_header(&mapped)) return 1;

    __atomic_store_n(&mapped.header->substituteEnabled, enabled, __ATOMIC_RELEASE);
    if (!enabled) {
        for (uint32_t i = 0; i < recam::kShmLanes; ++i) {
            recam::ShmLane& lane = mapped.header->lane[i];
            __atomic_store_n(&lane.published, 0ull, __ATOMIC_RELEASE);
            __atomic_store_n(&lane.publishedNs, 0ull, __ATOMIC_RELEASE);
        }
    }
    printf("{\"ok\": true, \"substitute_enabled\": %s}\n", enabled ? "true" : "false");
    return 0;
}

int recam::cli::transform(int argc, char** argv)
{
    if (geteuid() != 0) {
        fprintf(stderr, "Must run as root.\n");
        return 1;
    }
    if (argc != 3) {
        fprintf(stderr, "Usage: recam transform <-1|0|90|180|270> <0|1>\n");
        return 2;
    }

    int32_t rot = -1;
    if (!strcmp(argv[1], "auto") || !strcmp(argv[1], "-1")) {
        rot = -1;
    } else {
        char* end = nullptr;
        const long v = strtol(argv[1], &end, 10);
        if (!end || *end != '\0' || (v != 0 && v != 90 && v != 180 && v != 270)) {
            fprintf(stderr, "Invalid rotation: %s (expected -1, 0, 90, 180, or 270)\n", argv[1]);
            return 2;
        }
        rot = static_cast<int32_t>(v);
    }

    uint32_t mirror = 0;
    if (!strcmp(argv[2], "1") || !strcmp(argv[2], "true") || !strcmp(argv[2], "on")) {
        mirror = 1;
    } else if (!strcmp(argv[2], "0") || !strcmp(argv[2], "false") || !strcmp(argv[2], "off")) {
        mirror = 0;
    } else {
        fprintf(stderr, "Invalid mirror value: %s (expected 0 or 1)\n", argv[2]);
        return 2;
    }

    MappedHeader mapped;
    if (!open_shm_header(&mapped)) return 1;

    __atomic_store_n(&mapped.header->rotationOverride, rot, __ATOMIC_RELEASE);
    __atomic_store_n(&mapped.header->mirrorHorizontal, mirror, __ATOMIC_RELEASE);
    printf("{\"ok\": true, \"rotation_override\": %d, \"mirror_horizontal\": %s}\n",
           rot, mirror ? "true" : "false");
    return 0;
}

int recam::cli::clear()
{
    if (geteuid() != 0) {
        fprintf(stderr, "Must run as root.\n");
        return 1;
    }

    MappedHeader mapped;
    if (!open_shm_header(&mapped)) return 1;

    for (uint32_t i = 0; i < recam::kShmLanes; ++i) {
        recam::ShmLane& lane = mapped.header->lane[i];
        __atomic_store_n(&lane.published, 0ull, __ATOMIC_RELEASE);
        __atomic_store_n(&lane.publishedNs, 0ull, __ATOMIC_RELEASE);
    }
    printf("{\"ok\": true, \"cleared\": true}\n");
    return 0;
}
