/*
 * Copyright 2021 IBM Corporation
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

#include <NAM/NAM_NameService.h>
#include <TRANS/ConnectionHandshake.h>
#include <TRANS/TCPCommon.h>
#include <TRANS/TCPInstance.h>
#include <TRANS/TCPReceiver.h>
#include <TRC/DistilleryDebug.h>
#include <TRC/RuntimeTrcAspects.h>
#include <UTILS/Formatter.h>
#include <UTILS/HostInfo.h>
#include <UTILS/RuntimeMessages.h>
#include <UTILS/SBuffer.h>
#include <UTILS/SupportFunctions.h>
#include <UTILS/TlsContext.h>
#include <UTILS/auto_array.h>

#include <arpa/inet.h>
#include <sys/epoll.h>
#include <sys/eventfd.h>
#include <time.h>

#include <algorithm>

UTILS_NAMESPACE_USE;
NAM_NAMESPACE_USE;
using namespace std;
DEBUG_NAMESPACE_USE

#define CTOR_INIT                                                                                  \
    _wait_called(false), _secure(TCPInstance::instance()->isSecure()), _epoll_fd(-1),              \
      _shutdown_fd(-1), _shutdown_other_fd(-1), _shutdown_requested(false), _accept_epoll_fd(-1),  \
      _handoff_fd(-1), _acceptor_stop(false),                                                      \
      _max_pending(sizeFromEnv("STREAMS_TCP_ACCEPT_MAX_PENDING", MAX_PENDING)),                    \
      _max_pending_per_peer(                                                                       \
        sizeFromEnv("STREAMS_TCP_ACCEPT_MAX_PENDING_PER_ADDRESS", MAX_PENDING_PER_PEER)),          \
      _tls_accept_timeout_ns(static_cast<int64_t>(sizeFromEnv(                                     \
                               "STREAMS_DATA_TLS_ACCEPT_TIMEOUT_USEC", TLS_ACCEPT_TIMEOUT_USEC)) * \
                             1000),                                                                \
      _max_past_tls(sizeFromEnv("STREAMS_DATA_TLS_ACCEPT_MAX_PENDING", MAX_PAST_TLS)),             \
      _max_past_tls_per_peer(                                                                      \
        sizeFromEnv("STREAMS_DATA_TLS_ACCEPT_MAX_PENDING_PER_ADDRESS", MAX_PAST_TLS_PER_PEER)),    \
      _max_past_tls_per_job(                                                                       \
        sizeFromEnv("STREAMS_DATA_TLS_ACCEPT_MAX_PENDING_PER_JOB", MAX_PAST_TLS_PER_JOB)),         \
      _recheck_fd(-1), _acceptor_generation(0), _unauthenticated(0), _past_tls(0),                 \
      _stat_accepted(0), _stat_handed_over(0), _stat_evicted(0), _stat_expired(0),                 \
      _stat_refused(0), _stat_closed_by_peer(0), _stat_peak(0), _stat_evicted_past_tls(0),         \
      _stat_peak_past_tls(0), _stat_untrusted(0), _stat_rechecks(0)

#define PREFETCH_SIZE (32 * 1024)

uint16_t TCPReceiver::PORT_BASE = 10000;

const size_t TCPReceiver::MAX_PENDING;
const size_t TCPReceiver::MAX_PENDING_PER_PEER;
const size_t TCPReceiver::MAX_PAST_TLS;
const size_t TCPReceiver::MAX_PAST_TLS_PER_PEER;
const size_t TCPReceiver::MAX_PAST_TLS_PER_JOB;
const int TCPReceiver::TLS_REFRESH_MS;
const long TCPReceiver::TLS_ACCEPT_TIMEOUT_USEC;
const int TCPReceiver::MAX_ACCEPTS_PER_WAKEUP;
const uint32_t TCPReceiver::MAX_HANDSHAKE_SIZE;

namespace {

/* A positive number of the environment, or the default. */
size_t sizeFromEnv(const char* name, size_t value)
{
    const char* env = getenv(name);
    if (env != NULL && *env != '\0') {
        char* end = NULL;
        unsigned long long v = strtoull(env, &end, 10);
        if (end != NULL && *end == '\0' && v > 0) {
            return static_cast<size_t>(v);
        }
    }
    return value;
}

int64_t monotonicNanos()
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000000000 + ts.tv_nsec;
}

std::string addressOf(in_addr_t addr)
{
    char buf[INET_ADDRSTRLEN] = "?";
    struct in_addr a;
    a.s_addr = addr;
    inet_ntop(AF_INET, &a, buf, sizeof(buf));
    return buf;
}

} // namespace

/*
 * A connection that the acceptor accepted: its TLS handshake (with TLS), then its connection
 * handshake (a header, then its body), before a deadline.
 */
struct TCPReceiver::pending_connection_t
{
    enum Step
    {
        TLS,
        HEADER,
        BODY
    };

    internal_port_data_t* accept_port = nullptr;
    InetSocket* socket = nullptr; // owned until it is handed over
    int fd = -1;
    in_addr_t peer = 0;
    int64_t accepted = 0; // when (CLOCK_MONOTONIC, ns)
    int64_t deadline = 0;
    bool counted = true;  // not past TLS: counts against the limits
    bool pastTls = false; // past TLS, not handed over: counts against the limits past TLS
    uint64_t peerJob = 0; // past TLS: the job of the peer's certificate
    Step step = TLS;
    uint32_t events = EPOLLIN; // what the acceptor's epoll instance waits for
    unsigned char header[sizeof(socket_header_t)];
    uint32_t got = 0;  // bytes of the header, then of the body
    uint32_t size = 0; // of the body
    std::unique_ptr<unsigned char[]> body;
};

ostream& Distillery::operator<<(ostream& strm, const TCPReceiver::internal_port_data_t& p)
{
    strm << "{socket: " << **p.sock << " ns:" << p.ns_label << "}";

    return strm;
}

TCPReceiver::TCPReceiver(const vector<port_data_t>& ports)
  : CTOR_INIT
{
    string hostinfo;
    string networkaddress;
    in_addr_t addr = INADDR_ANY;

    try {
        addr = HostInfo::getNetworkAddr(hostinfo, networkaddress, false);
    } catch (HostInfoException& e) {
        const char* msg = (ports.size() > 0) ? ports[0].ns_label : "";
        THROW_CHAR(TCPReceiver, msg, TRANSHostInfoNotAvailable);
    }

    NAM_NameService* ns = NAM_NameService::getInstance();

    // build temporary port list
    list<internal_port_data_t*> new_sockets;
    for (vector<port_data_t>::const_iterator it = ports.begin(); it != ports.end(); it++) {
        std::vector<std::string> parts;
        tokenize(it->ns_label, parts, ".@", false);
        uint16_t tcp_port = PORT_BASE + atoi(parts[1].c_str());
        SPCDBG(L_DEBUG, "Assigning port " << tcp_port << " to label " << it->ns_label,
               CORE_TRANS_TCP);
        internal_port_data_t* pd = createAcceptSocket(tcp_port, &(*it), addr);
        new_sockets.push_back(pd);
    }

    // register port labels and add socket entries to _port_data list
    registerPortLabels(ns, hostinfo.c_str(), new_sockets);
}

TCPReceiver::~TCPReceiver()
{
    SPCDBG(L_TRACE, "enter", CORE_TRANS_TCP);

    stopAcceptor();

    // TODO move shutdown in separate call before destructor
    doShutdown();

    PortList::iterator it = _port_data.begin();
    while (it != _port_data.end()) {
        internal_port_data_t* pd = *it;
        if (!pd->accept) {
            pd->sock->close();
        }
        deletePort(pd);
        it++;
    }

    _port_data.clear();

    // Connections handed over and never taken
    for (internal_port_data_t* pd : _handoff) {
        pd->sock->close();
        deletePort(pd);
    }
    _handoff.clear();

    close(_shutdown_fd);
    close(_shutdown_other_fd);
    close(_epoll_fd);
    if (_accept_epoll_fd != -1) {
        close(_accept_epoll_fd);
    }
    if (_handoff_fd != -1) {
        close(_handoff_fd);
    }
    if (_recheck_fd != -1) {
        close(_recheck_fd);
    }
    SPCDBG(L_TRACE, "exit", CORE_TRANS_TCP);
}

