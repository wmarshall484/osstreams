/*
 * SPDX-License-Identifier: Apache-2.0
 */

#pragma once

#include <K8S/K8STypes.h>
#include <cstdlib>
#include <curl/curl.h>
#include <string>

K8S_NAMESPACE_BEGIN

/*
 * TLS of the REST APIs of the controller (streams-api.<namespace>:10000) and of the consistent
 * region operators (streams-<job>-consistentregion-api.<namespace>.svc:10000). When TLS is on, the
 * controller mounts the CA's certificate (no key) into the PE pod and names it in
 * STREAMS_TLS_CA_FILE: the PE then calls the APIs with HTTPS, trusts that CA only (not the
 * system's), and checks that the server's certificate names the host it dials. Without it (TLS
 * turned off in the chart, or a pod of a controller without TLS), plain HTTP. Header-only: the name
 * service of libstreams-runtime uses it too. Not on the per-tuple path: control-plane requests
 * only.
 */

/* The CA file, read once: empty when TLS is off. */
inline std::string const& restCaFile()
{
    static const std::string file = [] {
        const char* env = std::getenv("STREAMS_TLS_CA_FILE");
        return std::string(env == NULL ? "" : env);
    }();
    return file;
}

/* The scheme of the URLs of the REST APIs. */
inline std::string const& restScheme()
{
    static const std::string scheme = restCaFile().empty() ? "http://" : "https://";
    return scheme;
}

/*
 * Sets the TLS options of a request to a REST API: with TLS, HTTPS only (no other protocol, even
 * if a URL lacks the scheme), the CA file as the only trusted CA, the peer's certificate and its
 * host name verified. Nothing without TLS.
 */
inline void setRestTls(CURL* curl)
{
    std::string const& ca = restCaFile();
    if (ca.empty()) {
        return;
    }
    curl_easy_setopt(curl, CURLOPT_PROTOCOLS_STR, "https");
    curl_easy_setopt(curl, CURLOPT_CAINFO, ca.c_str());
    curl_easy_setopt(curl, CURLOPT_CAPATH, NULL);
    curl_easy_setopt(curl, CURLOPT_SSL_VERIFYPEER, 1L);
    curl_easy_setopt(curl, CURLOPT_SSL_VERIFYHOST, 2L);
    /*
     * The handles that live as long as the PE (subscriptions, consistent region) read the CA file
     * again after a minute, not a day: a new CA reaches them.
     */
    curl_easy_setopt(curl, CURLOPT_CA_CACHE_TIMEOUT, 60L);
}

K8S_NAMESPACE_END
