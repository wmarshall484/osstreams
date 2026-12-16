/*
 * SPDX-License-Identifier: Apache-2.0
 */

/*
 * What the transport sends after a static connection breaks and connects again (TRANS,
 * TCPConnection::doWriteAfterReconnect), which keeps the checkpoints of a consistent region
 * consistent: a TCPSender and a TCPReceiver, each in a process of its own, over the loopback
 * interface. The receiver stops after the first tuples; a second receiver takes its port; the
 * sender then sends more.
 *
 * - A sender of an operator inside a consistent region (PEImpl::configureAutoRetryAfterReconnect:
 *   auto retry off) drops everything it sends after the connection came back, its tuples and
 *   DrainMarkers (sent with alwaysRetryAfterReconnect false), until a write with
 *   alwaysRetryAfterReconnect and resetReconnectionState, as a ResetMarker is sent; then it sends
 *   again. So no drain of the region completes across a broken connection: the PE downstream never
 *   gets its DrainMarker, and the region resets (the consistent region operator relies on it for
 *   the drain that it holds until a region is healthy for the first time).
 * - Any other sender (auto retry on, the default) sends what comes after the reconnection.
 */

#include "../Utility/UtlTestCommon.h"

#include <NAM/NAM_NameService.h>
#include <TRANS/DataSender.h>
#include <TRANS/TCPCommon.h>
#include <TRANS/TCPInstance.h>
#include <TRANS/TCPReceiver.h>
#include <UTILS/DistilleryApplication.h>

#include <signal.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

#include <atomic>
#include <chrono>
#include <cstring>
#include <iostream>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

using namespace std;
using namespace Distillery;

namespace {

const char* const MARKER = "tuple-of-the-test:";
const uint64_t JOB = 5;
const uint32_t SIZE = 64;

/* The tuples the sender sends: before the break, after it, the "ResetMarker", after it. */
const uint64_t BEFORE = 100;
const uint64_t AFTER = 50;
const uint64_t RESET = BEFORE + AFTER;
const uint64_t LAST = RESET + 50;
/* At most what a receiver reports. */
const uint64_t MAX_INDICES = 1024;

std::string g_root;

std::string portLabel(uint16_t port)
{
    return "1." + std::to_string(port) + "@" + std::to_string(JOB);
}

/* The indexes of the tuples a receiver got, in order. */
class Collector : public DataReceiver::Callback
{
  public:
    std::mutex mutex;
    std::vector<uint64_t> indices;
    std::atomic<uint64_t> count{ 0 };

