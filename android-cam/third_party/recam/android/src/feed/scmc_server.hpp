// SCMC v1 bidirectional camera-state control channel multiplexed onto the SCAM TCP port.
#pragma once

#include <stdint.h>
#include <atomic>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "../common/shmframe.hpp"

namespace recam {

class ScmcServer {
public:
    static constexpr uint8_t  kVersion               = 0x01;
    static constexpr uint8_t  kCmdSubscribe          = 0x01;
    static constexpr uint8_t  kCmdPing               = 0x02;
    static constexpr uint8_t  kCmdPong               = 0x03;
    static constexpr uint8_t  kEvtCameraState        = 0x10;
    static constexpr uint8_t  kFlagLensFilterApplied = 0x01;
    static constexpr size_t   kHeaderBytes           = 8;
    static constexpr size_t   kStateEventBytes       = 20;

    ScmcServer() = default;
    ~ScmcServer();

    ScmcServer(const ScmcServer&) = delete;
    ScmcServer& operator=(const ScmcServer&) = delete;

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
    void enqueue_state_event(Client& c, const CameraSnapshot& snap, uint32_t seq);
    void enqueue_pong(Client& c);
    bool handle_client_rx(Client& c);
    bool flush_client_tx(Client& c);
    static void close_client(Client& c);

    std::atomic<bool>  mRunning{false};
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
};

}  // namespace recam
