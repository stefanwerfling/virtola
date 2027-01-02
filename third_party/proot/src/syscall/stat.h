#ifndef SYSCALL_STAT_H
#define SYSCALL_STAT_H

#include <stdbool.h>
#include <limits.h>     /* PATH_MAX, */
#include <sys/stat.h>   /* struct stat, */

#include "tracee/tracee.h"

/* Passed to the extensions with the STAT_SYSCALL event.  */
struct stat_syscall_state {
	/* The host path of the file, or "" when the tracee asked about
	 * its descriptor @fd.  */
	char host_path[PATH_MAX];
	int fd;

	/* What the host reported; what the tracee will get.  */
	struct stat stat_buf;
};

extern bool answer_stat_at_enter(Tracee *tracee, int status);

#endif /* SYSCALL_STAT_H */
