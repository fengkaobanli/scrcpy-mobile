#include "../cli/commands.hpp"

// recam feed - fills the payload's shared frame ring.

#include <fcntl.h>
#include <signal.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/file.h>
#include <time.h>
#include <unistd.h>
#include <string.h>
#include <errno.h>
#include <arpa/inet.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <sys/socket.h>

#include <cstdio>
#include <cstdlib>
#include <string>
#include <vector>

#include <KittyMemoryMgr.hpp>
#include "target.hpp"
#include "decoder.hpp"
#include "scale.hpp"
#include "scmc_server.hpp"
#include "../common/control.hpp"
#include "../common/shmframe.hpp"
#include "../common/ring_access.hpp"

namespace t = recam::target;
using recam::ShmHeader;
using recam::ShmLane;

static volatile sig_atomic_t g_stop = 0;
static void on_signal(int) { g_stop = 1; }
static void on_reload_signal(int);

static uint64_t now_ns()
{
    struct timespec ts {};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<uint64_t>(ts.tv_sec) * 1000000000ull + static_cast<uint64_t>(ts.tv_nsec);
}

// ---------------------------------------------------------------- control block

// No ptrace: the payload publishes here so a feeder can attach to a live process.
static bool read_control(pid_t pid, uintptr_t addr, recam::ControlBlock* out)
{
    char path[64];
    snprintf(path, sizeof(path), "/proc/%d/mem", pid);
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) { KITTY_LOGE("feed: open %s: %s", path, strerror(errno)); return false; }

    ssize_t n = pread(fd, out, sizeof(*out), static_cast<off_t>(addr));
    close(fd);

    if (n != static_cast<ssize_t>(sizeof(*out))) {
        KITTY_LOGE("feed: short read of the control block");
        return false;
    }
    if (out->magic != recam::kControlMagic) {
        KITTY_LOGE("feed: bad control magic 0x%llx",
                   static_cast<unsigned long long>(out->magic));
        return false;
    }
    if (out->version != recam::kControlVersion) {
        KITTY_LOGE("feed: control block is v%u, this tool speaks v%u - rebuild and "
                   "re-inject the payload.", out->version, recam::kControlVersion);
        return false;
    }
    return true;
}

// ---------------------------------------------------------------- frame source

// Where the UI stages the clip to play; absent means the built-in test pattern.
static const char* const kDefaultSource = "/data/local/tmp/recam_source.mp4";

static recam::VideoDecoder g_decoder;
static bool                g_haveVideo = false;
static bool                g_noTestPattern = false;
static bool                g_hasInitialFilter = false;
static uint32_t            g_initialFilter = recam::kLensFilterAll;
static uint16_t            g_scamListenPort = 0; // 0 = disabled; >0 binds 0.0.0.0:<port> for direct SCAM v1
static uint64_t            g_idleTimeoutNs = 2800ull * 1000 * 1000;
// Brief grace window when a TCP sender disconnects to allow seamless resolution-change reconnects
// without flashing back to the physical camera.
static const uint64_t      kReconnectGraceNs = 350ull * 1000 * 1000;

static void clear_all_lanes(ShmHeader* h)
{
    if (!h) return;
    for (uint32_t i = 0; i < recam::kShmLanes; ++i) {
        recam::ShmLane& l = h->lane[i];
        __atomic_store_n(&l.published, 0ull, __ATOMIC_RELEASE);
        __atomic_store_n(&l.publishedNs, 0ull, __ATOMIC_RELEASE);
    }
}

// Localhost only: reached from a desktop through `adb forward`, never off-device.
static const uint16_t kListenPort = 27183;

static recam::VideoDecoder g_stream;
static bool                g_streamLive = false;
static int                 g_listenFd   = -1;
static int                 g_scamListenFd = -1;
static char                g_clientIp[40] = {0};
static recam::ScmcServer   g_scmcServer;
static bool                g_hapticSyncDefault = true;
static std::string         g_hapticControlFile = recam::ScmcServer::kDefaultHapticControlFile;

static void on_reload_signal(int)
{
    g_scmcServer.notify_config_changed();
}

struct PendingProbe {
    int         fd = -1;
    char        ip[40] = {0};
    const char* sourceName = "";
    uint64_t    acceptedNs = 0;
};
static std::vector<PendingProbe> g_pendingProbes;

