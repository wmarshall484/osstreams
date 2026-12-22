/*
 * SPDX-License-Identifier: Apache-2.0
 */

// The CPU budget of thread elasticity's limit (Runtime/Utility/CPUBudget.h): cgroup v2 and v1 CPU
// quotas read from cgroup file systems that the test writes into a temporary directory.

#include "../Utility/UtlTestCommon.h"

#include <SPL/Runtime/Utility/CPUBudget.h>
#include <UTILS/DistilleryApplication.h>

#include <cmath>
#include <cstdlib>
#include <fstream>
#include <iostream>
#include <sys/stat.h>

using namespace std;
using namespace SPL;
using namespace Distillery;

namespace {

bool near(double a, double b)
{
    return std::fabs(a - b) < 1e-9;
}

class Fixture
{
  public:
    Fixture()
    {
        char tmpl[] = "/tmp/cpu-budget-test.XXXXXX";
        char* d = ::mkdtemp(tmpl);
        FASSERT(d != NULL);
        root_ = d;
    }
    ~Fixture()
    {
        int rc = ::system(("rm -rf '" + root_ + "'").c_str());
        (void)rc;
    }

    // writes content to root/path, creating the directories on the way
    void write(const string& path, const string& content)
    {
        string dir = root_;
        string::size_type pos = 0, next;
        while ((next = path.find('/', pos)) != string::npos) {
            dir += "/" + path.substr(pos, next - pos);
            ::mkdir(dir.c_str(), 0755);
            pos = next + 1;
        }
        ofstream out(root_ + "/" + path);
        out << content;
    }

    void mkdir(const string& path) { write(path + "/.keep", ""); }

    const string& root() const { return root_; }

  private:
    string root_;
};

}

class CpuBudgetTest : public DistilleryApplication
{
  public:
    virtual int run(const std::vector<std::string>& /*remains*/)
    {
        testBudget();
        testV2();
        testV1();
        cerr << "Success!" << endl;
        return 0;
    }

    void testBudget()
    {
        FASSERT(near(cpuBudget(4, 0), 4));
        FASSERT(near(cpuBudget(4, 0.5), 1));
        FASSERT(near(cpuBudget(2, 3), 2));
        FASSERT(near(cpuBudget(8, 2.5), 2.5));
        FASSERT(near(cpuBudget(3, 3), 3));
        FASSERT(processCPUBudget() >= 1);
        cerr << "budget: ok, this process: " << processCPUBudget() << endl;
    }

    void testV2()
    {
        {
            // a container with its own cgroup namespace: its cgroup is the mount's root
            Fixture f;
            f.write("cgroup.controllers", "cpu memory\n");
            f.write("cpu.max", "300000 100000\n");
            FASSERT(near(cgroupCPUQuota(f.root(), "0::/\n"), 3));
            f.write("cpu.max", "max 100000\n");
            FASSERT(near(cgroupCPUQuota(f.root(), "0::/\n"), 0));
            f.write("cpu.max", "50000 100000\n");
            FASSERT(near(cgroupCPUQuota(f.root(), "0::/\n"), 0.5));
        }
        {
            // a nested cgroup: the smallest quota of it and the cgroups above it
            Fixture f;
            f.write("kubepods/pod1/cpu.max", "150000 100000\n");
            f.write("kubepods/pod1/c1/cpu.max", "max 100000\n");
            f.write("kubepods/cpu.max", "max 100000\n");
            FASSERT(near(cgroupCPUQuota(f.root(), "0::/kubepods/pod1/c1\n"), 1.5));
            f.write("kubepods/pod1/c1/cpu.max", "100000 100000\n");
            FASSERT(near(cgroupCPUQuota(f.root(), "0::/kubepods/pod1/c1\n"), 1));
            // no quota anywhere
            FASSERT(near(cgroupCPUQuota(f.root(), "0::/other\n"), 0));
        }
        {
            // a path that is not under the mount: looked up from the mount's root
            Fixture f;
            f.write("cpu.max", "200000 100000\n");
            FASSERT(near(cgroupCPUQuota(f.root(), "0::/docker/abc\n"), 2));
        }
        {
            // a malformed file, and no cgroup file system at all
            Fixture f;
            f.write("cpu.max", "garbage\n");
            FASSERT(near(cgroupCPUQuota(f.root(), "0::/\n"), 0));
            FASSERT(near(cgroupCPUQuota(f.root() + "/missing", "0::/\n"), 0));
            FASSERT(near(cgroupCPUQuota(f.root(), ""), 0));
        }
        cerr << "cgroup v2: ok" << endl;
    }

    void testV1()
    {
        {
            // docker on cgroup v1: the container's cgroup is mounted as the root of cpu/
            Fixture f;
            f.write("cpu/cpu.cfs_quota_us", "300000\n");
            f.write("cpu/cpu.cfs_period_us", "100000\n");
            const char* self = "9:name=systemd:/docker/abc\n"
                               "2:cpuacct:/docker/abc\n"
                               "1:cpu:/docker/abc\n"
                               "0::/docker/abc\n";
            FASSERT(near(cgroupCPUQuota(f.root(), self), 3));
            // a quota below one CPU stays fractional
            f.write("cpu/cpu.cfs_quota_us", "50000\n");
            FASSERT(near(cgroupCPUQuota(f.root(), self), 0.5));
            FASSERT(near(cpuBudget(4, cgroupCPUQuota(f.root(), self)), 1));
            // no quota
            f.write("cpu/cpu.cfs_quota_us", "-1\n");
            FASSERT(near(cgroupCPUQuota(f.root(), self), 0));
        }
        {
            // cpu and cpuacct mounted together, a nested cgroup
            Fixture f;
            f.write("cpu,cpuacct/cpu.cfs_quota_us", "-1\n");
            f.write("cpu,cpuacct/cpu.cfs_period_us", "100000\n");
            f.write("cpu,cpuacct/a/cpu.cfs_quota_us", "250000\n");
            f.write("cpu,cpuacct/a/cpu.cfs_period_us", "100000\n");
            f.mkdir("cpu,cpuacct/a/b");
            FASSERT(near(cgroupCPUQuota(f.root(), "3:cpu,cpuacct:/a/b\n"), 2.5));
        }
        cerr << "cgroup v1: ok" << endl;
    }
};

MAIN_APP(CpuBudgetTest)
