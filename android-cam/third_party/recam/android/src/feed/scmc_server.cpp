#include "scmc_server.hpp"

#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <signal.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#include <algorithm>
#include <KittyUtils.hpp>

namespace recam {

namespace {

constexpr uint64_t kPollIntervalMs          = 50ull;
constexpr uint64_t kIdlePollIntervalMs      = 750ull;  // Low-power idle poll when no SCMC clients are connected
constexpr uint64_t kConfigCheckIntervalMs   = 500ull;  // Fallback stat() poll in addition to instant SIGUSR1 wake
constexpr uint64_t kLogcatRestartBackoffMs  = 500ull;
constexpr uint64_t kActivateDebounceMs      = 80ull;   // <= 100-150ms fast wake & lens switch
constexpr uint64_t kIdleDebounceMs          = 1600ull; // ~1.5-2.0s hold before emitting IDLE
constexpr uint64_t kActivityTimeoutMs       = 1800ull; // ~1.8-2.0s fallback when disconnect hook missed
constexpr size_t   kMaxClients              = 32;
constexpr size_t   kMaxRxBytes              = 4096;
constexpr size_t   kMaxTxBytes              = 64 * 1024;
constexpr size_t   kMaxLogcatLineBufBytes   = 64 * 1024;

uint64_t mono_ms()
{
    struct timespec ts {};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<uint64_t>(ts.tv_sec) * 1000ull + static_cast<uint64_t>(ts.tv_nsec) / 1000000ull;
}

uint64_t realtime_epoch_ms()
{
    struct timespec ts {};
    clock_gettime(CLOCK_REALTIME, &ts);
    return static_cast<uint64_t>(ts.tv_sec) * 1000ull + static_cast<uint64_t>(ts.tv_nsec) / 1000000ull;
}

uint16_t clamp_u16(uint32_t v)
{
    return (v > 0xFFFFu) ? 0xFFFFu : static_cast<uint16_t>(v);
}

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

bool parse_bool_file(const char* path, bool defaultVal)
{
    const int fd = ::open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return defaultVal;
    char buf[32]{};
    const ssize_t n = ::read(fd, buf, sizeof(buf) - 1);
    ::close(fd);
    if (n <= 0) return defaultVal;
    for (ssize_t i = 0; i < n; ++i) {
        const char ch = buf[i];
        if (ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n') continue;
        if (ch == '0' || ch == 'f' || ch == 'F' || ch == 'n' || ch == 'N') return false;
        if (ch == '1' || ch == 't' || ch == 'T' || ch == 'y' || ch == 'Y') return true;
        break;
    }
    return defaultVal;
}

}  // namespace

ScmcServer::~ScmcServer()
{
    stop();
}

void ScmcServer::configure_haptic(bool initialEnabled, std::string controlFilePath)
{
    mHapticDefaultEnabled = initialEnabled;
    mHapticEnabled = initialEnabled;
    mHapticControlFile = std::move(controlFilePath);
    mHasControlStat = false;
}

void ScmcServer::notify_config_changed()
{
    mConfigDirty.store(true, std::memory_order_release);
    const int fd = mWakeWriteFd.load(std::memory_order_acquire);
    if (fd >= 0) {
        const uint8_t b = 2;
        const ssize_t ignored = ::write(fd, &b, 1);
        (void)ignored;
    }
}

void ScmcServer::start()
{
    if (mRunning.exchange(true)) return;
    if (pipe2(mWakePipe, O_NONBLOCK | O_CLOEXEC) != 0) {
        mWakePipe[0] = mWakePipe[1] = -1;
    }
    mWakeWriteFd.store(mWakePipe[1], std::memory_order_release);
    mThread = std::thread(&ScmcServer::run_loop, this);
    KITTY_LOGI("scmc: control server started (poll=%llums, wakeDebounce=%llums, idleDebounce=%llums, timeout=%llums, hapticDefault=%s, hapticCtrl=%s)",
               static_cast<unsigned long long>(kPollIntervalMs),
               static_cast<unsigned long long>(kActivateDebounceMs),
               static_cast<unsigned long long>(kIdleDebounceMs),
               static_cast<unsigned long long>(kActivityTimeoutMs),
               mHapticDefaultEnabled ? "on" : "off",
               mHapticControlFile.empty() ? "none" : mHapticControlFile.c_str());
}

void ScmcServer::stop()
{
    if (!mRunning.exchange(false)) return;
    wake();
    if (mThread.joinable()) {
        mThread.join();
    }
    {
        std::lock_guard<std::mutex> lock(mMutex);
        for (auto& c : mClients) close_client(c);
        mClients.clear();
        for (auto& c : mIncoming) close_client(c);
        mIncoming.clear();
        mShm = nullptr;
    }
    mWakeWriteFd.store(-1, std::memory_order_release);
    if (mWakePipe[0] >= 0) { ::close(mWakePipe[0]); mWakePipe[0] = -1; }
    if (mWakePipe[1] >= 0) { ::close(mWakePipe[1]); mWakePipe[1] = -1; }
    KITTY_LOGI("scmc: control server stopped");
}

void ScmcServer::set_shm_header(ShmHeader* header)
{
    {
        std::lock_guard<std::mutex> lock(mMutex);
        mShm = header;
    }
    wake();
}

void ScmcServer::add_client(int fd, const char* peerIp)
{
    if (fd < 0) return;

    const int fl = fcntl(fd, F_GETFL, 0);
    fcntl(fd, F_SETFL, (fl < 0 ? 0 : fl) | O_NONBLOCK);
    int one = 1;
    setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));

