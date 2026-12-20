#include "scmc_server.hpp"

#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <string.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

#include <algorithm>
#include <KittyUtils.hpp>

namespace recam {

namespace {

constexpr uint64_t kPollIntervalMs      = 50ull;
constexpr uint64_t kIdlePollIntervalMs  = 750ull;  // Low-power idle poll when no SCMC clients are connected
constexpr uint64_t kActivateDebounceMs  = 80ull;   // <= 100-150ms fast wake & lens switch
constexpr uint64_t kIdleDebounceMs      = 1600ull; // ~1.5-2.0s hold before emitting IDLE
constexpr uint64_t kActivityTimeoutMs   = 1800ull; // ~1.8-2.0s fallback when disconnect hook missed
constexpr size_t   kMaxClients          = 32;
constexpr size_t   kMaxRxBytes          = 4096;
constexpr size_t   kMaxTxBytes          = 64 * 1024;

uint64_t mono_ms()
{
    struct timespec ts {};
    clock_gettime(CLOCK_MONOTONIC, &ts);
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

}  // namespace

ScmcServer::~ScmcServer()
{
    stop();
}

void ScmcServer::start()
{
    if (mRunning.exchange(true)) return;
    if (pipe2(mWakePipe, O_NONBLOCK | O_CLOEXEC) != 0) {
        mWakePipe[0] = mWakePipe[1] = -1;
    }
    mThread = std::thread(&ScmcServer::run_loop, this);
    KITTY_LOGI("scmc: control server started (poll=%llums, wakeDebounce=%llums, idleDebounce=%llums, timeout=%llums)",
               static_cast<unsigned long long>(kPollIntervalMs),
               static_cast<unsigned long long>(kActivateDebounceMs),
               static_cast<unsigned long long>(kIdleDebounceMs),
               static_cast<unsigned long long>(kActivityTimeoutMs));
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

void ScmcServer::wake()
{
    if (mWakePipe[1] >= 0) {
        const uint8_t b = 1;
        const ssize_t ignored = ::write(mWakePipe[1], &b, 1);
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
    poll_shm_state(lastPollMs);

    while (mRunning.load()) {
        std::vector<pollfd> pfds;
        bool hasClients = false;
        {
            std::lock_guard<std::mutex> lock(mMutex);
            if (!mIncoming.empty()) {
                for (auto& c : mIncoming) {
                    mClients.push_back(std::move(c));
                }
                mIncoming.clear();
            }

            hasClients = !mClients.empty();
            pfds.reserve(mClients.size() + 1);
            if (mWakePipe[0] >= 0) {
                pfds.push_back({mWakePipe[0], POLLIN, 0});
            }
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
            size_t idx = 0;
            if (mWakePipe[0] >= 0) {
                if (pfds[0].revents & POLLIN) drain_wake();
                idx = 1;
            }

            std::lock_guard<std::mutex> lock(mMutex);
            size_t clientIdx = 0;
            for (; idx < pfds.size() && clientIdx < mClients.size(); ++idx) {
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

        const uint64_t nowMs = mono_ms();
        if (lastPollMs == 0 || nowMs < lastPollMs || (nowMs - lastPollMs) >= kPollIntervalMs) {
            lastPollMs = nowMs;
            poll_shm_state(nowMs);
        }
    }
}

}  // namespace recam
