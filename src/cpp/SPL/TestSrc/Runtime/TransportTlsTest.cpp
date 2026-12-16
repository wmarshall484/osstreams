/*
 * SPDX-License-Identifier: Apache-2.0
 */

/*
 * The TLS of the data plane (TRANS, TlsContext): a TCPSender and a TCPReceiver, each in a
 * process of its own (the TLS settings are the process's), over the loopback interface, with
 * certificates made here, at test time, in a temporary directory: never committed.
 *
 * - tuples flow over mutual TLS 1.3, small and large, none stuck in the TLS buffers;
 * - a CA the other end does not trust, an expired certificate, a certificate of another
 *   installation are refused, both ways;
 * - a plain sender gets nothing to a TLS receiver, a TLS sender nothing to a plain one;
 * - a sender must be of the job it says in its connection handshake, and of the receiver's job
 *   unless the port imports streams; a receiver must be of the job of the port the sender dials;
 * - revocation: a certificate that a CRL lists is refused, both ways; no CRL, an expired one, one
 *   of no CA of ca.crt or not signed by its CA, and no connection is made (fail closed); a CRL
 *   that expires while the PE runs refuses the connections made from then on; an open connection
 *   whose peer a new CRL lists is closed, by the receiver and by the sender, and not made again;
 *   a receiver waiting for its senders (wait()) checks those connected so far when the files
 *   change, and keeps waiting; a sender's connection that completes after the files changed is
 *   checked with the new ones; a file of CRLs cannot take a CA back to an older CRL, or take its
 *   CRL away, and keeps back no new certificate or CA (CRL numbers of any width);
 * - the connections past TLS in their connection handshake are capped, by address and by job.
 */

#include "../Utility/UtlTestCommon.h"

#include <NAM/NAM_NameService.h>
#include <TRANS/ConnectionHandshake.h>
#include <TRANS/DataSender.h>
#include <TRANS/TCPCommon.h>
#include <TRANS/TCPConnection.h>
#include <TRANS/TCPInstance.h>
#include <TRANS/TCPReceiver.h>
#include <UTILS/DistilleryApplication.h>
#include <UTILS/HostInfo.h>
#include <UTILS/SBuffer.h>
#include <UTILS/Socket.h>
#include <UTILS/TlsContext.h>

#include <openssl/bn.h>
#include <openssl/err.h>
#include <openssl/evp.h>
#include <openssl/pem.h>
#include <openssl/x509v3.h>

#include <arpa/inet.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <poll.h>
#include <signal.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

#include <atomic>
#include <chrono>
#include <cstring>
#include <functional>
#include <iostream>
#include <memory>
#include <string>
#include <thread>
#include <vector>

using namespace std;
using namespace Distillery;

namespace {

const char* const INSTALLATION = "tls-test";
const char* const MARKER = "tuple-of-the-test:";

std::string g_root;
int g_serial = 1;

/*
 * Certificates.
 */
struct Pki
{
    EVP_PKEY* key = nullptr;
    X509* cert = nullptr;
};

EVP_PKEY* newKey()
{
    EVP_PKEY* key = EVP_EC_gen("P-256");
    FASSERT(key != nullptr);
    return key;
}

void addExt(X509* cert, X509* issuer, int nid, const char* value)
{
    X509V3_CTX ctx;
    X509V3_set_ctx_nodb(&ctx);
    X509V3_set_ctx(&ctx, issuer, cert, nullptr, nullptr, 0);
    X509_EXTENSION* ext = X509V3_EXT_conf_nid(nullptr, &ctx, nid, value);
    FASSERT(ext != nullptr);
    X509_add_ext(cert, ext, -1);
    X509_EXTENSION_free(ext);
}

/* A certificate valid from `from` to `to` seconds from now, by the issuer (itself if none). */
Pki makeCert(const Pki* issuer,
             const std::string& cn,
             bool ca,
             const std::string& uri,
             long from = -300,
             long to = 86400)
{
    Pki p;
    p.key = newKey();
    p.cert = X509_new();
    X509_set_version(p.cert, 2);
    ASN1_INTEGER_set(X509_get_serialNumber(p.cert), g_serial++);
    X509_gmtime_adj(X509_getm_notBefore(p.cert), from);
    X509_gmtime_adj(X509_getm_notAfter(p.cert), to);
    X509_set_pubkey(p.cert, p.key);
    X509_NAME* name = X509_get_subject_name(p.cert);
    X509_NAME_add_entry_by_txt(name, "CN", MBSTRING_ASC,
                               reinterpret_cast<const unsigned char*>(cn.c_str()), -1, -1, 0);
    X509* issuerCert = issuer != nullptr ? issuer->cert : p.cert;
    X509_set_issuer_name(p.cert, X509_get_subject_name(issuerCert));
    if (ca) {
        addExt(p.cert, issuerCert, NID_basic_constraints, "critical,CA:TRUE,pathlen:0");
        addExt(p.cert, issuerCert, NID_key_usage, "critical,keyCertSign,cRLSign");
    } else {
        addExt(p.cert, issuerCert, NID_basic_constraints, "critical,CA:FALSE");
        addExt(p.cert, issuerCert, NID_key_usage, "critical,digitalSignature");
        addExt(p.cert, issuerCert, NID_ext_key_usage, "serverAuth,clientAuth");
        if (!uri.empty()) {
            addExt(p.cert, issuerCert, NID_subject_alt_name, ("URI:" + uri).c_str());
        }
    }
    addExt(p.cert, issuerCert, NID_subject_key_identifier, "hash");
    FASSERT(X509_sign(p.cert, issuer != nullptr ? issuer->key : p.key, EVP_sha256()) > 0);
    return p;
}

std::string jobUri(uint64_t job,
                   const std::string& installation = INSTALLATION,
                   const std::string& uid = "")
{
    return std::string(TlsContext::URI_PREFIX) + installation + ":job:" + std::to_string(job) +
           ":job" + std::to_string(job) + ":" +
           (uid.empty() ? "0b6c6d3e-0000-4000-8000-00000000000" + std::to_string(job % 10) : uid);
}

/*
 * A CRL of the CA, listing the certificates, valid from `from` to `to` seconds from now, numbered,
 * signed by `signer` (the CA's key by default), written (atomically: a new file renamed) to the
 * path.
 */
void writeCrl(const std::string& path,
              const Pki& ca,
              const std::vector<const Pki*>& revoked,
              long from = -300,
              long to = 3600,
              long number = 1,
              const Pki* signer = nullptr,
              const char* bigNumber = nullptr)
{
    X509_CRL* crl = X509_CRL_new();
    FASSERT(crl != nullptr);
    X509_CRL_set_version(crl, 1);
    X509_CRL_set_issuer_name(crl, X509_get_subject_name(ca.cert));
    ASN1_TIME* t = X509_gmtime_adj(nullptr, from);
    X509_CRL_set1_lastUpdate(crl, t);
    for (const Pki* p : revoked) {
        X509_REVOKED* r = X509_REVOKED_new();
        X509_REVOKED_set_serialNumber(r, X509_get_serialNumber(p->cert));
        X509_REVOKED_set_revocationDate(r, t);
        X509_CRL_add0_revoked(crl, r);
    }
    X509_gmtime_adj(t, to);
    X509_CRL_set1_nextUpdate(crl, t);
    ASN1_TIME_free(t);
    ASN1_INTEGER* n = ASN1_INTEGER_new();
    ASN1_INTEGER_set(n, number);
    if (bigNumber != nullptr) {
        BIGNUM* bn = nullptr;
        FASSERT(BN_dec2bn(&bn, bigNumber) > 0);
        ASN1_INTEGER_free(n);
        n = BN_to_ASN1_INTEGER(bn, nullptr);
        BN_free(bn);
        FASSERT(n != nullptr);
    }
    X509_CRL_add1_ext_i2d(crl, NID_crl_number, n, 0, 0);
    ASN1_INTEGER_free(n);
    X509_CRL_sort(crl);
    FASSERT(X509_CRL_sign(crl, signer != nullptr ? signer->key : ca.key, EVP_sha256()) > 0);
    std::string tmp = path + ".new";
    FILE* f = fopen(tmp.c_str(), "w");
    FASSERT(f != nullptr);
    PEM_write_X509_CRL(f, crl);
    fclose(f);
    FASSERT(rename(tmp.c_str(), path.c_str()) == 0);
    X509_CRL_free(crl);
}

/* The files given, one after the other, written (atomically) to the path. */
void concatenate(const std::string& path, const std::vector<std::string>& files)
{
    std::string tmp = path + ".new";
    FILE* out = fopen(tmp.c_str(), "w");
    FASSERT(out != nullptr);
    for (const auto& file : files) {
        FILE* in = fopen(file.c_str(), "r");
        FASSERT(in != nullptr);
        char buf[4096];
        size_t n;
        while ((n = fread(buf, 1, sizeof(buf), in)) > 0) {
            FASSERT(fwrite(buf, 1, n, out) == n);
        }
        fclose(in);
    }
    fclose(out);
    FASSERT(rename(tmp.c_str(), path.c_str()) == 0);
}

/* The files of an end: its certificate and key, and the CAs it trusts. */
std::string writeFiles(const std::string& name, const Pki& leaf, const std::vector<Pki*>& cas)
{
    std::string dir = g_root + "/" + name;
    FASSERT(mkdir(dir.c_str(), 0700) == 0);
    FILE* f = fopen((dir + "/tls.crt").c_str(), "w");
    FASSERT(f != nullptr);
    PEM_write_X509(f, leaf.cert);
    fclose(f);
    int fd = open((dir + "/tls.key").c_str(), O_WRONLY | O_CREAT | O_EXCL, 0600);
    FASSERT(fd >= 0);
    f = fdopen(fd, "w");
    PEM_write_PrivateKey(f, leaf.key, nullptr, nullptr, 0, nullptr, nullptr);
    fclose(f);
    f = fopen((dir + "/ca.crt").c_str(), "w");
    FASSERT(f != nullptr);
    for (Pki* ca : cas) {
        PEM_write_X509(f, ca->cert);
    }
    fclose(f);
    return dir;
}

/*
 * The two ends.
 */
struct End
{
    std::string dir;         // the TLS files, or empty for plain
    uint64_t job = 5;        // the job the sender says it is of (handshake), the receiver's port's
    bool imports = false;    // the receiver's port imports streams
    std::string crl;         // the CRLs, or none
    bool heartbeat = false;  // a sender's heartbeats (and its checks of its receivers)
    bool waits = false;      // the receiver waits for its senders (wait()) before it runs
    std::string alsoWaitFor; // a receiver's other required sender (one that never comes)
};

std::string portLabel(uint16_t port, uint64_t job)
{
    return "1." + std::to_string(port) + "@" + std::to_string(job);
}

void configure(const End& end)
{
    if (!end.dir.empty()) {
        TCPInstance::instance()->setSecurityDirectory(end.dir);
        if (!end.crl.empty()) {
            TCPInstance::instance()->setCrlFile(end.crl);
        }
        TCPInstance::instance()->setSecureMethod("TLSv1.3");
    }
}

class Counter : public DataReceiver::Callback
{
  public:
    std::atomic<uint64_t> count{ 0 };
    std::atomic<uint64_t> bytes{ 0 };
    std::atomic<uint64_t> bad{ 0 };
    /* The longest time between two tuples (microseconds), and when the last came. */
    std::atomic<uint64_t> maxGapUs{ 0 };
    std::atomic<uint64_t> disconnects{ 0 };
    std::chrono::steady_clock::time_point last;

