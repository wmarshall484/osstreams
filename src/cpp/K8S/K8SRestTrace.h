/*
 * SPDX-License-Identifier: Apache-2.0
 */

#pragma once

#include <K8S/K8STypes.h>
#include <cstdlib>
#include <curl/curl.h>
#include <string>
#include <vector>

K8S_NAMESPACE_BEGIN

/*
 * The trace context of the PE's launch. With the chart's telemetry on, the controller gives the PE
 * pod the W3C trace context of the span of its launch (streams.pe.launch) in TRACEPARENT, and
 * TRACESTATE if it has one: OpenTelemetry's environment carrier. The PE sends it, as the headers
 * traceparent and tracestate, with its requests to the controller's REST API (connectivity, name
 * service, import/export), so that the controller's spans of these requests join the launch's
 * trace. The PE exports no span of its own: its requests are children of the launch. Not with the
 * polls (subscriptions every minute, the consistent region operator's notifications every 5 s) nor
 * with the requests to the consistent region operator (one per checkpoint): they would grow the
 * launch's trace for as long as the PE runs. Without TRACEPARENT (telemetry off), nothing.
 *
 * Header-only: the name service of libstreams-runtime uses it too. Not on the per-tuple path:
 * control-plane requests only.
 */

/*
 * A traceparent of version 00 (W3C Trace Context): 00-<trace ID, 32 hex>-<parent ID, 16 hex>-
 * <flags, 2 hex>, in lower case, neither ID all zeros.
 */
inline bool isRestTraceparent(std::string const& value)
{
    if (value.size() != 55 || value.compare(0, 3, "00-") != 0 || value[35] != '-' ||
        value[52] != '-') {
        return false;
    }
    bool traceZero = true;
    bool parentZero = true;
    for (std::string::size_type i = 3; i < 55; ++i) {
        if (i == 35 || i == 52) {
            continue;
        }
        const char c = value[i];
        if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
            return false;
        }
        if (c != '0') {
            if (i < 35) {
                traceZero = false;
            } else if (i < 52) {
                parentZero = false;
            }
        }
    }
    return !traceZero && !parentZero;
}

/*
 * A tracestate that may go into a header: at most 512 characters, printable ASCII (no control
 * character, so no line break).
 */
inline bool isRestTracestate(std::string const& value)
{
    if (value.empty() || value.size() > 512) {
        return false;
    }
    for (std::string::size_type i = 0; i < value.size(); ++i) {
        const unsigned char c = static_cast<unsigned char>(value[i]);
        if (c < 0x20 || c > 0x7e) {
            return false;
        }
    }
    return true;
}

/*
 * The headers of a trace context: none if traceparent is missing or invalid, tracestate only with
 * a valid traceparent and if it is valid itself.
 */
inline std::vector<std::string> restTraceHeaders(const char* traceparent, const char* tracestate)
{
    std::vector<std::string> headers;
    if (traceparent == NULL || !isRestTraceparent(traceparent)) {
        return headers;
    }
    headers.push_back(std::string("traceparent: ") + traceparent);
    if (tracestate != NULL && isRestTracestate(tracestate)) {
        headers.push_back(std::string("tracestate: ") + tracestate);
    }
    return headers;
}

/* The headers of the PE's trace context, read once from TRACEPARENT and TRACESTATE. */
inline std::vector<std::string> const& restTraceHeaders()
{
    static const std::vector<std::string> headers =
      restTraceHeaders(std::getenv("TRACEPARENT"), std::getenv("TRACESTATE"));
    return headers;
}

/*
 * Appends the PE's trace context to a list of headers for CURLOPT_HTTPHEADER (NULL: a new list),
 * and returns the list; the list unchanged when there is none, or no memory.
 */
inline curl_slist* appendRestTraceContext(curl_slist* headers)
{
    for (std::string const& header : restTraceHeaders()) {
        curl_slist* result = curl_slist_append(headers, header.c_str());
        if (result == NULL) {
            return headers;
        }
        headers = result;
    }
    return headers;
}

K8S_NAMESPACE_END
