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

//----------------------------------------------------------------------------
//
// Title-
//       Socket.h
//
// Purpose-
//       Put a simpler interface on sockets
//
//----------------------------------------------------------------------------

#ifndef _SOCKET_H_
#define _SOCKET_H_

#include <fcntl.h>
#include <netinet/in.h>
#include <openssl/ssl.h>
#include <sys/socket.h>
#include <sys/types.h>
#include <sys/uio.h>
#include <unistd.h>

#include <UTILS/DistilleryException.h>
#include <UTILS/UTILSTypes.h>
#include <string>

UTILS_NAMESPACE_BEGIN

class Socket
{
  protected:
    int _fd;

    Socket(int domain, int type, int protocol);

  public:
    virtual ~Socket();

    virtual void close();
    void listen(int backlog = 1024);
    virtual int accept();
    int accept_nb();
    void setsockopt(const int level, const int option_name, int option_value);
    void getsockopt(const int level, const int option_name, int& option_value);
    void setsockopt(const int level,
                    const int option_name,
                    const void* option_value,
                    socklen_t option_len);
    void getsockopt(const int level,
                    const int option_name,
                    void* option_value,
                    socklen_t& option_len);
    int setflag(int value, bool reset = false);
    bool getflag(int value);

    int getAvailableBytes() const;

    int operator*();

    virtual void print(std::ostream& strm) const = 0;
};

std::ostream& operator<<(std::ostream& strm, const Socket& sock);

class InetSocket : public Socket
{
  protected:
    int _domain;
    std::string _ip;
    void setTCPQuickAck();

  public:
    InetSocket(int domain = AF_INET, int type = SOCK_STREAM);
    virtual ~InetSocket();

    void bind(uint16_t port = 0, in_addr_t = INADDR_ANY);
    virtual void connect(const std::string& host, uint16_t port);
    int getPort() const;

    virtual ssize_t read(void* buf, size_t count);
    virtual ssize_t write(const void* buf, size_t count);

    virtual ssize_t send(const void* buf, size_t len, int flags);
    virtual ssize_t writev(const struct iovec* iov, int iovcnt);

    virtual void block(const long sec, const long usec, timeval& time);

    virtual void attach(int fd);
    virtual void print(std::ostream& strm) const;

    /**
     * Whether data that read() returns is already buffered by the socket (TLS: a decrypted record
     * or more), where epoll and select do not see it. Never for a plain socket.
     */
    virtual bool hasPendingData() const { return false; }

    /**
     * The job whose certificate the server must present (TLS); call before connect(). Nothing
     * for a plain socket.
     */
    virtual void expectPeerJob(uint64_t jobId) {}

    /**
     * The job the peer's verified certificate names (TLS), once connected or attached.
     * @return false for a plain socket
     */
    virtual bool getPeerJob(uint64_t& jobId) const { return false; }

  private:
    void updateTCPTimeout();
};

/**
 * A TLS connection of the data plane (see TlsContext): mutual TLS 1.3, both ends verified.
 *
 * A client (the sender of a connection) connects as a plain InetSocket would, then makes the TLS
 * handshake: connect() throws SecureHandshakeWantRead until the handshake is done (call it again
 * once the socket is ready, as for ConnectionInProgress), and CertificateValidationFailed if the
 * server's certificate does not name the job expectPeerJob() gave. A server (the receiver) makes
 * the handshake in attach(), within the given time.
 *
 * The writes are those of a non-blocking socket: they return what was sent, -1 with EWOULDBLOCK
 * when nothing was, and must then be called again with the same bytes. A write of several
 * buffers sends at most one TLS record (16 KiB) at a time, copied into a buffer of the socket,
 * except a single buffer of a record or more, sent as it is: no allocation per write.
 */
class SecureInetSocket : public InetSocket
{
  private:
    /** The most a TLS record carries: a write of several buffers is copied up to that. */
    static const size_t RECORD_LEN = 16384;

    SSL* _ssl;
    const bool _server;
    bool _isInetConnected;
    bool _handshakeDone;
    /** When the client's handshake must be done (CLOCK_MONOTONIC, ns), once started. */
    int64_t _handshakeDeadline;
    bool _hasExpectedJob;
    uint64_t _expectedJob;
    bool _hasPeerJob;
    uint64_t _peerJob;
    char* _record;

    void checkPeer();

  public:
    /** @param server whether the socket is the server end of a connection (attach()) */
    explicit SecureInetSocket(bool server);

    virtual ~SecureInetSocket();

    virtual void close();

    virtual int accept();
    virtual void connect(const std::string& host, uint16_t port);

    virtual ssize_t read(void* buf, size_t count);
    virtual ssize_t write(const void* buf, size_t count);

    virtual ssize_t send(const void* buf, size_t len, int flags);
    virtual ssize_t writev(const struct iovec* iov, int iovcnt);

    virtual void block(const long sec, const long usec, timeval& time);

    /** Attach an accepted connection and make the TLS handshake (server). */
    virtual void attach(int fd);

    virtual bool hasPendingData() const;
    virtual void expectPeerJob(uint64_t jobId);
    virtual bool getPeerJob(uint64_t& jobId) const;

    /** How long a TLS handshake may take (microseconds). */
    static long getHandshakeTimeoutUsec();
};

class UnixSocket : public Socket
{
  protected:
    int _domain;
    std::string _sockname;

  public:
    UnixSocket(int domain = AF_UNIX);
    virtual ~UnixSocket();

    void bind(const std::string& sockname, bool abstract = false);
    void connect(const std::string& sockname, bool abstract = false);

    void attach(int fd);
    virtual void print(std::ostream& strm) const;
};

DECL_EXCEPTION(UTILS_NAMESPACE, Socket, Distillery);
DECL_EXCEPTION(UTILS_NAMESPACE, ConnectionInProgress, Socket);
DECL_EXCEPTION(UTILS_NAMESPACE, SecureHandshakeWantRead, Socket);
DECL_EXCEPTION(UTILS_NAMESPACE, InvalidSecureMethod, Socket);
DECL_EXCEPTION(UTILS_NAMESPACE, SecureResourceError, Socket);
DECL_EXCEPTION(UTILS_NAMESPACE, SecureLocationError, Socket);
DECL_EXCEPTION(UTILS_NAMESPACE, CertificateValidationFailed, Socket);

UTILS_NAMESPACE_END

#endif

// Local Variables: ***
// mode:c++ ***
// End: ***
