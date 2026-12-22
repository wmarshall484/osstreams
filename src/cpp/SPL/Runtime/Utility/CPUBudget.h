/*
 * SPDX-License-Identifier: Apache-2.0
 */

#ifndef SPL_RUNTIME_UTILITY_CPU_BUDGET_H
#define SPL_RUNTIME_UTILITY_CPU_BUDGET_H

#include <string>

namespace SPL {

/// The CPUs that this process may keep busy: the CPUs in its affinity mask, at most its cgroup's
/// CPU quota (cgroupCPUQuota), at least 1. Fractional: a quota of 1.5 CPUs gives 1.5.
double processCPUBudget();

/// The budget for a process with affinityCPUs CPUs in its affinity mask and a cgroup CPU quota of
/// quotaCPUs (0: none): min(affinityCPUs, quotaCPUs), at least 1.
double cpuBudget(double affinityCPUs, double quotaCPUs);

/// The CPU quota, in CPUs, of the cgroup of a process whose /proc/self/cgroup reads
/// procSelfCgroup, with the cgroup file systems mounted under cgroupRoot (normally
/// /sys/fs/cgroup): the smallest of the quotas of its cgroup and of the cgroups above it, from
/// cgroup v2's cpu.max ("max" means none) and cgroup v1's cpu.cfs_quota_us / cpu.cfs_period_us
/// (-1 means none). 0 if there is none. A cgroup path that is not under the mount (a container
/// whose cgroup is mounted as the root) is looked up from the mount's root.
double cgroupCPUQuota(const std::string& cgroupRoot, const std::string& procSelfCgroup);

}

#endif /* SPL_RUNTIME_UTILITY_CPU_BUDGET_H */
