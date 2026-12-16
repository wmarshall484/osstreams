/*
 * SPDX-License-Identifier: Apache-2.0
 */

#include <TRC/RuntimeTrcAspects.h>
#include <UTILS/Socket.h>
#include <UTILS/TlsContext.h>

#include <openssl/err.h>
#include <openssl/pem.h>
#include <openssl/x509v3.h>

#include <sys/stat.h>
#include <time.h>

#include <algorithm>
#include <cerrno>
#include <cstring>
#include <map>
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

/* The files of a context: the certificate, its key, the CAs, and the CRLs (if any). */
const int FILES = 4;

struct State
{
    std::mutex mutex;
    bool configured = false;
    std::string directory;
    std::string installation;
    /* The file of the CRLs: none, no revocation. */
    std::string crlFile;
    /* The PE's job, if the caller gave it: its certificate must name it. */
    bool hasOwnJob = false;
    uint64_t ownJob = 0;
    /* The job and UID that the certificate names (none if it names no job of the installation). */
    bool certHasJob = false;
    uint64_t certJob = 0;
    std::string certUid;
    SSL_CTX* ctx = nullptr;
    /* The context's generation: one more with each new context. */
    uint64_t generation = 0;
    /*
     * The CRL in use for each CA of ca.crt, by the CA certificate's SHA-256 (a reference each):
     * a later file may not take a CA back to an older CRL (a lower number), and the CRL of a CA
     * that a new file lacks, or has unusable, stays in use. Lost when the process restarts.
     */
    std::map<std::string, X509_CRL*> crls;
    /* What the last file of CRLs had wrong (reported once). */
    std::string lastCrlProblem;
    FileStamp stamps[FILES];
    /* When the files were last checked (CLOCK_MONOTONIC, seconds). */
    int64_t lastCheck = 0;
    bool checked = false;
    std::string lastFailure;
};

int64_t monotonicSeconds()
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<int64_t>(ts.tv_sec);
}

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

std::string nameOf(const X509_NAME* name)
{
    char buf[256];
    X509_NAME_oneline(name, buf, sizeof(buf));
    return buf;
}

/* The CRLs of a map: freed. */
void freeCrls(std::map<std::string, X509_CRL*>& crls)
{
    for (auto& c : crls) {
        X509_CRL_free(c.second);
    }
    crls.clear();
}

/* What identifies a CA: the SHA-256 of its certificate (two CAs may have the same name). */
std::string digestOf(X509* cert)
{
    unsigned char md[EVP_MAX_MD_SIZE];
    unsigned int n = 0;
    if (X509_digest(cert, EVP_sha256(), md, &n) != 1) {
        ERR_clear_error();
        return std::string();
    }
    return std::string(reinterpret_cast<const char*>(md), n);
}

/* The CRL number of a CRL (null if it has none): the caller frees it. */
ASN1_INTEGER* crlNumberOf(X509_CRL* crl)
{
    return static_cast<ASN1_INTEGER*>(X509_CRL_get_ext_d2i(crl, NID_crl_number, nullptr, nullptr));
}

/*
 * The order of two CRLs of a CA by their numbers, whatever their width (RFC 5280: up to 20
 * octets): one without a number before any with one.
 */
int compareCrlNumbers(X509_CRL* a, X509_CRL* b)
{
    ASN1_INTEGER* na = crlNumberOf(a);
    ASN1_INTEGER* nb = crlNumberOf(b);
    int result = 0;
    if (na == nullptr || nb == nullptr) {
        result = (na != nullptr) - (nb != nullptr);
    } else {
        result = ASN1_INTEGER_cmp(na, nb);
    }
    ASN1_INTEGER_free(na);
    ASN1_INTEGER_free(nb);
    ERR_clear_error();
    return result;
}

std::string crlNumberText(X509_CRL* crl)
{
    ASN1_INTEGER* n = crlNumberOf(crl);
    if (n == nullptr) {
        ERR_clear_error();
        return "none";
    }
    std::string result = "?";
    char* text = i2s_ASN1_INTEGER(nullptr, n);
    if (text != nullptr) {
        result = text;
        OPENSSL_free(text);
    }
    ASN1_INTEGER_free(n);
    ERR_clear_error();
    return result;
}