TCPReceiver::internal_port_data_t* TCPReceiver::createAcceptSocket(uint16_t tcp_port,
                                                                   const port_data_t* p,
                                                                   in_addr_t addr)
{
    if (_epoll_fd == -1) {
        _epoll_fd = epoll_create(2);
        if (_epoll_fd == -1) {
            ErrnoString s(errno);
            THROW_CHAR(TCPReceiver, "epoll_create() failed", TRANSSystemCallFailed, "epoll_create",
                       s.c_str());
        }

        SPCDBG(L_INFO, "epoll fd=" << _epoll_fd, CORE_TRANS_TCP);

        int shutdown_fd[2];

        if (pipe(shutdown_fd)) {
            ErrnoString s(errno);
            THROW_CHAR(TCPReceiver, "pipe() failed", TRANSSystemCallFailed, "pipe", s.c_str());
        }

        SPCDBG(L_INFO, "shutdown fd=" << shutdown_fd[1] << " (+" << shutdown_fd[0] << ")",
               CORE_TRANS_TCP);

        _shutdown_other_fd = shutdown_fd[0];
        _shutdown_fd = shutdown_fd[1];

        struct epoll_event evt;
        memset(&evt, 0, sizeof(evt));
        evt.events = EPOLLIN;
        evt.data.ptr = &_shutdown_fd;
        if (epoll_ctl(_epoll_fd, EPOLL_CTL_ADD, shutdown_fd[0], &evt)) {
            ErrnoString s(errno);
            THROW_CHAR(TCPReceiver, "epoll_ctl_add failed", TRANSSystemCallFailed, "epoll_ctl_add",
                       s.c_str());
        }

        // The acceptor's epoll instance: the accept ports, the connections being accepted, and
        // the shutdown request; and what it hands over to the receive loop
        _accept_epoll_fd = epoll_create1(EPOLL_CLOEXEC);
        _handoff_fd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
        if (_accept_epoll_fd == -1 || _handoff_fd == -1) {
            ErrnoString s(errno);
            THROW_CHAR(TCPReceiver, "epoll_create1() or eventfd() failed", TRANSSystemCallFailed,
                       "epoll_create1", s.c_str());
        }
        memset(&evt, 0, sizeof(evt));
        evt.events = EPOLLIN;
        evt.data.ptr = &_shutdown_fd;
        if (epoll_ctl(_accept_epoll_fd, EPOLL_CTL_ADD, shutdown_fd[0], &evt)) {
            ErrnoString s(errno);
            THROW_CHAR(TCPReceiver, "epoll_ctl_add failed", TRANSSystemCallFailed, "epoll_ctl_add",
                       s.c_str());
        }
        memset(&evt, 0, sizeof(evt));
        evt.events = EPOLLIN;
        evt.data.ptr = &_handoff_fd;
        if (epoll_ctl(_epoll_fd, EPOLL_CTL_ADD, _handoff_fd, &evt)) {
            ErrnoString s(errno);
            THROW_CHAR(TCPReceiver, "epoll_ctl_add failed", TRANSSystemCallFailed, "epoll_ctl_add",
                       s.c_str());
        }
        // With TLS: the acceptor tells the receive loop that the TLS files changed
        if (_secure) {
            _recheck_fd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
            memset(&evt, 0, sizeof(evt));
            evt.events = EPOLLIN;
            evt.data.ptr = &_recheck_fd;
            if (_recheck_fd == -1 || epoll_ctl(_epoll_fd, EPOLL_CTL_ADD, _recheck_fd, &evt)) {
                ErrnoString s(errno);
                THROW_CHAR(TCPReceiver, "eventfd() or epoll_ctl_add failed", TRANSSystemCallFailed,
                           "eventfd", s.c_str());
            }
        }
    }

    // TODO make internal_port_data_t accept port constructor
    internal_port_data_t* pd = new internal_port_data_t;
    pd->user_data = p->user_data;
    pd->callback = p->callback;
    pd->accept = true;
    pd->sock = new InetSocket;
    pd->recipients = p->recipients;
    pd->connections = p->recipients.size();
    if (p->ns_label) {
        pd->ns_label = p->ns_label;
    }
    if (p->operator_ns_label) {
        pd->operator_ns_label = p->operator_ns_label;
    }
    pd->prefetch_buffer = NULL;
    pd->prefetch_size = 0;
    pd->prefetch_offset = 0;
    DataSender::Id id;
    pd->senderId = id;
    pd->epollRegistered = false;
    pd->otherJobs = p->otherJobs;
    pd->listener = NULL;

    try {
        pd->sock->bind(tcp_port, addr);
    } catch (SocketException& ex) {
        SPCDBG(L_ERROR,
               "Caught exception " << ex.getType() << " thrown from: " << ex.getLocation()
                                   << " with explanation: " << ex.getExplanation(),
               CORE_TRANS_TCP);
        THROW_NESTED(BindFailed, "Unable to bind to " << tcp_port, ex, TRANSSystemCallFailed,
                     "bind", "");
    }

    pd->sock->listen();
    // The acceptor accepts every connection there is, then waits
    pd->sock->setflag(O_NONBLOCK);
    _listeners.insert(pd);

    if (!pd->epollRegistered) {
        struct epoll_event evt;
        memset(&evt, 0, sizeof(evt));
        evt.events = EPOLLIN;
        evt.data.ptr = pd;
        if (epoll_ctl(_accept_epoll_fd, EPOLL_CTL_ADD, **pd->sock, &evt)) {
            ErrnoString s(errno);
            THROW_CHAR(TCPReceiver, "epoll_ctl(... EPOLL_CTL_ADD) failed", TRANSSystemCallFailed,
                       "epoll_ctl(... EPOLL_CTL_ADD)", s.c_str());
        }
        pd->epollRegistered = true;
    } else {
        // Socket already registered with epoll
        std::stringstream ss;
        ss << "Socket fd=" << **pd->sock << " from sender " << pd->senderId
           << " already registered with the epoll instance";
        THROW_STRING(LogicError, pd->ns_label.str(), TRANSLogicError, ss.str().c_str());
    }
    return pd;
}

TCPReceiver::internal_port_data_t* TCPReceiver::newDataPort(internal_port_data_t* accept_port,
                                                            InetSocket* socket,
                                                            bool required,
                                                            const DataSender::Id& senderId)
{
    // TODO make internal_port_data_t data port constructor
    std::unique_ptr<internal_port_data_t> new_pd(new internal_port_data_t);
#ifdef PREFETCH_SIZE
    new_pd->prefetch_buffer = new unsigned char[PREFETCH_SIZE];
#else
    new_pd->prefetch_buffer = NULL;
#endif
    new_pd->user_data = accept_port->user_data;
    new_pd->callback = accept_port->callback;
    new_pd->accept = false;
    new_pd->sock = socket;
    new_pd->ns_label = accept_port->ns_label;
    new_pd->operator_ns_label = accept_port->operator_ns_label;
    new_pd->connections = 0;
    new_pd->reqConnFlag = required;
    new_pd->prefetch_offset = 0;
    new_pd->prefetch_size = 0;
    new_pd->epollRegistered = false;
    new_pd->senderId = senderId;
    new_pd->otherJobs = accept_port->otherJobs;
    new_pd->listener = accept_port;
    return new_pd.release();
}

void TCPReceiver::checkConnectionHandshake(unsigned char* data,
                                           uint32_t size,
                                           const string& ns_label,
                                           bool& required,
                                           DataSender::Id& senderId)
{
    try {
        // Check the handshake by creating the object
        SBuffer sbuf(data, size);
        // The constructor throws an exception if erroneous connection.
        ConnectionHandshake handshake(sbuf, ns_label);
        required = handshake.isRequiredConnection();
        senderId = handshake.getSenderId();
    } catch (UnexpectedInstanceException const& ex) {
        SPCDBG(L_ERROR,
               "Rejecting Connection for input port "
                 << QT(ns_label) << ", connection handshake exception : " << ex.getExplanation(),
               CORE_TRANS_TCP);
        THROW_NESTED(HandshakeError, "Unexpected instance exception", ex);
    } catch (UnexpectedLabelException const& ex) {
        SPCDBG(L_ERROR,
               "Rejecting Connection for input port "
                 << QT(ns_label) << ", connection handshake exception : " << ex.getExplanation(),
               CORE_TRANS_TCP);
        THROW_NESTED(HandshakeError, "Unexpected label exception", ex);
    } catch (DistilleryException const& ex) {
        SPCDBG(L_ERROR,
               "Rejecting Connection for input port "
                 << QT(ns_label) << ", connection handshake exception : " << ex.getExplanation(),
               CORE_TRANS_TCP);
        THROW_NESTED(HandshakeError, "Bad Connection Handshake", ex);
    }
}

std::string TCPReceiver::refusal(InetSocket* socket,
                                 const internal_port_data_t* accept_port,
                                 const DataSender::Id* senderId)
{
    uint64_t peerJob = 0;
    if (!socket->getPeerJob(peerJob)) {
        return "it has no verified certificate";
    }
    if (accept_port->ns_label.empty()) {
        // A connection of the transport's own tests has no label: any job of the installation.
        return "";
    }
    uint64_t ownJob = accept_port->ns_label.getJobId();
    if (senderId != NULL && senderId->jobId != peerJob) {
        return "it says it is a PE of job " + toString(senderId->jobId) +
               ", its certificate is of job " + toString(peerJob);
    }
    if (peerJob != ownJob && !accept_port->otherJobs) {
        return "its certificate is of job " + toString(peerJob) + ", and this input port of job " +
               toString(ownJob) + " imports no stream";
    }
    return "";
}