static int open_tcp_listener(uint32_t bindAddrHostOrder, uint16_t port, const char* label)
{
    const int fd = socket(AF_INET, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (fd < 0) { KITTY_LOGE("feed: %s socket: %s", label, strerror(errno)); return -1; }

    int on = 1;
    setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &on, sizeof(on));
    // Advertise a large TCP receive window before listen/accept for high-bitrate H.264 & RAW NV12.
    int rcvBuf = 8 * 1024 * 1024;
    setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &rcvBuf, sizeof(rcvBuf));

    sockaddr_in a{};
    a.sin_family      = AF_INET;
    a.sin_addr.s_addr = htonl(bindAddrHostOrder);
    a.sin_port        = htons(port);

    if (bind(fd, reinterpret_cast<sockaddr*>(&a), sizeof(a)) != 0 ||
        listen(fd, 16) != 0) {
        KITTY_LOGE("feed: cannot listen on %s port %u: %s", label, port, strerror(errno));
        close(fd);
        return -1;
    }
    return fd;
}

static void start_listener()
{
    g_listenFd = open_tcp_listener(INADDR_LOOPBACK, kListenPort, "127.0.0.1");
    if (g_listenFd >= 0) {
        KITTY_LOGI("feed: listening on 127.0.0.1:%u (SCAM v1 / SCMC / Annex-B / FLV)", kListenPort);
    }
    if (g_scamListenPort > 0) {
        g_scamListenFd = open_tcp_listener(INADDR_ANY, g_scamListenPort, "0.0.0.0");
        if (g_scamListenFd >= 0) {
            KITTY_LOGI("feed: listening on 0.0.0.0:%u for SCAM v1 video & SCMC control connections",
                       g_scamListenPort);
        }
    }
}

static bool attach_video_client(int fd, const char* ipBuf, const char* sourceName)
{
    int actualRcvBuf = 0;
    socklen_t actualLen = sizeof(actualRcvBuf);
    getsockopt(fd, SOL_SOCKET, SO_RCVBUF, &actualRcvBuf, &actualLen);

    if (g_streamLive) {
        KITTY_LOGI("feed: replacing existing sender (%s) with new %s sender %s (SO_RCVBUF=%d)",
                   g_clientIp[0] ? g_clientIp : "?", sourceName, ipBuf, actualRcvBuf);
        g_stream.close();
        g_streamLive = false;
    } else {
        KITTY_LOGI("feed: %s sender connected from %s (SO_RCVBUF=%d)", sourceName, ipBuf, actualRcvBuf);
    }

    strncpy(g_clientIp, ipBuf, sizeof(g_clientIp) - 1);
    g_clientIp[sizeof(g_clientIp) - 1] = '\0';
    g_streamLive = g_stream.open_stream(fd);
    if (!g_streamLive) {
        close(fd);
        g_clientIp[0] = '\0';
        return false;
    }
    return true;
}

// Peek up to 4 bytes without blocking to route "SCMC" control subscribers separately from video streams.
// Returns 1 if routed to video stream, 0 if routed to SCMC or closed, -1 if still waiting for bytes.
static int try_route_client(int fd, const char* ipBuf, const char* sourceName)
{
    uint8_t peek[4]{};
    const ssize_t n = recv(fd, peek, sizeof(peek), MSG_PEEK | MSG_DONTWAIT);
    if (n == 4) {
        if (memcmp(peek, "SCMC", 4) == 0) {
            g_scmcServer.add_client(fd, ipBuf);
            return 0;
        }
        return attach_video_client(fd, ipBuf, sourceName) ? 1 : 0;
    }
    if (n > 0) {
        if (memcmp(peek, "SCMC", static_cast<size_t>(n)) != 0) {
            return attach_video_client(fd, ipBuf, sourceName) ? 1 : 0;
        }
        return -1;
    }
    if (n == 0) {
        close(fd);
        return 0;
    }
    if (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR) {
        return -1;
    }
    close(fd);
    return 0;
}

static bool accept_from(int listenFd, const char* sourceName)
{
    if (listenFd < 0) return false;
    bool acceptedVideo = false;
    for (int iter = 0; iter < 16; ++iter) {
        sockaddr_in peer{};
        socklen_t peerLen = sizeof(peer);
        const int fd = accept4(listenFd, reinterpret_cast<sockaddr*>(&peer), &peerLen,
                               SOCK_NONBLOCK | SOCK_CLOEXEC);
        if (fd < 0) {
            static int warned = 0;
            if (errno != EAGAIN && errno != EWOULDBLOCK && warned++ < 3)
                KITTY_LOGE("feed: accept4(%s): %s", sourceName, strerror(errno));
            break;
        }

        int one = 1;
        setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
        int rcvBuf = 8 * 1024 * 1024;
        setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &rcvBuf, sizeof(rcvBuf));

        char ipBuf[40] = {0};
        inet_ntop(AF_INET, &peer.sin_addr, ipBuf, sizeof(ipBuf));

        const int routed = try_route_client(fd, ipBuf, sourceName);
        if (routed == 1) {
            acceptedVideo = true;
        } else if (routed == -1) {
            if (g_pendingProbes.size() >= 16) {
                close(g_pendingProbes.front().fd);
                g_pendingProbes.erase(g_pendingProbes.begin());
            }
            PendingProbe p{};
            p.fd = fd;
            strncpy(p.ip, ipBuf, sizeof(p.ip) - 1);
            p.sourceName = sourceName;
            p.acceptedNs = now_ns();
            g_pendingProbes.push_back(p);
        }
    }
    return acceptedVideo;
}