/*
 * The CRLs into the context's store (which has ca.crt): for each CA of ca.crt, the latest CRL of
 * the file signed by it whose nextUpdate has not passed, unless the CRL that CA had in the
 * previous context is newer (a higher number: a file may not take a CA back), and that one if
 * the file has none usable. CRLs of other CAs are ignored. Every peer's certificate is then
 * checked against the CRL of its CA (leaf only): a CA without one refuses its peers.
 *
 * What the file has wrong goes to `problems`, but takes nothing else away: a new certificate,
 * key or ca.crt is used all the same (the kubelet updates the job's secret and the config map
 * of the CRLs independently anyway), with the CRLs read before. Only a first context (the PE
 * starts) needs a usable CRL: false, and why, otherwise.
 */
bool loadCrls(SSL_CTX* ctx,
              const State& s,
              bool first,
              std::map<std::string, X509_CRL*>& inUse,
              std::string& summary,
              std::string& problems,
              std::string& why)
{
    std::vector<std::string> trouble;
    std::vector<X509_CRL*> crls;
    BIO* in = BIO_new_file(s.crlFile.c_str(), "r");
    if (in == nullptr) {
        trouble.push_back("cannot read the CRLs " + s.crlFile + ": " + TlsContext::lastError());
    } else {
        for (;;) {
            X509_CRL* crl = PEM_read_bio_X509_CRL(in, nullptr, nullptr, nullptr);
            if (crl == nullptr) {
                unsigned long e = ERR_peek_last_error();
                if (ERR_GET_LIB(e) == ERR_LIB_PEM && ERR_GET_REASON(e) == PEM_R_NO_START_LINE) {
                    ERR_clear_error();
                } else if (e != 0) {
                    trouble.push_back("a CRL of " + s.crlFile +
                                      " cannot be read: " + TlsContext::lastError());
                    /* Half a file: none of it. */
                    for (X509_CRL* c : crls) {
                        X509_CRL_free(c);
                    }
                    crls.clear();
                }
                break;
            }
            crls.push_back(crl);
        }
        BIO_free(in);
    }
    X509_STORE* store = SSL_CTX_get_cert_store(ctx);
    STACK_OF(X509_OBJECT)* objects = X509_STORE_get0_objects(store);
    std::vector<X509*> cas;
    for (int i = 0; i < sk_X509_OBJECT_num(objects); i++) {
        X509* ca = X509_OBJECT_get0_X509(sk_X509_OBJECT_value(objects, i));
        if (ca != nullptr) {
            cas.push_back(ca);
        }
    }
    /* Each CRL of the file: of a CA of ca.crt (its name), signed by it, not expired. */
    std::vector<X509*> signer(crls.size(), nullptr);
    int ignored = 0;
    for (size_t c = 0; c < crls.size(); c++) {
        X509_CRL* crl = crls[c];
        const std::string issuer = nameOf(X509_CRL_get_issuer(crl));
        bool named = false;
        for (X509* ca : cas) {
            if (X509_NAME_cmp(X509_get_subject_name(ca), X509_CRL_get_issuer(crl)) != 0) {
                continue;
            }
            named = true;
            EVP_PKEY* key = X509_get0_pubkey(ca);
            if (key != nullptr && X509_CRL_verify(crl, key) == 1) {
                signer[c] = ca;
                break;
            }
        }
        ERR_clear_error();
        if (!named) {
            /* Of a CA that is not (or no longer, or not yet) in ca.crt. */
            ignored++;
            continue;
        }
        if (signer[c] == nullptr) {
            trouble.push_back("the CRL of " + issuer + " is not signed by that CA");
            continue;
        }
        const ASN1_TIME* next = X509_CRL_get0_nextUpdate(crl);
        if (next == nullptr) {
            trouble.push_back("the CRL of " + issuer + " has no nextUpdate");
            signer[c] = nullptr;
        } else if (X509_cmp_current_time(next) <= 0) {
            trouble.push_back("the CRL of " + issuer + " (number " + crlNumberText(crl) +
                              ") expired at " + asn1Time(next));
            signer[c] = nullptr;
        }
    }
    /* For each CA: the latest of the file, or the one of the previous context if newer. */
    int usable = 0;
    long revoked = 0;
    std::string earliest;
    const ASN1_TIME* earliestTime = nullptr;
    std::string missing;
    std::string kept;
    bool ok = true;
    for (X509* ca : cas) {
        const std::string name = nameOf(X509_get_subject_name(ca));
        const std::string id = digestOf(ca);
        X509_CRL* best = nullptr;
        for (size_t c = 0; c < crls.size(); c++) {
            if (signer[c] == ca && (best == nullptr || compareCrlNumbers(crls[c], best) > 0)) {
                best = crls[c];
            }
        }
        auto before = s.crls.find(id);
        X509_CRL* previous = before != s.crls.end() ? before->second : nullptr;
        X509_CRL* chosen = best;
        if (previous != nullptr && (best == nullptr || compareCrlNumbers(best, previous) < 0)) {
            if (best != nullptr) {
                trouble.push_back("the CRL of " + name + " (number " + crlNumberText(best) +
                                  ") is older than the one read before (number " +
                                  crlNumberText(previous) + ")");
            }
            chosen = previous;
            kept += (kept.empty() ? "" : ", ") + name + " (number " + crlNumberText(previous) + ")";
        }
        if (chosen == nullptr) {
            missing += (missing.empty() ? "" : ", ") + name;
            continue;
        }
        if (X509_STORE_add_crl(store, chosen) != 1) {
            why = "cannot use the CRL of " + name + ": " + TlsContext::lastError();
            ok = false;
            break;
        }
        X509_CRL_up_ref(chosen);
        inUse[id] = chosen;
        const ASN1_TIME* next = X509_CRL_get0_nextUpdate(chosen);
        if (next != nullptr && X509_cmp_current_time(next) > 0) {
            usable++;
            if (earliestTime == nullptr || ASN1_TIME_compare(next, earliestTime) < 0) {
                earliestTime = next;
                earliest = asn1Time(next);
            }
        }
        STACK_OF(X509_REVOKED)* entries = X509_CRL_get_REVOKED(chosen);
        revoked += entries != nullptr ? sk_X509_REVOKED_num(entries) : 0;
    }
    for (X509_CRL* crl : crls) {
        X509_CRL_free(crl);
    }
    std::ostringstream text;
    for (size_t i = 0; i < trouble.size(); i++) {
        text << (i == 0 ? "" : "; ") << trouble[i];
    }
    problems = text.str();
    if (ok && first && usable == 0) {
        why = problems.empty()
                ? "the file " + s.crlFile + " has no CRL of a CA of " + path(s.directory, CA_FILE)
                : problems;
        ok = false;
    }
    if (!ok) {
        freeCrls(inUse);
        return false;
    }
    X509_STORE_set_flags(store, X509_V_FLAG_CRL_CHECK);
    std::ostringstream out;
    out << usable << " valid CRL(s) of " << s.crlFile << " (" << revoked
        << " certificate(s) revoked)";
    if (earliestTime != nullptr) {
        out << ", the first to expire at " << earliest;
    }
    if (!kept.empty()) {
        out << "; kept from before: " << kept;
    }
    if (ignored > 0) {
        out << "; " << ignored << " of CAs not in " << CA_FILE << " ignored";
    }
    if (!missing.empty()) {
        out << "; no CRL of " << missing << ": its peers are refused";
    }
    summary = out.str();
    return true;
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

/* The job and UID that a certificate names, for the installation: false if none. */
bool jobOf(X509* cert, const std::string& installation, uint64_t& job, std::string& uid)
{
    std::vector<std::string> uris;
    urisOf(cert, uris);
    for (const auto& uri : uris) {
        if (TlsContext::parseJobUri(uri, installation, job, &uid)) {
            return true;
        }
    }
    return false;
}

/*
 * A context of the files: TLS 1.3, both ends present a certificate that the other verifies
 * (chain to a CA of ca.crt, validity), no session resumption (the connections live long), no
 * tickets. In a PE (s.hasOwnJob), the certificate must name its job.
 */
SSL_CTX* build(const State& s,
               std::string& why,
               bool& certHasJob,
               uint64_t& certJob,
               std::string& certUid,
               std::map<std::string, X509_CRL*>& crls,
               std::string& crlSummary,
               std::string& crlProblems)
{
    const std::string& directory = s.directory;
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
    certHasJob = jobOf(SSL_CTX_get0_certificate(ctx), s.installation, certJob, certUid);
    if (s.hasOwnJob && (!certHasJob || certJob != s.ownJob)) {
        why = "the certificate " + cert + " is not of this PE's job " + std::to_string(s.ownJob) +
              " of the installation " + s.installation +
              (certHasJob ? " but of job " + std::to_string(certJob) : std::string()) +
              ": the files are another job's";
        SSL_CTX_free(ctx);
        return nullptr;
    }
    if (!s.crlFile.empty() &&
        !loadCrls(ctx, s, s.ctx == nullptr, crls, crlSummary, crlProblems, why)) {
        SSL_CTX_free(ctx);
        return nullptr;
    }
    return ctx;
}

void describe(SSL_CTX* ctx, const std::string& directory, const std::string& crls)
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
    if (!crls.empty()) {
        s << "; " << crls;
    }
    SPCDBG(L_INFO, s.str(), CORE_TRANS_TCP_SECURE);
}

