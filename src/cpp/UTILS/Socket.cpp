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

#include <errno.h>
#include <netinet/tcp.h>
#include <openssl/err.h>
#include <poll.h>
#include <sys/ioctl.h>
#include <sys/un.h>

#include <TRC/RuntimeTrcAspects.h>
#include <UTILS/HostInfo.h>
#include <UTILS/Security.h>
#include <UTILS/Socket.h>
#include <UTILS/SupportFunctions.h>
#include <UTILS/TlsContext.h>

#include <strings.h>
#include <time.h>

#include <algorithm>

#ifdef USE_LIBC_STUB
#include "libc_stub.h"
#endif

/*
 * NOTE(xrg) this flag is linux specific and only available since kernel 2.6.
 * It is originally declared in linux/tcp.h. However, because of an
 * incompatibility with older GCC, including that file on RHEL6 leads to
 * compiler errors. Therefore, we include that definition here.
 *
 * FIXME(xrg) this is a temporary solution that is only necessary because we
 * rely on TCP timeout to discover when a connection has died. This should go
 * when we revisit the heartbeat system.
 */
#ifndef TCP_USER_TIMEOUT
#define TCP_USER_TIMEOUT 18
#endif

UTILS_NAMESPACE_USE;
DEBUG_NAMESPACE_USE;
using namespace std;

/************************* SOCKET *************************/

Socket::Socket(int domain, int type, int protocol)
{
    _fd = ::socket(domain, type, protocol);

    ERRNO_EX(_fd == -1, Socket, "socket() failed");
}

void Socket::setsockopt(const int level, const int option_name, int option_value)
{
    ERRNO_EX(
      ::setsockopt(_fd, level, option_name, reinterpret_cast<void*>(&option_value), sizeof(int)),
      Socket,
      "setsockopt(level=" << level << ", option_name=" << option_name
                          << ", option_value=" << option_value << ") failed");
}

void Socket::setsockopt(const int level,
                        const int option_name,
                        const void* option_value,
                        socklen_t option_len)
{
    ERRNO_EX(::setsockopt(_fd, level, option_name, option_value, option_len), Socket,
             "setsockopt(level=" << level << ", option_name=" << option_name << ") failed");
}

void Socket::getsockopt(const int level, const int option_name, int& option_value)
{
    socklen_t len = sizeof(int);
    ERRNO_EX(::getsockopt(_fd, level, option_name, reinterpret_cast<void*>(&option_value), &len),
             Socket,
             "setsockopt(level=" << level << ", option_name=" << option_name
                                 << ", option_value=" << option_value << ") failed");
}

void Socket::getsockopt(const int level,
                        const int option_name,
                        void* option_value,
                        socklen_t& option_len)
{
    ERRNO_EX(::getsockopt(_fd, level, option_name, option_value, &option_len), Socket,
             "setsockopt(level=" << level << ", option_name=" << option_name << ") failed");
}

Socket::~Socket()
{
    if (_fd != -1) {
        SPCDBG(L_INFO, "Socket::close(), FD = " << _fd, CORE_TRANS_TCP_SECURE);
        ::close(_fd);
    }
}

void Socket::close()
{
    if (_fd != -1) {
        SPCDBG(L_DEBUG, "Socket::close(), FD = " << _fd, CORE_TRANS_TCP_SECURE);
        ::close(_fd);
    }

    _fd = -1;
}

int Socket::setflag(int value, bool reset)
{
    int flags = fcntl(_fd, F_GETFL, 0);

    if (flags == -1) {
        return -1;
    }

    if (reset) {
        flags &= ~value;
    } else {
        flags |= value;
    }

    return fcntl(_fd, F_SETFL, flags);
}

bool Socket::getflag(int value)
{
    int flags = fcntl(_fd, F_GETFL, 0);

    if (flags != -1 && (flags & value) == value) {
        return true;
    }

    return false;
}

int Socket::getAvailableBytes() const
{
    int avail = 0;
    ioctl(_fd, FIONREAD, &avail);
    return avail;
}

void Socket::listen(int backlog)
{
    ERRNO_EX(::listen(_fd, backlog), Socket, "listen() failed");
}

int Socket::accept()
{
    int fd = accept_nb();
    ERRNO_EX(fd < 0, Socket, "accept() failed");
    return fd;
}