    Client c{};
    c.fd = fd;
    c.peerIp = (peerIp && peerIp[0]) ? peerIp : "unknown";
    c.rxBuf.reserve(128);
    c.txBuf.reserve(256);

    bool rejected = false;
    {
        std::lock_guard<std::mutex> lock(mMutex);
        if (!mRunning.load() || (mClients.size() + mIncoming.size()) >= kMaxClients) {
            rejected = true;
        } else {
            mIncoming.push_back(std::move(c));
        }
    }
    if (rejected) {
        KITTY_LOGW("scmc: rejecting control client %s (pool full or stopped)",
                   peerIp ? peerIp : "?");
        ::close(fd);
        return;
    }
    KITTY_LOGI("scmc: control client connected from %s (fd=%d)",
               peerIp ? peerIp : "unknown", fd);
    wake();
}

size_t ScmcServer::subscriber_count() const
{
    std::lock_guard<std::mutex> lock(mMutex);
    size_t n = 0;
    for (const auto& c : mClients) {
        if (c.subscribed) n++;
    }
    return n;
}

bool ScmcServer::has_subscribed_clients_locked() const
{
    for (const auto& c : mClients) {
        if (c.subscribed) return true;
    }
    return false;
}

void ScmcServer::wake()
{
    const int fd = mWakeWriteFd.load(std::memory_order_acquire);
    if (fd >= 0) {
        const uint8_t b = 1;
        const ssize_t ignored = ::write(fd, &b, 1);
        (void)ignored;
    }
}

void ScmcServer::drain_wake()
{
    if (mWakePipe[0] < 0) return;
    uint8_t buf[64];
    while (::read(mWakePipe[0], buf, sizeof(buf)) > 0) {}
}

void ScmcServer::close_client(Client& c)
{
    if (c.fd >= 0) {
        ::close(c.fd);
        c.fd = -1;
    }
}

void ScmcServer::enqueue_state_event(Client& c, const CameraSnapshot& snap, uint32_t seq)
{
    uint8_t pkt[kStateEventBytes]{};
    pkt[0] = 'S';
    pkt[1] = 'C';
    pkt[2] = 'M';
    pkt[3] = 'C';
    pkt[4] = kVersion;
    pkt[5] = kEvtCameraState;
    write_be16(pkt + 6, 12u); // payload_len = 12
    pkt[8] = snap.state;
    pkt[9] = kFlagLensFilterApplied;
    const uint16_t w = (snap.state == kCameraStateIdle) ? 0u : snap.width;
    const uint16_t h = (snap.state == kCameraStateIdle) ? 0u : snap.height;
    const uint16_t s = (snap.state == kCameraStateIdle) ? 0u : snap.activeStreams;
    write_be16(pkt + 10, w);
    write_be16(pkt + 12, h);
    write_be16(pkt + 14, s);
    write_be32(pkt + 16, seq);

    c.txBuf.insert(c.txBuf.end(), pkt, pkt + sizeof(pkt));
}