/*
 * The acceptor.
 */

void TCPReceiver::startAcceptor()
{
    if (_acceptor.joinable()) {
        return;
    }
    _acceptor = std::thread(&TCPReceiver::acceptLoop, this);
}

void TCPReceiver::stopAcceptor()
{
    if (!_acceptor.joinable()) {
        return;
    }
    _acceptor_stop.store(true, std::memory_order_release);
    char c = 'x';
    if (!writeAll(_shutdown_fd, &c, 1)) {
        ErrnoString s(errno);
        SPCDBG(L_ERROR, "Cannot stop the acceptor: " << s.c_str(), CORE_TRANS_TCP);
    }
    _acceptor.join();
}

TCPReceiver::AcceptStats TCPReceiver::acceptStats() const
{
    AcceptStats stats;
    stats.accepted = _stat_accepted.load(std::memory_order_relaxed);
    stats.handedOver = _stat_handed_over.load(std::memory_order_relaxed);
    stats.evicted = _stat_evicted.load(std::memory_order_relaxed);
    stats.expired = _stat_expired.load(std::memory_order_relaxed);
    stats.refused = _stat_refused.load(std::memory_order_relaxed);
    stats.closedByPeer = _stat_closed_by_peer.load(std::memory_order_relaxed);
    stats.peakPending = _stat_peak.load(std::memory_order_relaxed);
    stats.evictedPastTls = _stat_evicted_past_tls.load(std::memory_order_relaxed);
    stats.peakPastTls = _stat_peak_past_tls.load(std::memory_order_relaxed);
    stats.untrusted = _stat_untrusted.load(std::memory_order_relaxed);
    stats.rechecks = _stat_rechecks.load(std::memory_order_relaxed);
    return stats;
}

void TCPReceiver::checkTlsFiles()
{
    const uint64_t generation = TlsContext::refresh();
    if (generation == _acceptor_generation) {
        return;
    }
    const bool first = _acceptor_generation == 0;
    _acceptor_generation = generation;
    if (first) {
        return;
    }
    SPCDBG(L_INFO, "The TLS files changed: the peers of the connections are checked again",
           CORE_TRANS_TCP);
    uint64_t one = 1;
    if (::write(_recheck_fd, &one, sizeof(one)) != sizeof(one) && errno != EAGAIN) {
        ErrnoString s(errno);
        SPCDBG(L_ERROR, "Cannot ask for the connections to be checked again: " << s.c_str(),
               CORE_TRANS_TCP);
    }
}

bool TCPReceiver::peerStillTrusted(internal_port_data_t* pd)
{
    std::string why;
    if (pd->sock->peerStillTrusted(why)) {
        return true;
    }
    _stat_untrusted.fetch_add(1, std::memory_order_relaxed);
    SPCDBG(L_ERROR,
           "Closing the TLS connection of sender "
             << QT(pd->senderId) << " on input port " << QT(pd->ns_label)
             << ": its certificate no longer verifies (" << why << ")",
           CORE_TRANS_TCP);
    return false;
}

void TCPReceiver::takeRecheckRequest()
{
    // The eventfd stays readable (epoll is level-triggered) until it is read
    uint64_t count = 0;
    if (::read(_recheck_fd, &count, sizeof(count)) < 0 && errno != EAGAIN) {
        ErrnoString s(errno);
        SPCDBG(L_ERROR, "Cannot read the check count: " << s.c_str(), CORE_TRANS_TCP);
    }
    _stat_rechecks.fetch_add(1, std::memory_order_relaxed);
}

void TCPReceiver::recheckPeers()
{
    takeRecheckRequest();
    for (internal_port_data_t* pd : _port_data) {
        if (!pd->accept && pd->epollRegistered && !peerStillTrusted(pd)) {
            // As a connection lost: its sender connects again (and is refused if it must be)
            closeDataPort(pd);
        }
    }
}

uint32_t TCPReceiver::recheckWaiting(PortList& waiting)
{
    takeRecheckRequest();
    uint32_t again = 0;
    PortList::iterator it = waiting.begin();
    while (it != waiting.end()) {
        internal_port_data_t* pd = *it;
        if (peerStillTrusted(pd)) {
            it++;
            continue;
        }
        // A required sender is waited for again: it connects again (and is refused if it must be)
        internal_port_data_t* listener = pd->listener;
        if (pd->reqConnFlag && listener != NULL &&
            listener->connections < listener->recipients.size()) {
            listener->connections++;
            again++;
        }
        pd->sock->close();
        deletePort(pd);
        it = waiting.erase(it);
    }
    return again;
}

void TCPReceiver::acceptLoop()
{
    SPCDBG(L_DEBUG, "The acceptor starts", CORE_TRANS_TCP);
    const int MAX_EVENTS = 16;
    struct epoll_event events[MAX_EVENTS];
    bool stop = false;
    if (_secure) {
        checkTlsFiles();
    }
    while (!stop && !_acceptor_stop.load(std::memory_order_acquire)) {
        // Until the first deadline of a connection being accepted; with TLS, a look at the TLS
        // files now and then
        int timeout = _secure ? TLS_REFRESH_MS : -1;
        if (!_pending.empty()) {
            int64_t first = INT64_MAX;
            for (pending_connection_t* pc : _pending) {
                first = std::min(first, pc->deadline);
            }
            int64_t left = first - monotonicNanos();
            timeout = left <= 0 ? 0 : static_cast<int>(std::min<int64_t>(left / 1000000 + 1, 1000));
        }
        int n = epoll_wait(_accept_epoll_fd, events, MAX_EVENTS, timeout);
        if (n < 0) {
            if (errno == EINTR) {
                continue;
            }
            ErrnoString s(errno);
            SPCDBG(L_ERROR, "The acceptor's epoll_wait failed: " << s.c_str(), CORE_TRANS_TCP);
            usleep(100000);
            continue;
        }
        for (int i = 0; i < n && !stop; i++) {
            // The kinds of tags: the shutdown pipe, a connection being accepted, an accept port;
            // anything else is an event of a connection closed by an earlier event of the batch
            void* ptr = events[i].data.ptr;
            if (ptr == &_shutdown_fd) {
                stop = true;
                break;
            }
            pending_connection_t* pc = static_cast<pending_connection_t*>(ptr);
            internal_port_data_t* listener = static_cast<internal_port_data_t*>(ptr);
            if (_pending.count(pc) != 0) {
                advance(pc);
            } else if (_listeners.count(listener) != 0) {
                acceptAll(listener);
            }
        }
        // The connections whose handshake is late
        const int64_t now = monotonicNanos();
        std::vector<pending_connection_t*> late;
        for (pending_connection_t* pc : _pending) {
            if (pc->deadline <= now) {
                late.push_back(pc);
            }
        }
        for (pending_connection_t* pc : late) {
            SPCDBG(L_INFO,
                   "Closing a connection to input port "
                     << QT(pc->accept_port->ns_label) << " from " << addressOf(pc->peer) << ": its "
                     << (pc->step == pending_connection_t::TLS ? "TLS" : "connection")
                     << " handshake is not done in time",
                   CORE_TRANS_TCP);
            _stat_expired.fetch_add(1, std::memory_order_relaxed);
            dropPending(pc, true);
        }
        if (_secure && !stop) {
            checkTlsFiles();
        }
    }
    std::vector<pending_connection_t*> all(_pending.begin(), _pending.end());
    for (pending_connection_t* pc : all) {
        dropPending(pc, true);
    }
    SPCDBG(L_DEBUG, "The acceptor stops", CORE_TRANS_TCP);
}

void TCPReceiver::makeRoom(in_addr_t peer)
{
    for (int round = 0; round < 2; round++) {
        // First the address's share, then all
        bool ofPeer = round == 0;
        if (ofPeer) {
            auto it = _pending_per_peer.find(peer);
            if (it == _pending_per_peer.end() || it->second < _max_pending_per_peer) {
                continue;
            }
        } else if (_unauthenticated < _max_pending) {
            continue;
        }
        pending_connection_t* oldest = NULL;
        for (pending_connection_t* pc : _pending) {
            if (pc->counted && (!ofPeer || pc->peer == peer) &&
                (oldest == NULL || pc->accepted < oldest->accepted)) {
                oldest = pc;
            }
        }
        if (oldest == NULL) {
            continue;
        }
        uint64_t evicted = _stat_evicted.fetch_add(1, std::memory_order_relaxed) + 1;
        if (evicted % 100 == 1) {
            SPCDBG(L_WARN,
                   "Input port " << QT(oldest->accept_port->ns_label)
                                 << " closed a connection from " << addressOf(oldest->peer)
                                 << " still in its handshake, the oldest, for a new one from "
                                 << addressOf(peer) << ": " << _unauthenticated
                                 << " connections in their handshake (" << evicted
                                 << " closed so far)",
                   CORE_TRANS_TCP);
        }
        dropPending(oldest, true);
    }
}

