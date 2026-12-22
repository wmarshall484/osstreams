/*
 * SPDX-License-Identifier: Apache-2.0
 */

#include <TRC/RuntimeTrcAspects.h>
#include <UTILS/Socket.h>
#include <UTILS/TlsContext.h>

#include <openssl/err.h>
#include <openssl/x509v3.h>

#include <sys/stat.h>
#include <time.h>

#include <cerrno>
#include <cstring>
#include <mutex>
#include <sstream>
#include <vector>

UTILS_NAMESPACE_USE;
DEBUG_NAMESPACE_USE;

const char* const TlsContext::URI_PREFIX = "urn:osstreams:";

namespace {

const char* const CERT_FILE = "tls.crt";
const char* const KEY_FILE = "tls.key";
const char* const CA_FILE = "ca.crt";

/*
 * TLS 1.3 only: both ends are this runtime. AES-128-GCM first (AES-NI), then the others of
 * TLS 1.3.
 */
const char* const CIPHER_SUITES =
  "TLS_AES_128_GCM_SHA256:TLS_AES_256_GCM_SHA384:TLS_CHACHA20_POLY1305_SHA256";

/* What identifies a version of a file: a renewal replaces it (the kubelet swaps a symlink). */
struct FileStamp
{
    bool exists = false;
    dev_t dev = 0;
    ino_t ino = 0;
    off_t size = 0;
    struct timespec mtime = { 0, 0 };

