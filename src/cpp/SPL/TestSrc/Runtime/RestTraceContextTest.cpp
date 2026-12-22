/*
 * SPDX-License-Identifier: Apache-2.0
 */

// The trace context that a PE on Kubernetes sends with its requests to the controller's REST API
// (K8S/K8SRestTrace.h): the headers made of TRACEPARENT and TRACESTATE, which the controller sets
// in the PE's pod when telemetry is on. Malformed values (a wrong length, upper case, an ID of
// zeros, a line break that would add a header) give no header. Only the requests a PE sends once
// per event of its launch carry them, not its polls, lookups or completions.

#include "../Utility/UtlTestCommon.h"

#include <K8S/K8SRestTrace.h>
#include <UTILS/DistilleryApplication.h>

#include <cstdlib>
#include <iostream>
#include <string>

using namespace std;
using namespace Distillery;
using namespace K8S;

namespace {

const char* VALID = "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01";

}

class RestTraceContextTest : public DistilleryApplication
{
  public:
    virtual int run(const std::vector<std::string>& /*remains*/)
    {
        testTraceparent();
        testTracestate();
        testHeaders();
        testEnvironment();
        testRequests();
        cerr << "Success!" << endl;
        return 0;
    }

    void testTraceparent()
    {
        FASSERT(isRestTraceparent(VALID));
        // not sampled
        FASSERT(isRestTraceparent("00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-00"));
        // another version, a wrong length, upper case, separators, zero IDs, other characters
        FASSERT(!isRestTraceparent("01-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01"));
        FASSERT(!isRestTraceparent("00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-011"));
        FASSERT(!isRestTraceparent("00-0af7651916cd43dd8448eb211c80319-b7ad6b7169203331-01"));
        FASSERT(!isRestTraceparent("00-0AF7651916CD43DD8448EB211C80319C-b7ad6b7169203331-01"));
        FASSERT(!isRestTraceparent("00_0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01"));
        FASSERT(!isRestTraceparent("00-0af7651916cd43dd8448eb211c80319c_b7ad6b7169203331-01"));
        FASSERT(!isRestTraceparent("00-00000000000000000000000000000000-b7ad6b7169203331-01"));
        FASSERT(!isRestTraceparent("00-0af7651916cd43dd8448eb211c80319c-0000000000000000-01"));
        FASSERT(!isRestTraceparent("00-0af7651916cd43dd8448eb211c80319c-b7ad6b716920333g-01"));
        FASSERT(!isRestTraceparent(""));
        // a line break that would add a header of its own
        FASSERT(!isRestTraceparent("00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-0\n"));
        cerr << "traceparent: ok" << endl;
    }

    void testTracestate()
    {
        FASSERT(isRestTracestate("congo=t61rcWkgMzE,rojo=00f067aa0ba902b7"));
        FASSERT(!isRestTracestate(""));
        FASSERT(!isRestTracestate("a=b\r\nAuthorization: Bearer x"));
        FASSERT(!isRestTracestate(std::string(513, 'a')));
        FASSERT(isRestTracestate(std::string(512, 'a')));
        cerr << "tracestate: ok" << endl;
    }

    void testHeaders()
    {
        auto h = restTraceHeaders(VALID, NULL);
        FASSERT(h.size() == 1);
        FASSERT(h[0] == std::string("traceparent: ") + VALID);
        h = restTraceHeaders(VALID, "rojo=00f067aa0ba902b7");
        FASSERT(h.size() == 2);
        FASSERT(h[1] == "tracestate: rojo=00f067aa0ba902b7");
        // a tracestate without a valid traceparent, or an invalid one: none
        FASSERT(restTraceHeaders(NULL, "rojo=00f067aa0ba902b7").empty());
        FASSERT(restTraceHeaders("garbage", "rojo=00f067aa0ba902b7").empty());
        h = restTraceHeaders(VALID, "a=b\nc");
        FASSERT(h.size() == 1);
        cerr << "headers: ok" << endl;
    }

    void testEnvironment()
    {
        // what a PE reads once, from its pod's environment
        FASSERT(::setenv("TRACEPARENT", VALID, 1) == 0);
        FASSERT(::setenv("TRACESTATE", "rojo=00f067aa0ba902b7", 1) == 0);
        auto const& h = restTraceHeaders();
        FASSERT(h.size() == 2);
        FASSERT(h[0] == std::string("traceparent: ") + VALID);
        // read once: later changes do not matter
        FASSERT(::unsetenv("TRACEPARENT") == 0);
        FASSERT(restTraceHeaders().size() == 2);
        cerr << "environment: ok" << endl;
    }

    void testRequests()
    {
        // once per event of the launch: traced
        FASSERT(isTracedRestRequest(RestRequest::Connectivity));
        FASSERT(isTracedRestRequest(RestRequest::Registration));
        // repeated for as long as the PE runs, in loops, or as often as the application likes:
        // never, or the launch's trace would grow without end
        FASSERT(!isTracedRestRequest(RestRequest::Lookup));
        FASSERT(!isTracedRestRequest(RestRequest::Poll));
        FASSERT(!isTracedRestRequest(RestRequest::ConsistentRegion));
        FASSERT(!isTracedRestRequest(RestRequest::ImportExport));
        cerr << "requests: ok" << endl;
    }
};

MAIN_APP(RestTraceContextTest)
