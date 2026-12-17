/*
 * SPDX-License-Identifier: Apache-2.0
 */

/*
 * transbench: the transport between PEs (TRANS: TCPSender -> TCPReceiver), as two PEs of a job
 * use it, over the loopback interface, plain or with the data plane's TLS. Standalone SPL
 * applications fuse into one PE and never use this transport; the tcp_hop benchmark uses the
 * TCPSink and TCPSource operators instead.
 *
 * Two processes: the receiver (a child) and the sender, each pinned to a CPU if asked.
 *
 *   transbench throughput SIZE COUNT [options]   COUNT messages of SIZE bytes, as fast as the
 *                                                sender can write them
 *   transbench latency SIZE COUNT RATE [options] messages paced at RATE per second; the time
 *                                                from write to delivery (CLOCK_MONOTONIC)
 *
 * Options (after the others): warmup=N (messages not measured, default COUNT / 10), tls (make a
 * CA, its CRL and a certificate in a temporary directory, removed at the end, and use TLS with
 * the CRL, as PEs do), rx-cpu=N, tx-cpu=N, port=N.
 *
 * Prints one line: transbench <mode> size=... tls=on|off msgs_per_s=... MB_per_s=...
 * cpu_ns_per_msg=... (throughput) or p50_us=... p99_us=... p999_us=... max_us=... (latency).
 */

#include <NAM/NAM_NameService.h>
#include <TRANS/DataSender.h>
#include <TRANS/TCPInstance.h>
#include <TRANS/TCPReceiver.h>
#include <UTILS/DistilleryApplication.h>

#include <openssl/evp.h>
#include <openssl/pem.h>
#include <openssl/x509v3.h>

#include <fcntl.h>
#include <sched.h>
#include <signal.h>
#include <sys/resource.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <iostream>
#include <memory>
#include <string>
#include <thread>
#include <vector>

using namespace std;
using namespace Distillery;

namespace {

const uint64_t JOB = 5;

int64_t nowNanos()
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000000000 + ts.tv_nsec;
}

int64_t cpuNanos()
{
    struct rusage ru;
    getrusage(RUSAGE_SELF, &ru);
    return (static_cast<int64_t>(ru.ru_utime.tv_sec) + ru.ru_stime.tv_sec) * 1000000000 +
           (static_cast<int64_t>(ru.ru_utime.tv_usec) + ru.ru_stime.tv_usec) * 1000;
}

void pin(int cpu)
{
    if (cpu < 0) {
        return;
    }
    cpu_set_t set;
    CPU_ZERO(&set);
    CPU_SET(cpu, &set);
    if (sched_setaffinity(0, sizeof(set), &set) != 0) {
        perror("sched_setaffinity");
    }
}

void die(const char* what)
{
    cerr << "transbench: " << what << endl;
    exit(1);
}

/*
 * Certificates, made here (TLS runs): a CA, and one certificate of the job for both ends.
 */
void addExt(X509* cert, X509* issuer, int nid, const char* value)
{
    X509V3_CTX ctx;
    X509V3_set_ctx_nodb(&ctx);
    X509V3_set_ctx(&ctx, issuer, cert, nullptr, nullptr, 0);
    X509_EXTENSION* ext = X509V3_EXT_conf_nid(nullptr, &ctx, nid, value);
    if (ext == nullptr) {
        die("cannot make an extension");
    }
    X509_add_ext(cert, ext, -1);
    X509_EXTENSION_free(ext);
}

X509* makeCert(EVP_PKEY* key, X509* issuer, EVP_PKEY* issuerKey, const char* cn, const string& uri)
{
    X509* x = X509_new();
    X509_set_version(x, 2);
    ASN1_INTEGER_set(X509_get_serialNumber(x), issuer == nullptr ? 1 : 2);
    X509_gmtime_adj(X509_getm_notBefore(x), -300);
    X509_gmtime_adj(X509_getm_notAfter(x), 86400);
    X509_set_pubkey(x, key);
    X509_NAME* name = X509_get_subject_name(x);
    X509_NAME_add_entry_by_txt(name, "CN", MBSTRING_ASC, reinterpret_cast<const unsigned char*>(cn),
                               -1, -1, 0);
    X509* signer = issuer != nullptr ? issuer : x;
    X509_set_issuer_name(x, X509_get_subject_name(signer));
    if (issuer == nullptr) {
        addExt(x, signer, NID_basic_constraints, "critical,CA:TRUE,pathlen:0");
        addExt(x, signer, NID_key_usage, "critical,keyCertSign,cRLSign");
    } else {
        addExt(x, signer, NID_basic_constraints, "critical,CA:FALSE");
        addExt(x, signer, NID_key_usage, "critical,digitalSignature");
        addExt(x, signer, NID_ext_key_usage, "serverAuth,clientAuth");
        addExt(x, signer, NID_subject_alt_name, ("URI:" + uri).c_str());
    }
    if (X509_sign(x, issuerKey != nullptr ? issuerKey : key, EVP_sha256()) <= 0) {
        die("cannot sign");
    }
    return x;
}