void TCPReceiver::uncount(pending_connection_t* pc)
{
    if (pc->counted) {
        pc->counted = false;
        _unauthenticated--;
        auto it = _pending_per_peer.find(pc->peer);
        if (it != _pending_per_peer.end() && --it->second == 0) {
            _pending_per_peer.erase(it);
        }
    }
    if (pc->pastTls) {
        pc->pastTls = false;
        _past_tls--;
        auto it = _past_tls_per_peer.find(pc->peer);
        if (it != _past_tls_per_peer.end() && --it->second == 0) {
            _past_tls_per_peer.erase(it);
        }
        auto jt = _past_tls_per_job.find(pc->peerJob);
        if (jt != _past_tls_per_job.end() && --jt->second == 0) {
            _past_tls_per_job.erase(jt);
        }
    }
}

void TCPReceiver::makeRoomPastTls(in_addr_t peer, uint64_t job)
{
    for (int round = 0; round < 3; round++) {
        // First the job's share, then the address's, then all
        bool full;
        if (round == 0) {
            auto it = _past_tls_per_job.find(job);
            full = it != _past_tls_per_job.end() && it->second >= _max_past_tls_per_job;
        } else if (round == 1) {
            auto it = _past_tls_per_peer.find(peer);
            full = it != _past_tls_per_peer.end() && it->second >= _max_past_tls_per_peer;
        } else {
            full = _past_tls >= _max_past_tls;
        }
        if (!full) {
            continue;
        }
        pending_connection_t* oldest = NULL;
        for (pending_connection_t* pc : _pending) {
            if (pc->pastTls && (round != 0 || pc->peerJob == job) &&
                (round != 1 || pc->peer == peer) &&
                (oldest == NULL || pc->accepted < oldest->accepted)) {
                oldest = pc;
            }
        }
        if (oldest == NULL) {
            continue;
        }
        uint64_t evicted = _stat_evicted_past_tls.fetch_add(1, std::memory_order_relaxed) + 1;
        if (evicted % 100 == 1) {
            SPCDBG(L_WARN,
                   "Input port " << QT(oldest->accept_port->ns_label)
                                 << " closed a TLS connection of job " << oldest->peerJob
                                 << " from " << addressOf(oldest->peer)
                                 << " still in its connection handshake, the oldest, for a new one"
                                 << " of job " << job << " from " << addressOf(peer) << ": "
                                 << _past_tls << " connections in their connection handshake ("
                                 << evicted << " closed so far)",
                   CORE_TRANS_TCP);
        }
        dropPending(oldest, true);
    }
}

void TCPReceiver::countPastTls(pending_connection_t* pc, uint64_t job)
{
    pc->pastTls = true;
    pc->peerJob = job;
    _past_tls++;
    _past_tls_per_peer[pc->peer]++;
    _past_tls_per_job[job]++;
    if (_past_tls > _stat_peak_past_tls.load(std::memory_order_relaxed)) {
        _stat_peak_past_tls.store(_past_tls, std::memory_order_relaxed);
    }
}

void TCPReceiver::acceptAll(internal_port_data_t* accept_port)
{
    const int listen_fd = **accept_port->sock;
    // A few at a time: the connections being accepted and their deadlines go on meanwhile (epoll
    // says the port is ready again)
    for (int accepts = 0; accepts < MAX_ACCEPTS_PER_WAKEUP; accepts++) {
        struct sockaddr_in addr;
        socklen_t len = sizeof(addr);
        memset(&addr, 0, sizeof(addr));
        int fd =
          ::accept4(listen_fd, reinterpret_cast<struct sockaddr*>(&addr), &len, SOCK_CLOEXEC);
        if (fd < 0) {
            if (errno == EINTR || errno == ECONNABORTED) {
                continue;
            }
            if (errno != EAGAIN && errno != EWOULDBLOCK) {
                ErrnoString s(errno);
                SPCDBG(L_WARN,
                       "Cannot accept a connection on input port " << QT(accept_port->ns_label)
                                                                   << ": " << s.c_str(),
                       CORE_TRANS_TCP);
                if (errno == EMFILE || errno == ENFILE) {
                    // Wait a little: epoll says the port is ready again at once
                    usleep(10000);
                }
            }
            return;
        }
        in_addr_t peer = addr.sin_family == AF_INET ? addr.sin_addr.s_addr : 0;
        _stat_accepted.fetch_add(1, std::memory_order_relaxed);
        SPCDBG(L_INFO,
               "New connection accepted on " << QT(accept_port->ns_label) << " from "
                                             << addressOf(peer) << ": " << fd,
               CORE_TRANS_TCP);
        makeRoom(peer);
        InetSocket* socket = NULL;
        try {
            socket = TCPInstance::instance()->newSocket(true, _secure);
        } catch (DistilleryException const& ex) {
            ::close(fd);
            _stat_refused.fetch_add(1, std::memory_order_relaxed);
            SPCDBG(L_ERROR,
                   "Cannot take a connection on input port " << QT(accept_port->ns_label) << ": "
                                                             << ex.getExplanation(),
                   CORE_TRANS_TCP);
            continue;
        }
        try {
            // The socket owns the fd from here
            socket->attachNonBlocking(fd);
        } catch (DistilleryException const& ex) {
            delete socket;
            _stat_refused.fetch_add(1, std::memory_order_relaxed);
            SPCDBG(L_INFO,
                   "Skipping Connection for input port "
                     << QT(accept_port->ns_label) << ", socket exception : " << ex.getExplanation(),
                   CORE_TRANS_TCP);
            continue;
        }
        pending_connection_t* pc = new pending_connection_t;
        pc->accept_port = accept_port;
        pc->socket = socket;
        pc->fd = fd;
        pc->peer = peer;
        pc->accepted = monotonicNanos();
        // The TLS handshake within its time; then the connection handshake within its own
        pc->deadline =
          pc->accepted +
          (_secure ? _tls_accept_timeout_ns
                   : static_cast<int64_t>(ConnectionHandshake::getTimeoutUsec(false)) * 1000);
        pc->step = _secure ? pending_connection_t::TLS : pending_connection_t::HEADER;
        struct epoll_event evt;
        memset(&evt, 0, sizeof(evt));
        evt.events = EPOLLIN;
        evt.data.ptr = pc;
        if (epoll_ctl(_accept_epoll_fd, EPOLL_CTL_ADD, fd, &evt)) {
            ErrnoString s(errno);
            SPCDBG(L_ERROR, "Cannot watch a connection being accepted: " << s.c_str(),
                   CORE_TRANS_TCP);
            delete socket;
            delete pc;
            continue;
        }
        _pending.insert(pc);
        _unauthenticated++;
        _pending_per_peer[peer]++;
        if (_unauthenticated > _stat_peak.load(std::memory_order_relaxed)) {
            _stat_peak.store(_unauthenticated, std::memory_order_relaxed);
        }
        advance(pc);
    }
}