    void onConnected(const unsigned long long, PortLabel const&, const bool) {}
    void onDisconnected(const unsigned long long, PortLabel const&, const bool) {}
    void onMessage(void* msg, uint32_t size, const DataReceiver::user_data_t&)
    {
        const char* data = static_cast<const char*>(msg);
        size_t m = strlen(MARKER);
        if (size < m + 8 || memcmp(data, MARKER, m) != 0) {
            return; // a heartbeat
        }
        uint64_t index = 0;
        memcpy(&index, data + m, sizeof(index));
        std::lock_guard<std::mutex> lock(mutex);
        if (indices.size() < MAX_INDICES) {
            indices.push_back(index);
        }
        count++;
    }
};

/*
 * A receiver, in a child: collects tuples for `seconds`, or until it has `expect`, writes their
 * indexes to the pipe (their number first), then closes its port and its connections. It listens
 * on TCPReceiver::PORT_BASE + `base` + port and registers its label there: a receiver that takes
 * the label of one that stopped listens on another TCP port (that of the first stays in TIME_WAIT
 * a while), as a PE launched again in a pod of its own has another address, and the sender finds
 * it by the label.
 */
pid_t startReceiver(uint16_t port, uint16_t base, int fd, double seconds, uint64_t expect)
{
    pid_t pid = fork();
    FASSERT(pid >= 0);
    if (pid != 0) {
        return pid;
    }
    try {
        TCPReceiver::PORT_BASE = static_cast<uint16_t>(TCPReceiver::PORT_BASE + base);
        Collector collector;
        DataReceiver::port_data_t pd;
        std::string label = portLabel(port);
        pd.ns_label = label.c_str();
        pd.callback = &collector;
        pd.user_data.u64 = 0;
        pd.recipients.insert("2.3@" + std::to_string(JOB));
        std::vector<DataReceiver::port_data_t> ports(1, pd);
        TCPReceiver receiver(ports);
        std::thread runner([&receiver]() {
            try {
                receiver.run();
            } catch (...) {
            }
        });
        auto start = std::chrono::steady_clock::now();
        while (std::chrono::duration<double>(std::chrono::steady_clock::now() - start).count() <
                 seconds &&
               collector.count < expect) {
            usleep(20000);
        }
        std::vector<uint64_t> out;
        {
            std::lock_guard<std::mutex> lock(collector.mutex);
            out.push_back(collector.indices.size());
            out.insert(out.end(), collector.indices.begin(), collector.indices.end());
        }
        FASSERT(write(fd, out.data(), out.size() * sizeof(uint64_t)) ==
                static_cast<ssize_t>(out.size() * sizeof(uint64_t)));
        receiver.shutdown();
        runner.join();
    } catch (DistilleryException const& e) {
        std::cerr << "receiver: " << e << std::endl;
        _exit(2);
    }
    _exit(0);
}

/*
 * The connection callback of the sender, as a PE has one on each port (PEOPortConnectionCallback):
 * without one, the transport keeps no reconnection state.
 */
class Connections : public DataSender::ConnectionCallback
{
  public:
    std::atomic<int> reconnects{ 0 };
    void onConnecting(bool isReconnect, bool)
    {
        if (isReconnect) {
            reconnects++;
        }
    }
    void onConnected(const std::string&) {}
    void onDisconnected() {}
    void onClosed() {}
};

std::vector<uint64_t> readIndices(int fd)
{
    uint64_t n = 0;
    FASSERT(read(fd, &n, sizeof(n)) == sizeof(n));
    std::vector<uint64_t> indices(n);
    size_t want = n * sizeof(uint64_t);
    size_t got = 0;
    while (got < want) {
        ssize_t r = read(fd, reinterpret_cast<char*>(indices.data()) + got, want - got);
        FASSERT(r > 0);
        got += static_cast<size_t>(r);
    }
    return indices;
}

/*
 * The sender, in a child: a static, required connection, with auto retry as given. Sends the
 * tuples before the break, waits for a byte on `go` (the first receiver is gone, the second
 * listens), then sends those after it as a PE sends tuples and DrainMarkers
 * (alwaysRetryAfterReconnect and resetReconnectionState false), one as a PE sends a ResetMarker
 * (both true), and the last ones as tuples again.
 */
pid_t startSender(uint16_t port, bool autoRetry, int go)
{
    pid_t pid = fork();
    FASSERT(pid >= 0);
    if (pid != 0) {
        return pid;
    }
    alarm(60);
    try {
        setenv("STREAMS_TCP_HEARTBEAT", "false", 1);
        TCPInstance::instance()->setId(TCPInstance::makeId(JOB, 2, 0));
        std::vector<DataSender::PortDescription> pds;
        std::shared_ptr<DataSender::ConnectionCallback> callback(new Connections());
        pds.push_back(DataSender::PortDescription(portLabel(port), callback));
        std::unique_ptr<DataSender> sender(
          TCPInstance::instance()->newSender(3, pds, TCPInstance::Static));
        sender->setAutoRetryAfterReconnect(autoRetry);
        sender->connect();
        std::vector<unsigned char> buf(SIZE, 0);
        size_t m = strlen(MARKER);
        memcpy(buf.data(), MARKER, m);
        auto send = [&](uint64_t index, bool retryAndReset) {
            memcpy(buf.data() + m, &index, sizeof(index));
            sender->write(buf.data(), SIZE, retryAndReset, retryAndReset);
        };
        for (uint64_t index = 0; index < BEFORE; index++) {
            send(index, false);
        }
        char c = 0;
        FASSERT(read(go, &c, 1) == 1);
        for (uint64_t index = BEFORE; index < RESET; index++) {
            send(index, false);
            usleep(2000);
        }
        send(RESET, true);
        for (uint64_t index = RESET + 1; index < LAST; index++) {
            send(index, false);
        }
        usleep(1000000);
        sender->shutdown();
    } catch (DistilleryException const& e) {
        std::cerr << "sender: " << e << std::endl;
        _exit(2);
    }
    _exit(0);
}

struct Outcome
{
    std::vector<uint64_t> first;  // what the first receiver got
    std::vector<uint64_t> second; // what the second got
};

uint16_t g_port = 3100;

Outcome breakAndReconnect(bool autoRetry)
{
    uint16_t port = g_port++;
    Outcome outcome;
    int r1fds[2], r2fds[2], gofds[2];
    FASSERT(pipe(r1fds) == 0 && pipe(r2fds) == 0 && pipe(gofds) == 0);
    pid_t r1 = startReceiver(port, 0, r1fds[1], 10, BEFORE);
    close(r1fds[1]);
    usleep(300000); // the receiver listens and registers its label
    pid_t s = startSender(port, autoRetry, gofds[0]);
    close(gofds[0]);
    /* The first receiver stops once it has the tuples before the break: the connection breaks. */
    outcome.first = readIndices(r1fds[0]);
    int status = 0;
    waitpid(r1, &status, 0);
    FASSERT(WIFEXITED(status) && WEXITSTATUS(status) == 0);
    close(r1fds[0]);
    /* A receiver of the same label: the sender connects again. */
    pid_t r2 = startReceiver(port, 1000, r2fds[1], 15, autoRetry ? LAST - BEFORE : LAST - RESET);
    close(r2fds[1]);
    usleep(300000);
    FASSERT(write(gofds[1], "g", 1) == 1);
    close(gofds[1]);
    outcome.second = readIndices(r2fds[0]);
    waitpid(r2, &status, 0);
    FASSERT(WIFEXITED(status) && WEXITSTATUS(status) == 0);
    close(r2fds[0]);
    kill(s, SIGKILL);
    waitpid(s, &status, 0);
    return outcome;
}

/* How many of the indexes are in [from, to). */
size_t among(const std::vector<uint64_t>& indices, uint64_t from, uint64_t to)
{
    size_t n = 0;
    for (uint64_t i : indices) {
        if (i >= from && i < to) {
            n++;
        }
    }
    return n;
}

/* The indexes are from, from + 1, ... to - 1, in order. */
bool exactly(const std::vector<uint64_t>& indices, uint64_t from, uint64_t to)
{
    if (indices.size() != to - from) {
        return false;
    }
    for (uint64_t i = 0; i < indices.size(); i++) {
        if (indices[i] != from + i) {
            return false;
        }
    }
    return true;
}

#define CHECK(what, cond)                                                                          \
    do {                                                                                           \
        std::cout << ((cond) ? "ok   " : "FAIL ") << what << std::endl;                            \
        if (!(cond)) {                                                                             \
            failures++;                                                                            \
        }                                                                                          \
    } while (0)

} // namespace

