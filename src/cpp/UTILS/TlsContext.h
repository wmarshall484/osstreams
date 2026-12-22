/*
 * SPDX-License-Identifier: Apache-2.0
 */

//----------------------------------------------------------------------------
//
// Title-
//       TlsContext.h
//
// Purpose-
//       The TLS of the data plane: the connections between PEs
//
//----------------------------------------------------------------------------

#ifndef _TLS_CONTEXT_H_
#define _TLS_CONTEXT_H_

#include <UTILS/UTILSTypes.h>
#include <openssl/ssl.h>
#include <openssl/x509.h>

#include <cstdint>
#include <string>

UTILS_NAMESPACE_BEGIN

/**
 * The TLS of the connections between PEs (the data plane): mutual TLS 1.3, with OpenSSL.
 *
 * Every PE has the certificate of its job and its key, and the CA certificates of its
 * installation, in one directory (the job's secret, mounted by the job's PEs only):
 *
 *   tls.crt  the job's certificate, issued by the installation's data-plane CA;
 *   tls.key  its private key;
 *   ca.crt   the CA certificates to trust (one, two while the CA is rotated).
 *
 * Both ends of a connection present their certificate, and each checks the other's: that it
 * chains to a CA of ca.crt, is valid now, and names a job of this installation, by the URI in
 * its subject alternative names:
 *
 *   urn:osstreams:<installation>:job:<job ID>[:<job name>:<job UID>]
 *
 * (the installation is the Kubernetes namespace). Which job a peer must be is the caller's
 * check (see peerJob() of the sockets): a sender requires the job of the port it dials, a
 * receiver the job the sender claims in its connection handshake. A peer of this PE's own job
 * ID must also have its job's UID: a certificate of an earlier job that had the same ID (a
 * job deleted, its ID given again) is refused.
 *
 * Revocation: in a PE, the CRLs of the installation's CAs, in a file of their own (the config
 * map that the controller publishes them in: a CRL is public). A peer whose certificate a CRL of
 * its CA lists is refused (leaf only: the CAs are the controller's); so is one whose CA has no
 * CRL, and every peer once the CRL is past its nextUpdate (a controller stopped for long): no CRL,
 * no new connection (fail closed). A CRL whose issuer is no CA of ca.crt is ignored (the files of
 * a rotation may arrive one before the other); so is one that is not signed by its CA, has no
 * nextUpdate, or is past it. Each CA of ca.crt keeps the CRL it had (by the SHA-256 of its
 * certificate) if the new file has none usable, or an older one (a lower CRL number, compared
 * whatever its width): a file cannot take a CA back to an earlier CRL while the process runs.
 * What the file of the CRLs has wrong is reported, and keeps nothing else back: the certificate,
 * its key and ca.crt of the new context are used all the same (the kubelet updates the job's
 * secret and the config map of the CRLs independently anyway). A PE that starts needs a usable
 * CRL; a restarted one accepts any valid CRL (the controller never publishes a lower number).
 *
 * The files are read again, for new connections, when they change (a renewal of the
 * certificate, a rotation of the CA, a new CRL): the context checks them at most every
 * RELOAD_SECONDS (CLOCK_MONOTONIC), when a connection is made and when refresh() is called (the
 * receivers' acceptors and the senders' heartbeat thread call it). Each new context has a new
 * generation: the connections established with an earlier one check their peer again
 * (stillTrusted()), and are closed if it no longer verifies (revoked, expired, of a CA that left
 * ca.crt); their sender connects again. Files that cannot be read, a key that is not the
 * certificate's, or a certificate of another job than the PE's own keep the previous context
 * (and are reported); without any, no connection is made (fail closed).
 */
class TlsContext
{
  public:
    /** The URI scheme and prefix of the identities. */
    static const char* const URI_PREFIX;

    /** How often, at most, the files are checked for a change. */
    static const int RELOAD_SECONDS = 10;

    /**
     * Use the files of the directory, for the installation: read them now; and the CRLs of the
     * file, if one is given (none: no revocation, the transport's tools and tests).
     * @throws SecureLocationError if they cannot be read, or the key is not the certificate's
     */
    static void configure(const std::string& directory,
                          const std::string& installation,
                          const std::string& crlFile = std::string());

    /**
     * Use the files of the directory, for the installation, in a PE of the job, and the CRLs of
     * the file: read them now.
     * @throws SecureLocationError if they cannot be read, the key is not the certificate's, the
     * certificate does not name the job (the secret of another job), or there is no usable CRL
     */
    static void configure(const std::string& directory,
                          const std::string& installation,
                          uint64_t ownJob,
                          const std::string& crlFile);

    /** Whether configure() was called. */
    static bool isConfigured();

    /** The installation that the peers must belong to. */
    static std::string getInstallation();

    /** Whether the peers' certificates are checked against CRLs. */
    static bool checksRevocation();

    /**
     * A new TLS connection, of the current context (read again if the files changed): the
     * caller frees it.
     * @param generation if not null: the generation of the context
     * @throws SecureResourceError if there is no context
     */
    static SSL* newConnection(uint64_t* generation = nullptr);

    /**
     * Read the files again if they changed, and the last check is RELOAD_SECONDS old.
     * @return the generation of the current context: it grows with each new one (0: none)
     */
    static uint64_t refresh();

    /** The generation of the current context, without reading the files (0: none). */
    static uint64_t generation();

    /**
     * Whether a peer's certificate, verified at its handshake with an earlier context, verifies
     * with the current one: it chains to a CA of ca.crt, is valid now, and no CRL lists it. A
     * CRL that is missing or out of date is not the peer's doing: it refuses new connections,
     * not those there are.
     * @param peer the peer's certificate
     * @param peerIsServer whether the peer is the server of the connection (the receiver)
     * @param why why not, otherwise
     */
    static bool stillTrusted(X509* peer, bool peerIsServer, std::string& why);

    /**
     * The job that the verified certificate of the peer of a connection names.
     * @param ssl the connection, after its handshake
     * @param jobId the job's ID, if it names one of the installation
     * @param why why not, otherwise
     * @return whether the peer's certificate names a job of the installation
     */
    static bool peerJob(SSL* ssl, uint64_t& jobId, std::string& why);

    /**
     * Parse an identity URI.
     * @param uid if not null: the job's UID, if the URI has one (empty otherwise)
     * @return whether it is an identity of a job of the installation
     */
    static bool parseJobUri(const std::string& uri,
                            const std::string& installation,
                            uint64_t& jobId,
                            std::string* uid = nullptr);

    /** The error of the last OpenSSL call of this thread, with its reason, and clear them. */
    static std::string lastError();

    /** Forget the configuration (tests). */
    static void reset();
};

UTILS_NAMESPACE_END

#endif