static bool poll_pending_probes()
{
    if (g_pendingProbes.empty()) return false;
    bool acceptedVideo = false;
    const uint64_t now = now_ns();
    constexpr uint64_t kProbeTimeoutNs = 2000ull * 1000 * 1000;

    for (auto it = g_pendingProbes.begin(); it != g_pendingProbes.end(); ) {
        const int routed = try_route_client(it->fd, it->ip, it->sourceName);
        if (routed == 1) {
            acceptedVideo = true;
            it = g_pendingProbes.erase(it);
        } else if (routed == 0) {
            it = g_pendingProbes.erase(it);
        } else if (now > it->acceptedNs && (now - it->acceptedNs) >= kProbeTimeoutNs) {
            KITTY_LOGW("feed: closing silent connection from %s after probe timeout", it->ip);
            close(it->fd);
            it = g_pendingProbes.erase(it);
        } else {
            ++it;
        }
    }
    return acceptedVideo;
}

// Always check listeners even when g_streamLive is true so a fresh sender or SCMC control
// subscriber is accepted immediately without interrupting unrelated connections.
static bool poll_listener()
{
    bool acceptedVideo = false;
    if (accept_from(g_scamListenFd, "SCAM")) acceptedVideo = true;
    if (accept_from(g_listenFd, "local"))    acceptedVideo = true;
    if (poll_pending_probes())               acceptedVideo = true;
    return acceptedVideo;
}

static void produce_pattern(uint8_t* dst, uint32_t w, uint32_t h, uint64_t frameNo)
{
    struct Bar { uint8_t y, u, v; };
    static const Bar kBars[8] = {
        {255,128,128},{226,  0,149},{179,171,  0},{150, 44, 21},
        {105,212,235},{ 76, 85,255},{ 29,255,107},{  0,128,128},
    };

    const uint32_t shift = static_cast<uint32_t>((frameNo * 8) % w);
    uint8_t* y = dst;
    uint8_t* u = y + static_cast<size_t>(w) * h;
    uint8_t* v = u + static_cast<size_t>(w / 2) * (h / 2);

    // Luma: one row is enough, then replicate.
    std::vector<uint8_t> rowY(w);
    for (uint32_t x = 0; x < w; x++)
        rowY[x] = kBars[(((x + shift) % w) * 8) / w].y;
    for (uint32_t r = 0; r < h; r++)
        memcpy(y + static_cast<size_t>(r) * w, rowY.data(), w);

    // A moving marker makes a stalled feed obvious at a glance.
    const uint32_t bs = h / 10;
    const uint32_t bx = static_cast<uint32_t>((frameNo * 7) % (w - bs));
    const uint32_t by = static_cast<uint32_t>((frameNo * 3) % (h - bs));
    for (uint32_t r = by; r < by + bs; r++)
        memset(y + static_cast<size_t>(r) * w + bx, 255, bs);

    // Chroma at half resolution.
    const uint32_t cw = w / 2, ch = h / 2;
    std::vector<uint8_t> rowU(cw), rowV(cw);
    for (uint32_t x = 0; x < cw; x++) {
        const Bar& b = kBars[((((x * 2) + shift) % w) * 8) / w];
        rowU[x] = b.u;
        rowV[x] = b.v;
    }
    for (uint32_t r = 0; r < ch; r++) {
        memcpy(u + static_cast<size_t>(r) * cw, rowU.data(), cw);
        memcpy(v + static_cast<size_t>(r) * cw, rowV.data(), cw);
    }
}

// A lane nobody has asked about for this long is handed back to the free pool.
static const uint64_t kLaneIdleNs = 2ull * 1000 * 1000 * 1000;