void ScmcServer::enqueue_haptic_event(Client& c, const HapticEvent& ev, uint32_t seq)
{
    uint8_t pkt[kHapticEventBytes]{};
    encode_haptic_event(pkt, ev, seq);
    c.txBuf.insert(c.txBuf.end(), pkt, pkt + sizeof(pkt));
}

void ScmcServer::enqueue_pong(Client& c)
{
    uint8_t pkt[kHeaderBytes] = {'S', 'C', 'M', 'C', kVersion, kCmdPong, 0x00, 0x00};
    c.txBuf.insert(c.txBuf.end(), pkt, pkt + sizeof(pkt));
}

bool ScmcServer::flush_client_tx(Client& c)
{
    while (c.txOff < c.txBuf.size()) {
        const ssize_t n = ::send(c.fd, c.txBuf.data() + c.txOff,
                                 c.txBuf.size() - c.txOff, MSG_NOSIGNAL | MSG_DONTWAIT);
        if (n > 0) {
            c.txOff += static_cast<size_t>(n);
            continue;
        }
        if (n < 0 && errno == EINTR) continue;
        if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) break;
        return false;
    }
    if (c.txOff >= c.txBuf.size()) {
        c.txBuf.clear();
        c.txOff = 0;
    } else if (c.txOff >= 4096) {
        c.txBuf.erase(c.txBuf.begin(), c.txBuf.begin() + static_cast<ptrdiff_t>(c.txOff));
        c.txOff = 0;
    }
    return c.txBuf.size() <= kMaxTxBytes;
}

bool ScmcServer::handle_client_rx(Client& c)
{
    uint8_t tmp[512];
    for (;;) {
        const ssize_t n = ::recv(c.fd, tmp, sizeof(tmp), MSG_DONTWAIT);
        if (n > 0) {
            if (c.rxBuf.size() + static_cast<size_t>(n) > kMaxRxBytes) {
                KITTY_LOGW("scmc: client %s exceeded rx buffer limit; closing", c.peerIp.c_str());
                return false;
            }
            c.rxBuf.insert(c.rxBuf.end(), tmp, tmp + n);
            continue;
        }
        if (n == 0) return false;
        if (errno == EINTR) continue;
        if (errno == EAGAIN || errno == EWOULDBLOCK) break;
        return false;
    }

    size_t consumed = 0;
    while (c.rxBuf.size() - consumed >= kHeaderBytes) {
        const uint8_t* hdr = c.rxBuf.data() + consumed;
        if (memcmp(hdr, "SCMC", 4) != 0) {
            KITTY_LOGW("scmc: bad magic from %s; closing", c.peerIp.c_str());
            return false;
        }
        const uint8_t ver = hdr[4];
        const uint8_t cmd = hdr[5];
        const uint16_t payloadLen =
            static_cast<uint16_t>((static_cast<uint16_t>(hdr[6]) << 8) | hdr[7]);
        if (ver != kVersion || payloadLen > 1024u) {
            KITTY_LOGW("scmc: unsupported version=%u or payloadLen=%u from %s; closing",
                       ver, payloadLen, c.peerIp.c_str());
            return false;
        }
        if (c.rxBuf.size() - consumed < kHeaderBytes + payloadLen) {
            break;
        }

        if (cmd == kCmdSubscribe) {
            const bool firstSub = !c.subscribed;
            c.subscribed = true;
            enqueue_state_event(c, mPublished, mPublishedSeq);
            KITTY_LOGI("scmc: %s %s -> snapshot state=%s %ux%u streams=%u seq=%u",
                       c.peerIp.c_str(), firstSub ? "subscribed" : "re-subscribed",
                       camera_state_name(mPublished.state),
                       mPublished.width, mPublished.height, mPublished.activeStreams, mPublishedSeq);
        } else if (cmd == kCmdPing) {
            enqueue_pong(c);
        } else {
            KITTY_LOGW("scmc: unknown cmd=0x%02x from %s (ignored)", cmd, c.peerIp.c_str());
        }

        consumed += kHeaderBytes + payloadLen;
    }
    if (consumed > 0) {
        c.rxBuf.erase(c.rxBuf.begin(), c.rxBuf.begin() + static_cast<ptrdiff_t>(consumed));
    }
    return flush_client_tx(c);
}