    bool operator==(const FileStamp& o) const
    {
        return exists == o.exists && dev == o.dev && ino == o.ino && size == o.size &&
               mtime.tv_sec == o.mtime.tv_sec && mtime.tv_nsec == o.mtime.tv_nsec;
    }
    bool operator!=(const FileStamp& o) const { return !(*this == o); }
};

FileStamp stampOf(const std::string& path)
{
    FileStamp s;
    struct stat st;
    if (::stat(path.c_str(), &st) == 0) {
        s.exists = true;
        s.dev = st.st_dev;
        s.ino = st.st_ino;
        s.size = st.st_size;
        s.mtime = st.st_mtim;
    }
    return s;
}

struct State
{
    std::mutex mutex;
    bool configured = false;
    std::string directory;
    std::string installation;
    SSL_CTX* ctx = nullptr;
    FileStamp stamps[3];
    time_t lastCheck = 0;
    std::string lastFailure;
};

State& state()
{
    static State s;
    return s;
}

std::string path(const std::string& directory, const char* file)
{
    if (!directory.empty() && directory.back() == '/') {
        return directory + file;
    }
    return directory + "/" + file;
}

std::string asn1Time(const ASN1_TIME* t)
{
    BIO* bio = BIO_new(BIO_s_mem());
    if (bio == nullptr) {
        return "?";
    }
    ASN1_TIME_print(bio, t);
    char* data = nullptr;
    long len = BIO_get_mem_data(bio, &data);
    std::string result(data != nullptr ? data : "", len > 0 ? len : 0);
    BIO_free(bio);
    return result;
}

/* The identity URIs of a certificate. */
void urisOf(X509* cert, std::vector<std::string>& uris)
{
    GENERAL_NAMES* names =
      static_cast<GENERAL_NAMES*>(X509_get_ext_d2i(cert, NID_subject_alt_name, nullptr, nullptr));
    if (names == nullptr) {
        return;
    }
    for (int i = 0; i < sk_GENERAL_NAME_num(names); i++) {
        const GENERAL_NAME* name = sk_GENERAL_NAME_value(names, i);
        if (name->type == GEN_URI) {
            const ASN1_IA5STRING* uri = name->d.uniformResourceIdentifier;
            uris.emplace_back(reinterpret_cast<const char*>(ASN1_STRING_get0_data(uri)),
                              ASN1_STRING_length(uri));
        }
    }
    GENERAL_NAMES_free(names);
}

/*
 * A context of the files: TLS 1.3, both ends present a certificate that the other verifies
 * (chain to a CA of ca.crt, validity), no session resumption (the connections live long), no
 * tickets.
 */
SSL_CTX* build(const std::string& directory, std::string& why)
{
    ERR_clear_error();
    SSL_CTX* ctx = SSL_CTX_new(TLS_method());
    if (ctx == nullptr) {
        why = "cannot create a TLS context: " + TlsContext::lastError();
        return nullptr;
    }
    const std::string cert = path(directory, CERT_FILE);
    const std::string key = path(directory, KEY_FILE);
    const std::string ca = path(directory, CA_FILE);
    bool ok = SSL_CTX_set_min_proto_version(ctx, TLS1_3_VERSION) == 1 &&
              SSL_CTX_set_ciphersuites(ctx, CIPHER_SUITES) == 1;
    if (!ok) {
        why = "cannot set TLS 1.3: " + TlsContext::lastError();
        SSL_CTX_free(ctx);
        return nullptr;
    }
    SSL_CTX_set_options(ctx, SSL_OP_NO_TICKET | SSL_OP_NO_RENEGOTIATION);
    SSL_CTX_set_num_tickets(ctx, 0);
    SSL_CTX_set_session_cache_mode(ctx, SSL_SESS_CACHE_OFF);
    /*
     * Writes return once a record is out (the transport retries the rest, as with writev), and
     * may be retried from another buffer of the same bytes. The reads take what the socket has.
     */
    SSL_CTX_set_mode(ctx, SSL_MODE_ENABLE_PARTIAL_WRITE | SSL_MODE_ACCEPT_MOVING_WRITE_BUFFER);
    SSL_CTX_set_read_ahead(ctx, 1);
    SSL_CTX_set_verify(ctx, SSL_VERIFY_PEER | SSL_VERIFY_FAIL_IF_NO_PEER_CERT, nullptr);
    SSL_CTX_set_verify_depth(ctx, 1);
    if (SSL_CTX_load_verify_locations(ctx, ca.c_str(), nullptr) != 1) {
        why = "cannot read the CA certificates " + ca + ": " + TlsContext::lastError();
        SSL_CTX_free(ctx);
        return nullptr;
    }
    if (SSL_CTX_use_certificate_chain_file(ctx, cert.c_str()) != 1) {
        why = "cannot read the certificate " + cert + ": " + TlsContext::lastError();
        SSL_CTX_free(ctx);
        return nullptr;
    }
    if (SSL_CTX_use_PrivateKey_file(ctx, key.c_str(), SSL_FILETYPE_PEM) != 1) {
        /* Never the key's content: the file name and OpenSSL's reason only. */
        why = "cannot read the private key " + key + ": " + TlsContext::lastError();
        SSL_CTX_free(ctx);
        return nullptr;
    }
    if (SSL_CTX_check_private_key(ctx) != 1) {
        why = "the private key " + key + " is not the certificate's: " + TlsContext::lastError();
        SSL_CTX_free(ctx);
        return nullptr;
    }
    return ctx;
}

void describe(SSL_CTX* ctx, const std::string& directory)
{
    X509* cert = SSL_CTX_get0_certificate(ctx);
    if (cert == nullptr) {
        return;
    }
    std::vector<std::string> uris;
    urisOf(cert, uris);
    std::ostringstream s;
    s << "Data-plane TLS: the certificate of " << path(directory, CERT_FILE) << " names";
    for (const auto& uri : uris) {
        s << ' ' << uri;
    }
    if (uris.empty()) {
        s << " no URI";
    }
    s << ", valid until " << asn1Time(X509_get0_notAfter(cert));
    SPCDBG(L_INFO, s.str(), CORE_TRANS_TCP_SECURE);
}

/* Read the files again if they changed; the caller holds the mutex. */
void refresh(State& s, bool force)
{
    const time_t now = ::time(nullptr);
    if (!force && s.ctx != nullptr && now - s.lastCheck < TlsContext::RELOAD_SECONDS) {
        return;
    }
    s.lastCheck = now;
    FileStamp stamps[3] = { stampOf(path(s.directory, CERT_FILE)),
                            stampOf(path(s.directory, KEY_FILE)),
                            stampOf(path(s.directory, CA_FILE)) };
    if (!force && s.ctx != nullptr && stamps[0] == s.stamps[0] && stamps[1] == s.stamps[1] &&
        stamps[2] == s.stamps[2]) {
        return;
    }
    std::string why;
    SSL_CTX* ctx = build(s.directory, why);
    if (ctx == nullptr) {
        /* Report each failure once; keep the context there is, if any. */
        if (why != s.lastFailure) {
            SPCDBG(L_ERROR,
                   "Data-plane TLS: " << why
                                      << (s.ctx != nullptr ? "; new connections keep the files "
                                                             "read before"
                                                           : ""),
                   CORE_TRANS_TCP_SECURE);
            s.lastFailure = why;
        }
        return;
    }
    s.lastFailure.clear();
    if (s.ctx != nullptr) {
        SPCDBG(L_INFO, "Data-plane TLS: read the files of " << s.directory << " again",
               CORE_TRANS_TCP_SECURE);
        /* The connections of the old context keep it: each holds a reference. */
        SSL_CTX_free(s.ctx);
    }
    s.ctx = ctx;
    for (int i = 0; i < 3; i++) {
        s.stamps[i] = stamps[i];
    }
    describe(ctx, s.directory);
}

} // namespace