/* Read the files again if they changed; the caller holds the mutex. */
void reload(State& s, bool force)
{
    const int64_t now = monotonicSeconds();
    if (!force && s.ctx != nullptr && s.checked && now - s.lastCheck < TlsContext::RELOAD_SECONDS) {
        return;
    }
    s.lastCheck = now;
    s.checked = true;
    FileStamp stamps[FILES] = { stampOf(path(s.directory, CERT_FILE)),
                                stampOf(path(s.directory, KEY_FILE)),
                                stampOf(path(s.directory, CA_FILE)),
                                s.crlFile.empty() ? FileStamp() : stampOf(s.crlFile) };
    if (!force && s.ctx != nullptr && std::equal(stamps, stamps + FILES, s.stamps)) {
        return;
    }
    std::string why;
    bool certHasJob = false;
    uint64_t certJob = 0;
    std::string certUid;
    std::map<std::string, X509_CRL*> crls;
    std::string crlSummary;
    std::string crlProblems;
    SSL_CTX* ctx = build(s, why, certHasJob, certJob, certUid, crls, crlSummary, crlProblems);
    if ((ctx != nullptr || !crlProblems.empty()) && crlProblems != s.lastCrlProblem) {
        if (!crlProblems.empty()) {
            SPCDBG(L_ERROR,
                   "Data-plane TLS: the CRLs of "
                     << s.crlFile << ": " << crlProblems
                     << "; for those CAs, the CRLs read before (if any) stay in use",
                   CORE_TRANS_TCP_SECURE);
        }
        s.lastCrlProblem = crlProblems;
    }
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
    s.generation++;
    s.certHasJob = certHasJob;
    s.certJob = certJob;
    s.certUid = certUid;
    freeCrls(s.crls);
    s.crls.swap(crls);
    for (int i = 0; i < FILES; i++) {
        s.stamps[i] = stamps[i];
    }
    describe(ctx, s.directory, crlSummary);
}

