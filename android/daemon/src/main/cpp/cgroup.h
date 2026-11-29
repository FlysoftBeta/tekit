#ifndef TEKIT_CGROUP_H
#define TEKIT_CGROUP_H

/*
 * Moves the calling process out of every `pid_<n>` cgroup it inherited from its launcher into a
 * sibling group called `name` under the same `uid_<uid>` directory. init kills a stopped service
 * together with its whole process cgroup and setsid() does not change the cgroup, so the daemon
 * must leave it to outlive the command service. Mirrors CgroupDetach.kt in teksystemd.
 */
void tk_cgroup_detach(const char *name);

#endif
