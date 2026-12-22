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

#ifndef TRANS_TCPRECEIVER_H_
#define TRANS_TCPRECEIVER_H_

#include <TRANS/DataReceiver.h>
#include <TRANS/DataSender.h>
#include <TRANS/OperatorPortLabelImpl.h>
#include <TRANS/PortLabelImpl.h>
#include <TRANS/TCPCommon.h>
#include <UTILS/DistilleryException.h>
#include <UTILS/LinkedList.h>
#include <UTILS/Socket.h>
#include <UTILS/UTILSTypes.h>
#include <netinet/in.h>

#include <atomic>
#include <deque>
#include <map>
#include <mutex>
#include <set>
#include <string>
#include <thread>
#include <vector>

// forward declarations
namespace NAM {
class NAM_NameService;
}

UTILS_NAMESPACE_BEGIN

/// \internal
/// This class implements a TCP receiver to receive data from several
/// TCPSender.
///
/// The connections are accepted by a thread of their own (the acceptor): it accepts them, makes
/// their TLS handshake (with TLS) and reads their connection handshake without blocking, and
/// hands those it accepts to the thread that receives the tuples (wait(), run()). A client that
/// connects and sends nothing, or sends slowly, delays no tuple of the connections there are.
/// Each connection has a deadline: the TLS handshake TLS_ACCEPT_TIMEOUT_USEC after it was
/// accepted, the connection handshake its own timeout after that. At most MAX_PENDING
/// connections not past their TLS handshake (in clear: not handed over) at a time, and
/// MAX_PENDING_PER_PEER of one address: a new one closes the oldest of them (a client that holds
/// the slots can delay a sender's connection, not keep it out). With TLS, the connections past
/// their TLS handshake but not their connection handshake (a peer of the installation) have caps
/// of their own, MAX_PAST_TLS in all, MAX_PAST_TLS_PER_JOB of one peer job and
/// MAX_PAST_TLS_PER_PEER of one address, with the same eviction.
///
/// With TLS, when the TLS files change (a CA that leaves ca.crt, a renewed certificate), the
/// acceptor tells the receive loop, which checks the peer of each of its connections again and
/// closes those that no longer verify (expired, of a CA no longer trusted); their sender connects
/// again.
class TCPReceiver : public DataReceiver
{
  public:
    static uint16_t PORT_BASE;

    /// Connections not past their TLS handshake at a time, of all addresses and of one
    /// (STREAMS_TCP_ACCEPT_MAX_PENDING, STREAMS_TCP_ACCEPT_MAX_PENDING_PER_ADDRESS).
    static const size_t MAX_PENDING = 64;
    static const size_t MAX_PENDING_PER_PEER = 8;
    /// Connections past their TLS handshake, not past their connection handshake, at a time: in
    /// all, of one address and of one peer job (STREAMS_DATA_TLS_ACCEPT_MAX_PENDING,
    /// STREAMS_DATA_TLS_ACCEPT_MAX_PENDING_PER_ADDRESS, STREAMS_DATA_TLS_ACCEPT_MAX_PENDING_PER_JOB).
    static const size_t MAX_PAST_TLS = 64;
    static const size_t MAX_PAST_TLS_PER_PEER = 8;
    static const size_t MAX_PAST_TLS_PER_JOB = 16;
    /// How often, at most, the acceptor looks for new TLS files (milliseconds; TlsContext reads
    /// them at most every RELOAD_SECONDS).
    static const int TLS_REFRESH_MS = 1000;
    /// How long a TLS handshake of an accepted connection may take, microseconds
    /// (STREAMS_DATA_TLS_ACCEPT_TIMEOUT_USEC).
    static const long TLS_ACCEPT_TIMEOUT_USEC = 2000000;
    /// Connections accepted at most per wake-up of the acceptor.
    static const int MAX_ACCEPTS_PER_WAKEUP = 64;
    /// The most bytes a connection handshake may have.
    static const uint32_t MAX_HANDSHAKE_SIZE = 64 * 1024;