void TCPReceiver::advance(pending_connection_t* pc)
{
    internal_port_data_t* accept_port = pc->accept_port;
    const std::string label = accept_port->ns_label.str();
    try {
        for (;;) {
            switch (pc->step) {
                case pending_connection_t::TLS: {
                    InetSocket::AcceptStatus status = pc->socket->acceptStep();
                    if (status != InetSocket::ACCEPTED) {
                        uint32_t want = status == InetSocket::WANTS_WRITE ? EPOLLOUT : EPOLLIN;
                        if (want != pc->events) {
                            struct epoll_event evt;
                            memset(&evt, 0, sizeof(evt));
                            evt.events = want;
                            evt.data.ptr = pc;
                            if (epoll_ctl(_accept_epoll_fd, EPOLL_CTL_MOD, pc->fd, &evt) == 0) {
                                pc->events = want;
                            }
                        }
                        return;
                    }
                    if (pc->events != EPOLLIN) {
                        struct epoll_event evt;
                        memset(&evt, 0, sizeof(evt));
                        evt.events = EPOLLIN;
                        evt.data.ptr = pc;
                        if (epoll_ctl(_accept_epoll_fd, EPOLL_CTL_MOD, pc->fd, &evt) == 0) {
                            pc->events = EPOLLIN;
                        }
                    }
                    // The port's job, at once: a PE of another job reads nothing of a port that
                    // imports no stream, and sends it nothing
                    std::string why = refusal(pc->socket, accept_port, NULL);
                    if (!why.empty()) {
                        SPCDBG(L_ERROR,
                               "Refusing a TLS connection on input port " << QT(label) << ": "
                                                                          << why,
                               CORE_TRANS_TCP);
                        _stat_refused.fetch_add(1, std::memory_order_relaxed);
                        dropPending(pc, true);
                        return;
                    }
                    // Past TLS: a PE of the installation, which no longer counts against the
                    // limits of the TLS handshakes, but against those past it (of its job, of
                    // its address); its connection handshake within its time
                    uncount(pc);
                    uint64_t peerJob = 0;
                    pc->socket->getPeerJob(peerJob);
                    makeRoomPastTls(pc->peer, peerJob);
                    countPastTls(pc, peerJob);
                    pc->deadline =
                      monotonicNanos() +
                      static_cast<int64_t>(ConnectionHandshake::getTimeoutUsec(true)) * 1000;
                    pc->step = pending_connection_t::HEADER;
                    pc->got = 0;
                    break;
                }
                case pending_connection_t::HEADER: {
                    if (label.empty()) {
                        // No connection handshake without a label (the transport's tests)
                        handOver(pc, true, DataSender::Id());
                        return;
                    }
                    ssize_t n = pc->socket->readNonBlocking(pc->header + pc->got,
                                                            sizeof(pc->header) - pc->got);
                    if (n < 0) {
                        return;
                    }
                    if (n == 0) {
                        SPCDBG(L_INFO,
                               "Connection to input port " << QT(label) << " from "
                                                           << addressOf(pc->peer)
                                                           << " closed before its handshake",
                               CORE_TRANS_TCP);
                        _stat_closed_by_peer.fetch_add(1, std::memory_order_relaxed);
                        dropPending(pc, true);
                        return;
                    }
                    pc->got += static_cast<uint32_t>(n);
                    if (pc->got < sizeof(pc->header)) {
                        break;
                    }
                    socket_header_t hdr;
                    memcpy(&hdr, pc->header, sizeof(hdr));
                    uint32_t size = hdr.messageSize();
                    if (!hdr.isValid() || size == 0 || size > MAX_HANDSHAKE_SIZE) {
                        SPCDBG(L_ERROR,
                               "Rejecting Connection for input port "
                                 << QT(label) << " from " << addressOf(pc->peer) << ": "
                                 << (hdr.isValid()
                                       ? "a connection handshake of " + toString(size) + " bytes"
                                       : std::string("no connection handshake")),
                               CORE_TRANS_TCP);
                        _stat_refused.fetch_add(1, std::memory_order_relaxed);
                        dropPending(pc, true);
                        return;
                    }
                    pc->size = size;
                    pc->body.reset(new unsigned char[size]);
                    pc->got = 0;
                    pc->step = pending_connection_t::BODY;
                    break;
                }
                case pending_connection_t::BODY: {
                    ssize_t n =
                      pc->socket->readNonBlocking(pc->body.get() + pc->got, pc->size - pc->got);
                    if (n < 0) {
                        return;
                    }
                    if (n == 0) {
                        SPCDBG(L_INFO,
                               "Connection to input port " << QT(label) << " from "
                                                           << addressOf(pc->peer)
                                                           << " closed in its handshake",
                               CORE_TRANS_TCP);
                        _stat_closed_by_peer.fetch_add(1, std::memory_order_relaxed);
                        dropPending(pc, true);
                        return;
                    }
                    pc->got += static_cast<uint32_t>(n);
                    if (pc->got < pc->size) {
                        break;
                    }
                    bool required = true;
                    DataSender::Id senderId;
                    checkConnectionHandshake(pc->body.get(), pc->size, label, required, senderId);
                    if (pc->socket->isSecure()) {
                        std::string why = refusal(pc->socket, accept_port, &senderId);
                        if (!why.empty()) {
                            SPCDBG(L_ERROR,
                                   "Refusing a TLS connection on input port " << QT(label) << ": "
                                                                              << why,
                                   CORE_TRANS_TCP);
                            _stat_refused.fetch_add(1, std::memory_order_relaxed);
                            dropPending(pc, true);
                            return;
                        }
                    }
                    handOver(pc, required, senderId);
                    return;
                }
            }
        }
    } catch (const HandshakeErrorException& ex) {
        SPCDBG(L_INFO,
               "Rejecting Connection for input port "
                 << QT(label) << ", connection handshake exception : " << ex.getExplanation(),
               CORE_TRANS_TCP);
    } catch (const CertificateValidationFailedException& ex) {
        // A client whose certificate does not verify: revoked, expired, of another CA...
        SPCDBG(L_ERROR,
               "Refusing a TLS connection on input port "
                 << QT(label) << " from " << addressOf(pc->peer) << ": " << ex.getExplanation(),
               CORE_TRANS_TCP);
    } catch (const DistilleryException& ex) {
        SPCDBG(L_INFO,
               "Skipping Connection for input port "
                 << QT(label) << ", socket exception : " << ex.getExplanation(),
               CORE_TRANS_TCP);
    } catch (const std::exception& ex) {
        SPCDBG(L_ERROR, "Skipping Connection for input port " << QT(label) << ": " << ex.what(),
               CORE_TRANS_TCP);
    }
    _stat_refused.fetch_add(1, std::memory_order_relaxed);
    dropPending(pc, true);
}

void TCPReceiver::handOver(pending_connection_t* pc, bool required, const DataSender::Id& senderId)
{
    epoll_ctl(_accept_epoll_fd, EPOLL_CTL_DEL, pc->fd, NULL);
    // The receive loop reads it as it reads every connection: blocking, once epoll says
    pc->socket->setBlocking();
    internal_port_data_t* new_pd = newDataPort(pc->accept_port, pc->socket, required, senderId);
    pc->socket = NULL;
    dropPending(pc, false);
    _stat_handed_over.fetch_add(1, std::memory_order_relaxed);
    {
        std::lock_guard<std::mutex> lock(_handoff_mutex);
        _handoff.push_back(new_pd);
    }
    uint64_t one = 1;
    if (::write(_handoff_fd, &one, sizeof(one)) != sizeof(one) && errno != EAGAIN) {
        ErrnoString s(errno);
        SPCDBG(L_ERROR, "Cannot hand over a connection: " << s.c_str(), CORE_TRANS_TCP);
    }
}

void TCPReceiver::dropPending(pending_connection_t* pc, bool close)
{
    if (_pending.erase(pc) == 0) {
        return;
    }
    uncount(pc);
    if (close && pc->socket != NULL) {
        epoll_ctl(_accept_epoll_fd, EPOLL_CTL_DEL, pc->fd, NULL);
        pc->socket->close();
        delete pc->socket;
        pc->socket = NULL;
    }
    delete pc;
}

void TCPReceiver::takeHandedOver(std::deque<internal_port_data_t*>& into)
{
    uint64_t count = 0;
    if (::read(_handoff_fd, &count, sizeof(count)) < 0 && errno != EAGAIN) {
        ErrnoString s(errno);
        SPCDBG(L_ERROR, "Cannot read the hand-over count: " << s.c_str(), CORE_TRANS_TCP);
    }
    std::lock_guard<std::mutex> lock(_handoff_mutex);
    while (!_handoff.empty()) {
        into.push_back(_handoff.front());
        _handoff.pop_front();
    }
}

void TCPReceiver::registerConnection(internal_port_data_t* new_pd)
{
    SPCDBG(L_DEBUG,
           "Accept port " << new_pd->ns_label.str() << ": registering connection from sender id "
                          << QT(new_pd->senderId) << " with PE restart count "
                          << new_pd->senderId.peRestartCount,
           CORE_TRANS_TCP);
    _port_data.push_back(new_pd);
    if (!new_pd->epollRegistered) {
        struct epoll_event evt;
        memset(&evt, 0, sizeof(evt));
        evt.events = EPOLLIN;
        evt.data.ptr = new_pd;
        if (epoll_ctl(_epoll_fd, EPOLL_CTL_ADD, **new_pd->sock, &evt)) {
            ErrnoString s(errno);
            THROW_CHAR(TCPReceiver, "epoll_ctl_add failed", TRANSSystemCallFailed,
                       "epoll_ctl(...EPOLL_CTL_ADD)", s.c_str());
        }
        new_pd->epollRegistered = true;
        new_pd->callback->onConnected(new_pd->ns_label.getPortId(), new_pd->senderId.toPortLabel(),
                                      !new_pd->reqConnFlag);
    } else {
        // Socket already registered with epoll
        std::stringstream ss;
        ss << "Socket fd=" << **new_pd->sock << " from " << new_pd->senderId
           << " already registered with the epoll instance";
        THROW_STRING(LogicError, new_pd->ns_label.str(), TRANSLogicError, ss.str().c_str());
    }
}