void writeTlsFiles(const string& dir, const string& installation)
{
    EVP_PKEY* caKey = EVP_EC_gen("P-256");
    EVP_PKEY* key = EVP_EC_gen("P-256");
    if (caKey == nullptr || key == nullptr) {
        die("cannot make a key");
    }
    X509* ca = makeCert(caKey, nullptr, nullptr, "transbench CA", "");
    X509* cert = makeCert(key, ca, caKey, "transbench job",
                          "urn:osstreams:" + installation + ":job:" + to_string(JOB));
    FILE* f = fopen((dir + "/tls.crt").c_str(), "w");
    PEM_write_X509(f, cert);
    fclose(f);
    int fd = open((dir + "/tls.key").c_str(), O_WRONLY | O_CREAT | O_EXCL, 0600);
    if (fd < 0) {
        die("cannot write the key");
    }
    f = fdopen(fd, "w");
    PEM_write_PrivateKey(f, key, nullptr, nullptr, 0, nullptr, nullptr);
    fclose(f);
    f = fopen((dir + "/ca.crt").c_str(), "w");
    PEM_write_X509(f, ca);
    fclose(f);
    /* The CA's CRL, valid a day, empty: the ends check each other against it, as PEs do. */
    X509_CRL* crl = X509_CRL_new();
    if (crl == nullptr || X509_CRL_set_version(crl, 1) != 1 ||
        X509_CRL_set_issuer_name(crl, X509_get_subject_name(ca)) != 1) {
        die("cannot make a CRL");
    }
    ASN1_TIME* t = X509_gmtime_adj(nullptr, -300);
    X509_CRL_set1_lastUpdate(crl, t);
    X509_gmtime_adj(t, 86400);
    X509_CRL_set1_nextUpdate(crl, t);
    ASN1_TIME_free(t);
    if (X509_CRL_sign(crl, caKey, EVP_sha256()) <= 0) {
        die("cannot sign the CRL");
    }
    f = fopen((dir + "/ca.crl").c_str(), "w");
    PEM_write_X509_CRL(f, crl);
    fclose(f);
    X509_CRL_free(crl);
    X509_free(cert);
    X509_free(ca);
    EVP_PKEY_free(key);
    EVP_PKEY_free(caKey);
}

struct Options
{
    string mode;
    uint32_t size = 64;
    uint64_t count = 0;
    uint64_t rate = 0;
    uint64_t warmup = 0;
    bool tls = false;
    string tlsDir;
    int rxCpu = -1;
    int txCpu = -1;
    uint16_t port = 0;
};

/* What the receiver sends back. */
struct Report
{
    uint64_t received;
    int64_t elapsedNanos;
    int64_t cpuNanos;
    int64_t p50;
    int64_t p99;
    int64_t p999;
    int64_t max;
};

class Receiver : public DataReceiver::Callback
{
  public:
    explicit Receiver(const Options& o)
      : opts(o)
    {
        if (opts.mode == "latency") {
            latencies.reserve(opts.count);
        }
    }

    void onConnected(const unsigned long long, PortLabel const&, const bool) {}
    void onDisconnected(const unsigned long long, PortLabel const&, const bool) {}
    void onMessage(void* msg, uint32_t size, const DataReceiver::user_data_t&)
    {
        if (size < 16) {
            return; // heartbeats
        }
        int64_t now = nowNanos();
        uint64_t index;
        int64_t sent;
        memcpy(&index, msg, sizeof(index));
        memcpy(&sent, static_cast<char*>(msg) + 8, sizeof(sent));
        uint64_t n = ++received;
        if (n == opts.warmup + 1) {
            startNanos = now;
            startCpu = cpuNanos();
        }
        if (opts.mode == "latency" && n > opts.warmup) {
            latencies.push_back(now - sent);
        }
        if (n == opts.count) {
            endNanos = now;
            endCpu = cpuNanos();
            done = true;
        }
    }