    /// What the acceptor did (diagnostics, tests).
    struct AcceptStats
    {
        uint64_t accepted = 0;       ///< connections accepted
        uint64_t handedOver = 0;     ///< handed to the receive loop
        uint64_t evicted = 0;        ///< closed to make room for a newer one
        uint64_t expired = 0;        ///< closed at their deadline
        uint64_t refused = 0;        ///< closed by a check, or a handshake that failed
        uint64_t closedByPeer = 0;   ///< closed by the client before it was done
        uint64_t peakPending = 0;    ///< most connections not past TLS at once
        uint64_t evictedPastTls = 0; ///< past TLS, closed to make room for a newer one
        uint64_t peakPastTls = 0;    ///< most connections past TLS, not handed over, at once
        uint64_t untrusted = 0; ///< handed over, closed: their peer no longer verifies (TLS files)
        uint64_t rechecks = 0;  ///< times the TLS files changed and the connections were checked
    };

    /// What the acceptor did so far.
    AcceptStats acceptStats() const;

  protected:
    typedef struct _internal_port_data_t
    {
        DataReceiver::Callback* callback; // PE Input Port message callback
        user_data_t user_data;            // PE Input Port user data
        PortLabelImpl ns_label;           // PE Input port Label
        OperatorPortLabelImpl operator_ns_label;
        bool accept; // Flag indicating if this is a socket
                     // listening for new connections
        InetSocket* sock;
        unsigned char* prefetch_buffer;   // Pre-fetch buffer
        uint32_t prefetch_offset;         // Current offset into pre-fetch buffer
        uint32_t prefetch_size;           // Size of data in pre-fetch buffer
        std::set<std::string> recipients; // Required senders that will connect
        uint32_t connections;             // Number of senders remaining to be connected
        bool reqConnFlag;                 // Flag indicating if this is a required connection
        DataSender::Id senderId;          // Id of sender connected to this port
        bool epollRegistered; // true if port registered with the epoll instance, otherwise false
        bool otherJobs;       // whether PEs of other jobs may connect (imports)
        struct _internal_port_data_t* listener; // a connection's accept port
    } internal_port_data_t;

    /// A connection that the acceptor accepted and has not handed over yet (in the .cpp).
    struct pending_connection_t;

    bool _wait_called;
    // Whether the connections use TLS (TCPInstance::isSecure() at construction): the sockets the
    // receiver makes are of that kind, whatever TCPInstance says later
    const bool _secure;
    int _epoll_fd;
    int _shutdown_fd;
    int _shutdown_other_fd;
    // Written by shutdown(), from another thread; read by the receive loop and the acceptor
    std::atomic<bool> _shutdown_requested;
    typedef std::list<internal_port_data_t*> PortList;
    PortList _port_data;

    // The acceptor: its epoll instance (the accept ports and the connections it accepts), its
    // thread, what it hands over (connections accepted, an eventfd that the receive loop's epoll
    // instance watches), and when it must stop
    int _accept_epoll_fd;
    int _handoff_fd;
    std::thread _acceptor;
    std::mutex _handoff_mutex;
    std::deque<internal_port_data_t*> _handoff;
    std::atomic<bool> _acceptor_stop;
    // The acceptor's limits
    const size_t _max_pending;
    const size_t _max_pending_per_peer;
    const int64_t _tls_accept_timeout_ns;
    const size_t _max_past_tls;
    const size_t _max_past_tls_per_peer;
    const size_t _max_past_tls_per_job;
    // With TLS: an eventfd that the acceptor writes when the TLS files changed (a new
    // generation), and that the receive loop's epoll instance watches; the generation the
    // acceptor last told
    int _recheck_fd;
    uint64_t _acceptor_generation;
    // The accept ports, as the acceptor's epoll instance tags them (set before it starts)
    std::set<internal_port_data_t*> _listeners;
    // The acceptor's connections; those not past TLS, in all and by address (only its thread
    // uses them)
    std::set<pending_connection_t*> _pending;
    size_t _unauthenticated;
    std::map<in_addr_t, size_t> _pending_per_peer;
    // Those past TLS, not handed over: in all, by address, by peer job
    size_t _past_tls;
    std::map<in_addr_t, size_t> _past_tls_per_peer;
    std::map<uint64_t, size_t> _past_tls_per_job;
    // What it did (read by other threads)
    std::atomic<uint64_t> _stat_accepted, _stat_handed_over, _stat_evicted, _stat_expired,
      _stat_refused, _stat_closed_by_peer, _stat_peak, _stat_evicted_past_tls, _stat_peak_past_tls,
      _stat_untrusted, _stat_rechecks;

