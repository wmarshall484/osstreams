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
 *   unless the port imports streams; a receiver must be of the job of the port the sender dials.
 */

#include "../Utility/UtlTestCommon.h"

#include <NAM/NAM_NameService.h>
#include <TRANS/DataSender.h>
#include <TRANS/TCPInstance.h>
#include <TRANS/TCPReceiver.h>
#include <UTILS/DistilleryApplication.h>
#include <UTILS/HostInfo.h>
#include <UTILS/TlsContext.h>

#include <openssl/evp.h>
#include <openssl/pem.h>
#include <openssl/x509v3.h>

#include <arpa/inet.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <signal.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

#include <atomic>
#include <chrono>
#include <cstring>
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
 * The CAs that an end trusts, written again while it runs (atomically: a new file renamed), as
 * the kubelet gives a PE the ca.crt of a rotation.
 */
void writeCas(const std::string& dir, const std::vector<const Pki*>& cas)
{
    std::string tmp = dir + "/ca.crt.new";
    FILE* f = fopen(tmp.c_str(), "w");
    FASSERT(f != nullptr);
    for (const Pki* ca : cas) {
        PEM_write_X509(f, ca->cert);
    }
    fclose(f);
    FASSERT(rename(tmp.c_str(), (dir + "/ca.crt").c_str()) == 0);
}

/*
 * The two ends.
 */
struct End
{
    std::string dir;      // the TLS files, or empty for plain
    uint64_t job = 5;     // the job the sender says it is of (handshake), the receiver's port's
    bool imports = false; // the receiver's port imports streams
};

std::string portLabel(uint16_t port, uint64_t job)
{
    return "1." + std::to_string(port) + "@" + std::to_string(job);
}

void configure(const End& end)
{
    if (!end.dir.empty()) {
        TCPInstance::instance()->setSecurityDirectory(end.dir);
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
    std::chrono::steady_clock::time_point last;

    void onConnected(const unsigned long long, PortLabel const&, const bool) {}
    void onDisconnected(const unsigned long long, PortLabel const&, const bool) {}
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
        pd.otherJobs = end.imports;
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
               (expect == 0 || counter.count < expect)) {
            usleep(20000);
        }
        uint64_t result[4] = { counter.count, counter.bytes, counter.bad, counter.maxGapUs };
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
 * `size` bytes, then stays `linger` seconds before it closes. Killed if it cannot connect.
 */
pid_t startSender(const End& end,
                  uint16_t port,
                  uint64_t dialJob,
                  uint64_t count,
                  uint32_t size,
                  double linger,
                  int timeout,
                  useconds_t pace = 0)
{
    pid_t pid = fork();
    FASSERT(pid >= 0);
    if (pid != 0) {
        return pid;
    }
    alarm(timeout);
    try {
        /* No heartbeats: a tuple stuck in a TLS buffer would wait for none. */
        setenv("STREAMS_TCP_HEARTBEAT", "false", 1);
        configure(end);
        TCPInstance::instance()->setId(TCPInstance::makeId(end.job, 2, 0));
        std::vector<DataSender::PortDescription> pds;
        pds.push_back(DataSender::PortDescription(portLabel(port, dialJob)));
        std::unique_ptr<DataSender> sender(
          TCPInstance::instance()->newSender(3, pds, TCPInstance::Static));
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
};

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
    auto start = std::chrono::steady_clock::now();
    while (std::chrono::duration<double>(std::chrono::steady_clock::now() - start).count() <
           seconds) {
        for (int fd : slow) {
            /* A TLS record's first byte, or a header's: never a whole one. */
            send(fd, "\x16", 1, MSG_NOSIGNAL | MSG_DONTWAIT);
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
                int trickling = 0)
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
    usleep(300000); // the receiver listens and registers its label
    pid_t s =
      startSender(tx, port, dialJob, count, size, linger, static_cast<int>(seconds) + 2, pace);
    Result result;
    if (silent > 0 || trickling > 0) {
        usleep(1000000); // the sender connects, and sends
        result.intruders = intrude(port, silent, trickling, 8);
    }
    uint64_t counts[4] = { 0, 0, 0, 0 };
    FASSERT(read(fds[0], counts, sizeof(counts)) == sizeof(counts));
    result.count = counts[0];
    result.bytes = counts[1];
    result.bad = counts[2];
    result.maxGapUs = counts[3];
    int status = 0;
    kill(s, SIGKILL);
    waitpid(s, &status, 0);
    result.senderDone = WIFEXITED(status) && WEXITSTATUS(status) == 0;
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
         * within its time, a few at a time). 4000 tuples, one every 2 ms (8 s, longer under the
         * sanitizers); 24 silent clients and 4 that trickle, for 8 s.
         */
        r = exchange(plain, plain, 4000, 64, 60, 0, 0.5, 2000, 24, 4);
        CHECK("plain: silent clients delay no tuple (" + std::to_string(r.count) +
                " tuples, longest gap " + std::to_string(r.maxGapUs / 1000) + " ms, " +
                std::to_string(r.intruders) + " clients)",
              r.count == 4000 && r.bad == 0 && r.maxGapUs < 1500000 && r.intruders == 28);
        r = exchange(rx, tx, 4000, 64, 60, 0, 0.5, 2000, 24, 4);
        CHECK("TLS: silent clients delay no tuple (" + std::to_string(r.count) +
                " tuples, longest gap " + std::to_string(r.maxGapUs / 1000) + " ms, " +
                std::to_string(r.intruders) + " clients)",
              r.count == 4000 && r.bad == 0 && r.maxGapUs < 1500000 && r.intruders == 28);
        r = exchange(rx, tx, 100, 64, 6);
        CHECK("TLS: a sender connects once the silent clients are gone", r.count == 100);

        /* A PE's files must be of its job. */
        bool refused = false;
        try {
            TlsContext::configure(rx.dir, INSTALLATION, 7);
        } catch (SecureLocationErrorException const& e) {
            refused = true;
        }
        CHECK("a PE of job 7 does not take the certificate of job 5", refused);
        TlsContext::reset();
        bool taken = true;
        try {
            TlsContext::configure(rx.dir, INSTALLATION, 5);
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