void TCPReceiver::takeConnections()
{
    std::deque<internal_port_data_t*> accepted;
    takeHandedOver(accepted);
    while (!accepted.empty()) {
        internal_port_data_t* new_pd = accepted.front();
        accepted.pop_front();
        internal_port_data_t* listener = new_pd->listener;
        try {
            // Verified with TLS files older than the receive loop's check
            if (_secure && !peerStillTrusted(new_pd)) {
                new_pd->sock->close();
                deletePort(new_pd);
                continue;
            }
            rejectSameSender(&new_pd, _port_data);
            rejectUnexpectedSender(&new_pd, listener);
            if (new_pd != NULL) {
                registerConnection(new_pd);
            }
        } catch (...) {
            // The one that failed, unless it is the ports' already (registerConnection()), and
            // the others: closed
            if (new_pd != NULL &&
                std::find(_port_data.begin(), _port_data.end(), new_pd) == _port_data.end()) {
                new_pd->sock->close();
                deletePort(new_pd);
            }
            for (internal_port_data_t* pd : accepted) {
                pd->sock->close();
                deletePort(pd);
            }
            throw;
        }
    }
}

void TCPReceiver::closeDataPort(internal_port_data_t* pd)
{
    if (pd->epollRegistered) {
        if (epoll_ctl(_epoll_fd, EPOLL_CTL_DEL, **pd->sock, NULL)) {
            ErrnoString s(errno);
            THROW(TCPReceiver, "Unable to remove fd=" << **pd->sock << " from epoll",
                  TRANSSystemCallFailed, "epoll_ctl(...EPOLL_CTL_DEL)", s.c_str());
        }
        pd->epollRegistered = false;
        pd->callback->onDisconnected(pd->ns_label.getPortId(), pd->senderId.toPortLabel(),
                                     !pd->reqConnFlag);
    } else {
        // Trying to unregister a socket which is not registered with epoll
        std::stringstream ss;
        ss << " Trying to remove fd=" << **pd->sock << " from sender " << pd->senderId
           << " from epoll instance when socket not registered";
        // TODO remove        THROW_STRING(LogicError, pd->ns_label.str(), TRANSLogicError,
        // ss.str().c_str());
        SPCDBG(L_DEBUG, "Receiver " << pd->ns_label.str() << ss.str().c_str(), CORE_TRANS_TCP);
    }
    if (pd->sock != NULL) {
        pd->sock->close();
    }
    pd->prefetch_size = 0;
}

void TCPReceiver::deletePort(internal_port_data_t* pd)
{
    if (pd->sock != NULL) {
        delete pd->sock;
    }
#ifdef PREFETCH_SIZE
    delete[] pd->prefetch_buffer;
#endif
    delete pd;
}

void TCPReceiver::rejectSameSender(internal_port_data_t** ppd, PortList& ports)
{
    internal_port_data_t* newPd = *ppd;

    // Check only for data ports which do not have a test senderId
    if (isAcceptPort(newPd) || newPd->senderId.isForTesting()) {
        return;
    }

    SPCDBG(L_DEBUG, "Checking accepted connection from senderId: " << QT(newPd->senderId),
           CORE_TRANS_TCP);

    PortList::iterator it = ports.begin();
    while (it != ports.end()) {
        internal_port_data_t* pd = *it;
        if (isAcceptPort(pd) || pd->senderId.isForTesting()) {
            it++;
            continue;
        }

        SPCDBG(L_TRACE, "Compare with pd senderId: " << QT(pd->senderId), CORE_TRANS_TCP);

        if (pd->senderId.jobId == newPd->senderId.jobId &&
            pd->senderId.peId == newPd->senderId.peId &&
            pd->senderId.outPortId == newPd->senderId.outPortId) {

            if (pd->senderId.peRestartCount <= newPd->senderId.peRestartCount) {
                SPCDBG(L_INFO,
                       "Accepting new connection from sender id "
                         << QT(newPd->senderId) << " with PE restart count "
                         << newPd->senderId.peRestartCount
                         << ", closing existing connection from PE with restart count "
                         << pd->senderId.peRestartCount,
                       CORE_TRANS_TCP);

                // newPd has higher or same PE launch count, close old pd and
                // remove from list
                closeDataPort(pd);
                deletePort(pd);
                PortList::iterator tmp(it);
                it++;
                ports.erase(tmp);

                // TODO for equal launch counts, investigate draining the old
                // connection before reading the new one
            } else if (pd->senderId.peRestartCount > newPd->senderId.peRestartCount) {
                SPCDBG(
                  L_INFO,
                  "Rejecting connection from sender id "
                    << QT(newPd->senderId) << " with PE restart count "
                    << newPd->senderId.peRestartCount
                    << " because a connection exists for same sender id from PE with restart count "
                    << pd->senderId.peRestartCount,
                  CORE_TRANS_TCP);

                // newPd has lower PE launch count, close and delete
                closeDataPort(newPd);
                deletePort(newPd);
                *ppd = NULL; // return NULL pointer
                break;
            }
        } else {
            it++;
        }
    }
}

void TCPReceiver::rejectUnexpectedSender(internal_port_data_t** ppd, internal_port_data_t* pd)
{
    if (*ppd == NULL) {
        return;
    }
    std::string newLabel = (*ppd)->senderId.toPortLabel().str();
    if ((*ppd)->reqConnFlag && pd->recipients.count(newLabel) != 1) {
        SPCDBG(L_WARN, "Rejecting unexpected connection " << newLabel << " on " << QT(pd->ns_label),
               CORE_TRANS_TCP);
        closeDataPort(*ppd);
        deletePort(*ppd);
        *ppd = NULL;
    }
}

void TCPReceiver::wait()
{
    assert(_wait_called == false);
    _wait_called = true;

    PortList new_clients;
    uint32_t total_recipients = 0;
    // The connections handed over and not looked at yet, and the one being looked at
    std::deque<internal_port_data_t*> accepted;
    internal_port_data_t* current = NULL;

    // Calculate count of expected connections on all input ports
    PortList::iterator it1 = _port_data.begin();
    while (it1 != _port_data.end()) {
        if (!(*it1)->accept) {
            THROW_STRING(LogicError, (*it1)->ns_label.str(), TRANSLogicError,
                         "(*it1)->accept != true");
        }

        total_recipients += (*it1)->recipients.size();
        it1++;
    }

    try {
        // The acceptor accepts the connections, and hands them over
        startAcceptor();

        // Wait for all expected connections
        while (total_recipients) {
            struct epoll_event evt;
            memset(&evt, 0, sizeof(evt));

            SPCDBG(L_INFO, "Waiting for " << total_recipients << " recipient(s)", CORE_TRANS_TCP);

            int ret = epoll_wait(_epoll_fd, &evt, 1, -1);

            if (ret == -1) {
                if (errno == EINTR) {
                    continue;
                } else {
                    ErrnoString s(errno);
                    THROW(AcceptError, "epoll_wait(" << _epoll_fd << "...)", TRANSSystemCallFailed,
                          "epoll_wait", s.c_str());
                }
            }

            if (ret != 1) {
                THROW(AcceptError, "Expecting 1 from epoll_wait(" << _epoll_fd << "...)",
                      TRANSSystemCallFailed, "epoll_wait", ret);
            }
            if (evt.data.ptr == &_shutdown_fd) {
                SPCDBG(L_INFO, "Shutdown signal received", CORE_TRANS_TCP);
                doShutdown();
                THROW(ShutdownRequested, "");
            }
            if (evt.data.ptr == &_recheck_fd) {
                // The TLS files changed: the connections accepted so far are checked again
                uint32_t again = recheckWaiting(new_clients);
                if (again > 0) {
                    total_recipients += again;
                    SPCDBG(L_INFO,
                           "Waiting again for " << again
                                                << " recipient(s) whose certificate no longer "
                                                   "verifies",
                           CORE_TRANS_TCP);
                }
                continue;
            }
            if (evt.data.ptr != &_handoff_fd) {
                EPollEventString str(evt.events);
                THROW(AcceptError, "Invalid event on epoll_wait(" << _epoll_fd << "...)",
                      TRANSSystemCallFailed, "epoll_wait", str.c_str());
            }

            // The connections that the acceptor accepted
            takeHandedOver(accepted);
            while (!accepted.empty()) {
                internal_port_data_t* new_pd = accepted.front();
                accepted.pop_front();
                current = new_pd;
                internal_port_data_t* pd = new_pd->listener;
                if (_secure && !peerStillTrusted(new_pd)) {
                    current = NULL;
                    new_pd->sock->close();
                    deletePort(new_pd);
                    continue;
                }
                rejectSameSender(&new_pd, new_clients);
                rejectUnexpectedSender(&new_pd, pd);
                current = NULL;

                if (new_pd == NULL) {
                    continue;
                }

                if ((pd->connections > 0) && new_pd->reqConnFlag) {
                    pd->connections--;
                    total_recipients--;

                    if (pd->connections > 0) {
                        SPCDBG(L_INFO,
                               "Still waiting for " << pd->connections << " recipients on "
                                                    << QT(pd->ns_label),
                               CORE_TRANS_TCP);
                    }
                } else {
                    SPCDBG(L_INFO, "Not waiting for additional connection on " << QT(pd->ns_label),
                           CORE_TRANS_TCP);
                }

                new_clients.push_back(new_pd);
            }
        }

        // For each new connection, register its file descriptor and event EPOLLIN with the current
        // epoll instance _epoll_fd Add new connection to _port_data
        list<internal_port_data_t*>::iterator it2 = new_clients.begin();
        while (it2 != new_clients.end()) {
            internal_port_data_t* pd = *it2;
            _port_data.push_back(pd);

            if (!pd->epollRegistered) {
                struct epoll_event evt;
                memset(&evt, 0, sizeof(evt));
                evt.events = EPOLLIN;
                evt.data.ptr = pd;
                if (epoll_ctl(_epoll_fd, EPOLL_CTL_ADD, **pd->sock, &evt)) {
                    ErrnoString s(errno);
                    THROW(TCPReceiver, "epoll_ctl(" << _epoll_fd << ", EPOLL_CTL_ADD...)",
                          TRANSSystemCallFailed, "epoll_ctl", s.c_str());
                }
                pd->epollRegistered = true;
                pd->callback->onConnected(pd->ns_label.getPortId(), pd->senderId.toPortLabel(),
                                          !pd->reqConnFlag);
            } else {
                // Socket already registered with epoll
                std::stringstream ss;
                ss << "Socket fd=" << **pd->sock << " from " << pd->senderId
                   << " already registered with the epoll instance";
                THROW_STRING(LogicError, pd->ns_label.str(), TRANSLogicError, ss.str().c_str());
            }
            it2++;
        }
    } catch (...) {
        // The connections accepted and not registered: closed (those registered are the ports'),
        // and those handed over and not looked at yet, the one being looked at included
        for (internal_port_data_t* pd : new_clients) {
            if (std::find(_port_data.begin(), _port_data.end(), pd) == _port_data.end()) {
                pd->sock->close();
                deletePort(pd);
            }
        }
        if (current != NULL) {
            accepted.push_front(current);
        }
        for (internal_port_data_t* pd : accepted) {
            pd->sock->close();
            deletePort(pd);
        }
        throw;
    }
}