    /// Make room for a connection from the address: close the oldest connection not past TLS,
    /// of the address if it has its share, else of any.
    void makeRoom(in_addr_t peer);

    /// Make room for a connection past TLS, of the address and peer job: close the oldest
    /// connection past TLS of the job if it has its share, then of the address, then of all.
    void makeRoomPastTls(in_addr_t peer, uint64_t job);

    /// The connection is past its TLS handshake: it counts against the limits past TLS.
    void countPastTls(pending_connection_t* pc, uint64_t job);

    /// The connection no longer counts against the limits it counts against (past its TLS
    /// handshake, handed over, closed).
    void uncount(pending_connection_t* pc);

    /// With TLS: if the TLS files changed since the acceptor last looked, tell the receive loop.
    void checkTlsFiles();

    /// Take the acceptor's request to check the connections again (the TLS files changed).
    void takeRecheckRequest();

    /// The receive loop: check the peers of the connections again (the TLS files changed), and
    /// close those that no longer verify.
    void recheckPeers();

    /// wait(): check the peers of the connections accepted so far again (the TLS files changed),
    /// and close those that no longer verify; the required ones are waited for again.
    /// @return how many more connections to wait for
    uint32_t recheckWaiting(PortList& waiting);

    /// Whether the peer of a connection handed over still verifies (TLS); logged and counted if
    /// not. Always for a plain connection.
    bool peerStillTrusted(internal_port_data_t* pd);

    /// Start the acceptor, if it is not running.
    void startAcceptor();

    /// Stop the acceptor and wait for it; close what it did not hand over.
    void stopAcceptor();

    /// The acceptor's loop.
    void acceptLoop();

    /// Accept the connections that an accept port has.
    void acceptAll(internal_port_data_t* accept_port);

    /// Go on with a connection being accepted; it is handed over, or closed, once done.
    void advance(pending_connection_t* pc);

    /// Hand a connection accepted over to the receive loop.
    void handOver(pending_connection_t* pc, bool required, const DataSender::Id& senderId);

    /// Forget a connection being accepted: close it unless it was handed over.
    void dropPending(pending_connection_t* pc, bool close);

    /// The connections that the acceptor handed over.
    void takeHandedOver(std::deque<internal_port_data_t*>& into);

    /// Create a socket to listen for new connections
    /// @param tcp_port port to listen on
    /// @param p PE input port
    /// @param addr IPv4 address to bind to
    /// @return A TCPReceiver port
    internal_port_data_t* createAcceptSocket(uint16_t tcp_port,
                                             const port_data_t* p,
                                             in_addr_t addr = INADDR_ANY);

    /// Accept expected connections
    /// @param recipients The required number of senders that will connect
    void acceptConnections(uint32_t recipients);

    /// A port of an accepted connection.
    /// @param accept_port The listener port that received the new connection
    /// @param socket the connection, which the port owns
    /// @param required Flag indicating if this is a required connection
    /// @param senderId The sender Id read from the handshake buffer
    /// @return A TCPReceiver port
    internal_port_data_t* newDataPort(internal_port_data_t* accept_port,
                                      InetSocket* socket,
                                      bool required,
                                      const DataSender::Id& senderId);

    /// Check the connection handshake.
    /// @param data the handshake, as the sender sent it
    /// @param size its size
    /// @param ns_label Label of the input port
    /// @param required (Out) Flag indicating if this is a required connection
    /// @param senderId (Out) The sender Id read from the handshake buffer
    /// @throws HandshakeError if it is not a handshake for the port
    void checkConnectionHandshake(unsigned char* data,
                                  uint32_t size,
                                  const std::string& ns_label,
                                  bool& required,
                                  DataSender::Id& senderId);

    /// With TLS: why a sender is refused: its certificate is not of the job it claims in its
    /// handshake, or of another job than the port's if the port imports no stream.
    /// @param socket the connection
    /// @param accept_port the listener port
    /// @param senderId the sender Id read from the handshake, null before it is read
    /// @return why, empty if the sender is not refused
    std::string refusal(InetSocket* socket,
                        const internal_port_data_t* accept_port,
                        const DataSender::Id* senderId);

    /// Register the connections handed over: with the epoll instance, and in the ports.
    void registerConnection(internal_port_data_t* new_pd);