int Socket::accept_nb()
{
    struct sockaddr_in cli_addr;
    socklen_t clilen = sizeof(cli_addr);

    int cli_fd = ::accept(_fd, (struct sockaddr*)&cli_addr, &clilen);
    ERRNO_EX(cli_fd < 0 && errno != EAGAIN, Socket, "accept() failed");

    return cli_fd;
}

int Socket::operator*()
{
    return _fd;
}

ostream& UTILS_NAMESPACE::operator<<(ostream& strm, const Socket& sock)
{
    sock.print(strm);
    return strm;
}

/************************* INET SOCKET *************************/

InetSocket::InetSocket(int domain, int type)
  : Socket(domain, type, 0)
  , _domain(domain)
  , _ip("undefined")
{}

InetSocket::~InetSocket() {}

void InetSocket::bind(uint16_t port, in_addr_t addr)
{
    _ip = "<bind>";

    struct sockaddr_in bindaddr;
    memset(&bindaddr, 0, sizeof(bindaddr));
    bindaddr.sin_family = _domain;
    bindaddr.sin_addr.s_addr = addr;
    bindaddr.sin_port = htons(port);
    ERRNO_EX(::bind(_fd, reinterpret_cast<sockaddr*>(&bindaddr), sizeof(bindaddr)), Socket,
             "bind(" << port << addr << ") failed");
}

void InetSocket::connect(const string& host, uint16_t port)
{
    HostInfo h(host);

    _ip = h.getStringIPAddress();

    struct sockaddr_in remote_addr;
    memset(&remote_addr, 0, sizeof(remote_addr));
    remote_addr.sin_family = _domain;
    remote_addr.sin_addr = h.getIPAddress_in();
    remote_addr.sin_port = htons(port);

    int ret = ::connect(_fd, reinterpret_cast<sockaddr*>(&remote_addr), sizeof(remote_addr));
    ERRNO_EX((ret < 0) && (errno == EINPROGRESS || errno == EALREADY), ConnectionInProgress,
             "connect(" << host << "," << port << ") failed");
    ERRNO_EX(ret < 0, Socket, "connect(" << host << "," << port << ") failed");

    updateTCPTimeout();
}

int InetSocket::getPort() const
{
    struct sockaddr_in myaddr_in;
    socklen_t addrlen = sizeof(myaddr_in);
    ERRNO_EX(::getsockname(_fd, (struct sockaddr*)&myaddr_in, &addrlen), Socket,
             "getsockname() failed");

    return ntohs(myaddr_in.sin_port);
}

ssize_t InetSocket::read(void* buf, size_t count)
{
    /*
     * Setting TCP_QUICKACK is not permanent; we have to keep setting it
     * after every time we do TCP operations. Since the acking delays only
     * manifest on the receive side, we only do this for reads.
     */
    ssize_t ret = ::read(_fd, buf, count);
    setTCPQuickAck();
    return ret;
}

ssize_t InetSocket::write(const void* buf, size_t count)
{
    return ::write(_fd, buf, count);
}

ssize_t InetSocket::send(const void* buf, size_t len, int flags)
{
    return ::send(_fd, buf, len, flags);
}

ssize_t InetSocket::writev(const struct iovec* iov, int iovcnt)
{
    return ::writev(_fd, iov, iovcnt);
}

void InetSocket::block(const long sec, const long usec, timeval& time)
{
    int ret;
    do {
        time.tv_sec = sec;
        time.tv_usec = usec;
        fd_set writeset;
        FD_ZERO(&writeset);
        FD_SET(_fd, &writeset);
        // Select returns the count of fds receiving events or 0 if timeout
        ret = select(_fd + 1, NULL, &writeset, NULL, &time);
    } while (ret == -1 && errno == EINTR);
}

void InetSocket::attach(int fd)
{
    SPCDBG(L_DEBUG, "InetSocket::attach(), " << _fd << " -> " << fd, CORE_TRANS_TCP_SECURE);
    Socket::close();
    _fd = fd;
    updateTCPTimeout();
    setTCPQuickAck();
}

void InetSocket::attachNonBlocking(int fd)
{
    attach(fd);
    setflag(O_NONBLOCK);
}

ssize_t InetSocket::readNonBlocking(void* buf, size_t count)
{
    ssize_t ret = ::read(_fd, buf, count);
    if (ret < 0 && errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR) {
        return 0;
    }
    if (ret < 0) {
        errno = EAGAIN;
    }
    return ret;
}