uint16_t TCPReceiver::port() const
{
    if (_port_data.size() != 1) {
        THROW_CHAR(InvalidArgument, "_port_data.size() != 1", TRANSInvalidArgument,
                   "_port_data.size()", _port_data.size());
    }

    PortList::const_iterator it = _port_data.begin();
    return (*it)->sock->getPort();
}

void TCPReceiver::getAllConnectionLabels(std::vector<std::string>& labels) const
{
    PortList::const_iterator it = _port_data.begin();
    for (; it != _port_data.end(); it++) {
        std::set<std::string>::const_iterator jt = (*it)->recipients.begin();
        for (; jt != (*it)->recipients.end(); jt++) {
            unsigned long long portId = (*it)->ns_label.getPortId();
            std::string prefix = boost::lexical_cast<std::string>(portId) + ":";
            labels.push_back(prefix + *jt);
        }
    }
}

void TCPReceiver::shutdown()
{
    _shutdown_requested.store(true, std::memory_order_release);
    char c = 'x';
    if (!writeAll(_shutdown_fd, &c, 1)) {
        ErrnoString s(errno);
        SPCDBG(L_ERROR, "Cannot post the shutdown request: " << s.c_str(), CORE_TRANS_TCP);
    }

    SPCDBG(L_INFO, "Posting shutdown request", CORE_TRANS_TCP);
}

uint32_t TCPReceiver::readOrDie(internal_port_data_t* pd,
                                void* data,
                                size_t min_size,
                                size_t max_size)
{
    size_t readBytes = 0;
    SPCDBG(L_TRACE,
           "readOrDie(" << *pd << ", " << data << ", " << min_size << ", " << max_size << ")",
           CORE_TRANS_TCP);

    if (max_size == 0 || min_size == 0) {
        return 0; // read nothing
    }
    do {
        ssize_t rc = pd->sock->read(data, max_size);

        if (rc < 0) {
            ErrnoString s(errno);
            SPCDBG(L_ERROR, "Read error: " << strerror(errno), CORE_TRANS_TCP);
            THROW(ReadError, "read(" << *pd << "...)", TRANSSystemCallFailed, "read", s.c_str());
        }

        if (rc == 0) {
            SPCDBG(L_INFO, "Connection lost: " << *pd, CORE_TRANS_TCP);
            closeDataPort(pd);
            return 0;
        }

        readBytes += rc;
        data = (char*)data + rc;

        if ((uint32_t)rc > min_size) {
            min_size = 0;
        } else {
            min_size -= rc;
        }

        max_size -= rc;

        SPCDBG(L_TRACE, "readOrDie iteration: min=" << min_size << " max=" << max_size,
               CORE_TRANS_TCP);
    } while (min_size);

    return readBytes;
}

uint32_t TCPReceiver::prefetchOrRead(internal_port_data_t* pd,
                                     unsigned char** data_ptr,
                                     unsigned char* small_buffer)
{
    // This function is called only if there is data in the prefetch buffer

    // prefetch_offset = current prefetch buffer read position
    // prefetch_size = count of bytes available in the prefetch buffer

    SPCDBG(L_TRACE,
           "prefetchOrRead(" << *pd << ", " << (void*)*data_ptr << ", " << (void*)small_buffer
                             << ")",
           CORE_TRANS_TCP);

    if (pd->prefetch_size < sizeof(socket_header_t)) {
        // The previous read has left the system in an inconsistent state
        THROW(ReadError,
              "pd->prefetch_size=" << pd->prefetch_size
                                   << " must be greater or equal to sizeof(socket_header_t)="
                                   << sizeof(socket_header_t),
              TRANSDataCorrupted);
    }

    // validate the next message header and get message size
    socket_header_t* hdr =
      reinterpret_cast<socket_header_t*>(pd->prefetch_buffer + pd->prefetch_offset);
    if (!hdr->isValid()) {
        string s = hdr->toString();
        THROW_CHAR(ReadError, "Bad MAGIC", TRANSInvalidMessageHeader, s.c_str());
    }
    uint32_t msgSize = hdr->messageSize();
    uint32_t hdrSize = sizeof(*hdr);

    // TODO limit the amount allocated - what is the MAX_TUPLE_SIZE?
    unsigned char* data = msgSize > TCP_SMALL_BUFFER ? new unsigned char[msgSize] : small_buffer;

    pd->prefetch_offset += hdrSize;
    pd->prefetch_size -= hdrSize;

    // if (message size > 0)
    //   assert(prefetch_offset points at the message payload)
    // else
    //   assert(prefetch_offset points at the next message buffer)

    if (pd->prefetch_size >= msgSize) {
        SPCDBG(L_TRACE,
               "prefetch buffer contains what we need or more (" << msgSize << " / "
                                                                 << pd->prefetch_size << ")",
               CORE_TRANS_TCP);

        // copy message payload into data
        memcpy(data, pd->prefetch_buffer + pd->prefetch_offset, msgSize);

        pd->prefetch_offset += msgSize;
        pd->prefetch_size -= msgSize;

        // assert(prefetch_offset points at the beginning of the next message header)

        if (pd->prefetch_size > 0 && pd->prefetch_size < hdrSize) {
            // make sure that there is at least a full message header in the prefetech
            // buffer and move it to the front of the buffer
            memcpy(pd->prefetch_buffer, pd->prefetch_buffer + pd->prefetch_offset,
                   pd->prefetch_size);
            pd->prefetch_offset = 0;
            if (readOrDie(pd, pd->prefetch_buffer + pd->prefetch_size, hdrSize - pd->prefetch_size,
                          hdrSize - pd->prefetch_size) == 0) {
                // We got EOF. the socket has already been removed from the
                // epoll list. We'll treat the current buffer as the last one
                pd->prefetch_size = 0;
            } else {
                pd->prefetch_size = hdrSize;
            }
        }
    } else {
        SPCDBG(L_TRACE,
               "prefetch buffer too small. Need at least " << msgSize - pd->prefetch_size
                                                           << " bytes",
               CORE_TRANS_TCP);
        // make sure that there is at least a full message payload in the 'data' buffer;
        // copy the beginning from the prefetch_buffer and the rest from readOrDie
        memcpy(data, pd->prefetch_buffer + pd->prefetch_offset, pd->prefetch_size);
        if (readOrDie(pd, data + pd->prefetch_size, msgSize - pd->prefetch_size,
                      msgSize - pd->prefetch_size) == 0) {
            // We got EOF. the socket has already been removed from the
            // epoll list. Unable to get a complete buffer. skipping socket
            pd->prefetch_size = 0;
            return 0;
        }

        pd->prefetch_offset = 0;
        pd->prefetch_size = 0;
    }

    // assert(prefetch_size == 0 or prefetch_size >= sizeof message header)
    // assert(prefetch_offset points at the beginning of the next message header)

    *data_ptr = data;
    return msgSize;
}