// Answer new size requests and retire abandoned lanes.
static void service_lanes(ShmHeader* h, uint64_t nowN)
{
    for (uint32_t i = 0; i < recam::kShmLanes; i++) {
        recam::ShmLane& l = h->lane[i];
        // Fast path only reads atomic metadata. Exclusive access is needed for
        // reconfiguration, never for normal publications or camera copies.
        const uint32_t requested = __atomic_load_n(&l.reqWidth, __ATOMIC_ACQUIRE);
        if (!requested) continue;
        const uint64_t stamp = __atomic_load_n(&l.reqNs, __ATOMIC_ACQUIRE);
        const bool idle = nowN > stamp && nowN - stamp > kLaneIdleNs;
        if (!idle && __atomic_load_n(&l.width, __ATOMIC_ACQUIRE) != 0) continue;
        recam::RingWrite access(&l.access, recam::kWriter + 1);
        if (!access) continue;
        const uint32_t rw = l.reqWidth, rh = l.reqHeight;
        if (!rw || !rh) continue;
        const uint64_t current = __atomic_load_n(&l.reqNs, __ATOMIC_ACQUIRE);
        if (nowN > current && nowN - current > kLaneIdleNs) {
            KITTY_LOGI("feed: retiring lane %u (%ux%u), nobody is asking", i, rw, rh);
            l.published = 0;
            __atomic_store_n(&l.width, 0u, __ATOMIC_RELEASE); l.height = 0; l.bufBytes = 0;
            l.reqHeight = 0;
            __atomic_store_n(&l.reqWidth, 0u, __ATOMIC_RELEASE);
            continue;
        }

        if (recam::lane_configured(l)) continue;

        uint32_t storedW, storedH;
        if (!recam::lane_geometry(rw, rh, storedW, storedH)) {
            // Invalid geometry is rejected before lane claims by the payload.
            // Avoid per-frame warnings if a malformed request nevertheless arrives.
            continue;
        }

        l.published = 0;
        l.publishedNs = 0;
        l.bufBytes  = recam::lane_frame_bytes(storedW, storedH);
        l.height    = storedH;
        __atomic_store_n(&l.width, storedW, __ATOMIC_RELEASE);
        KITTY_LOGI("feed: lane %u now serving %ux%u from %ux%u stored pixels",
                   i, rw, rh, storedW, storedH);
    }
}

// ---------------------------------------------------------------- main

enum class Outcome { Stopped, Reattach, Error };

