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
 * The REST APIs of the controller (streams-api.<namespace>:10000) and of the consistent region
 * operators want "Authorization: Bearer <token>" with every request. The token is
 * STREAMS_API_TOKEN, which the controller gives the PE pod from its job's token secret (the job's
 * own token, which the APIs accept for this job's resources only); the bootstrap keeps it.
 * Header-only: the name service of libstreams-runtime uses it too.
 */

/*
 * The header, read once: empty, and an error traced, when the PE has no token, or one that is not
 * a bearer token (RFC 6750: letters, digits, -._~+/ then =), which must not reach a header. White
 * space around the token is ignored. The token is never traced.
 */
inline std::string const& restAuthorizationHeader()
{
    static const std::string header = [] {
        const char* env = std::getenv("STREAMS_API_TOKEN");
        std::string token = env == NULL ? "" : env;
        const char* space = " \t\n\v\f\r";
        const std::string::size_type first = token.find_first_not_of(space);
        if (first == std::string::npos) {
            SPCDBG(L_ERROR, "STREAMS_API_TOKEN is not set: the REST API will refuse this PE",
                   DEBUG_NAMESPACE_QUALIFIER K8S_GENERAL);
            return std::string();
        }
        token = token.substr(first, token.find_last_not_of(space) - first + 1);
        const std::string::size_type end = token.find_last_not_of('=');
        const bool valid =
          end != std::string::npos &&
          token.find_first_not_of("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
                                  "0123456789-._~+/") > end;
        if (!valid) {
            SPCDBG(L_ERROR,
                   "STREAMS_API_TOKEN is not a bearer token: the REST API will refuse this PE",
                   DEBUG_NAMESPACE_QUALIFIER K8S_GENERAL);
            return std::string();
        }
        return "Authorization: Bearer " + token;
    }();
    return header;
}

/*
 * Appends the header to a list of headers for CURLOPT_HTTPHEADER (NULL: a new list), and returns
 * the list; the list unchanged when there is no header to add, or no memory.
 */
inline curl_slist* appendRestAuthorization(curl_slist* headers)
{
    std::string const& header = restAuthorizationHeader();
    if (header.empty()) {
        return headers;
    }
    curl_slist* result = curl_slist_append(headers, header.c_str());
    return result != NULL ? result : headers;
}

K8S_NAMESPACE_END