    void onConnected(const unsigned long long, PortLabel const&, const bool) {}
    void onDisconnected(const unsigned long long, PortLabel const&, const bool) { disconnects++; }
    void onMessage(void* msg, uint32_t size, const DataReceiver::user_data_t&)
    {
        if (size == 0) {
            return; // heartbeat
        }
        const char* data = static_cast<const char*>(msg);
        size_t m = strlen(MARKER);
        if (size < m + 8 || memcmp(data, MARKER, m) != 0) {
            bad++;
            return;
        }
        /* The payload repeats its index: check every byte. */
        uint64_t index = 0;
        memcpy(&index, data + m, sizeof(index));
        for (uint32_t i = m + 8; i < size; i++) {
            if (static_cast<unsigned char>(data[i]) !=
                static_cast<unsigned char>((index + i) & 0xff)) {
                bad++;
                return;
            }
        }
        bytes += size;
        auto now = std::chrono::steady_clock::now();
        if (count > 0) {
            uint64_t gap = static_cast<uint64_t>(
              std::chrono::duration_cast<std::chrono::microseconds>(now - last).count());
            if (gap > maxGapUs) {
                maxGapUs = gap;
            }
        }
        last = now;
        count++;
    }
};

/* What the receiver writes to the pipe: its counts. */
const int RESULTS = 17;

/* Where a receiver that waits for its senders is. */
const uint64_t WAITING = 0;
const uint64_t WAITED = 1;
const uint64_t WAIT_FAILED = 2;

/*
 * The receiver, in a child: counts the tuples for `seconds`, or until it has `expect`, and
 * writes the counts to the pipe.
 */
pid_t startReceiver(const End& end,
                    uint16_t port,
                    const std::string& senderLabel,
                    int fd,
                    double seconds,
                    uint64_t expect)
{
    pid_t pid = fork();
    FASSERT(pid >= 0);
    if (pid != 0) {
        return pid;
    }
    try {
        configure(end);
        Counter counter;
        DataReceiver::port_data_t pd;
        std::string label = portLabel(port, end.job);
        pd.ns_label = label.c_str();
        pd.callback = &counter;
        pd.user_data.u64 = 0;
        pd.recipients.insert(senderLabel);
        if (!end.alsoWaitFor.empty()) {
            pd.recipients.insert(end.alsoWaitFor);
        }
        pd.otherJobs = end.imports;
        std::vector<DataReceiver::port_data_t> ports(1, pd);
        TCPReceiver receiver(ports);
        std::atomic<uint64_t> waitState{ WAITING };
        const bool waits = end.waits;
        std::thread runner([&receiver, &waitState, waits]() {
            if (waits) {
                try {
                    receiver.wait();
                    waitState = WAITED;
                } catch (...) {
                    waitState = WAIT_FAILED;
                    return;
                }
            }
            try {
                receiver.run();
            } catch (...) {
            }
        });
        auto start = std::chrono::steady_clock::now();
        while (std::chrono::duration<double>(std::chrono::steady_clock::now() - start).count() <
                 seconds &&
               (expect == 0 || counter.count < expect)) {
            usleep(20000);
        }
        TCPReceiver::AcceptStats stats = receiver.acceptStats();
        uint64_t result[RESULTS] = { counter.count,       counter.bytes,     counter.bad,
                                     counter.maxGapUs,    stats.accepted,    stats.handedOver,
                                     stats.evicted,       stats.expired,     stats.refused,
                                     stats.closedByPeer,  stats.peakPending, stats.evictedPastTls,
                                     stats.peakPastTls,   stats.untrusted,   stats.rechecks,
                                     counter.disconnects, waitState };
        FASSERT(write(fd, result, sizeof(result)) == sizeof(result));
        receiver.shutdown();
        runner.join();
    } catch (DistilleryException const& e) {
        std::cerr << "receiver: " << e << std::endl;
        _exit(2);
    }
    _exit(0);
}

/*
 * The sender, in a child: connects (a static, required connection), sends `count` tuples of
 * `size` bytes, then stays `linger` seconds before it closes. Killed if it cannot connect. If
 * `reportFd` is one: a byte to it once a connection of the sender is closed because its
 * receiver no longer verifies.
 */
pid_t startSender(const End& end,
                  uint16_t port,
                  uint64_t dialJob,
                  uint64_t count,
                  uint32_t size,
                  double linger,
                  int timeout,
                  useconds_t pace = 0,
                  int reportFd = -1,
                  uint64_t outPort = 3)
{
    pid_t pid = fork();
    FASSERT(pid >= 0);
    if (pid != 0) {
        return pid;
    }
    alarm(timeout);
    if (reportFd >= 0) {
        std::thread([reportFd]() {
            while (TCPConnection::untrustedClosed() == 0) {
                usleep(50000);
            }
            char one = 1;
            if (write(reportFd, &one, 1) != 1) {
                _exit(3);
            }
        }).detach();
    }
    try {
        /* No heartbeats: a tuple stuck in a TLS buffer would wait for none. */
        setenv("STREAMS_TCP_HEARTBEAT", end.heartbeat ? "true" : "false", 1);
        configure(end);
        TCPInstance::instance()->setId(TCPInstance::makeId(end.job, 2, 0));
        std::vector<DataSender::PortDescription> pds;
        pds.push_back(DataSender::PortDescription(portLabel(port, dialJob)));
        std::unique_ptr<DataSender> sender(
          TCPInstance::instance()->newSender(outPort, pds, TCPInstance::Static));
        sender->connect();
        std::vector<unsigned char> buf(size);
        size_t m = strlen(MARKER);
        memcpy(buf.data(), MARKER, m);
        for (uint64_t index = 0; index < count; index++) {
            memcpy(buf.data() + m, &index, sizeof(index));
            for (uint32_t i = m + 8; i < size; i++) {
                buf[i] = static_cast<unsigned char>((index + i) & 0xff);
            }
            sender->write(buf.data(), size);
            if (pace > 0) {
                usleep(pace);
            }
        }
        usleep(static_cast<useconds_t>(linger * 1e6));
        sender->shutdown();
    } catch (DistilleryException const& e) {
        std::cerr << "sender: " << e << std::endl;
        _exit(2);
    }
    _exit(0);
}

struct Result
{
    uint64_t count = 0;
    uint64_t bytes = 0;
    uint64_t bad = 0;
    uint64_t maxGapUs = 0;
    int intruders = 0;
    bool senderDone = false;
    uint64_t disconnects = 0;       // the receiver's connections that ended (EOF, closed)
    uint64_t waitState = WAITING;   // a receiver that waits for its senders: where it is
    TCPReceiver::AcceptStats stats; // the receiver's acceptor
};

std::string describe(const TCPReceiver::AcceptStats& s)
{
    return "accepted " + std::to_string(s.accepted) + ", handed over " +
           std::to_string(s.handedOver) + ", evicted " + std::to_string(s.evicted) + ", expired " +
           std::to_string(s.expired) + ", refused " + std::to_string(s.refused) +
           ", closed by the client " + std::to_string(s.closedByPeer) + ", at most " +
           std::to_string(s.peakPending) + " at once; past TLS: evicted " +
           std::to_string(s.evictedPastTls) + ", at most " + std::to_string(s.peakPastTls) +
           " at once; closed when the TLS files changed " + std::to_string(s.untrusted) +
           " (checked " + std::to_string(s.rechecks) + " time(s))";
}

Result readResult(int fd)
{
    Result result;
    uint64_t counts[RESULTS] = { 0 };
    FASSERT(read(fd, counts, sizeof(counts)) == sizeof(counts));
    result.count = counts[0];
    result.bytes = counts[1];
    result.bad = counts[2];
    result.maxGapUs = counts[3];
    result.stats.accepted = counts[4];
    result.stats.handedOver = counts[5];
    result.stats.evicted = counts[6];
    result.stats.expired = counts[7];
    result.stats.refused = counts[8];
    result.stats.closedByPeer = counts[9];
    result.stats.peakPending = counts[10];
    result.stats.evictedPastTls = counts[11];
    result.stats.peakPastTls = counts[12];
    result.stats.untrusted = counts[13];
    result.stats.rechecks = counts[14];
    result.disconnects = counts[15];
    result.waitState = counts[16];
    return result;
}

/*
 * Clients that connect to the receiver's port and send nothing (`silent`), or a byte now and
 * then (`trickling`), for `seconds`: what a process that reaches a data port can do.
 */
int intrude(uint16_t port, int silent, int trickling, double seconds)
{
    std::string hostinfo, networkaddress;
    in_addr_t addr = HostInfo::getNetworkAddr(hostinfo, networkaddress, false);
    auto open1 = [&]() {
        int fd = socket(AF_INET, SOCK_STREAM, 0);
        FASSERT(fd >= 0);
        struct sockaddr_in a;
        memset(&a, 0, sizeof(a));
        a.sin_family = AF_INET;
        /* The receiver listens on PORT_BASE + the port of its label. */
        a.sin_port = htons(static_cast<uint16_t>(TCPReceiver::PORT_BASE + port));
        a.sin_addr.s_addr = addr;
        if (connect(fd, reinterpret_cast<struct sockaddr*>(&a), sizeof(a)) != 0) {
            close(fd);
            return -1;
        }
        return fd;
    };
    std::vector<int> quiet, slow;
    for (int i = 0; i < silent; i++) {
        int fd = open1();
        if (fd >= 0) {
            quiet.push_back(fd);
        }
    }
    for (int i = 0; i < trickling; i++) {
        int fd = open1();
        if (fd >= 0) {
            slow.push_back(fd);
        }
    }
    /*
     * The start of a ClientHello, valid as far as it goes (a record of 512 bytes, which never
     * comes whole), a byte every 400 ms: in clear, a connection handshake's header that never
     * comes whole either.
     */
    static const unsigned char hello[] = { 0x16, 0x03, 0x01, 0x02, 0x00, 0x01,
                                           0x00, 0x01, 0xfc, 0x03, 0x03 };
    size_t next = 0;
    auto start = std::chrono::steady_clock::now();
    while (std::chrono::duration<double>(std::chrono::steady_clock::now() - start).count() <
           seconds) {
        unsigned char c = next < sizeof(hello) ? hello[next] : 0;
        next++;
        for (int fd : slow) {
            send(fd, &c, 1, MSG_NOSIGNAL | MSG_DONTWAIT);
        }
        usleep(400000);
    }
    int connected = static_cast<int>(quiet.size() + slow.size());
    for (int fd : quiet) {
        close(fd);
    }
    for (int fd : slow) {
        close(fd);
    }
    return connected;
}

uint16_t g_port = 3100;

/* One run: a receiver and a sender; what the receiver got. */
Result exchange(const End& rx,
                const End& tx,
                uint64_t count,
                uint32_t size,
                double seconds,
                uint64_t dialJob = 0,
                double linger = 0.5,
                useconds_t pace = 0,
                int silent = 0,
                int trickling = 0,
                double senderDelay = 0,
                const std::function<void(uint16_t)>& during = nullptr,
                bool* senderSawUntrusted = nullptr,
                const std::function<void()>& beforeSender = nullptr)
{
    uint16_t port = g_port++;
    if (dialJob == 0) {
        dialJob = rx.job;
    }
    int fds[2];
    FASSERT(pipe(fds) == 0);
    std::string senderLabel = "2.3@" + std::to_string(tx.job);
    pid_t r = startReceiver(rx, port, senderLabel, fds[1], seconds, count);
    /* The receiver alone writes: if it dies, the read below ends. */
    close(fds[1]);
    auto started = std::chrono::steady_clock::now();
    if (beforeSender) {
        beforeSender();
    }
    // The receiver listens
    std::this_thread::sleep_until(
      started + std::chrono::microseconds(static_cast<int64_t>(300000 + senderDelay * 1e6)));
    int reports[2] = { -1, -1 };
    if (senderSawUntrusted != nullptr) {
        FASSERT(pipe(reports) == 0);
    }
    pid_t s = startSender(tx, port, dialJob, count, size, linger, static_cast<int>(seconds) + 2,
                          pace, reports[1]);
    if (reports[1] >= 0) {
        close(reports[1]);
    }
    int intruders = 0;
    if (silent > 0 || trickling > 0) {
        usleep(1000000); // the sender connects, and sends
        intruders = intrude(port, silent, trickling, 8);
    }
    if (during) {
        during(port);
    }
    Result result = readResult(fds[0]);
    result.intruders = intruders;
    int status = 0;
    kill(s, SIGKILL);
    waitpid(s, &status, 0);
    result.senderDone = WIFEXITED(status) && WEXITSTATUS(status) == 0;
    if (senderSawUntrusted != nullptr) {
        /* The sender is gone: its end of the pipe is closed, a byte if it wrote one. */
        char one = 0;
        *senderSawUntrusted = read(reports[0], &one, 1) == 1;
        close(reports[0]);
    }
    waitpid(r, &status, 0);
    FASSERT(WIFEXITED(status) && WEXITSTATUS(status) == 0);
    close(fds[0]);
    return result;
}

/* The receiver's address, and a client socket connected to its port (-1 if it cannot). */
int connectTo(uint16_t port)
{
    std::string hostinfo, networkaddress;
    in_addr_t addr = HostInfo::getNetworkAddr(hostinfo, networkaddress, false);
    int fd = socket(AF_INET, SOCK_STREAM, 0);
    FASSERT(fd >= 0);
    struct sockaddr_in a;
    memset(&a, 0, sizeof(a));
    a.sin_family = AF_INET;
    a.sin_port = htons(static_cast<uint16_t>(TCPReceiver::PORT_BASE + port));
    a.sin_addr.s_addr = addr;
    if (connect(fd, reinterpret_cast<struct sockaddr*>(&a), sizeof(a)) != 0) {
        close(fd);
        return -1;
    }
    return fd;
}

/* The connection handshake of a dynamic sender of job `job` to the port, as a sender sends it. */
std::string handshakeBytes(uint16_t port, uint64_t rxJob, uint64_t job)
{
    DataSender::Id id(job, 77, 0, 0);
    ConnectionHandshake handshake(id, portLabel(port, rxJob), false);
    SBuffer buffer;
    handshake.serialize(buffer);
    socket_header_t header(buffer.getSerializedDataSize());
    std::string bytes(reinterpret_cast<const char*>(&header), sizeof(header));
    bytes.append(reinterpret_cast<const char*>(buffer.getUCharPtr()),
                 buffer.getSerializedDataSize());
    return bytes;
}

/*
 * A client, in a child, that makes its handshakes slowly but in time: the TLS handshake with the
 * files of `dir` (none: plain) and then the connection handshake, one byte every `perByte` us;
 * then it stays `hold` seconds. Exits 0 if the receiver kept the connection all along. Each
 * handshake drips for `budget` seconds at most, then sends the rest at once: the client is slow
 * (many reads of the acceptor, across the evictions of the others) but leaves the receiver the
 * rest of its deadline, however slow the machine (the sanitizers).
 */
pid_t startSlowClient(uint16_t port,
                      const std::string& dir,
                      const std::string& bytes,
                      double hold,
                      useconds_t perByte,
                      double budget)
{
    pid_t pid = fork();
    FASSERT(pid >= 0);
    if (pid != 0) {
        return pid;
    }
    alarm(40);
    int fd = connectTo(port);
    if (fd < 0) {
        _exit(3);
    }
    auto spent = [](std::chrono::steady_clock::time_point since) {
        return std::chrono::duration<double>(std::chrono::steady_clock::now() - since).count();
    };
    if (dir.empty()) {
        auto start = std::chrono::steady_clock::now();
        for (size_t i = 0; i < bytes.size(); i++) {
            if (spent(start) >= budget) {
                /* The budget spent: the rest at once. */
                size_t rest = bytes.size() - i;
                if (send(fd, bytes.data() + i, rest, MSG_NOSIGNAL) != static_cast<ssize_t>(rest)) {
                    _exit(4);
                }
                break;
            }
            if (send(fd, &bytes[i], 1, MSG_NOSIGNAL) != 1) {
                _exit(4);
            }
            usleep(perByte);
        }
    } else {
        /* OpenSSL over a BIO pair: the bytes it writes go out one at a time. */
        SSL_CTX* ctx = SSL_CTX_new(TLS_client_method());
        SSL_CTX_set_min_proto_version(ctx, TLS1_3_VERSION);
        if (SSL_CTX_use_certificate_file(ctx, (dir + "/tls.crt").c_str(), SSL_FILETYPE_PEM) != 1 ||
            SSL_CTX_use_PrivateKey_file(ctx, (dir + "/tls.key").c_str(), SSL_FILETYPE_PEM) != 1 ||
            SSL_CTX_load_verify_locations(ctx, (dir + "/ca.crt").c_str(), nullptr) != 1) {
            _exit(8);
        }
        SSL_CTX_set_verify(ctx, SSL_VERIFY_PEER, nullptr);
        SSL* ssl = SSL_new(ctx);
        BIO* inner = nullptr;
        BIO* net = nullptr;
        BIO_new_bio_pair(&inner, 0, &net, 0);
        SSL_set_bio(ssl, inner, inner);
        SSL_set_connect_state(ssl);
        fcntl(fd, F_SETFL, fcntl(fd, F_GETFL) | O_NONBLOCK);
        bool done = false;
        size_t written = 0;
        auto end = std::chrono::steady_clock::now() + std::chrono::seconds(20);
        /* Each handshake (TLS, then the connection's) drips within its budget. */
        auto phase = std::chrono::steady_clock::now();
        while (std::chrono::steady_clock::now() < end) {
            if (!done) {
                ERR_clear_error();
                done = SSL_do_handshake(ssl) == 1;
                if (done) {
                    phase = std::chrono::steady_clock::now();
                }
            }
            if (done && written < bytes.size()) {
                size_t n = 0;
                if (SSL_write_ex(ssl, bytes.data() + written, bytes.size() - written, &n) == 1) {
                    written += n;
                }
            }
            bool idle = true;
            char out[16384];
            int chunk = spent(phase) >= budget ? static_cast<int>(sizeof(out)) : 1;
            int got = BIO_ctrl_pending(net) > 0 ? BIO_read(net, out, chunk) : 0;
            if (got > 0) {
                if (send(fd, out, got, MSG_NOSIGNAL) != got) {
                    _exit(4);
                }
                idle = false;
                if (chunk == 1) {
                    usleep(perByte);
                }
            }
            char in[16384];
            ssize_t n = recv(fd, in, sizeof(in), 0);
            if (n > 0) {
                BIO_write(net, in, static_cast<int>(n));
                idle = false;
            } else if (n == 0) {
                _exit(5);
            }
            if (done && written == bytes.size() && BIO_ctrl_pending(net) == 0) {
                break;
            }
            if (idle) {
                usleep(1000);
            }
        }
        if (!done || written != bytes.size()) {
            _exit(6);
        }
        fcntl(fd, F_SETFL, fcntl(fd, F_GETFL) & ~O_NONBLOCK);
    }
    /* Kept: no end of the connection while it stays. */
    auto end = std::chrono::steady_clock::now() + std::chrono::duration<double>(hold);
    while (std::chrono::steady_clock::now() < end) {
        char c;
        ssize_t n = recv(fd, &c, 1, MSG_DONTWAIT);
        if (n == 0 || (n < 0 && errno != EAGAIN && errno != EWOULDBLOCK)) {
            _exit(7);
        }
        usleep(100000);
    }
    _exit(0);
}

/*
 * Clients, in a child, with the certificate of `dir`: each makes the TLS handshake (the receiver
 * verifies it) and then sends nothing, for `hold` seconds: a PE of the installation that holds
 * connections in their connection handshake. Exits with the number of handshakes done.
 */
pid_t startTlsHolders(uint16_t port, const std::string& dir, int count, double hold)
{
    pid_t pid = fork();
    FASSERT(pid >= 0);
    if (pid != 0) {
        return pid;
    }
    alarm(40);
    SSL_CTX* ctx = SSL_CTX_new(TLS_client_method());
    SSL_CTX_set_min_proto_version(ctx, TLS1_3_VERSION);
    if (SSL_CTX_use_certificate_file(ctx, (dir + "/tls.crt").c_str(), SSL_FILETYPE_PEM) != 1 ||
        SSL_CTX_use_PrivateKey_file(ctx, (dir + "/tls.key").c_str(), SSL_FILETYPE_PEM) != 1 ||
        SSL_CTX_load_verify_locations(ctx, (dir + "/ca.crt").c_str(), nullptr) != 1) {
        _exit(255);
    }
    SSL_CTX_set_verify(ctx, SSL_VERIFY_PEER, nullptr);
    int done = 0;
    std::vector<SSL*> held;
    for (int i = 0; i < count; i++) {
        int fd = connectTo(port);
        if (fd < 0) {
            continue;
        }
        SSL* ssl = SSL_new(ctx);
        SSL_set_fd(ssl, fd);
        if (SSL_connect(ssl) == 1) {
            done++;
        }
        held.push_back(ssl);
        /* The receiver past their TLS handshake, one at a time: the oldest first. */
        usleep(20000);
    }
    usleep(static_cast<useconds_t>(hold * 1e6));
    _exit(done);
}

/*
 * A sender that sends 600 tuples, one every 5 ms, while `holders` clients of the installation (the
 * sender's files) hold connections past TLS, in their connection handshake: the sender gets in,
 * the holders beyond the caps are closed for newer ones (the oldest first).
 */
Result heldPastTls(const End& rx, const End& tx, int holders, int& done)
{
    uint16_t port = g_port++;
    int fds[2];
    FASSERT(pipe(fds) == 0);
    std::string senderLabel = "2.3@" + std::to_string(tx.job);
    const uint64_t count = 600;
    pid_t r = startReceiver(rx, port, senderLabel, fds[1], 30, count);
    close(fds[1]);
    usleep(300000);
    pid_t h = startTlsHolders(port, tx.dir, holders, 3);
    usleep(100000);
    pid_t s = startSender(tx, port, rx.job, count, 64, 0.5, 30, 5000);
    Result result = readResult(fds[0]);
    int status = 0;
    waitpid(s, &status, 0);
    result.senderDone = WIFEXITED(status) && WEXITSTATUS(status) == 0;
    waitpid(h, &status, 0);
    done = WIFEXITED(status) ? WEXITSTATUS(status) : -1;
    waitpid(r, &status, 0);
    FASSERT(WIFEXITED(status) && WEXITSTATUS(status) == 0);
    close(fds[0]);
    return result;
}

/*
 * A receiver whose slots for connections in their handshake are full: 20 silent clients take
 * them first; a sender connects meanwhile (it gets in, the oldest silent client closed for it),
 * and so does a client that makes its handshakes slowly, within the deadline; once the silent
 * clients' deadlines passed, the same sender connects again to the same receiver.
 */
Result crowded(const End& rx, const End& tx, int& slowStatus, int& silentConnected)
{
    uint16_t port = g_port++;
    int fds[2];
    FASSERT(pipe(fds) == 0);
    std::string senderLabel = "2.3@" + std::to_string(tx.job);
    const uint64_t first = 1000;
    const uint64_t second = 500;
    pid_t r = startReceiver(rx, port, senderLabel, fds[1], 60, first + second);
    close(fds[1]);
    usleep(300000);
    std::thread wave([&]() { silentConnected = intrude(port, 20, 0, 5); });
    usleep(700000);
    pid_t s1 = startSender(tx, port, rx.job, first, 64, 0.2, 40, 2000);
    usleep(100000);
    pid_t slow = startSlowClient(port, tx.dir, handshakeBytes(port, rx.job, tx.job), 2,
                                 tx.dir.empty() ? 5000 : 500, 1.0);
    int status = 0;
    waitpid(s1, &status, 0);
    wave.join();
    pid_t s2 = startSender(tx, port, rx.job, second, 64, 0.5, 40, 1000);
    Result result = readResult(fds[0]);
    waitpid(s2, &status, 0);
    result.senderDone = WIFEXITED(status) && WEXITSTATUS(status) == 0;
    waitpid(slow, &status, 0);
    slowStatus = WIFEXITED(status) ? WEXITSTATUS(status) : 99;
    waitpid(r, &status, 0);
    FASSERT(WIFEXITED(status) && WEXITSTATUS(status) == 0);
    close(fds[0]);
    return result;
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

class TransportTlsTest : public DistilleryApplication
{
  public:
    virtual int run(const std::vector<std::string>& /*remains*/)
    {
        signal(SIGPIPE, SIG_IGN);
        char tmpl[] = "/tmp/transport-tls-test-XXXXXX";
        FASSERT(mkdtemp(tmpl) != nullptr);
        g_root = tmpl;
        FASSERT(mkdir((g_root + "/ns").c_str(), 0700) == 0);
        setenv("STREAMS_NS", ("FS:" + g_root + "/ns").c_str(), 1);
        setenv("STREAMS_DOMAIN_ID", "tls-test-domain", 1);
        setenv("STREAMS_INSTANCE_ID", INSTALLATION, 1);
        setenv("STREAMS_CONN_HANDSHAKE_TIMEOUT_USEC", "2000000", 1);
        /* Ports of a run of their own: those of a run before may be in TIME_WAIT still. */
        g_port = 3100 + static_cast<uint16_t>((getpid() ^ time(nullptr)) % 40000);
        int failures = 0;

        /* The CA of the installation, another CA, and certificates. */
        Pki ca = makeCert(nullptr, "test data-plane CA", true, "");
        Pki other = makeCert(nullptr, "another CA", true, "");
        Pki job5 = makeCert(&ca, "job5", false, jobUri(5));
        Pki job5b = makeCert(&ca, "job5", false, jobUri(5));
        Pki job7 = makeCert(&ca, "job7", false, jobUri(7));
        Pki job5other = makeCert(&other, "job5", false, jobUri(5));
        Pki job5expired = makeCert(&ca, "job5", false, jobUri(5), -7200, -3600);
        Pki job5elsewhere = makeCert(&ca, "job5", false, jobUri(5, "another-namespace"));
        Pki job5nouri = makeCert(&ca, "job5", false, "");
        Pki job5earlier = makeCert(&ca, "job5", false,
                                   jobUri(5, INSTALLATION, "0b6c6d3e-0000-4000-8000-0000000000ff"));

        End rx{ writeFiles("rx", job5, { &ca }) };
        End tx{ writeFiles("tx", job5b, { &ca }) };
        End plain;
        End txOtherCa{ writeFiles("tx-other-ca", job5other, { &other }) };
        End txTrustsBoth{ writeFiles("tx-trusts-both", job5other, { &ca, &other }) };
        End rxTrustsOther{ writeFiles("rx-trusts-other", job5, { &other }) };
        End rxOtherCa{ writeFiles("rx-other-ca", job5other, { &ca }) };
        End txExpired{ writeFiles("tx-expired", job5expired, { &ca }) };
        End rxExpired{ writeFiles("rx-expired", job5expired, { &ca }) };
        End txElsewhere{ writeFiles("tx-elsewhere", job5elsewhere, { &ca }) };
        End txNoUri{ writeFiles("tx-no-uri", job5nouri, { &ca }) };
        End tx7{ writeFiles("tx-job7", job7, { &ca }), 7 };
        End rx7{ writeFiles("rx-job7", job7, { &ca }), 5 };
        End txEarlier{ writeFiles("tx-earlier", job5earlier, { &ca }) };

        /* The URIs. */
        uint64_t id = 0;
        CHECK("an identity URI names its job",
              TlsContext::parseJobUri(jobUri(42), INSTALLATION, id) && id == 42);
        CHECK("a URI of another installation is refused",
              !TlsContext::parseJobUri(jobUri(42, "other"), INSTALLATION, id));
        CHECK("a URI of a prefix of the installation is refused",
              !TlsContext::parseJobUri(jobUri(42, "tls-test-x"), INSTALLATION, id));
        CHECK("a URI without digits is refused",
              !TlsContext::parseJobUri("urn:osstreams:tls-test:job:x1", INSTALLATION, id));
        CHECK("a URI with a job ID too long is refused",
              !TlsContext::parseJobUri("urn:osstreams:tls-test:job:123456789012345678901",
                                       INSTALLATION, id));

        Result r;
        /* Tuples flow over TLS: plain first, for reference. */
        r = exchange(plain, plain, 2000, 64, 6);
        CHECK("plain: 2000 small tuples", r.count == 2000 && r.bad == 0);
        r = exchange(rx, tx, 2000, 64, 6);
        CHECK("TLS: 2000 small tuples, none stuck in a TLS buffer", r.count == 2000 && r.bad == 0);
        r = exchange(rx, tx, 200, 100000, 8);
        CHECK("TLS: 200 tuples of 100 kB, intact", r.count == 200 && r.bad == 0);
        r = exchange(rx, tx, 20, 3000000, 8);
        CHECK("TLS: 20 tuples of 3 MB, intact", r.count == 20 && r.bad == 0);
        r = exchange(rx, txTrustsBoth, 100, 64, 6);
        CHECK("TLS: no tuple from a sender of another CA, even trusting ours", r.count == 0);

        /* Plain and TLS do not mix: nothing passes. */
        r = exchange(rx, plain, 100, 64, 3);
        CHECK("a TLS receiver gets nothing from a plain sender", r.count == 0 && r.bad == 0);
        r = exchange(plain, tx, 100, 64, 3);
        CHECK("a plain receiver gets nothing from a TLS sender", r.count == 0 && r.bad == 0);
        CHECK("the TLS sender does not connect to a plain receiver", !r.senderDone);

        /*
         * Trust. A sender that refuses the receiver never connects; a receiver that refuses the
         * sender does so after the sender's side of the TLS 1.3 handshake is done (the sender
         * learns it at its next writes, as when a plain receiver refuses a connection
         * handshake): it gets no tuple.
         */
        r = exchange(rx, txOtherCa, 100, 64, 3);
        CHECK("a sender that trusts another CA does not connect", r.count == 0 && !r.senderDone);
        r = exchange(rxOtherCa, tx, 100, 64, 3);
        CHECK("a receiver of another CA is refused by the sender", r.count == 0 && !r.senderDone);
        r = exchange(rxTrustsOther, tx, 100, 64, 3);
        CHECK("a receiver that trusts another CA refuses the sender", r.count == 0);
        r = exchange(rx, txExpired, 100, 64, 3);
        CHECK("a sender with an expired certificate is refused", r.count == 0);
        r = exchange(rxExpired, tx, 100, 64, 3);
        CHECK("a receiver with an expired certificate is refused", r.count == 0 && !r.senderDone);
        r = exchange(rx, txElsewhere, 100, 64, 3);
        CHECK("a sender of another installation is refused", r.count == 0);
        r = exchange(rx, txNoUri, 100, 64, 3);
        CHECK("a sender whose certificate names no job is refused", r.count == 0);

        /* Jobs. */
        r = exchange(rx, tx7, 100, 64, 3);
        CHECK("a PE of another job is refused on a port that imports nothing", r.count == 0);
        End rxImports = rx;
        rxImports.imports = true;
        r = exchange(rxImports, tx7, 100, 64, 6);
        CHECK("a PE of another job is accepted on a port that imports streams", r.count == 100);
        End tx7as5 = tx7;
        tx7as5.job = 5;
        r = exchange(rxImports, tx7as5, 100, 64, 3);
        CHECK("a sender that says it is of another job than its certificate is refused",
              r.count == 0);
        r = exchange(rx7, tx, 100, 64, 3);
        CHECK("a receiver of another job than the port the sender dials is refused",
              r.count == 0 && !r.senderDone);
        r = exchange(rx, txEarlier, 100, 64, 3);
        CHECK("a PE with a certificate of an earlier job of the same ID (another UID) is refused",
              r.count == 0);

        /*
         * Clients that reach the data port and send nothing, or a byte now and then: the tuples of
         * the connection there is never wait for them (the acceptor makes the handshakes, each
         * within its time). 4000 tuples, one every 2 ms (8 s, longer under the sanitizers); 24
         * silent clients and then 4 that trickle, for 8 s, all of one address: 8 at a time (the
         * address's share), each newer one closing the oldest; those left expire at their
         * deadline, the trickling ones too.
         */
        for (int secure = 0; secure < 2; secure++) {
            r = secure ? exchange(rx, tx, 4000, 64, 60, 0, 0.5, 2000, 24, 4)
                       : exchange(plain, plain, 4000, 64, 60, 0, 0.5, 2000, 24, 4);
            CHECK(std::string(secure ? "TLS" : "plain") + ": silent clients delay no tuple (" +
                    std::to_string(r.count) + " tuples, longest gap " +
                    std::to_string(r.maxGapUs / 1000) + " ms, " + std::to_string(r.intruders) +
                    " clients; " + describe(r.stats) + ")",
                  r.count == 4000 && r.bad == 0 && r.maxGapUs < 1500000 && r.intruders == 28 &&
                    r.stats.accepted >= 29 && r.stats.handedOver == 1 && r.stats.evicted >= 20 &&
                    r.stats.expired >= 8 && r.stats.peakPending == 8);
        }

        /*
         * The slots full: a sender gets in anyway (the oldest client in its handshake is closed
         * for it), a client that makes its handshakes slowly but in time is kept, and the same
         * sender connects again to the same receiver once the silent clients expired. Eight
         * slots in all (one address: 64 of its own), then four of the address (64 in all). The
         * sender dials the host's name, which may be another address than the clients': then it
         * takes a slot of its own address, one more at once.
         */
        struct Crowd
        {
            const char* what;
            bool secure;
            const char* total;
            const char* perAddress;
            uint64_t peak;
        };
        for (const Crowd& c : { Crowd{ "plain, 8 slots", false, "8", "64", 8 },
                                Crowd{ "TLS, 8 slots", true, "8", "64", 8 },
                                Crowd{ "plain, 4 slots of an address", false, "64", "4", 4 } }) {
            setenv("STREAMS_TCP_ACCEPT_MAX_PENDING", c.total, 1);
            setenv("STREAMS_TCP_ACCEPT_MAX_PENDING_PER_ADDRESS", c.perAddress, 1);
            int slow = -1;
            int silent = 0;
            r = c.secure ? crowded(rx, tx, slow, silent) : crowded(plain, plain, slow, silent);
            unsetenv("STREAMS_TCP_ACCEPT_MAX_PENDING");
            unsetenv("STREAMS_TCP_ACCEPT_MAX_PENDING_PER_ADDRESS");
            uint64_t evicted = 20 - c.peak + 1;
            uint64_t expired = c.peak - 1;
            CHECK(std::string(c.what) + ": a sender gets in, a slow client in time is kept, the " +
                    "sender again after the silent clients (" + std::to_string(r.count) +
                    " tuples, slow client " + std::to_string(slow) + ", " + std::to_string(silent) +
                    " silent clients; " + describe(r.stats) + ")",
                  r.count == 1500 && r.bad == 0 && slow == 0 && silent == 20 &&
                    r.stats.handedOver == 3 && r.stats.evicted >= evicted &&
                    r.stats.expired >= expired && r.stats.peakPending >= c.peak &&
                    r.stats.peakPending <= c.peak + 1);
        }

        /*
         * Revocation. The CRLs of an end: its CA's (empty, or listing certificates). A peer that
         * its CA's CRL lists is refused, both ways; with an empty CRL the tuples flow.
         */
        std::string crlDir = g_root + "/crl";
        FASSERT(mkdir(crlDir.c_str(), 0700) == 0);
        auto crlFile = [&](const std::string& name) { return crlDir + "/" + name + ".crl"; };
        writeCrl(crlFile("empty"), ca, {});
        writeCrl(crlFile("tx-revoked"), ca, { &job5b });
        writeCrl(crlFile("rx-revoked"), ca, { &job5 });
        End rxCrl = rx;
        rxCrl.crl = crlFile("empty");
        End txCrl = tx;
        txCrl.crl = crlFile("empty");
        r = exchange(rxCrl, txCrl, 2000, 64, 6);
        CHECK("TLS with CRLs: 2000 small tuples", r.count == 2000 && r.bad == 0);
        End rxRevokesTx = rx;
        rxRevokesTx.crl = crlFile("tx-revoked");
        r = exchange(rxRevokesTx, txCrl, 100, 64, 3);
        CHECK("a sender whose certificate the receiver's CRL lists is refused (" +
                describe(r.stats) + ")",
              r.count == 0 && r.stats.refused >= 1);
        End txRevokesRx = tx;
        txRevokesRx.crl = crlFile("rx-revoked");
        r = exchange(rxCrl, txRevokesRx, 100, 64, 3);
        CHECK("a receiver whose certificate the sender's CRL lists is refused (" +
                describe(r.stats) + ")",
              r.count == 0 && !r.senderDone && r.stats.refused >= 1);

        /* No CRL, a CRL that cannot be used: no context (fail closed). */
        auto refusedWith = [&](const std::string& crl, bool pe) {
            TlsContext::reset();
            try {
                if (pe) {
                    TlsContext::configure(rx.dir, INSTALLATION, 5, crl);
                } else {
                    TlsContext::configure(rx.dir, INSTALLATION, crl);
                }
            } catch (SecureLocationErrorException const& e) {
                return true;
            }
            return false;
        };
        CHECK("a PE without CRLs is refused", refusedWith("", true));
        CHECK("a missing CRL file is refused", refusedWith(crlDir + "/none.crl", true));
        writeCrl(crlFile("expired"), ca, {}, -7200, -3600);
        CHECK("an expired CRL is refused", refusedWith(crlFile("expired"), false));
        writeCrl(crlFile("of-another-ca"), other, {});
        CHECK("a CRL of no CA of ca.crt alone is refused",
              refusedWith(crlFile("of-another-ca"), false));
        writeCrl(crlFile("forged"), ca, {}, -300, 3600, 1, &other);
        CHECK("a CRL not signed by its CA is refused", refusedWith(crlFile("forged"), false));
        {
            /* No nextUpdate: a CRL that would never expire. */
            X509_CRL* crl = X509_CRL_new();
            X509_CRL_set_version(crl, 1);
            X509_CRL_set_issuer_name(crl, X509_get_subject_name(ca.cert));
            ASN1_TIME* t = X509_gmtime_adj(nullptr, -300);
            X509_CRL_set1_lastUpdate(crl, t);
            ASN1_TIME_free(t);
            FASSERT(X509_CRL_sign(crl, ca.key, EVP_sha256()) > 0);
            FILE* f = fopen(crlFile("forever").c_str(), "w");
            PEM_write_X509_CRL(f, crl);
            fclose(f);
            X509_CRL_free(crl);
        }
        CHECK("a CRL without nextUpdate is refused", refusedWith(crlFile("forever"), false));
        TlsContext::reset();
        CHECK("a PE with its CRLs is accepted", !refusedWith(crlFile("empty"), true));
        TlsContext::reset();

        /*
         * A CRL that expires while the receiver runs (6 s after it is written; the receiver
         * starts with it at once): the connections made then (8 s) are refused.
         */
        writeCrl(crlFile("short"), ca, {}, -300, 6);
        End rxShort = rx;
        rxShort.crl = crlFile("short");
        r = exchange(rxShort, tx, 100, 64, 14, 0, 0.5, 0, 0, 0, 8);
        CHECK("a receiver whose CRL expired refuses new connections (" + describe(r.stats) + ")",
              r.count == 0 && r.stats.refused >= 1);

        /*
         * A connection open when a new CRL lists its peer: the receiver (its acceptor reads its
         * files again, at most every RELOAD_SECONDS) closes it, and the sender, which connects
         * again, is refused. 8000 tuples, one every 2 ms (16 s or more): the CRL changes after 2 s.
         */
        std::string rxLive = crlDir + "/rx-live.crl";
        writeCrl(rxLive, ca, {}, -300, 3600, 1);
        End rxLiveEnd = rx;
        rxLiveEnd.crl = rxLive;
        auto start = std::chrono::steady_clock::now();
        r = exchange(rxLiveEnd, tx, 8000, 64, 20, 0, 0.5, 2000, 0, 0, 0, [&](uint16_t) {
            usleep(2000000);
            writeCrl(rxLive, ca, { &job5b }, -300, 3600, 2);
        });
        double took =
          std::chrono::duration<double>(std::chrono::steady_clock::now() - start).count();
        CHECK("the receiver closes an open connection whose sender a new CRL lists, and refuses it "
              "then (" +
                std::to_string(r.count) + " tuples; " + describe(r.stats) + ")",
              r.count > 0 && r.count < 8000 && r.bad == 0 && r.stats.untrusted == 1 &&
                r.stats.refused >= 1 && took < 40);
        /*
         * The same from the sender's end: its heartbeat thread reads its files again, closes the
         * connection whose receiver a new CRL lists, and does not connect again; the receiver
         * closed nothing.
         */
        std::string txLive = crlDir + "/tx-live.crl";
        writeCrl(txLive, ca, {}, -300, 3600, 1);
        End txLiveEnd = tx;
        txLiveEnd.crl = txLive;
        txLiveEnd.heartbeat = true;
        bool senderClosed = false;
        r = exchange(
          rxCrl, txLiveEnd, 8000, 64, 20, 0, 0.5, 2000, 0, 0, 0,
          [&](uint16_t) {
              usleep(2000000);
              writeCrl(txLive, ca, { &job5 }, -300, 3600, 2);
          },
          &senderClosed);
        CHECK("the sender closes an open connection whose receiver a new CRL lists, and does not "
              "connect again (" +
                std::to_string(r.count) + " tuples, the sender " +
                (senderClosed ? "closed it" : "closed none") + ", the receiver saw " +
                std::to_string(r.disconnects) + " end; " + describe(r.stats) + ")",
              senderClosed && r.count > 0 && r.count < 8000 && r.bad == 0 && r.disconnects >= 1 &&
                r.stats.untrusted == 0 && r.stats.handedOver == 1 && !r.senderDone);

        /*
         * A receiver that waits for its senders (wait(), before run()) when the TLS files
         * change: it checks those connected so far, and keeps waiting. A CRL that revokes no one
         * (1.5 s in; the acceptor sees it within RELOAD_SECONDS), then the sender (14 s in): the
         * tuples flow. A CRL that revokes the sender, connected already, while the receiver
         * waits for another one: the connection is closed, and the sender refused.
         */
        /* The parent forks the ends: it starts no thread (ThreadSanitizer). */
        auto laterCrl = [&](const std::string& file, const std::vector<const Pki*>& revoked) {
            return [file, revoked, &ca]() {
                usleep(1500000);
                writeCrl(file, ca, revoked, -300, 3600, 2);
            };
        };
        std::string waitLive = crlDir + "/wait-live.crl";
        writeCrl(waitLive, ca, {}, -300, 3600, 1);
        End rxWaits = rx;
        rxWaits.crl = waitLive;
        rxWaits.waits = true;
        r = exchange(rxWaits, tx, 100, 64, 30, 0, 0.5, 0, 0, 0, 14, nullptr, nullptr,
                     laterCrl(waitLive, {}));
        CHECK("a receiver waiting for its senders checks them when the TLS files change, and "
              "keeps waiting (" +
                std::to_string(r.count) + " tuples, wait " + std::to_string(r.waitState) + "; " +
                describe(r.stats) + ")",
              r.count == 100 && r.bad == 0 && r.waitState == WAITED && r.stats.rechecks >= 1 &&
                r.stats.untrusted == 0);
        std::string waitRevoked = crlDir + "/wait-revoked.crl";
        writeCrl(waitRevoked, ca, {}, -300, 3600, 1);
        End rxWaitsForTwo = rxWaits;
        rxWaitsForTwo.crl = waitRevoked;
        rxWaitsForTwo.alsoWaitFor = "2.4@5";
        /*
         * The other required sender (port 4, a certificate the CRL does not list) comes 13.5 s
         * in, after the first was closed: the receiver still waits for the first one's place.
         */
        pid_t second = -1;
        auto waitedFrom = std::chrono::steady_clock::now();
        r = exchange(
          rxWaitsForTwo, tx, 100, 64, 18, 0, 0.5, 150000, 0, 0, 0,
          [&](uint16_t port) {
              std::this_thread::sleep_until(waitedFrom + std::chrono::milliseconds(13500));
              End other = rx;
              other.crl = crlFile("empty");
              second = startSender(other, port, 5, 100, 64, 10, 14, 50000, -1, 4);
          },
          nullptr, laterCrl(waitRevoked, { &job5b }));
        if (second > 0) {
            kill(second, SIGKILL);
            waitpid(second, nullptr, 0);
        }
        CHECK("a receiver waiting for its senders closes a connected one that a new CRL lists, "
              "refuses it then, and still waits for its place when the other one comes (" +
                std::to_string(r.count) + " tuples, wait " + std::to_string(r.waitState) + "; " +
                describe(r.stats) + ")",
              r.count == 0 && r.waitState == WAITING && r.stats.rechecks >= 1 &&
                r.stats.untrusted == 1 && r.stats.refused >= 1 && r.stats.handedOver >= 2);

        /*
         * A sender's connection whose TLS handshake completes after the files changed (made with
         * the context of before: a non-blocking connect that took long): its receiver is checked
         * with the new files. Two receivers that answer 11 s after the files were read, the CRL
         * changed meanwhile: it lists the first one's certificate, not the second one's.
         */
        {
            TlsContext::reset();
            std::string late = crlDir + "/late.crl";
            writeCrl(late, ca, {}, -300, 3600, 1);
            TlsContext::configure(tx.dir, INSTALLATION, late);
            auto read = std::chrono::steady_clock::now();
            writeCrl(late, ca, { &job5 }, -300, 3600, 2);
            /* Joined before the next fork (ThreadSanitizer). */
            std::vector<std::thread> servers;
            auto serve = [&](const End& end, double at, int& fd) {
                fd = socket(AF_INET, SOCK_STREAM, 0);
                FASSERT(fd >= 0);
                struct sockaddr_in a;
                memset(&a, 0, sizeof(a));
                a.sin_family = AF_INET;
                a.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
                FASSERT(bind(fd, reinterpret_cast<struct sockaddr*>(&a), sizeof(a)) == 0);
                FASSERT(listen(fd, 1) == 0);
                socklen_t len = sizeof(a);
                FASSERT(getsockname(fd, reinterpret_cast<struct sockaddr*>(&a), &len) == 0);
                uint16_t port = ntohs(a.sin_port);
                servers.emplace_back([end, at, fd, read]() {
                    struct pollfd p = { fd, POLLIN, 0 };
                    if (poll(&p, 1, 30000) != 1) {
                        return;
                    }
                    int c = accept(fd, nullptr, nullptr);
                    if (c < 0) {
                        return;
                    }
                    std::this_thread::sleep_until(
                      read + std::chrono::milliseconds(static_cast<long>(at * 1000)));
                    SSL_CTX* ctx = SSL_CTX_new(TLS_server_method());
                    SSL_CTX_set_min_proto_version(ctx, TLS1_3_VERSION);
                    SSL_CTX_use_certificate_file(ctx, (end.dir + "/tls.crt").c_str(),
                                                 SSL_FILETYPE_PEM);
                    SSL_CTX_use_PrivateKey_file(ctx, (end.dir + "/tls.key").c_str(),
                                                SSL_FILETYPE_PEM);
                    SSL* ssl = SSL_new(ctx);
                    SSL_set_fd(ssl, c);
                    if (SSL_accept(ssl) == 1) {
                        char b;
                        while (SSL_read(ssl, &b, 1) > 0) {
                        }
                    }
                    SSL_free(ssl);
                    SSL_CTX_free(ctx);
                    ERR_clear_error();
                    ::close(c);
                });
                return port;
            };
            int fdRevoked = -1;
            int fdKept = -1;
            uint16_t revokedPort = serve(rx, 11.5, fdRevoked);
            uint16_t keptPort = serve(rx7, 11, fdKept);
            /* Both sockets made with the files read first (RELOAD_SECONDS not passed yet). */
            std::this_thread::sleep_until(read + std::chrono::seconds(9));
            std::unique_ptr<SecureInetSocket> kept(new SecureInetSocket(false));
            std::unique_ptr<SecureInetSocket> revoked(new SecureInetSocket(false));
            uint64_t firstGeneration = TlsContext::generation();
            auto connect = [](SecureInetSocket& sock, uint16_t port, uint64_t job,
                              std::string& why) {
                sock.expectPeerJob(job);
                for (int i = 0; i < 200; i++) {
                    try {
                        sock.connect("127.0.0.1", port);
                        return true;
                    } catch (SecureHandshakeWantReadException const& e) {
                        usleep(50000);
                    } catch (DistilleryException const& e) {
                        why = e.getExplanation();
                        return false;
                    }
                }
                why = "no end";
                return false;
            };
            std::string keptWhy;
            std::string revokedWhy;
            bool keptOk = connect(*kept, keptPort, 7, keptWhy);
            bool revokedOk = connect(*revoked, revokedPort, 5, revokedWhy);
            CHECK("a connection whose TLS handshake completes after the files changed checks its "
                  "receiver with the new files: refused if a new CRL lists it, kept otherwise (" +
                    (revokedOk ? std::string("connected") : revokedWhy) + "; " +
                    (keptOk ? std::string("connected") : keptWhy) + ")",
                  !revokedOk && revokedWhy.find("no longer verifies") != std::string::npos &&
                    keptOk && TlsContext::generation() > firstGeneration);
            kept.reset();
            revoked.reset();
            for (auto& t : servers) {
                t.join();
            }
            ::close(fdRevoked);
            ::close(fdKept);
            TlsContext::reset();
        }
        /*
         * The CRL of each CA of ca.crt stays until a newer one comes, whatever the file has
         * meanwhile: two CAs (a rotation), the file read again every RELOAD_SECONDS. The CA's
         * CRL #5 lists a certificate; then a file without a CRL of that CA, one with a CRL of it
         * not signed by it, one with its older CRL #4 (a rollback): the certificate stays
         * refused, and each of these files gives a new context all the same (the CRLs keep
         * nothing else back). CRL numbers beyond 64 bits are compared in full: #2^64+1, which
         * lists nothing, frees it; then #2^63 (lower), which lists it, is not read.
         */
        TlsContext::reset();
        {
            End both{ writeFiles("rx-both", job5, { &ca, &other }) };
            std::string floors = crlDir + "/floors.crl";
            std::string ofCa = crlDir + "/floors-ca.crl";
            std::string ofOther = crlDir + "/floors-other.crl";
            std::string forged = crlDir + "/floors-forged.crl";
            writeCrl(ofCa, ca, { &job5b }, -300, 3600, 5);
            writeCrl(ofOther, other, {}, -300, 3600, 1);
            concatenate(floors, { ofCa, ofOther });
            TlsContext::configure(both.dir, INSTALLATION, floors);
            std::string why;
            auto revokedNow = [&]() {
                why.clear();
                return !TlsContext::stillTrusted(job5b.cert, false, why) &&
                       why.find("revoked") != std::string::npos;
            };
            bool newContexts = true;
            auto readAgain = [&](const std::vector<std::string>& files) {
                uint64_t before = TlsContext::generation();
                concatenate(floors, files);
                sleep(TlsContext::RELOAD_SECONDS);
                newContexts = TlsContext::refresh() > before && newContexts;
            };
            bool revokedFirst = revokedNow();
            writeCrl(ofOther, other, {}, -300, 3600, 2);
            readAgain({ ofOther });
            bool keptWithout = revokedNow();
            writeCrl(forged, ca, {}, -300, 3600, 9, &other);
            readAgain({ forged, ofOther });
            bool keptForged = revokedNow();
            writeCrl(ofCa, ca, {}, -300, 3600, 4);
            readAgain({ ofCa, ofOther });
            bool keptOlder = revokedNow();
            writeCrl(ofCa, ca, {}, -300, 3600, 0, nullptr, "18446744073709551617");
            readAgain({ ofCa, ofOther });
            bool freedWide = !revokedNow();
            writeCrl(ofCa, ca, { &job5b }, -300, 3600, 0, nullptr, "9223372036854775808");
            readAgain({ ofCa, ofOther });
            bool keptWide = !revokedNow();
            CHECK("the CRL of a CA stays until a newer one comes: without one, with a forged one, "
                  "with an older one, the certificate it lists stays refused; numbers beyond 64 "
                  "bits compared in full; each file gives a new context (" +
                    std::to_string(revokedFirst) + std::to_string(keptWithout) +
                    std::to_string(keptForged) + std::to_string(keptOlder) +
                    std::to_string(freedWide) + std::to_string(keptWide) +
                    std::to_string(newContexts) + ")",
                  revokedFirst && keptWithout && keptForged && keptOlder && freedWide && keptWide &&
                    newContexts);
        }
        TlsContext::reset();

        /*
         * Connections past TLS, in their connection handshake: capped by address (4 here: the
         * clients share one) and by job (3, with 64 an address), the oldest closed for a newer
         * one; a sender of the same job gets in all the same. The sender dials the host's name,
         * which may be another address than the clients': then it takes a place of its own
         * address, one more at once.
         */
        int held = 0;
        /* A deadline long enough that the holders are closed for newer ones, not at it. */
        setenv("STREAMS_CONN_HANDSHAKE_TIMEOUT_USEC", "10000000", 1);
        setenv("STREAMS_DATA_TLS_ACCEPT_MAX_PENDING_PER_ADDRESS", "4", 1);
        r = heldPastTls(rx, tx, 12, held);
        CHECK("past TLS, 4 of an address at once: the sender gets in, the oldest closed (" +
                std::to_string(held) + " clients; " + describe(r.stats) + ")",
              r.count == 600 && r.bad == 0 && held == 12 && r.stats.evictedPastTls >= 8 &&
                r.stats.peakPastTls >= 4 && r.stats.peakPastTls <= 5 && r.stats.handedOver == 1);
        setenv("STREAMS_DATA_TLS_ACCEPT_MAX_PENDING_PER_ADDRESS", "64", 1);
        setenv("STREAMS_DATA_TLS_ACCEPT_MAX_PENDING_PER_JOB", "3", 1);
        r = heldPastTls(rx, tx, 12, held);
        CHECK("past TLS, 3 of a job at once: the sender gets in, the oldest closed (" +
                std::to_string(held) + " clients; " + describe(r.stats) + ")",
              r.count == 600 && r.bad == 0 && held == 12 && r.stats.evictedPastTls >= 9 &&
                r.stats.peakPastTls == 3 && r.stats.handedOver == 1);
        unsetenv("STREAMS_DATA_TLS_ACCEPT_MAX_PENDING_PER_ADDRESS");
        unsetenv("STREAMS_DATA_TLS_ACCEPT_MAX_PENDING_PER_JOB");
        setenv("STREAMS_CONN_HANDSHAKE_TIMEOUT_USEC", "2000000", 1);

        /* A PE's files must be of its job. */
        bool refused = false;
        try {
            TlsContext::configure(rx.dir, INSTALLATION, 7, crlFile("empty"));
        } catch (SecureLocationErrorException const& e) {
            refused = true;
        }
        CHECK("a PE of job 7 does not take the certificate of job 5", refused);
        TlsContext::reset();
        bool taken = true;
        try {
            TlsContext::configure(rx.dir, INSTALLATION, 5, crlFile("empty"));
        } catch (SecureLocationErrorException const& e) {
            taken = false;
        }
        CHECK("a PE of job 5 takes the certificate of job 5", taken);

        TlsContext::reset();
        std::string cleanup = "rm -rf '" + g_root + "'";
        if (system(cleanup.c_str()) != 0) {
            std::cerr << "cannot remove " << g_root << std::endl;
        }
        std::cout << (failures == 0 ? "PASSED" : "FAILED") << std::endl;
        return failures == 0 ? 0 : 1;
    }
};

}

MAIN_APP(SPL::TransportTlsTest)