void ScmcServer::broadcast_state_locked()
{
    size_t sentCount = 0;
    for (auto it = mClients.begin(); it != mClients.end(); ) {
        if (!it->subscribed) {
            ++it;
            continue;
        }
        enqueue_state_event(*it, mPublished, mPublishedSeq);
        if (!flush_client_tx(*it)) {
            KITTY_LOGI("scmc: control client %s disconnected during broadcast", it->peerIp.c_str());
            close_client(*it);
            it = mClients.erase(it);
            continue;
        }
        sentCount++;
        ++it;
    }
    KITTY_LOGI("scmc: broadcast EVT_CAMERA_STATE state=%s %ux%u streams=%u seq=%u -> %zu subscriber(s)",
               camera_state_name(mPublished.state),
               mPublished.width, mPublished.height, mPublished.activeStreams,
               mPublishedSeq, sentCount);
}

void ScmcServer::broadcast_haptic_locked(const HapticEvent& ev, uint32_t seq)
{
    size_t sentCount = 0;
    for (auto it = mClients.begin(); it != mClients.end(); ) {
        if (!it->subscribed) {
            ++it;
            continue;
        }
        enqueue_haptic_event(*it, ev, seq);
        if (!flush_client_tx(*it)) {
            KITTY_LOGI("scmc: control client %s disconnected during haptic broadcast", it->peerIp.c_str());
            close_client(*it);
            it = mClients.erase(it);
            continue;
        }
        sentCount++;
        ++it;
    }
    (void)sentCount;
    KITTY_LOGD("scmc: broadcast EVT_HAPTIC kind=%s dur=%ums int=%u sharp=%u usage=%s eff=%d seq=%u -> %zu subscriber(s)",
               haptic_kind_name(ev.kind),
               static_cast<unsigned>(ev.duration_ms),
               static_cast<unsigned>(ev.intensity),
               static_cast<unsigned>(ev.sharpness),
               haptic_usage_name(ev.usage),
               static_cast<int>(ev.effect_id),
               seq, sentCount);
}

void ScmcServer::refresh_haptic_config(uint64_t nowMs, bool force)
{
    if (mHapticControlFile.empty()) return;
    if (!force && mLastConfigCheckMs != 0 && nowMs >= mLastConfigCheckMs &&
        (nowMs - mLastConfigCheckMs) < kConfigCheckIntervalMs) {
        return;
    }
    mLastConfigCheckMs = nowMs;

    struct stat st {};
    if (::stat(mHapticControlFile.c_str(), &st) != 0) {
        if (mHasControlStat || force) {
            mHasControlStat = false;
            if (mHapticEnabled != mHapticDefaultEnabled) {
                mHapticEnabled = mHapticDefaultEnabled;
                KITTY_LOGI("scmc: haptic control file absent; reverting to default (%s)",
                           mHapticEnabled ? "enabled" : "disabled");
            }
        }
        return;
    }

    const bool unchanged = mHasControlStat && !force &&
        st.st_mtim.tv_sec == mLastControlMtimeSec &&
        st.st_mtim.tv_nsec == mLastControlMtimeNsec &&
        st.st_size == mLastControlSize;
    if (unchanged) return;

    mHasControlStat = true;
    mLastControlMtimeSec = st.st_mtim.tv_sec;
    mLastControlMtimeNsec = st.st_mtim.tv_nsec;
    mLastControlSize = st.st_size;

    const bool nextEnabled = parse_bool_file(mHapticControlFile.c_str(), mHapticDefaultEnabled);
    if (nextEnabled != mHapticEnabled) {
        mHapticEnabled = nextEnabled;
        KITTY_LOGI("scmc: haptic sync hot-switched -> %s (via %s)",
                   mHapticEnabled ? "enabled" : "disabled", mHapticControlFile.c_str());
    }
}

