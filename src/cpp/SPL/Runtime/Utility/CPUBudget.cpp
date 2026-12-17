/*
 * SPDX-License-Identifier: Apache-2.0
 */

#include <SPL/Runtime/Utility/CPUBudget.h>

#include <sched.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <cstdlib>
#include <fstream>
#include <sstream>

namespace SPL {

namespace {

bool isDirectory(const std::string& path)
{
    struct stat st;
    return ::stat(path.c_str(), &st) == 0 && S_ISDIR(st.st_mode);
}

bool readFile(const std::string& path, std::string& content)
{
    std::ifstream in(path);
    if (!in) {
        return false;
    }
    std::ostringstream s;
    s << in.rdbuf();
    content = s.str();
    return true;
}

// cgroup v2 cpu.max: "max 100000" or "150000 100000" (quota and period in microseconds)
double quotaV2(const std::string& dir)
{
    std::string content;
    if (!readFile(dir + "/cpu.max", content)) {
        return 0;
    }
    std::istringstream in(content);
    std::string quota;
    double period = 0;
    if (!(in >> quota >> period) || quota == "max" || period <= 0) {
        return 0;
    }
    double q = std::strtod(quota.c_str(), nullptr);
    return q > 0 ? q / period : 0;
}

// cgroup v1: cpu.cfs_quota_us ("-1": none) and cpu.cfs_period_us
double quotaV1(const std::string& dir)
{
    std::string quota, period;
    if (!readFile(dir + "/cpu.cfs_quota_us", quota) ||
        !readFile(dir + "/cpu.cfs_period_us", period)) {
        return 0;
    }
    double q = std::strtod(quota.c_str(), nullptr);
    double p = std::strtod(period.c_str(), nullptr);
    return q > 0 && p > 0 ? q / p : 0;
}

// The smallest quota of the cgroup at mount + path and of those above it, up to the mount's
// root. If the path is not under the mount, from the mount's root.
double smallestQuota(const std::string& mount,
                     std::string path,
                     double (*quota)(const std::string&))
{
    if (!isDirectory(mount)) {
        return 0;
    }
    while (!path.empty() && path != "/" && !isDirectory(mount + path)) {
        path = path.substr(0, path.rfind('/'));
    }
    double smallest = 0;
    while (true) {
        double q = quota(mount + (path == "/" ? "" : path));
        if (q > 0 && (smallest == 0 || q < smallest)) {
            smallest = q;
        }
        if (path.empty() || path == "/") {
            break;
        }
        path = path.substr(0, path.rfind('/'));
    }
    return smallest;
}

}

double cgroupCPUQuota(const std::string& cgroupRoot, const std::string& procSelfCgroup)
{
    // Lines "hierarchy-ID:controllers:path"; cgroup v2 has the ID 0 and no controllers.
    double smallest = 0;
    std::istringstream lines(procSelfCgroup);
    std::string line;
    while (std::getline(lines, line)) {
        std::string::size_type a = line.find(':');
        std::string::size_type b = a == std::string::npos ? a : line.find(':', a + 1);
        if (b == std::string::npos) {
            continue;
        }
        std::string id = line.substr(0, a);
        std::string controllers = line.substr(a + 1, b - a - 1);
        std::string path = line.substr(b + 1);
        double q = 0;
        if (id == "0" && controllers.empty()) {
            q = smallestQuota(cgroupRoot, path, quotaV2);
        } else {
            std::istringstream names(controllers);
            std::string name;
            bool cpu = false;
            while (std::getline(names, name, ',')) {
                cpu = cpu || name == "cpu";
            }
            if (cpu) {
                q = smallestQuota(cgroupRoot + "/cpu", path, quotaV1);
                if (q == 0) {
                    q = smallestQuota(cgroupRoot + "/" + controllers, path, quotaV1);
                }
            }
        }
        if (q > 0 && (smallest == 0 || q < smallest)) {
            smallest = q;
        }
    }
    return smallest;
}

double cpuBudget(double affinityCPUs, double quotaCPUs)
{
    double budget = quotaCPUs > 0 ? std::min(affinityCPUs, quotaCPUs) : affinityCPUs;
    return std::max(1.0, budget);
}

double processCPUBudget()
{
    // Without an affinity mask (sched_getaffinity fails, e.g. with more CPUs than a cpu_set_t
    // holds), the CPUs online: a budget of 1 would keep elasticity from trying any new count.
    long online = ::sysconf(_SC_NPROCESSORS_ONLN);
    double affinity = online > 0 ? static_cast<double>(online) : 1;
    cpu_set_t cpus;
    CPU_ZERO(&cpus);
    if (sched_getaffinity(0, sizeof(cpu_set_t), &cpus) == 0 && CPU_COUNT(&cpus) > 0) {
        affinity = CPU_COUNT(&cpus);
    }
    std::string self;
    double quota = readFile("/proc/self/cgroup", self) ? cgroupCPUQuota("/sys/fs/cgroup", self) : 0;
    return cpuBudget(affinity, quota);
}

}