/*
 * Whether a peer's certificate still verifies: the CRL itself missing or out of date is not the
 * peer's doing (it refuses new connections, not those there are).
 */
int keepDespiteTheCrl(int ok, X509_STORE_CTX* ctx)
{
    if (ok) {
        return 1;
    }
    switch (X509_STORE_CTX_get_error(ctx)) {
        case X509_V_ERR_UNABLE_TO_GET_CRL:
        case X509_V_ERR_CRL_HAS_EXPIRED:
        case X509_V_ERR_CRL_NOT_YET_VALID:
        case X509_V_ERR_UNABLE_TO_GET_CRL_ISSUER:
            return 1;
        default:
            return 0;
    }
}

} // namespace

namespace {

void configureState(const std::string& directory,
                    const std::string& installation,
                    bool hasOwnJob,
                    uint64_t ownJob,
                    const std::string& crlFile)
{
    State& s = state();
    std::lock_guard<std::mutex> lock(s.mutex);
    if (s.configured && s.directory == directory && s.installation == installation &&
        s.hasOwnJob == hasOwnJob && s.ownJob == ownJob && s.crlFile == crlFile &&
        s.ctx != nullptr) {
        return;
    }
    s.directory = directory;
    s.installation = installation;
    s.hasOwnJob = hasOwnJob;
    s.ownJob = ownJob;
    s.crlFile = crlFile;
    freeCrls(s.crls);
    s.lastCrlProblem.clear();
    s.lastFailure.clear();
    if (s.ctx != nullptr) {
        SSL_CTX_free(s.ctx);
        s.ctx = nullptr;
    }
    reload(s, true);
    if (s.ctx == nullptr) {
        std::string why = s.lastFailure;
        s.configured = false;
        THROW(SecureLocationError, "Data-plane TLS is not available: " << why);
    }
    s.configured = true;
}

} // namespace

void TlsContext::configure(const std::string& directory,
                           const std::string& installation,
                           const std::string& crlFile)
{
    configureState(directory, installation, false, 0, crlFile);
}