void TCPReceiver::run()
{
    // The acceptor accepts the connections, and hands them over
    startAcceptor();
    if (_secure) {
        runLoop<true>();
    } else {
        runLoop<false>();
    }
}

template<bool Secure>
void TCPReceiver::runLoop()
{
    unsigned char small_buffer[TCP_SMALL_BUFFER];
    // The shutdown request: a flag that shutdown() sets before it wakes the loop up (the pipe in
    // the epoll instance); a relaxed load is enough to see it soon
    auto shutdownRequested = [this]() {
        return _shutdown_requested.load(std::memory_order_relaxed);
    };

    while (!shutdownRequested()) {

        /*
         * Use prefetched data if we have any
         */

#if PREFETCH_SIZE
        PortList::iterator it = _port_data.begin();
        while (it != _port_data.end() && !shutdownRequested()) {
            internal_port_data_t* pd = *it;
            for (;;) {
                while (pd->prefetch_size > 0 && !shutdownRequested()) {
                    unsigned char* data_ptr = NULL;
                    uint32_t size = prefetchOrRead(pd, &data_ptr, small_buffer);
                    if (size == 0) {
                        // We either: (a) received a zero-length message, or
                        // (b) got EOF in read(), the socket has already been removed from
                        // the epoll list, skipping it now
                        continue;
                    }

                    pd->callback->onMessage(data_ptr, size, pd->user_data);

                    if (data_ptr != small_buffer) {
                        delete[] data_ptr;
                    }
                }
                if constexpr (Secure) {
                    // Records the TLS socket read ahead and decrypted: epoll cannot see them.
                    if (!shutdownRequested() && !pd->accept && pd->epollRegistered &&
                        pd->sock->hasPendingData()) {
                        pd->prefetch_size = readOrDie(pd, pd->prefetch_buffer,
                                                      sizeof(socket_header_t), PREFETCH_SIZE);
                        pd->prefetch_offset = 0;
                        continue;
                    }
                }
                break;
            }

            it++;
        }
#endif

        if (shutdownRequested()) {
            break;
        }

        /*
         * No prefetched data available, waiting for a socket to be active
         */

        struct epoll_event evt;
        memset(&evt, 0, sizeof(evt));

        SPCDBG(L_TRACE, "Entering epoll_wait()", CORE_TRANS_TCP);

        int rc = epoll_wait(_epoll_fd, &evt, 1, -1);

        SPCDBG(L_TRACE, "epoll_wait() returned with code " << rc, CORE_TRANS_TCP);

        if (rc == -1) {
            if (errno == EINTR) {
                continue;
            } else {
                ErrnoString s(errno);
                THROW_CHAR(TCPReceiver, "epoll_wait failed", TRANSSystemCallFailed, "epoll_wait",
                           s.c_str());
            }
        }

        if (rc != 1) {
            THROW_CHAR(AcceptError, "Invalid return code from epoll_wait", TRANSSystemCallFailed,
                       "epoll_wait", rc);
        }

        if (evt.data.ptr == &_shutdown_fd) {
            SPCDBG(L_INFO, "Shutdown signal received", CORE_TRANS_TCP);
            doShutdown();
            THROW(ShutdownRequested, "");
        }

        /*
         * The connections that the acceptor accepted.
         */
        if (evt.data.ptr == &_handoff_fd) {
            takeConnections();
            continue;
        }

        if constexpr (Secure) {
            // The TLS files changed (the acceptor says): the peers checked again
            if (evt.data.ptr == &_recheck_fd) {
                recheckPeers();
                continue;
            }
        }

        if (evt.events == EPOLLIN) {
            internal_port_data_t* pd = (internal_port_data_t*)evt.data.ptr;

            /*
             * Process read requests.
             */

            SPCDBG(L_TRACE,
                   "Reading data from fd=" << **pd->sock << ", " << evt.data.fd << ", ptr=0x" << pd,
                   CORE_TRANS_TCP);

            unsigned char* data_ptr = NULL;
            uint32_t size = 0;

#ifdef PREFETCH_SIZE
            pd->prefetch_size =
              readOrDie(pd, pd->prefetch_buffer, sizeof(socket_header_t), PREFETCH_SIZE);
            pd->prefetch_offset = 0;
            if (pd->prefetch_size == 0) {
                // We got EOF. the socket has already been removed from
                // the epoll list. skipping it now
                continue;
            }

            size = prefetchOrRead(pd, &data_ptr, small_buffer);
            if (size == 0) {
                // We either: (a) received a zero-length message, or
                // (b) got EOF in read(), the socket has already been removed from
                // the epoll list, skipping it now
                continue;
            }
#else
            // no prefetch, read only as much as needed
            socket_header_t hdr;

            if (readOrDie(pd, &hdr, sizeof(hdr), sizeof(hdr)) == 0) {
                // We got EOF. the socket has already been removed from
                // the epoll list. skipping it now
                continue;
            }

            if (!hdr.isValid()) {
                string s = hdr.toString();
                THROW_CHAR(ReadError, "Bad MAGIC", TRANSInvalidMessageHeader, s.c_str());
            }

            uint32_t msgSize = hdr.messageSize();

            unsigned char* data = new unsigned char[msgSize];

            if (readOrDie(pd, data, msgSize, msgSize) == 0) {
                // We either: (a) received a zero-length message, or
                // (b) got EOF in read(), the socket has already been removed from
                // the epoll list, skipping it now
                continue;
            }

            data_ptr = data;
            size = msgSize;
#endif
            pd->callback->onMessage(data_ptr, size, pd->user_data);

            if (data_ptr != small_buffer) {
                delete[] data_ptr;
            }
        } else if (evt.events & EPOLLHUP) {
            // Close data port (sender closed connection)
            internal_port_data_t* pd = (internal_port_data_t*)evt.data.ptr;
            closeDataPort(pd);
            SPCDBG(L_INFO, "Connection lost: " << *pd, CORE_TRANS_TCP);
            continue;
        } else {
            EPollEventString str(evt.events);
            THROW_CHAR(AcceptError, "Invalid event on epoll_wait", TRANSSystemCallFailed,
                       "epoll_wait", str.c_str());
        }
    }

    SPCDBG(L_INFO, "Shutdown signal received", CORE_TRANS_TCP);
    doShutdown();
}

void TCPReceiver::doShutdown()
{
    SPCDBG(L_TRACE, "Enter", CORE_TRANS_TCP);
    unregisterPortLabels();
    SPCDBG(L_TRACE, "Exit", CORE_TRANS_TCP);
}

void TCPReceiver::registerPortLabels(NAM_NameService* ns,
                                     const char* hostName,
                                     list<internal_port_data_t*>& ports)
{
    SPCDBG(L_TRACE, "Enter registerPortLabels", CORE_TRANS_TCP);

    for (list<internal_port_data_t*>::iterator it = ports.begin(); it != ports.end(); it++) {
        internal_port_data_t* pd = *it;
        pd->ns_label.rebind(ns, hostName, pd->sock->getPort(), 1000000 /* 1 second */);
        if (!pd->operator_ns_label.empty()) {
            pd->operator_ns_label.rebind(ns, pd->ns_label.getPEId(), pd->ns_label.getPortId(),
                                         1000000 /* 1 second */);
        }

        // internal port data record fully initialized, append it to the ports list
        _port_data.push_back(pd);
    }
    SPCDBG(L_TRACE, "Exit registerPortLabels", CORE_TRANS_TCP);
}

void TCPReceiver::unregisterPortLabels()
{
    SPCDBG(L_TRACE, "Enter unregisterPortLabels", CORE_TRANS_TCP);
    NAM_NameService* ns = NAM_NameService::getInstance();

    for (PortList::iterator it = _port_data.begin(); it != _port_data.end(); it++) {
        internal_port_data_t* pd = *it;
        pd->ns_label.unbind(ns);
        pd->operator_ns_label.unbind(ns);
    }
    SPCDBG(L_TRACE, "Exit unregisterPortLabels", CORE_TRANS_TCP);
}

IMPL_EXCEPTION(Distillery, TCPReceiver, DataReceiver);
IMPL_EXCEPTION(Distillery, BindFailed, TCPReceiver);
IMPL_EXCEPTION(Distillery, AcceptError, TCPReceiver);