namespace SPL {

class TransportReconnectTest : public DistilleryApplication
{
  public:
    virtual int run(const std::vector<std::string>& /*remains*/)
    {
        signal(SIGPIPE, SIG_IGN);
        char tmpl[] = "/tmp/transport-reconnect-test-XXXXXX";
        FASSERT(mkdtemp(tmpl) != nullptr);
        g_root = tmpl;
        FASSERT(mkdir((g_root + "/ns").c_str(), 0700) == 0);
        setenv("STREAMS_NS", ("FS:" + g_root + "/ns").c_str(), 1);
        setenv("STREAMS_DOMAIN_ID", "reconnect-test-domain", 1);
        setenv("STREAMS_INSTANCE_ID", "reconnect-test", 1);
        /* Ports of a run of their own: those of a run before may be in TIME_WAIT still. */
        g_port = 3100 + static_cast<uint16_t>((getpid() ^ time(nullptr)) % 40000);
        if (g_port > 50000) {
            g_port -= 2000; // the second receivers listen 1000 ports up
        }
        int failures = 0;

        /* A sender inside a consistent region. */
        Outcome region = breakAndReconnect(false);
        CHECK("inside a region: the first receiver gets the tuples before the break",
              exactly(region.first, 0, BEFORE));
        CHECK("inside a region: nothing sent after the reconnection reaches the second receiver "
              "before the ResetMarker ("
                << among(region.second, BEFORE, RESET) << " of " << AFTER << ")",
              among(region.second, BEFORE, RESET) == 0);
        CHECK("inside a region: the ResetMarker and what follows reach the second receiver ("
                << region.second.size() << " tuples)",
              exactly(region.second, RESET, LAST));

        /* Any other sender. */
        Outcome other = breakAndReconnect(true);
        CHECK("outside a region: the first receiver gets the tuples before the break",
              exactly(other.first, 0, BEFORE));
        CHECK("outside a region: what is sent after the reconnection reaches the second "
              "receiver ("
                << among(other.second, BEFORE, RESET) << " of " << AFTER << ")",
              among(other.second, BEFORE, RESET) > 0);
        CHECK("outside a region: the last tuples reach the second receiver",
              among(other.second, RESET, LAST) == LAST - RESET);

        std::string cleanup = "rm -rf '" + g_root + "'";
        if (system(cleanup.c_str()) != 0) {
            std::cerr << "cannot remove " << g_root << std::endl;
        }
        std::cout << (failures == 0 ? "PASSED" : "FAILED") << std::endl;
        return failures == 0 ? 0 : 1;
    }
};

}

MAIN_APP(SPL::TransportReconnectTest)