void TlsContext::configure(const std::string& directory,
                           const std::string& installation,
                           uint64_t ownJob,
                           const std::string& crlFile)
{
    if (crlFile.empty()) {
        THROW(SecureLocationError,
              "Data-plane TLS is not available: a PE needs the CRLs of its installation");
    }
    configureState(directory, installation, true, ownJob, crlFile);
}

bool TlsContext::checksRevocation()
{
    State& s = state();
    std::lock_guard<std::mutex> lock(s.mutex);
    return s.configured && !s.crlFile.empty();
}

uint64_t TlsContext::refresh()
{
    State& s = state();
    std::lock_guard<std::mutex> lock(s.mutex);
    if (!s.configured) {
        return 0;
    }
    reload(s, false);
    return s.generation;
}

uint64_t TlsContext::generation()
{
    State& s = state();
    std::lock_guard<std::mutex> lock(s.mutex);
    return s.configured ? s.generation : 0;
}

bool TlsContext::stillTrusted(X509* peer, bool peerIsServer, std::string& why)
{
    SSL_CTX* ctx = nullptr;
    {
        State& s = state();
        std::lock_guard<std::mutex> lock(s.mutex);
        if (s.ctx == nullptr) {
            return true;
        }
        ctx = s.ctx;
        SSL_CTX_up_ref(ctx);
    }
    bool ok = false;
    X509_STORE_CTX* verify = X509_STORE_CTX_new();
    if (verify != nullptr &&
        X509_STORE_CTX_init(verify, SSL_CTX_get_cert_store(ctx), peer, nullptr) == 1) {
        /* As the handshake verifies a peer (ssl_verify_cert_chain()). */
        X509_STORE_CTX_set_default(verify, peerIsServer ? "ssl_server" : "ssl_client");
        X509_VERIFY_PARAM_set1(X509_STORE_CTX_get0_param(verify), SSL_CTX_get0_param(ctx));
        X509_STORE_CTX_set_verify_cb(verify, keepDespiteTheCrl);
        ok = X509_verify_cert(verify) == 1;
        if (!ok) {
            why = X509_verify_cert_error_string(X509_STORE_CTX_get_error(verify));
        }
    } else {
        why = "cannot verify it: " + lastError();
    }
    X509_STORE_CTX_free(verify);
    SSL_CTX_free(ctx);
    ERR_clear_error();
    return ok;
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

SSL* TlsContext::newConnection(uint64_t* generation)
{
    State& s = state();
    std::lock_guard<std::mutex> lock(s.mutex);
    if (!s.configured) {
        THROW(SecureResourceError, "Data-plane TLS is not configured");
    }
    reload(s, false);
    if (generation != nullptr) {
        *generation = s.generation;
    }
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
                             uint64_t& jobId,
                             std::string* uid)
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
    if (uid != nullptr) {
        uid->clear();
        /* :<job name>:<job UID> */
        if (end != std::string::npos) {
            std::string rest = uri.substr(end + 1);
            size_t last = rest.rfind(':');
            if (last != std::string::npos && last > 0) {
                *uid = rest.substr(last + 1);
            }
        }
    }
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
    std::string installation;
    bool certHasJob = false;
    uint64_t certJob = 0;
    std::string certUid;
    {
        State& s = state();
        std::lock_guard<std::mutex> lock(s.mutex);
        installation = s.installation;
        certHasJob = s.certHasJob;
        certJob = s.certJob;
        certUid = s.certUid;
    }
    std::string uid;
    if (!jobOf(cert, installation, jobId, uid)) {
        why = "its certificate names no job of the installation " + installation;
        return false;
    }
    /*
     * A peer of this PE's job ID: of the same job (its UID), not of an earlier job that had the
     * ID.
     */
    if (certHasJob && jobId == certJob && !certUid.empty() && uid != certUid) {
        why = "its certificate is of an earlier job " + std::to_string(jobId) + " (UID " +
              (uid.empty() ? std::string("none") : uid) + ", this job's is " + certUid + ")";
        return false;
    }
    return true;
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
    s.crlFile.clear();
    freeCrls(s.crls);
    s.lastCrlProblem.clear();
    s.generation = 0;
    s.hasOwnJob = false;
    s.ownJob = 0;
    s.certHasJob = false;
    s.certJob = 0;
    s.certUid.clear();
    s.lastFailure.clear();
    s.lastCheck = 0;
    s.checked = false;
    for (auto& stamp : s.stamps) {
        stamp = FileStamp();
    }
}