void ScmcServer::start_haptic_monitor()
{
    if (mLogcatPid > 0) return;

    int pfd[2] = {-1, -1};
    if (pipe2(pfd, O_NONBLOCK | O_CLOEXEC) != 0) {
        KITTY_LOGW("scmc: haptic pipe2 failed: %s", strerror(errno));
        mLogcatRetryAfterMs = mono_ms() + kLogcatRestartBackoffMs;
        return;
    }

    const uint64_t startEpochMs = realtime_epoch_ms();
    const pid_t pid = ::fork();
    if (pid < 0) {
        KITTY_LOGW("scmc: haptic fork failed: %s", strerror(errno));
        ::close(pfd[0]);
        ::close(pfd[1]);
        mLogcatRetryAfterMs = mono_ms() + kLogcatRestartBackoffMs;
        return;
    }

    if (pid == 0) {
        // Child process: wire stdout to pipe, silence stdin/stderr, restore default signals, exec logcat.
        signal(SIGINT, SIG_DFL);
        signal(SIGTERM, SIG_DFL);
        signal(SIGHUP, SIG_DFL);
        signal(SIGPIPE, SIG_DFL);
        signal(SIGUSR1, SIG_DFL);

        ::close(pfd[0]);
        // Clear O_NONBLOCK on stdout write end for standard logcat stdio behavior.
        const int wfl = fcntl(pfd[1], F_GETFL, 0);
        if (wfl >= 0) fcntl(pfd[1], F_SETFL, wfl & ~O_NONBLOCK);

        if (dup2(pfd[1], STDOUT_FILENO) < 0) _exit(126);
        ::close(pfd[1]);

        const int devNull = ::open("/dev/null", O_RDWR);
        if (devNull >= 0) {
            dup2(devNull, STDIN_FILENO);
            dup2(devNull, STDERR_FILENO);
            if (devNull > STDERR_FILENO) ::close(devNull);
        }

        // All parent sockets/pipes carry O_CLOEXEC; exec logcat monitoring both main & system buffers.
        execl("/system/bin/logcat",
              "logcat",
              "-b", "main",
              "-b", "system",
              "-T", "1",
              "-v", "epoch",
              "-s",
              "aidl_vibrator:D",
              "VibratorManagerServiceExtImpl:I",
              "VibratorManagerService:I",
              static_cast<char*>(nullptr));
        _exit(127);
    }

    ::close(pfd[1]);
    mLogcatFd = pfd[0];
    mLogcatPid = pid;
    mLogcatLineBuf.clear();
    mHapticParser.reset(startEpochMs);
    KITTY_LOGI("scmc: haptic logcat monitor started (pid=%d, epochMs=%llu)",
               static_cast<int>(mLogcatPid), static_cast<unsigned long long>(startEpochMs));
}

void ScmcServer::stop_haptic_monitor(const char* reason)
{
    if (mLogcatFd >= 0) {
        ::close(mLogcatFd);
        mLogcatFd = -1;
    }
    mLogcatLineBuf.clear();
    mHapticParser.reset(0);

    if (mLogcatPid <= 0) return;

    const pid_t target = mLogcatPid;
    mLogcatPid = -1;

    ::kill(target, SIGTERM);
    int status = 0;
    bool reaped = false;
    for (int i = 0; i < 10; ++i) {
        const pid_t r = ::waitpid(target, &status, WNOHANG);
        if (r == target || (r < 0 && errno == ECHILD)) {
            reaped = true;
            break;
        }
        usleep(10000); // 10ms
    }
    if (!reaped) {
        ::kill(target, SIGKILL);
        for (;;) {
            const pid_t r = ::waitpid(target, &status, 0);
            if (r == target || (r < 0 && errno != EINTR)) break;
        }
    }
    KITTY_LOGI("scmc: haptic logcat monitor stopped (pid=%d, reason=%s)",
               static_cast<int>(target), reason ? reason : "unknown");
}

void ScmcServer::reconcile_haptic_monitor(uint64_t nowMs)
{
    bool hasSubs = false;
    {
        std::lock_guard<std::mutex> lock(mMutex);
        hasSubs = has_subscribed_clients_locked();
    }
    const bool wantMonitor = mRunning.load() && mHapticEnabled && hasSubs;
    if (wantMonitor) {
        if (mLogcatPid <= 0 && nowMs >= mLogcatRetryAfterMs) {
            start_haptic_monitor();
        }
    } else if (mLogcatPid > 0) {
        const char* reason = !mRunning.load() ? "server_stop"
            : (!mHapticEnabled ? "disabled" : "no_clients");
        stop_haptic_monitor(reason);
    }
}