static Outcome attach_and_feed()
{
    const pid_t pid = t::find(t::kProcName);
    if (pid <= 0) { KITTY_LOGE("feed: %s is not running.", t::kProcName); return Outcome::Error; }

    const uintptr_t ctrlAddr = t::find_control_block(pid);
    if (!ctrlAddr) {
        KITTY_LOGE("feed: no payload loaded in %s. Run recam inject first.", t::kProcName);
        return Outcome::Error;
    }

    recam::ControlBlock cb{};
    if (!read_control(pid, ctrlAddr, &cb)) return Outcome::Error;
    if (!cb.shm_fd || !cb.shm_size) {
        KITTY_LOGE("feed: the payload published no frame ring.");
        return Outcome::Error;
    }

    // Opening this path yields a new fd to the same object; no fd passing needed.
    char shmPath[64];
    snprintf(shmPath, sizeof(shmPath), "/proc/%d/fd/%u", pid, cb.shm_fd);
    int fd = open(shmPath, O_RDWR | O_CLOEXEC);
    if (fd < 0) {
        KITTY_LOGE("feed: open %s: %s", shmPath, strerror(errno));
        return Outcome::Error;
    }

    // Independent opens of the same ring must not publish concurrently. Keep
    // the lock for this attachment; the kernel releases it on SIGKILL.
    if (flock(fd, LOCK_EX | LOCK_NB) != 0) {
        KITTY_LOGE("feed: another producer owns this frame ring");
        close(fd);
        return Outcome::Error;
    }
    struct RingFd { int fd; ~RingFd() { close(fd); } } ringFd{fd};
    void* base = mmap(nullptr, cb.shm_size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (base == MAP_FAILED) { KITTY_LOGE("feed: mmap: %s", strerror(errno)); return Outcome::Error; }

    ShmHeader* h = static_cast<ShmHeader*>(base);
    if (h->magic != recam::kShmMagic || h->version != recam::kShmVersion ||
        h->laneCount != recam::kShmLanes || cb.shm_size != recam::shm_total_bytes()) {
        KITTY_LOGE("feed: bad ring magic/version");
        munmap(base, cb.shm_size);
        return Outcome::Error;
    }

    recam::recover_dead_producer(*h);
    __atomic_store_n(&h->allowColorbars, g_noTestPattern ? 0u : 1u, __ATOMIC_RELEASE);
    if (g_hasInitialFilter) {
        __atomic_store_n(&h->lensFilter, g_initialFilter, __ATOMIC_RELEASE);
    }
    if (g_noTestPattern) {
        clear_all_lanes(h);
    }
    g_scmcServer.set_shm_header(h);

    // Desktop verifies this acknowledgement against recam status before reporting
    // success. Keep stdout available even when platform logcat omits an error.
    printf("RECAM_FEED_READY pid=%d generation=%u mode=%s\n",
           getpid(), cb.generation, g_noTestPattern ? "passthrough" : "pattern");
    fflush(stdout);

    KITTY_LOGI("feed: attached to %s (pid %d) ring, %llu bytes, %u lanes (filter=%s)",
               t::kProcName, pid, static_cast<unsigned long long>(cb.shm_size),
               h->laneCount, recam::lens_filter_name(h->lensFilter));
    KITTY_LOGI("feed: source = %s, plus anything that connects. Ctrl-C to stop.",
               g_noTestPattern ? "live TCP only (idle passthrough)"
                               : (g_haveVideo ? "decoded video" : "built-in test pattern"));

    uint64_t frameNo = 0;
    uint64_t lastLog = 0;
    uint64_t lastCheck = now_ns();
    uint64_t deadline = now_ns();
    uint64_t lastLiveFrameNs = deadline;
    uint64_t disconnectedNs = 0;
    uint64_t fpsWindowStartNs = deadline;
    uint32_t fpsWindowFrames = 0;
    uint32_t currentFpsX10 = 0;
    bool     hasLivePublished = false;
    Outcome out = Outcome::Stopped;

    const uint64_t intervalNs = g_haveVideo
        ? static_cast<uint64_t>(g_decoder.frame_interval_us()) * 1000ull
        : 33333000ull;

    while (!g_stop) {
        service_lanes(h, now_ns());

        const bool acceptedNew = poll_listener();
        if (acceptedNew) {
            const uint64_t tNow = now_ns();
            lastLiveFrameNs = tNow;
            disconnectedNs = 0;
            fpsWindowStartNs = tNow;
            fpsWindowFrames = 0;
            currentFpsX10 = 0;
            strncpy(h->clientIp, g_clientIp, sizeof(h->clientIp) - 1);
            h->clientIp[sizeof(h->clientIp) - 1] = '\0';
        }

        // One decode feeds every lane; only the scale is paid per size.
        recam::SrcFrame src;
        bool haveSrc = false;
        recam::VideoDecoder* used = nullptr;

        if (g_streamLive) {
            haveSrc = g_stream.next(&src);
            if (haveSrc) {
                used = &g_stream;
                const uint64_t tNow = now_ns();
                lastLiveFrameNs = tNow;
                deadline = tNow;
                fpsWindowFrames++;
                if (tNow > fpsWindowStartNs && tNow - fpsWindowStartNs >= 1000000000ull) {
                    const uint64_t elapsedMs = (tNow - fpsWindowStartNs) / 1000000ull;
                    if (elapsedMs > 0) {
                        currentFpsX10 = static_cast<uint32_t>((fpsWindowFrames * 10000ull) / elapsedMs);
                    }
                    fpsWindowStartNs = tNow;
                    fpsWindowFrames = 0;
                }
            }
            // A returned frame owns pointers into the decoder: close only after
            // scaling it, even when EOF arrived in the same pump.
            if (g_stream.stream_ended() && !haveSrc) {
                KITTY_LOGI("feed: the sender hung up; %s",
                           g_noTestPattern ? "clearing lanes after reconnect grace" : "falling back");
                g_stream.close();
                g_streamLive = false;
                g_clientIp[0] = '\0';
                disconnectedNs = now_ns();
                deadline = disconnectedNs;
                currentFpsX10 = 0;
            }
        }
        const uint64_t now = now_ns();
        const bool fallbackDue = !g_noTestPattern && !haveSrc && (!g_streamLive ||
            (now - lastLiveFrameNs >= 2000000000ull && now >= deadline));
        if (fallbackDue && g_streamLive && now > deadline + intervalNs)
            deadline = now; // restart the fallback clock after a live gap
        if (fallbackDue && g_haveVideo) {
            haveSrc = g_decoder.next(&src);
            if (haveSrc) used = &g_decoder;
        }

        if (g_noTestPattern && !haveSrc) {
            const uint64_t lastAct = g_streamLive
                ? std::max(lastLiveFrameNs, g_stream.last_activity_ns())
                : lastLiveFrameNs;
            const bool reconnectExpired = hasLivePublished && !g_streamLive && disconnectedNs != 0 &&
                (now > disconnectedNs && now - disconnectedNs >= kReconnectGraceNs);
            const bool liveIdleExpired = g_streamLive &&
                (now > lastAct && now - lastAct >= g_idleTimeoutNs);
            if (reconnectExpired || liveIdleExpired) {
                clear_all_lanes(h);
                hasLivePublished = false;
                disconnectedNs = 0;
                currentFpsX10 = 0;
                if (liveIdleExpired) {
                    KITTY_LOGI("feed: closing idle stream after %llu ms without frames/heartbeat",
                               static_cast<unsigned long long>(g_idleTimeoutNs / 1000000ull));
                    g_stream.close();
                    g_streamLive = false;
                    g_clientIp[0] = '\0';
                } else {
                    KITTY_LOGI("feed: idle passthrough active (reason=sender_disconnected)");
                }
            }
        }

        // Update live telemetry in shared header for Android UI & notification.
        const bool subEnabled = __atomic_load_n(&h->substituteEnabled, __ATOMIC_ACQUIRE) != 0;
        const bool streamActiveNow = g_streamLive && subEnabled &&
            (now <= std::max(lastLiveFrameNs, g_stream.last_activity_ns()) + g_idleTimeoutNs);
        __atomic_store_n(&h->streamConnected, g_streamLive ? 1u : 0u, __ATOMIC_RELEASE);
        __atomic_store_n(&h->streamActive, streamActiveNow ? 1u : 0u, __ATOMIC_RELEASE);
        __atomic_store_n(&h->streamCodec, g_streamLive ? g_stream.stream_codec() : 0u, __ATOMIC_RELEASE);
        __atomic_store_n(&h->streamWidth, g_streamLive ? static_cast<uint32_t>(g_stream.width()) : 0u, __ATOMIC_RELEASE);
        __atomic_store_n(&h->streamHeight, g_streamLive ? static_cast<uint32_t>(g_stream.height()) : 0u, __ATOMIC_RELEASE);
        __atomic_store_n(&h->streamFpsX10, streamActiveNow ? currentFpsX10 : 0u, __ATOMIC_RELEASE);
        __atomic_store_n(&h->streamBitrateKbps, streamActiveNow ? g_stream.bitrate_kbps() : 0u, __ATOMIC_RELEASE);
        __atomic_store_n(&h->jpegWarning, (g_streamLive && g_stream.saw_jpeg()) ? 1u : 0u, __ATOMIC_RELEASE);
        __atomic_store_n(&h->senderRotationQuarters, g_streamLive ? g_stream.sender_rotation_quarters() : 0u, __ATOMIC_RELEASE);
        __atomic_store_n(&h->senderMirror, (g_streamLive && g_stream.sender_mirror()) ? 1u : 0u, __ATOMIC_RELEASE);
        if (!g_streamLive) h->clientIp[0] = '\0';

        // A live stream with no new output leaves the last publication intact.
        // Never replace it with a pattern merely because decoding is asynchronous.
        const bool publishFrame = (haveSrc && subEnabled) || fallbackDue;
        uint32_t served = 0;
        for (uint32_t i = 0; publishFrame && i < recam::kShmLanes; i++) {
            recam::ShmLane& l = h->lane[i];
            // Only this feeder configures an occupied lane; the payload claims
            // free lanes but never edits a served lane's geometry.
            const uint32_t lw = l.width, lh = l.height;
            if (!recam::lane_configured(l)) continue;

            recam::RingPublication publication(l);
            if (!publication.seq) {
                __atomic_add_fetch(&h->producerSkipped, 1, __ATOMIC_RELAXED);
                continue; // preserve the last complete frame; never wait on a reader
            }
            uint8_t* buf = static_cast<uint8_t*>(base) + l.dataOffset +
                           publication.slot * l.bufBytes;

            if (haveSrc) {
                if (!recam::scale_to_i420(src, buf, lw, lh)) continue;
            } else {
                produce_pattern(buf, lw, lh, frameNo);
            }

            // Publish only after the pixels are in place.
            const uint64_t publishedNs = now_ns();
            publication.publish(publishedNs);
            served++;
        }
        if (used) used->release();
        if (haveSrc && served > 0) hasLivePublished = true;

        if (publishFrame) frameNo++;
        if (g_streamLive && g_stream.stream_ended()) {
            g_stream.close();
            g_streamLive = false;
            disconnectedNs = now_ns();
            deadline = disconnectedNs;
        }
        if (g_streamLive && fallbackDue) {
            deadline += intervalNs;
            const uint64_t after = now_ns();
            if (deadline < after) deadline = after;
        }
        __atomic_add_fetch(&h->published, served, __ATOMIC_RELAXED);

        // A re-injected payload creates a new memfd; this mapping goes stale.
        if (now_ns() - lastCheck > 1000000000ull) {
            lastCheck = now_ns();
            recam::ControlBlock cur{};
            if (!read_control(pid, ctrlAddr, &cur) || cur.shm_fd != cb.shm_fd || cur.generation != cb.generation) {
                KITTY_LOGW("feed: the payload republished its ring - re-attaching.");
                out = Outcome::Reattach;
                break;
            }
        }

        if (now_ns() - lastLog > 5ull * 1000000000ull) {
            lastLog = now_ns();
            KITTY_LOGI("feed: %llu published, %llu consumed, %llu dropped, %u lane(s) live (filter=%s)",
                       static_cast<unsigned long long>(h->published),
                       static_cast<unsigned long long>(h->consumed),
                       static_cast<unsigned long long>(h->dropped), served,
                       recam::lens_filter_name(h->lensFilter));
        }

        if (g_streamLive) {
            // Socket readiness wakes us immediately; codec output is checked with
            // a 2 ms poll timeout. Live publication is not tied to the file tick.
            if (!haveSrc) g_stream.wait_stream(2);
            continue;
        }

        if (g_noTestPattern) {
            // Event-driven idle wait: sleep up to 750ms on all listening & pending probe sockets
            // so idle wakeups drop from 50/s to ~1.3/s while new TCP connections still wake
            // poll() with 0ms added latency and cameraserver health checks remain ~1s responsive.
            int idlePollMs = 750;
            if (!g_pendingProbes.empty()) {
                idlePollMs = 50;
            } else if (hasLivePublished && disconnectedNs != 0) {
                const uint64_t tNow = now_ns();
                if (tNow >= disconnectedNs + kReconnectGraceNs) {
                    idlePollMs = 10;
                } else {
                    const uint64_t remMs = (disconnectedNs + kReconnectGraceNs - tNow) / 1000000ull;
                    idlePollMs = static_cast<int>(std::max<uint64_t>(10ull, std::min<uint64_t>(50ull, remMs)));
                }
            }
            std::vector<pollfd> pfds;
            pfds.reserve(2 + g_pendingProbes.size());
            if (g_scamListenFd >= 0) pfds.push_back({g_scamListenFd, POLLIN, 0});
            if (g_listenFd >= 0)     pfds.push_back({g_listenFd, POLLIN, 0});
            for (const auto& p : g_pendingProbes) {
                pfds.push_back({p.fd, POLLIN, 0});
            }
            if (!pfds.empty()) poll(pfds.data(), pfds.size(), idlePollMs);
            else               usleep(static_cast<useconds_t>(idlePollMs) * 1000u);
            continue;
        }

        // File/pattern playback follows the source frame interval.
        deadline += intervalNs;
        const uint64_t after = now_ns();
        if (deadline > after) usleep(static_cast<useconds_t>((deadline - after) / 1000));
        else                  deadline = after;   // behind: drop the debt, do not spiral
    }

    g_scmcServer.set_shm_header(nullptr);
    if (g_noTestPattern) {
        clear_all_lanes(h);
        __atomic_store_n(&h->streamConnected, 0u, __ATOMIC_RELEASE);
        __atomic_store_n(&h->streamActive, 0u, __ATOMIC_RELEASE);
        __atomic_store_n(&h->streamFpsX10, 0u, __ATOMIC_RELEASE);
        __atomic_store_n(&h->streamBitrateKbps, 0u, __ATOMIC_RELEASE);
        __atomic_store_n(&h->jpegWarning, 0u, __ATOMIC_RELEASE);
        h->clientIp[0] = '\0';
    }
    munmap(base, cb.shm_size);
    if (out == Outcome::Stopped)
        KITTY_LOGI("feed: stopping after %llu frames (%s).",
                   static_cast<unsigned long long>(frameNo),
                   g_noTestPattern ? "physical camera passthrough restored"
                                   : "payload falls back to colour bars");
    return out;
}

int recam::cli::feed(int argc, char** argv)
{
    if (getuid() != 0) { KITTY_LOGE("Must run as root."); return 1; }

    // Install SIGINT/SIGTERM without SA_RESTART so long-timeout idle poll() interrupts immediately.
    struct sigaction sa {};
    sa.sa_handler = on_signal;
    sigemptyset(&sa.sa_mask);
    sa.sa_flags = 0;
    sigaction(SIGINT, &sa, nullptr);
    sigaction(SIGTERM, &sa, nullptr);
    struct sigaction saReload {};
    saReload.sa_handler = on_reload_signal;
    sigemptyset(&saReload.sa_mask);
    saReload.sa_flags = SA_RESTART;
    sigaction(SIGUSR1, &saReload, nullptr);
    signal(SIGHUP, SIG_IGN);
    signal(SIGPIPE, SIG_IGN);

    g_noTestPattern = false;
    g_hasInitialFilter = false;
    g_initialFilter = recam::kLensFilterAll;
    g_scamListenPort = 0;
    g_idleTimeoutNs = 2800ull * 1000 * 1000;
    g_hapticSyncDefault = true;
    g_hapticControlFile = recam::ScmcServer::kDefaultHapticControlFile;
    const char* src = nullptr;

    for (int i = 1; i < argc; ++i) {
        if (!strcmp(argv[i], "--no-test-pattern") || !strcmp(argv[i], "--passthrough")) {
            g_noTestPattern = true;
        } else if (!strcmp(argv[i], "--filter") && i + 1 < argc) {
            const char* f = argv[++i];
            if (!strcmp(f, "front"))      { g_initialFilter = recam::kLensFilterFront; g_hasInitialFilter = true; }
            else if (!strcmp(f, "back"))  { g_initialFilter = recam::kLensFilterBack;  g_hasInitialFilter = true; }
            else if (!strcmp(f, "all"))   { g_initialFilter = recam::kLensFilterAll;   g_hasInitialFilter = true; }
            else { fprintf(stderr, "feed: unknown filter '%s'\n", f); return 2; }
        } else if (!strcmp(argv[i], "--scam-port") && i + 1 < argc) {
            const long p = strtol(argv[++i], nullptr, 10);
            if (p >= 1024 && p <= 65535) g_scamListenPort = static_cast<uint16_t>(p);
            else { fprintf(stderr, "feed: invalid --scam-port '%ld'\n", p); return 2; }
        } else if (!strcmp(argv[i], "--idle-timeout-ms") && i + 1 < argc) {
            const long ms = strtol(argv[++i], nullptr, 10);
            if (ms >= 200 && ms <= 60000) g_idleTimeoutNs = static_cast<uint64_t>(ms) * 1000000ull;
        } else if (!strcmp(argv[i], "--haptic-sync") && i + 1 < argc) {
            const char* v = argv[++i];
            if (!strcmp(v, "1") || !strcmp(v, "true") || !strcmp(v, "on"))       g_hapticSyncDefault = true;
            else if (!strcmp(v, "0") || !strcmp(v, "false") || !strcmp(v, "off")) g_hapticSyncDefault = false;
            else { fprintf(stderr, "feed: invalid --haptic-sync '%s'\n", v); return 2; }
        } else if (!strcmp(argv[i], "--haptic-control-file") && i + 1 < argc) {
            g_hapticControlFile = argv[++i];
        } else if (argv[i][0] == '-') {
            fprintf(stderr, "feed: unknown option '%s'\n", argv[i]);
            return 2;
        } else {
            src = argv[i];
        }
    }

    if (!g_noTestPattern) {
        const char* fileSrc = src ? src : kDefaultSource;
        if (access(fileSrc, R_OK) == 0) {
            g_haveVideo = g_decoder.open(fileSrc);
            if (!g_haveVideo)
                KITTY_LOGW("feed: %s could not be decoded; using the test pattern.", fileSrc);
        } else {
            KITTY_LOGI("feed: no %s; using the test pattern.", fileSrc);
        }
    } else {
        g_haveVideo = false;
        KITTY_LOGI("feed: --no-test-pattern enabled; physical camera passthrough when idle.");
    }
    start_listener();
    if (g_listenFd < 0 && g_scamListenFd < 0) {
        fprintf(stderr, "feed: could not listen on port %u; see device log\n", kListenPort);
        g_decoder.close();
        return 1;
    }
    g_scmcServer.configure_haptic(g_hapticSyncDefault, g_hapticControlFile);
    g_scmcServer.start();

    int rc = 0;
    while (!g_stop) {
        const Outcome o = attach_and_feed();
        if (o == Outcome::Stopped) break;
        if (o == Outcome::Error)   { rc = 1; break; }
        usleep(200000);   // the payload was just re-injected; let it settle
    }

    g_scmcServer.stop();
    for (auto& p : g_pendingProbes) {
        if (p.fd >= 0) close(p.fd);
    }
    g_pendingProbes.clear();
    g_stream.close();
    g_decoder.close();
    if (g_listenFd >= 0) close(g_listenFd);
    if (g_scamListenFd >= 0) close(g_scamListenFd);
    return rc;
}