void InetSocket::print(ostream& strm) const
{
    strm << "[inet " << _ip << ":" << getPort() << " fd=" << _fd << "]";
}

void InetSocket::updateTCPTimeout()
{
    /*
     * Set the user-specified ACK timeout to 30 seconds (30,000 ms).
     */
    int timeout_ms = 30 * 1000;
    setsockopt(IPPROTO_TCP, TCP_USER_TIMEOUT, timeout_ms);
}

void InetSocket::setTCPQuickAck()
{
    /*
     * Acknowledge packets immediately. Not setting this can cause our receivers
     * to experience high latency because of nasty interactions with the
     * buffering on the send side from Nagle's algorithms. See RTC 40078 for a
     * full explanation.
     */
    int on = 1;
    setsockopt(IPPROTO_TCP, TCP_QUICKACK, on);
}

/************************* SECURE INET SOCKET *************************/

namespace {

int64_t monotonicNanos()
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000000000 + ts.tv_nsec;
}

/* TLS 1.3 handshakes of the data plane: 5 s unless STREAMS_DATA_TLS_HANDSHAKE_TIMEOUT_USEC. */
const long HANDSHAKE_TIMEOUT_USEC_DEFAULT = 5000000;

/*
 * The I/O of a connection: a socket BIO of OpenSSL, but that sends with MSG_NOSIGNAL (a peer
 * gone raises no SIGPIPE, as for the plain sockets of the transport). The fd is the BIO's data;
 * the socket closes it, never the BIO.
 */
int bioFd(BIO* b)
{
    return static_cast<int>(reinterpret_cast<intptr_t>(BIO_get_data(b)));
}

int bioWrite(BIO* b, const char* data, int len)
{
    errno = 0;
    int ret = static_cast<int>(::send(bioFd(b), data, static_cast<size_t>(len), MSG_NOSIGNAL));
    BIO_clear_retry_flags(b);
    if (ret <= 0 && BIO_sock_should_retry(ret)) {
        BIO_set_retry_write(b);
    }
    return ret;
}

int bioRead(BIO* b, char* out, int len)
{
    if (out == nullptr || len <= 0) {
        return 0;
    }
    errno = 0;
    int ret = static_cast<int>(::read(bioFd(b), out, static_cast<size_t>(len)));
    BIO_clear_retry_flags(b);
    if (ret <= 0 && BIO_sock_should_retry(ret)) {
        BIO_set_retry_read(b);
    }
    return ret;
}

int bioPuts(BIO* b, const char* str)
{
    return bioWrite(b, str, static_cast<int>(strlen(str)));
}

long bioCtrl(BIO* b, int cmd, long num, void* ptr)
{
    switch (cmd) {
        case BIO_C_SET_FD:
            BIO_set_data(b,
                         reinterpret_cast<void*>(static_cast<intptr_t>(*static_cast<int*>(ptr))));
            BIO_set_shutdown(b, static_cast<int>(num));
            BIO_set_init(b, 1);
            return 1;
        case BIO_C_GET_FD:
            if (!BIO_get_init(b)) {
                return -1;
            }
            if (ptr != nullptr) {
                *static_cast<int*>(ptr) = bioFd(b);
            }
            return bioFd(b);
        case BIO_CTRL_GET_CLOSE:
            return BIO_get_shutdown(b);
        case BIO_CTRL_SET_CLOSE:
            BIO_set_shutdown(b, static_cast<int>(num));
            return 1;
        case BIO_CTRL_DUP:
        case BIO_CTRL_FLUSH:
            return 1;
        default:
            return 0;
    }
}

int bioCreate(BIO* b)
{
    BIO_set_data(b, reinterpret_cast<void*>(static_cast<intptr_t>(-1)));
    BIO_set_init(b, 0);
    return 1;
}

int bioDestroy(BIO* b)
{
    BIO_set_init(b, 0);
    return 1;
}

BIO_METHOD* socketMethod()
{
    static BIO_METHOD* method = []() {
        BIO_METHOD* m = BIO_meth_new(
          BIO_get_new_index() | BIO_TYPE_SOURCE_SINK | BIO_TYPE_DESCRIPTOR, "data-plane socket");
        if (m != nullptr) {
            BIO_meth_set_write(m, bioWrite);
            BIO_meth_set_read(m, bioRead);
            BIO_meth_set_puts(m, bioPuts);
            BIO_meth_set_ctrl(m, bioCtrl);
            BIO_meth_set_create(m, bioCreate);
            BIO_meth_set_destroy(m, bioDestroy);
        }
        return m;
    }();
    return method;
}