void ScmcServer::handle_haptic_pipe()
{
    if (mLogcatFd < 0) return;

    char tmp[4096];
    bool eofOrErr = false;
    for (;;) {
        const ssize_t n = ::read(mLogcatFd, tmp, sizeof(tmp));
        if (n > 0) {
            if (mLogcatLineBuf.size() + static_cast<size_t>(n) > kMaxLogcatLineBufBytes) {
                mLogcatLineBuf.clear();
            }
            mLogcatLineBuf.append(tmp, static_cast<size_t>(n));
            continue;
        }
        if (n == 0) {
            eofOrErr = true;
            break;
        }
        if (errno == EINTR) continue;
        if (errno == EAGAIN || errno == EWOULDBLOCK) break;
        eofOrErr = true;
        break;
    }

    size_t start = 0;
    for (;;) {
        const size_t nl = mLogcatLineBuf.find('\n', start);
        if (nl == std::string::npos) break;
        const std::string_view line(mLogcatLineBuf.data() + start, nl - start);
        const auto ev = mHapticParser.feed_line(line, mono_ms());
        if (ev.has_value() && mHapticEnabled) {
            mHapticSeq++;
            std::lock_guard<std::mutex> lock(mMutex);
            broadcast_haptic_locked(*ev, mHapticSeq);
        }
        start = nl + 1;
    }
    if (start > 0) {
        mLogcatLineBuf.erase(0, start);
    }

    if (eofOrErr) {
        stop_haptic_monitor("logcat_eof");
        mLogcatRetryAfterMs = mono_ms() + kLogcatRestartBackoffMs;
    }
}

void ScmcServer::poll_shm_state(uint64_t nowMs)
{
    uint32_t rawState = kCameraStateIdle;
    uint32_t rawStreams = 0;
    uint32_t rawW = 0;
    uint32_t rawH = 0;
    uint64_t rawLastActMs = 0;
    bool     subEnabled = false;

    {
        std::lock_guard<std::mutex> lock(mMutex);
        if (mShm) {
            subEnabled   = __atomic_load_n(&mShm->substituteEnabled, __ATOMIC_ACQUIRE) != 0;
            rawState     = __atomic_load_n(&mShm->active_camera_state, __ATOMIC_ACQUIRE);
            rawStreams   = __atomic_load_n(&mShm->active_streams, __ATOMIC_ACQUIRE);
            rawW         = __atomic_load_n(&mShm->target_width, __ATOMIC_ACQUIRE);
            rawH         = __atomic_load_n(&mShm->target_height, __ATOMIC_ACQUIRE);
            rawLastActMs = __atomic_load_n(&mShm->last_activity_ms, __ATOMIC_ACQUIRE);
        }
    }

    bool timedOutToIdle = false;
    CameraSnapshot desired{};
    if (subEnabled && rawState != kCameraStateIdle) {
        const bool stale = (rawLastActMs > 0 && nowMs > rawLastActMs &&
                            (nowMs - rawLastActMs) >= kActivityTimeoutMs);
        if (stale) {
            timedOutToIdle = true;
            desired = {};
        } else {
            desired.state = static_cast<uint8_t>(
                rawState == kCameraStateFrontActive ? kCameraStateFrontActive : kCameraStateBackActive);
            desired.width = clamp_u16(rawW);
            desired.height = clamp_u16(rawH);
            desired.activeStreams = clamp_u16(rawStreams);
        }
    }

    if (desired == mPublished) {
        mHasPending = false;
        return;
    }

    if (!mHasPending || mPending != desired) {
        mHasPending = true;
        mPending = desired;
        mPendingSinceMs = nowMs;
    }

    uint64_t requiredDebounceMs = kActivateDebounceMs;
    if (desired.state == kCameraStateIdle) {
        requiredDebounceMs = timedOutToIdle ? 0ull : kIdleDebounceMs;
    }

    if (nowMs >= mPendingSinceMs && (nowMs - mPendingSinceMs) >= requiredDebounceMs) {
        mPublished = desired;
        mPublishedSeq++;
        mHasPending = false;

        std::lock_guard<std::mutex> lock(mMutex);
        broadcast_state_locked();
    }
}