void TlsContext::configure(const std::string& directory, const std::string& installation)
{
    State& s = state();
    std::lock_guard<std::mutex> lock(s.mutex);
    if (s.configured && s.directory == directory && s.installation == installation &&
        s.ctx != nullptr) {
        return;
    }
    s.directory = directory;
    s.installation = installation;
    s.lastFailure.clear();
    if (s.ctx != nullptr) {
        SSL_CTX_free(s.ctx);
        s.ctx = nullptr;
    }
    refresh(s, true);
    if (s.ctx == nullptr) {
        std::string why = s.lastFailure;
        THROW(SecureLocationError, "Data-plane TLS is not available: " << why);
    }
    s.configured = true;
}

bool TlsContext::isConfigured()
{
    State& s = state();
    std::lock_guard<std::mutex> lock(s.mutex);
    return s.configured;
}

std::string TlsContext::getInstallation()
{
    State& s = state();
    std::lock_guard<std::mutex> lock(s.mutex);
    return s.installation;
}

SSL* TlsContext::newConnection()
{
    State& s = state();
    std::lock_guard<std::mutex> lock(s.mutex);
    if (!s.configured) {
        THROW(SecureResourceError, "Data-plane TLS is not configured");
    }
    refresh(s, false);
    if (s.ctx == nullptr) {
        THROW(SecureResourceError, "Data-plane TLS has no certificate: " << s.lastFailure);
    }
    ERR_clear_error();
    SSL* ssl = SSL_new(s.ctx);
    if (ssl == nullptr) {
        THROW(SecureResourceError, "Cannot create a TLS connection: " << lastError());
    }
    return ssl;
}

bool TlsContext::parseJobUri(const std::string& uri,
                             const std::string& installation,
                             uint64_t& jobId)
{
    const std::string prefix = std::string(URI_PREFIX) + installation + ":job:";
    if (installation.empty() || uri.compare(0, prefix.size(), prefix) != 0) {
        return false;
    }
    size_t pos = prefix.size();
    size_t end = uri.find(':', pos);
    std::string digits = uri.substr(pos, end == std::string::npos ? std::string::npos : end - pos);
    if (digits.empty() || digits.size() > 19 || (digits.size() > 1 && digits[0] == '0')) {
        return false;
    }
    uint64_t value = 0;
    for (char c : digits) {
        if (c < '0' || c > '9') {
            return false;
        }
        value = value * 10 + static_cast<uint64_t>(c - '0');
    }
    jobId = value;
    return true;
}

bool TlsContext::peerJob(SSL* ssl, uint64_t& jobId, std::string& why)
{
    long verified = SSL_get_verify_result(ssl);
    if (verified != X509_V_OK) {
        why =
          std::string("its certificate is not trusted: ") + X509_verify_cert_error_string(verified);
        return false;
    }
    X509* cert = SSL_get0_peer_certificate(ssl);
    if (cert == nullptr) {
        why = "it presented no certificate";
        return false;
    }
    const std::string installation = getInstallation();
    std::vector<std::string> uris;
    urisOf(cert, uris);
    for (const auto& uri : uris) {
        if (parseJobUri(uri, installation, jobId)) {
            return true;
        }
    }
    why = "its certificate names no job of the installation " + installation;
    return false;
}

std::string TlsContext::lastError()
{
    std::ostringstream s;
    unsigned long code;
    bool first = true;
    while ((code = ERR_get_error()) != 0) {
        char buf[256];
        ERR_error_string_n(code, buf, sizeof(buf));
        s << (first ? "" : "; ") << buf;
        first = false;
    }
    if (first) {
        s << "no OpenSSL error" << (errno != 0 ? std::string(" (") + strerror(errno) + ")" : "");
    }
    return s.str();
}

void TlsContext::reset()
{
    State& s = state();
    std::lock_guard<std::mutex> lock(s.mutex);
    if (s.ctx != nullptr) {
        SSL_CTX_free(s.ctx);
        s.ctx = nullptr;
    }
    s.configured = false;
    s.directory.clear();
    s.installation.clear();
    s.lastFailure.clear();
    s.lastCheck = 0;
    for (auto& stamp : s.stamps) {
        stamp = FileStamp();
    }
}