/*
 * Whether the last I/O of the connection would block and must be called again: as
 * SSL_get_error() decides it, but without looking at the thread's error queue first (an error
 * left there by another call would make it SSL_ERROR_SSL).
 */
bool wouldBlock(SSL* ssl)
{
    BIO* rbio = SSL_get_rbio(ssl);
    BIO* wbio = SSL_get_wbio(ssl);
    if (SSL_want_read(ssl) && rbio != nullptr) {
        return BIO_should_read(rbio) || BIO_should_write(rbio);
    }
    if (SSL_want_write(ssl) && wbio != nullptr) {
        return BIO_should_write(wbio) || BIO_should_read(wbio);
    }
    return false;
}

} // namespace

long SecureInetSocket::getHandshakeTimeoutUsec()
{
    static const long timeout = []() {
        long value = HANDSHAKE_TIMEOUT_USEC_DEFAULT;
        const char* env = getenv("STREAMS_DATA_TLS_HANDSHAKE_TIMEOUT_USEC");
        if (env != NULL && *env != '\0') {
            char* end = NULL;
            long v = strtol(env, &end, 10);
            if (end != NULL && *end == '\0' && v > 0) {
                value = v;
            }
        }
        return value;
    }();
    return timeout;
}

SecureInetSocket::SecureInetSocket(bool server)
  : InetSocket()
  , _server(server)
  , _isInetConnected(false)
  , _handshakeDone(false)
  , _handshakeDeadline(0)
  , _hasExpectedJob(false)
  , _expectedJob(0)
  , _hasPeerJob(false)
  , _peerJob(0)
  , _record(server ? nullptr : new char[RECORD_LEN])
  , _generation(0)
{
    _ssl.reset(TlsContext::newConnection(&_generation));
}

SecureInetSocket::~SecureInetSocket() {}

void SecureInetSocket::setFd(int fd)
{
    BIO_METHOD* method = socketMethod();
    BIO* bio = method != nullptr ? BIO_new(method) : nullptr;
    if (bio == nullptr) {
        THROW(SecureResourceError,
              "Cannot create the I/O of a TLS connection: " << TlsContext::lastError());
    }
    BIO_set_fd(bio, fd, BIO_NOCLOSE);
    /* One BIO for both ways: the connection owns the one reference. */
    SSL_set_bio(_ssl.get(), bio, bio);
}

void SecureInetSocket::close()
{
    if (_fd != -1 && _handshakeDone && _ssl) {
        /*
         * Tell the peer, without waiting for its answer (the socket may be non-blocking: a
         * close_notify that does not fit is dropped).
         */
        SSL_shutdown(_ssl.get());
        ERR_clear_error();
    }
    if (_ssl) {
        setFd(-1);
    }
    Socket::close();
}

int SecureInetSocket::accept()
{
    /**
     * Secure sockets do not listen. Check out attach().
     */
    return -ENOTSUP;
}

void SecureInetSocket::expectPeerJob(uint64_t jobId)
{
    _hasExpectedJob = true;
    _expectedJob = jobId;
}

bool SecureInetSocket::getPeerJob(uint64_t& jobId) const
{
    if (_hasPeerJob) {
        jobId = _peerJob;
    }
    return _hasPeerJob;
}

bool SecureInetSocket::hasPendingData() const
{
    return _handshakeDone && SSL_has_pending(_ssl.get()) == 1;
}

/*
 * The peer's certificate is verified (chain, validity) by the handshake: it must also name a job
 * of the installation, and the expected one if there is one.
 */
void SecureInetSocket::checkPeer()
{
    uint64_t jobId = 0;
    std::string why;
    if (!TlsContext::peerJob(_ssl.get(), jobId, why)) {
        THROW(CertificateValidationFailed, "TLS peer refused: " << why);
    }
    if (_hasExpectedJob && jobId != _expectedJob) {
        THROW(CertificateValidationFailed, "TLS peer refused: its certificate is of job "
                                             << jobId << ", not of job " << _expectedJob);
    }
    _peerJob = jobId;
    _hasPeerJob = true;
    _peerCert.reset(SSL_get1_peer_certificate(_ssl.get()));
}