void ScmcServer::run_loop()
{
    uint64_t lastPollMs = mono_ms();
    refresh_haptic_config(lastPollMs, /*force=*/true);
    poll_shm_state(lastPollMs);

    while (mRunning.load()) {
        const uint64_t loopNowMs = mono_ms();
        const bool configDirty = mConfigDirty.exchange(false, std::memory_order_acq_rel);
        refresh_haptic_config(loopNowMs, configDirty);
        reconcile_haptic_monitor(loopNowMs);

        std::vector<pollfd> pfds;
        bool hasClients = false;
        int wakeIdx = -1;
        int logcatIdx = -1;
        size_t clientsStartIdx = 0;
        {
            std::lock_guard<std::mutex> lock(mMutex);
            if (!mIncoming.empty()) {
                for (auto& c : mIncoming) {
                    mClients.push_back(std::move(c));
                }
                mIncoming.clear();
            }

            hasClients = !mClients.empty();
            pfds.reserve(mClients.size() + 2);
            if (mWakePipe[0] >= 0) {
                wakeIdx = static_cast<int>(pfds.size());
                pfds.push_back({mWakePipe[0], POLLIN, 0});
            }
            if (mLogcatFd >= 0) {
                logcatIdx = static_cast<int>(pfds.size());
                pfds.push_back({mLogcatFd, POLLIN, 0});
            }
            clientsStartIdx = pfds.size();
            for (const auto& c : mClients) {
                short ev = POLLIN;
                if (c.txOff < c.txBuf.size()) ev |= POLLOUT;
                pfds.push_back({c.fd, ev, 0});
            }
        }

        const uint64_t targetPollMs = (hasClients || mHasPending) ? kPollIntervalMs : kIdlePollIntervalMs;
        const int ready = pfds.empty() ? 0 : ::poll(pfds.data(), pfds.size(), static_cast<int>(targetPollMs));
        if (pfds.empty()) {
            usleep(static_cast<useconds_t>(targetPollMs * 1000ull));
        }

        if (ready > 0) {
            if (wakeIdx >= 0 && (pfds[static_cast<size_t>(wakeIdx)].revents & POLLIN)) {
                drain_wake();
            }

            {
                std::lock_guard<std::mutex> lock(mMutex);
                size_t clientIdx = 0;
                for (size_t idx = clientsStartIdx; idx < pfds.size() && clientIdx < mClients.size(); ++idx) {
                    const short rev = pfds[idx].revents;
                    if (rev == 0) {
                        clientIdx++;
                        continue;
                    }
                    bool alive = true;
                    if (rev & (POLLERR | POLLNVAL)) {
                        alive = false;
                    }
                    if (alive && (rev & (POLLIN | POLLHUP))) {
                        alive = handle_client_rx(mClients[clientIdx]);
                    }
                    if (alive && (rev & POLLOUT)) {
                        alive = flush_client_tx(mClients[clientIdx]);
                    }
                    if (!alive) {
                        KITTY_LOGI("scmc: control client %s disconnected", mClients[clientIdx].peerIp.c_str());
                        close_client(mClients[clientIdx]);
                        mClients.erase(mClients.begin() + static_cast<ptrdiff_t>(clientIdx));
                    } else {
                        clientIdx++;
                    }
                }
            }

            // Process logcat after client pollfds so any client erased inside broadcast_haptic_locked
            // can never shift pfds[clientsStartIdx..] indices.
            if (logcatIdx >= 0 &&
                (pfds[static_cast<size_t>(logcatIdx)].revents & (POLLIN | POLLHUP | POLLERR | POLLNVAL))) {
                handle_haptic_pipe();
            }
        }

        const uint64_t nowMs = mono_ms();
        // Immediately reconcile monitor after RX/disconnect events so logcat starts on
        // first subscribe and stops immediately when the last client disconnects.
        reconcile_haptic_monitor(nowMs);

        if (lastPollMs == 0 || nowMs < lastPollMs || (nowMs - lastPollMs) >= kPollIntervalMs) {
            lastPollMs = nowMs;
            poll_shm_state(nowMs);
        }
    }

    stop_haptic_monitor("server_stop");
}

}  // namespace recam
