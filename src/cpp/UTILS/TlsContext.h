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
 * The files are read again, for new connections, when they change (a renewal of the
 * certificate, a rotation of the CA): the context checks them at most every RELOAD_SECONDS
 * (CLOCK_MONOTONIC). Connections already established keep their session: they are not
 * verified again when a CA leaves ca.crt or a certificate expires, and last until a PE ends
 * them (it ends, is launched again, or its peer goes away). Files that cannot be read, a key
 * that is not the certificate's, or a certificate of another job than the PE's own keep the
 * previous context (and are reported); without any, no connection is made (fail closed).
 */
class TlsContext
{
  public:
    /** The URI scheme and prefix of the identities. */
    static const char* const URI_PREFIX;

    /** How often, at most, the files are checked for a change. */
    static const int RELOAD_SECONDS = 10;

    /**
     * Use the files of the directory, for the installation: read them now.
     * @throws SecureLocationError if they cannot be read, or the key is not the certificate's
     */
    static void configure(const std::string& directory, const std::string& installation);

    /**
     * Use the files of the directory, for the installation, in a PE of the job: read them now.
     * @throws SecureLocationError if they cannot be read, the key is not the certificate's, or
     * the certificate does not name the job (the secret of another job)
     */
    static void configure(const std::string& directory,
                          const std::string& installation,
                          uint64_t ownJob);

    /** Whether configure() was called. */
    static bool isConfigured();

    /** The installation that the peers must belong to. */
    static std::string getInstallation();

    /**
     * A new TLS connection, of the current context (read again if the files changed): the
     * caller frees it.
     * @throws SecureResourceError if there is no context
     */
    static SSL* newConnection();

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
