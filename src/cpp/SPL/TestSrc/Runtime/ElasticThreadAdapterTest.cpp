/*
 * SPDX-License-Identifier: Apache-2.0
 */

// Thread elasticity's decisions (ElasticThreadAdapter) with a limit from the CPUs that the PE left
// idle: a level that was not measured yet may be at most the limit, a level that was measured, and
// measured better, may always be taken again.

#include "../Utility/UtlTestCommon.h"

#include <SPL/Runtime/ProcessingElement/ElasticThreadAdapter.h>
#include <UTILS/DistilleryApplication.h>

#include <functional>
#include <iostream>

using namespace std;
using namespace SPL;
using namespace Distillery;

namespace {

// The adapter with the host-wide CPU check (/proc/stat) answered by the test.
class TestAdapter : public ElasticThreadAdapter
{
  public:
    bool cpuUsageAcceptable = true;

  protected:
    bool isCPUUsageAcceptable() { return cpuUsageAcceptable; }
};

// Runs the adaptation for periods periods from level; throughput(level) gives the throughput of a
// period, idleCPUs(level) the CPUs left idle. Returns the levels chosen, one per period.
vector<uint32_t> adapt(TestAdapter& a,
                       uint32_t level,
                       uint32_t maxThreads,
                       int periods,
                       const function<double(uint32_t)>& throughput,
                       const function<double(uint32_t)>& idleCPUs)
{
    vector<uint32_t> levels;
    for (int i = 0; i < periods; ++i) {
        bool loadChanged = false;
        uint32_t limit = ElasticThreadAdapter::threadLimit(idleCPUs(level), level, maxThreads);
        level = a.calculateThreads(throughput(level), loadChanged, limit);
        levels.push_back(level);
    }
    return levels;
}

string str(const vector<uint32_t>& v)
{
    string s;
    for (uint32_t x : v) {
        s += (s.empty() ? "" : " ") + to_string(x);
    }
    return s;
}

}

class ElasticThreadAdapterTest : public DistilleryApplication
{
  public:
    virtual int run(const std::vector<std::string>& /*remains*/)
    {
        testThreadLimit();
        testUntriedLevelBlocked();
        testMeasuredLevelTakenAgain();
        cerr << "Success!" << endl;
        return 0;
    }

    // One thread more per idle CPU, a CPU counting from a quarter idle, at most the maximum.
    void testThreadLimit()
    {
        FASSERT(ElasticThreadAdapter::threadLimit(0.0, 2, 3) == 2);
        FASSERT(ElasticThreadAdapter::threadLimit(0.03, 2, 3) == 2);
        FASSERT(ElasticThreadAdapter::threadLimit(0.25, 2, 3) == 2);
        FASSERT(ElasticThreadAdapter::threadLimit(0.3, 2, 3) == 3);
        FASSERT(ElasticThreadAdapter::threadLimit(0.64, 2, 3) == 3);
        FASSERT(ElasticThreadAdapter::threadLimit(1.3, 2, 8) == 4);
        FASSERT(ElasticThreadAdapter::threadLimit(5.0, 2, 3) == 3);
        FASSERT(ElasticThreadAdapter::threadLimit(-0.2, 6, 8) == 6);
        cerr << "threadLimit: ok" << endl;
    }

    // elastic_adapt: min 2, max 3, 2 threads; queue elasticity untrusted the levels above (as
    // adjustingDone does when it turned queues on). With the CPUs busy, the untried third thread
    // is not taken; with a CPU idle, it is.
    void testUntriedLevelBlocked()
    {
        auto throughput = [](uint32_t) { return 1.5e6; };
        {
            TestAdapter a;
            a.initialize(2, 3, 2);
            a.untrustAbove();
            vector<uint32_t> levels = adapt(a, 2, 3, 6, throughput, [](uint32_t) { return 0.03; });
            cerr << "busy CPUs: " << str(levels) << endl;
            for (uint32_t l : levels) {
                FASSERT(l == 2);
            }
        }
        {
            TestAdapter a;
            a.initialize(2, 3, 2);
            a.untrustAbove();
            vector<uint32_t> levels = adapt(a, 2, 3, 1, throughput, [](uint32_t) { return 0.64; });
            cerr << "a CPU idle: " << str(levels) << endl;
            FASSERT(levels[0] == 3);
        }
    }

    // threads=8 on a PE whose CPUs other threads keep busy (no CPU idle at any level), 8 threads
    // better than 6 (the scheduler threads block on I/O). The first decision goes to 6, an
    // untried level below; 8 was measured, and measured better, so the adapter goes back to it
    // although the limit is 6, and stays there.
    void testMeasuredLevelTakenAgain()
    {
        TestAdapter a;
        a.initialize(2, 8, 8);
        auto throughput = [](uint32_t level) { return level >= 8 ? 100.0 : 60.0 + 3 * level; };
        vector<uint32_t> levels = adapt(a, 8, 8, 6, throughput, [](uint32_t) { return 0.0; });
        cerr << "measured level: " << str(levels) << endl;
        FASSERT(levels[0] == 6);
        FASSERT(levels[1] == 8);
        for (size_t i = 1; i < levels.size(); ++i) {
            FASSERT(levels[i] == 8);
        }
    }
};

MAIN_APP(ElasticThreadAdapterTest)