    /// The receive loop: take the connections that the acceptor handed over, check them (with
    /// TLS, their peer against the TLS files of now), and register them. Cold: out of the loop's
    /// code.
    __attribute__((noinline)) void takeConnections();

    /// The receive loop: the same for plain connections and TLS, but TLS also reads the data
    /// that a TLS socket buffered (records decrypted but not read yet), which epoll cannot see.
    template<bool Secure>
    void runLoop();

    /// Read a message from a port
    /// @param pd TCPReceiver port with data to be read
    /// @param data Pointer to buffer to read message into
    /// @param min_size Minimum amount of data to be read
    /// @param max_size Maximum amount of data to be read
    /// @return amount of data read from port
    uint32_t readOrDie(internal_port_data_t* pd, void* data, size_t min_size, size_t max_size);

    /// Pre-fetch or read a message from a port
    /// @param pd TCPReceiver port with data to be read
    /// @param data Pointer to buffer to read message into
    /// @param small_buffer
    /// @return amount of data pre-fetched or read from port
    uint32_t prefetchOrRead(internal_port_data_t* pd,
                            unsigned char** data,
                            unsigned char* small_buffer);

  public:
    /// Constructor
    /// @param ports vector of input port details, including callbacks and labels
    TCPReceiver(const std::vector<port_data_t>& ports);

    /// Destructor
    /// Close all the ports and unregister from the name service
    virtual ~TCPReceiver();

    /// Wait for all the required senders to connect
    virtual void wait();

    /// Run the receiver and process messages
    virtual void run();

    /// Ask the Receiver to shutdown and stop processing messages
    virtual void shutdown();

    /// Get the port that the Receiver is listening on (used for testing)
    /// @return port that the Receiver is listening on
    virtual uint16_t port() const;

    // Get the connection labels of all connections.
    // This function appends all the connection labels to the specified vector.
    // @param[out] labels vector which gets populated with connection labels
    virtual void getAllConnectionLabels(std::vector<std::string>& labels) const;

    friend std::ostream& operator<<(std::ostream& strm, const TCPReceiver::internal_port_data_t& p);

  private:
    /// Register PE Input port labels with the current name service, and add
    /// successfully registered port records to the _port_data list.
    /// @param ns The name service
    /// @param hostName The host name
    /// @param ports List of ports holding labels to register
    void registerPortLabels(NAM::NAM_NameService* ns,
                            const char* hostName,
                            std::list<internal_port_data_t*>& ports);

    /// Unregister PE Input port labels from the name service.
    void unregisterPortLabels();

    /// Cleanup resources at shutdown time.  This function is getting called
    /// from the main thread after a shutdown state transition.
    void doShutdown();

    /**
     * Unregister data port from the epoll instance and close it.
     * No action if the port is accept port.
     * @param pd data port
     */
    void closeDataPort(internal_port_data_t* pd);

    /**
     * Delete the memory allocated for this port.
     * On return, pd points to free memory.
     * @param pd
     */
    void deletePort(internal_port_data_t* pd);

    /**
     * Search the specified @c ports list for ports with the same SenderId as
     * the port pointed by @c ppd.  If one is found, then close the port
     * which is connected to the sender having a lower PE launch count.
     *
     * Do the search only for data ports which do not have a testing sender Id.
     *
     * @param ppd points to a port descriptor. On return it is set to NULL
     *    if the port was closed and deleted.
     * @param ports list of ports to search for ports with the same SenderId
     *    as @c pd.
     * @see DataSender::Id.isFortesting
     */
    void rejectSameSender(internal_port_data_t** ppd, PortList& ports);

    /**
     * Reject unexpected sender.
     */
    void rejectUnexpectedSender(internal_port_data_t** ppd, internal_port_data_t* pd);

    bool isAcceptPort(internal_port_data_t* pd) const { return pd->accept; }
};

DECL_EXCEPTION(UTILS_NAMESPACE, TCPReceiver, DataReceiver);
DECL_EXCEPTION(UTILS_NAMESPACE, BindFailed, TCPReceiver);
DECL_EXCEPTION(UTILS_NAMESPACE, AcceptError, TCPReceiver);

// Namespace-scope declarations of the friend operators defined in the .cpp file
// with a qualified name.
std::ostream& operator<<(std::ostream& strm, const TCPReceiver::internal_port_data_t& p);

UTILS_NAMESPACE_END

#endif // !TRANS_TCPRECEIVER_H_