bool SecureInetSocket::peerStillTrusted(std::string& why)
{
    if (!_handshakeDone) {
        return true;
    }
    return verifiedWithCurrentFiles(why);
}

bool SecureInetSocket::verifiedWithCurrentFiles(std::string& why)
{
    if (!_peerCert) {
        return true;
    }
    const uint64_t generation = TlsContext::generation();
    if (generation == _generation) {
        return true;
    }
    if (!TlsContext::stillTrusted(_peerCert.get(), !_server, why)) {
        return false;
    }
    _generation = generation;
    return true;
}

void SecureInetSocket::connect(const std::string& host, uint16_t port)
{
    if (!_isInetConnected) {
        InetSocket::connect(host, port);
        _isInetConnected = true;
        _handshakeDeadline = monotonicNanos() + getHandshakeTimeoutUsec() * 1000;
        setFd(_fd);
        SSL_set_connect_state(_ssl.get());
    }
    if (_handshakeDone) {
        return;
    }
    ERR_clear_error();
    int res = SSL_connect(_ssl.get());
    if (res != 1) {
        if (wouldBlock(_ssl.get())) {
            if (monotonicNanos() > _handshakeDeadline) {
                THROW(Socket, "TLS handshake with " << host << ":" << port << " timed out");
            }
            THROW(SecureHandshakeWantRead, "TLS handshake in progress");
        }
        int err = SSL_get_error(_ssl.get(), res);
        const long verified = SSL_get_verify_result(_ssl.get());
        std::string why = err == SSL_ERROR_SYSCALL && ERR_peek_error() == 0
                            ? std::string("the connection was closed (") +
                                (errno != 0 ? strerror(errno) : "end of file") +
                                "): is the server without TLS?"
                            : TlsContext::lastError();
        if (verified != X509_V_OK) {
            why = std::string("its certificate is not trusted: ") +
                  X509_verify_cert_error_string(verified) + " (" + why + ")";
        }
        ERR_clear_error();
        SPCDBG(L_INFO, "TLS handshake with " << host << ":" << port << " failed: " << why,
               CORE_TRANS_TCP_SECURE);
        THROW(Socket, "TLS handshake with " << host << ":" << port << " failed: " << why);
    }
    checkPeer();
    /*
     * The handshake verified the receiver with the files of the context the connection was made
     * with: a non-blocking connect may complete long after, and the files change meanwhile.
     */
    std::string stale;
    TlsContext::refresh();
    if (!verifiedWithCurrentFiles(stale)) {
        THROW(CertificateValidationFailed,
              "TLS peer refused: its certificate no longer verifies: " << stale);
    }
    _handshakeDone = true;
    SPCDBG(L_DEBUG,
           "TLS connection to " << host << ":" << port << " (" << SSL_get_version(_ssl.get())
                                << ", " << SSL_get_cipher_name(_ssl.get()) << ", job " << _peerJob
                                << ")",
           CORE_TRANS_TCP_SECURE);
}