    const Options& opts;
    uint64_t received = 0;
    int64_t startNanos = 0;
    int64_t endNanos = 0;
    int64_t startCpu = 0;
    int64_t endCpu = 0;
    vector<int64_t> latencies;
    atomic<bool> done{ false };
};

string portLabel(const Options& o)
{
    return "1." + to_string(o.port) + "@" + to_string(JOB);
}

/* In each process, after the fork: the transport's settings are the process's. */
void configureTls(const Options& o)
{
    if (o.tls) {
        TCPInstance::instance()->setSecurityDirectory(o.tlsDir);
        TCPInstance::instance()->setCrlFile(o.tlsDir + "ca.crl");
        TCPInstance::instance()->setSecureMethod("TLSv1.3");
    }
}

void runReceiver(Options o, int fd)
{
    pin(o.rxCpu);
    configureTls(o);
    Receiver counter(o);
    /* A port of its own: those of runs before may be in TIME_WAIT. */
    unique_ptr<TCPReceiver> listening;
    string label;
    for (int attempt = 0; !listening; attempt++) {
        DataReceiver::port_data_t pd;
        label = portLabel(o);
        pd.ns_label = label.c_str();
        pd.callback = &counter;
        pd.user_data.u64 = 0;
        pd.recipients.insert("2.3@" + to_string(JOB));
        vector<DataReceiver::port_data_t> ports(1, pd);
        try {
            listening.reset(new TCPReceiver(ports));
        } catch (DistilleryException const& e) {
            if (attempt >= 20) {
                cerr << "transbench: " << e << endl;
                die("the receiver cannot listen");
            }
            o.port = static_cast<uint16_t>(o.port + 7);
        }
    }
    TCPReceiver& receiver = *listening;
    if (write(fd, &o.port, sizeof(o.port)) != sizeof(o.port)) {
        die("cannot tell the sender");
    }
    thread runner([&receiver]() {
        try {
            receiver.run();
        } catch (...) {
        }
    });
    while (!counter.done) {
        usleep(1000);
    }
    Report r = {};
    r.received = counter.received;
    r.elapsedNanos = counter.endNanos - counter.startNanos;
    r.cpuNanos = counter.endCpu - counter.startCpu;
    if (!counter.latencies.empty()) {
        auto& l = counter.latencies;
        sort(l.begin(), l.end());
        r.p50 = l[l.size() / 2];
        r.p99 = l[std::min(l.size() - 1, l.size() * 99 / 100)];
        r.p999 = l[std::min(l.size() - 1, l.size() * 999 / 1000)];
        r.max = l.back();
    }
    if (write(fd, &r, sizeof(r)) != sizeof(r)) {
        die("cannot report");
    }
    receiver.shutdown();
    runner.join();
}

/* Returns the sender's CPU time over the measured messages. */
int64_t runSender(const Options& o)
{
    pin(o.txCpu);
    configureTls(o);
    TCPInstance::instance()->setId(TCPInstance::makeId(JOB, 2, 0));
    vector<DataSender::PortDescription> pds;
    pds.push_back(DataSender::PortDescription(portLabel(o)));
    unique_ptr<DataSender> sender(TCPInstance::instance()->newSender(3, pds, TCPInstance::Static));
    sender->connect();
    vector<unsigned char> buf(std::max<uint32_t>(o.size, 16), 0x5a);
    int64_t startCpu = 0;
    int64_t period = o.rate > 0 ? 1000000000 / static_cast<int64_t>(o.rate) : 0;
    int64_t next = nowNanos() + 1000000;
    for (uint64_t i = 0; i < o.count; i++) {
        if (i == o.warmup) {
            startCpu = cpuNanos();
        }
        if (period > 0) {
            int64_t now;
            while ((now = nowNanos()) < next) {
                if (next - now > 200000) {
                    struct timespec ts = { 0, static_cast<long>(next - now - 100000) };
                    nanosleep(&ts, nullptr);
                }
            }
            next += period;
        }
        int64_t sent = nowNanos();
        memcpy(buf.data(), &i, 8);
        memcpy(buf.data() + 8, &sent, 8);
        sender->write(buf.data(), static_cast<uint32_t>(buf.size()));
    }
    int64_t cpu = cpuNanos() - startCpu;
    return cpu;
}

} // namespace

class transbench : public DistilleryApplication
{
  public:
    transbench() { setKeepRemainingArguments(); }

