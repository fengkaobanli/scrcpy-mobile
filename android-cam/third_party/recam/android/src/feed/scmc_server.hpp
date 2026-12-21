// SCMC v1 bidirectional camera-state & haptic control channel multiplexed onto the SCAM TCP port.
#pragma once

#include <stdint.h>
#include <sys/types.h>
#include <atomic>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "../common/shmframe.hpp"
#include "haptic_parser.hpp"

namespace recam {

class ScmcServer {
public:
    static constexpr uint8_t  kVersion               = kScmcVersion;
    static constexpr uint8_t  kCmdSubscribe          = 0x01;
    static constexpr uint8_t  kCmdPing               = 0x02;
    static constexpr uint8_t  kCmdPong               = 0x03;
    static constexpr uint8_t  kEvtCameraState        = 0x10;
    static constexpr uint8_t  kEvtHaptic             = kScmcEvtHaptic;
    static constexpr uint8_t  kFlagLensFilterApplied = 0x01;
    static constexpr size_t   kHeaderBytes           = kScmcHeaderBytes;
    static constexpr size_t   kStateEventBytes       = 20;
    static constexpr size_t   kHapticEventBytes      = kScmcHapticPacket;
    static constexpr const char* kDefaultHapticControlFile = "/data/local/tmp/scrcpy_recam/haptic_sync";

    ScmcServer() = default;
    ~ScmcServer();

    ScmcServer(const ScmcServer&) = delete;
    ScmcServer& operator=(const ScmcServer&) = delete;

    // Configures initial haptic sync toggle and optional hot-reload control file path.
    // Call before start().
    void configure_haptic(bool initialEnabled, std::string controlFilePath);

    // Async-signal-safe notification (safe to call from SIGUSR1 handler) to reload
    // the haptic control file immediately without waiting for the next poll tick.
    void notify_config_changed();

    void start();
    void stop();

    // Safely attaches/detaches the current ShmHeader mapping across payload re-injections.
    void set_shm_header(ShmHeader* header);

    // Transfers ownership of a connected TCP socket whose first 4 bytes matched "SCMC".
    void add_client(int fd, const char* peerIp);

    size_t subscriber_count() const;

private:
    struct Client {
        int                  fd = -1;
        std::string          peerIp;
        bool                 subscribed = false;
        std::vector<uint8_t> rxBuf;
        std::vector<uint8_t> txBuf;
        size_t               txOff = 0;
    };

    struct CameraSnapshot {
        uint8_t  state = 0;
        uint16_t width = 0;
        uint16_t height = 0;
        uint16_t activeStreams = 0;

        bool operator==(const CameraSnapshot& o) const {
            return state == o.state && width == o.width &&
                   height == o.height && activeStreams == o.activeStreams;
        }
        bool operator!=(const CameraSnapshot& o) const { return !(*this == o); }
    };

    void run_loop();
    void wake();
    void drain_wake();
    void poll_shm_state(uint64_t nowMs);
    void broadcast_state_locked();
    void broadcast_haptic_locked(const HapticEvent& ev, uint32_t seq);
    void enqueue_state_event(Client& c, const CameraSnapshot& snap, uint32_t seq);
    void enqueue_haptic_event(Client& c, const HapticEvent& ev, uint32_t seq);
    void enqueue_pong(Client& c);
    bool handle_client_rx(Client& c);
    bool flush_client_tx(Client& c);
    static void close_client(Client& c);

    // Haptic logcat child-process management (accessed only on mThread).
    bool has_subscribed_clients_locked() const;
    void refresh_haptic_config(uint64_t nowMs, bool force);
    void reconcile_haptic_monitor(uint64_t nowMs);
    void start_haptic_monitor();
    void stop_haptic_monitor(const char* reason);
    void handle_haptic_pipe();

    std::atomic<bool>  mRunning{false};
    std::atomic<bool>  mConfigDirty{false};
    std::atomic<int>   mWakeWriteFd{-1};
    int                mWakePipe[2] = {-1, -1};
    std::thread        mThread;

    mutable std::mutex mMutex;
    ShmHeader*         mShm = nullptr;
    std::vector<Client> mClients;
    std::vector<Client> mIncoming;

    // Debounced camera state machine (accessed only on mThread).
    CameraSnapshot     mPublished{};
    uint32_t           mPublishedSeq = 1;
    bool               mHasPending = false;
    CameraSnapshot     mPending{};
    uint64_t           mPendingSinceMs = 0;

    // Haptic sync configuration & on-demand logcat monitor (accessed only on mThread after start()).
    bool               mHapticDefaultEnabled = true;
    bool               mHapticEnabled = true;
    std::string        mHapticControlFile = kDefaultHapticControlFile;
    uint64_t           mLastConfigCheckMs = 0;
    bool               mHasControlStat = false;
    long               mLastControlMtimeSec = 0;
    long               mLastControlMtimeNsec = 0;
    off_t              mLastControlSize = 0;

    pid_t              mLogcatPid = -1;
    int                mLogcatFd = -1;
    uint64_t           mLogcatRetryAfterMs = 0;
    std::string        mLogcatLineBuf;
    HapticLogParser    mHapticParser;
    uint32_t           mHapticSeq = 0;
};

}  // namespace recam