void SecureInetSocket::attachNonBlocking(int fd)
{
    InetSocket::attach(fd);
    /*
     * Once accepted, the receiver reads after epoll says there is data: a read waits for the
     * rest of a record only. A peer that stops in the middle of one loses its connection after
     * 10 s.
     */
    struct timeval tv = { 10, 0 };
    setsockopt(SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    setflag(O_NONBLOCK);
    setFd(fd);
    SSL_set_accept_state(_ssl.get());
}

InetSocket::AcceptStatus SecureInetSocket::acceptStep()
{
    if (_handshakeDone) {
        return ACCEPTED;
    }
    ERR_clear_error();
    int res = SSL_accept(_ssl.get());
    if (res == 1) {
        checkPeer();
        _handshakeDone = true;
        SPCDBG(L_DEBUG,
               "TLS connection accepted on fd " << _fd << " (" << SSL_get_version(_ssl.get())
                                                << ", " << SSL_get_cipher_name(_ssl.get())
                                                << ", job " << _peerJob << ")",
               CORE_TRANS_TCP_SECURE);
        return ACCEPTED;
    }
    if (wouldBlock(_ssl.get())) {
        return SSL_want_write(_ssl.get()) ? WANTS_WRITE : WANTS_READ;
    }
    int err = SSL_get_error(_ssl.get(), res);
    const long verified = SSL_get_verify_result(_ssl.get());
    std::string why = err == SSL_ERROR_SYSCALL && ERR_peek_error() == 0
                        ? std::string("the connection was closed")
                        : TlsContext::lastError();
    ERR_clear_error();
    if (verified != X509_V_OK) {
        /* The client's certificate: revoked, expired, of another CA... */
        THROW(CertificateValidationFailed, "TLS peer refused: its certificate is not trusted: "
                                             << X509_verify_cert_error_string(verified));
    }
    THROW(Socket, "TLS handshake refused (" << why << ")");
}

void SecureInetSocket::attach(int fd)
{
    attachNonBlocking(fd);
    /*
     * The handshake, within the timeout: non-blocking, waiting with poll().
     */
    const int64_t deadline = monotonicNanos() + getHandshakeTimeoutUsec() * 1000;
    for (;;) {
        AcceptStatus status = acceptStep();
        if (status == ACCEPTED) {
            break;
        }
        int64_t left = deadline - monotonicNanos();
        if (left <= 0) {
            THROW(Socket, "TLS handshake of fd " << fd << " timed out");
        }
        struct pollfd pfd;
        pfd.fd = fd;
        pfd.events = status == WANTS_READ ? POLLIN : POLLOUT;
        pfd.revents = 0;
        int ms = static_cast<int>(left / 1000000) + 1;
        int rc = poll(&pfd, 1, ms);
        if (rc < 0 && errno != EINTR) {
            THROW(Socket, "TLS handshake of fd " << fd << ": poll failed: " << strerror(errno));
        }
    }
    setBlocking();
}

ssize_t SecureInetSocket::readNonBlocking(void* buf, size_t count)
{
    size_t got = 0;
    if (SSL_read_ex(_ssl.get(), buf, count, &got) == 1) {
        return static_cast<ssize_t>(got);
    }
    if (wouldBlock(_ssl.get())) {
        errno = EAGAIN;
        return -1;
    }
    ERR_clear_error();
    return 0;
}

ssize_t SecureInetSocket::read(void* buf, size_t count)
{
    /*
     * TCP_QUICKACK after the reads of the socket only (as InetSocket::read does after each
     * read()), not after those of records that OpenSSL read ahead already: a system call per
     * record would cost more than the record.
     */
    SSL* ssl = _ssl.get();
    const bool buffered = SSL_has_pending(ssl) == 1;
    size_t got = 0;
    int ret = SSL_read_ex(ssl, buf, count, &got);
    if (ret == 1) {
        if (!buffered) {
            setTCPQuickAck();
        }
        return static_cast<ssize_t>(got);
    }
    /*
     * The receiver reads a blocking socket after epoll said it has data: whatever stops the read
     * ends the connection (its sender connects again), a read that times out too. A record that
     * fails its integrity check (data injected or changed on the way) ends it too.
     */
    int saved = errno;
    const bool blocked = wouldBlock(ssl);
    int err = blocked ? SSL_ERROR_WANT_READ : SSL_get_error(ssl, ret);
    if (err != SSL_ERROR_ZERO_RETURN) {
        std::string why = TlsContext::lastError();
        SPCDBG(L_INFO,
               "TLS read of fd " << _fd << " ended (" << Security::getErrorName(err) << ", " << why
                                 << ", errno " << saved << ")",
               CORE_TRANS_TCP_SECURE);
    }
    ERR_clear_error();
    return 0;
}

ssize_t SecureInetSocket::write(const void* buf, size_t count)
{
    if (count == 0) {
        return 0;
    }
    SSL* ssl = _ssl.get();
    size_t written = 0;
    int ret = SSL_write_ex(ssl, buf, count, &written);
    if (ret == 1) {
        return static_cast<ssize_t>(written);
    }
    if (wouldBlock(ssl)) {
        /* Call again with the same bytes (SSL_MODE_ACCEPT_MOVING_WRITE_BUFFER). */
        errno = EWOULDBLOCK;
        return -1;
    }
    int saved = errno;
    int err = SSL_get_error(ssl, ret);
    SPCDBG(L_DEBUG,
           "TLS write of fd " << _fd << " failed (" << Security::getErrorName(err) << ", "
                              << TlsContext::lastError() << ")",
           CORE_TRANS_TCP_SECURE);
    ERR_clear_error();
    errno = saved != 0 && saved != EWOULDBLOCK && saved != EAGAIN ? saved : EPIPE;
    return -1;
}

ssize_t SecureInetSocket::send(const void* buf, size_t len, int flags)
{
    return write(buf, len);
}

ssize_t SecureInetSocket::writev(const struct iovec* iov, int iovcnt)
{
    /*
     * One buffer of a record or more: sent as it is. Otherwise the buffers are copied, up to a
     * record, and sent as one: the caller sends the rest again (the call returns what was sent).
     */
    int first = 0;
    while (first < iovcnt && iov[first].iov_len == 0) {
        first++;
    }
    if (first == iovcnt) {
        return 0;
    }
    int last = iovcnt - 1;
    while (iov[last].iov_len == 0) {
        last--;
    }
    if (first == last && iov[first].iov_len >= RECORD_LEN) {
        return write(iov[first].iov_base, iov[first].iov_len);
    }
    char* record = _record.get();
    size_t len = 0;
    for (int i = first; i <= last && len < RECORD_LEN; i++) {
        size_t n = std::min(iov[i].iov_len, RECORD_LEN - len);
        memcpy(record + len, iov[i].iov_base, n);
        len += n;
    }
    return write(record, len);
}

void SecureInetSocket::block(const long sec, const long usec, timeval& time)
{
    int ret;
    do {
        time.tv_sec = sec;
        time.tv_usec = usec;
        fd_set writeset;
        FD_ZERO(&writeset);
        FD_SET(_fd, &writeset);
        // Select returns the count of fds receiving events or 0 if timeout
        ret = select(_fd + 1, NULL, &writeset, NULL, &time);
    } while (ret == -1 && errno == EINTR);
}

/************************* UNIX SOCKET *************************/

UnixSocket::UnixSocket(int domain)
  : Socket(domain, SOCK_STREAM, 0)
  , _sockname("???")
{}

UnixSocket::~UnixSocket() {}

void UnixSocket::bind(const string& sockname, bool abstract)
{
    sockaddr_un local_address;
    local_address.sun_family = AF_UNIX;
    memset(local_address.sun_path, 0, sizeof(local_address.sun_path));

    if (abstract) {
        // on Linux, a leading zero in the name of the socket means an
        // abstract path...
        local_address.sun_path[0] = 0;
        strcpy(&(local_address.sun_path[1]), sockname.c_str());
    } else {
        strcpy(local_address.sun_path, sockname.c_str());
    }
    ERRNO_EX(::bind(_fd, (sockaddr*)&local_address, sizeof(local_address)), Socket,
             "bind(" << (abstract ? "@" : "") << sockname << ") failed");

    _sockname = sockname;
}

void UnixSocket::connect(const string& sockname, bool abstract)
{
    sockaddr_un remote_address;
    remote_address.sun_family = AF_UNIX;
    memset(remote_address.sun_path, 0, sizeof(remote_address.sun_path));

    if (abstract) {
        // on Linux, a leading zero in the name of the socket means an
        // abstract path...
        remote_address.sun_path[0] = 0;
        strcpy(&(remote_address.sun_path[1]), sockname.c_str());
    } else {
        strcpy(remote_address.sun_path, sockname.c_str());
    }

    ERRNO_EX(::connect(_fd, (sockaddr*)&remote_address, sizeof(remote_address)), Socket,
             "connect(" << (abstract ? "@" : "") << sockname << ") failed");

    _sockname = sockname;
}

void UnixSocket::attach(int fd)
{
    _fd = fd;
    _sockname = "???";
}

void UnixSocket::print(ostream& strm) const
{
    strm << "[unix " << _sockname << " fd=" << _fd << "]";
}

IMPL_EXCEPTION(Distillery, Socket, Distillery);
IMPL_EXCEPTION(Distillery, ConnectionInProgress, Socket);
IMPL_EXCEPTION(Distillery, SecureHandshakeWantRead, Socket);
IMPL_EXCEPTION(Distillery, InvalidSecureMethod, Socket);
IMPL_EXCEPTION(Distillery, SecureResourceError, Socket);
IMPL_EXCEPTION(Distillery, SecureLocationError, Socket);
IMPL_EXCEPTION(Distillery, CertificateValidationFailed, Socket);