    virtual int run(const vector<string>& args)
    {
        signal(SIGPIPE, SIG_IGN);
        Options o;
        vector<string> pos;
        for (size_t i = 0; i < args.size(); i++) {
            const string& a = args[i];
            if (a == "tls") {
                o.tls = true;
            } else if (a.compare(0, 7, "warmup=") == 0) {
                o.warmup = strtoull(a.c_str() + 7, nullptr, 10);
            } else if (a.compare(0, 7, "rx-cpu=") == 0) {
                o.rxCpu = atoi(a.c_str() + 7);
            } else if (a.compare(0, 7, "tx-cpu=") == 0) {
                o.txCpu = atoi(a.c_str() + 7);
            } else if (a.compare(0, 5, "port=") == 0) {
                o.port = static_cast<uint16_t>(atoi(a.c_str() + 5));
            } else {
                pos.push_back(a);
            }
        }
        if (pos.size() < 3 || (pos[0] != "throughput" && pos[0] != "latency") ||
            (pos[0] == "latency" && pos.size() < 4)) {
            cerr
              << "usage: transbench throughput SIZE COUNT [tls] [warmup=N] [rx-cpu=N] [tx-cpu=N]"
              << endl
              << "       transbench latency SIZE COUNT RATE [tls] [warmup=N] [rx-cpu=N] [tx-cpu=N]"
              << endl;
            return 2;
        }
        o.mode = pos[0];
        o.size = static_cast<uint32_t>(strtoul(pos[1].c_str(), nullptr, 10));
        o.count = strtoull(pos[2].c_str(), nullptr, 10);
        if (o.mode == "latency") {
            o.rate = strtoull(pos[3].c_str(), nullptr, 10);
        }
        if (o.warmup == 0) {
            o.warmup = o.count / 10;
        }
        if (o.port == 0) {
            o.port = static_cast<uint16_t>(2000 + (getpid() ^ time(nullptr)) % 40000);
        }

        char tmpl[] = "/tmp/transbench-XXXXXX";
        if (mkdtemp(tmpl) == nullptr) {
            die("cannot make a temporary directory");
        }
        string root = tmpl;
        mkdir((root + "/ns").c_str(), 0700);
        setenv("STREAMS_NS", ("FS:" + root + "/ns").c_str(), 1);
        setenv("STREAMS_DOMAIN_ID", "transbench", 1);
        setenv("STREAMS_INSTANCE_ID", "transbench", 1);
        if (o.tls) {
            writeTlsFiles(root, "transbench");
            o.tlsDir = root + "/";
        }

        int fds[2];
        if (pipe(fds) != 0) {
            die("pipe");
        }
        pid_t child = fork();
        if (child < 0) {
            die("fork");
        }
        if (child == 0) {
            close(fds[0]);
            runReceiver(o, fds[1]);
            _exit(0);
        }
        close(fds[1]);
        if (read(fds[0], &o.port, sizeof(o.port)) != sizeof(o.port)) {
            die("the receiver did not start");
        }
        int64_t senderCpu = runSender(o);
        Report r;
        if (read(fds[0], &r, sizeof(r)) != sizeof(r)) {
            die("the receiver did not report");
        }
        int status = 0;
        waitpid(child, &status, 0);
        string cleanup = "rm -rf '" + root + "'";
        if (system(cleanup.c_str()) != 0) {
            cerr << "cannot remove " << root << endl;
        }

        uint64_t measured = o.count - o.warmup;
        char line[512];
        if (o.mode == "throughput") {
            double secs = r.elapsedNanos / 1e9;
            snprintf(line, sizeof(line),
                     "transbench throughput size=%u tls=%s msgs=%llu msgs_per_s=%.0f MB_per_s=%.1f "
                     "cpu_ns_per_msg=%.0f rx_cpu_ns_per_msg=%.0f tx_cpu_ns_per_msg=%.0f",
                     o.size, o.tls ? "on" : "off", static_cast<unsigned long long>(measured),
                     measured / secs, measured * static_cast<double>(o.size) / secs / 1e6,
                     static_cast<double>(r.cpuNanos + senderCpu) / measured,
                     static_cast<double>(r.cpuNanos) / measured,
                     static_cast<double>(senderCpu) / measured);
        } else {
            snprintf(line, sizeof(line),
                     "transbench latency size=%u tls=%s rate=%llu msgs=%llu p50_us=%.1f "
                     "p99_us=%.1f p999_us=%.1f max_us=%.1f",
                     o.size, o.tls ? "on" : "off", static_cast<unsigned long long>(o.rate),
                     static_cast<unsigned long long>(measured), r.p50 / 1e3, r.p99 / 1e3,
                     r.p999 / 1e3, r.max / 1e3);
        }
        cout << line << endl;
        return 0;
    }
};

MAIN_APP(transbench)
