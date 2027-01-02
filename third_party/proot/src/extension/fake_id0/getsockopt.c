#include <sys/socket.h>  /* SOL_SOCKET,SO_PEERCRED */
#include <sys/syscall.h> /* __NR_pidfd_open, __NR_pidfd_getfd, */
#include <unistd.h>      /* getuid(2), syscall(2), close(2), */
#include <stdio.h>       /* fopen(3), fgets(3), sscanf(3), snprintf(3), */
#include <errno.h>       /* E*, */
#include <linux/net.h>   /* SYS_GETSOCKOPT, */

#ifndef SO_PEERGROUPS
#define SO_PEERGROUPS 59
#endif

#include "tracee/reg.h"
#include "tracee/mem.h"
#include "extension/extension.h"
#include "extension/fake_id0/config.h"
#include "extension/fake_id0/getsockopt.h"
#include "extension/fake_id0/socket.h"

/**
 * Get fake_id0 Config for given pid
 *
 * If pid isn't under fake_id0 returns NULL
 */
static Config *get_fake_id_for_pid(pid_t pid)
{
	Tracee *tracee = get_tracee(NULL, pid, false);
	if (tracee == NULL)
		return NULL;
	Extension *extension = get_extension(tracee, fake_id0_callback);
	if (extension == NULL)
		return NULL;
	return talloc_get_type_abort(extension->config, Config);
}

/**
 * Tell whether the current syscall of @tracee is getsockopt(2), made
 * directly or through socketcall(2), that asks for the credentials or
 * the supplementary groups of the peer of a socket.  If so, the
 * address where they are reported is put in @optval, unless it is
 * NULL.
 */
bool is_peercred_getsockopt(const Tracee *tracee, word_t *optval)
{
	/* sockfd, level, optname, optval.  */
	word_t args[4];

	if (!get_socket_syscall_args(tracee, PR_getsockopt, SYS_GETSOCKOPT, args, 4))
		return false;

	if (args[1] != SOL_SOCKET
	    || (args[2] != SO_PEERCRED && args[2] != SO_PEERGROUPS))
		return false;

	if (optval != NULL)
		*optval = args[3];

	return true;
}

/**
 * Return the process at the other end of the socket @fd of @tracee,
 * as the kernel recorded it, or 0 if that can't be found out.
 */
static pid_t get_peer_pid(const Tracee *tracee, int fd)
{
	struct ucred cred;
	socklen_t size = sizeof(cred);
	pid_t pid = tracee->pid;
	char path[64];
	char line[64];
	FILE *status;
	int pidfd;
	int copy;

	/* pidfd_open(2) wants a process, and this may be one of its
	 * threads, which share its descriptors.  */
	pidfd = syscall(__NR_pidfd_open, pid, 0);
	if (pidfd < 0) {
		snprintf(path, sizeof(path), "/proc/%d/status", pid);
		status = fopen(path, "r");
		if (status == NULL)
			return 0;
		while (fgets(line, sizeof(line), status) != NULL) {
			if (sscanf(line, "Tgid: %d", &pid) == 1)
				break;
		}
		fclose(status);
		pidfd = syscall(__NR_pidfd_open, pid, 0);
		if (pidfd < 0)
			return 0;
	}

	copy = syscall(__NR_pidfd_getfd, pidfd, fd, 0);
	close(pidfd);
	if (copy < 0)
		return 0;

	pid = 0;
	if (getsockopt(copy, SOL_SOCKET, SO_PEERCRED, &cred, &size) == 0)
		pid = cred.pid;
	close(copy);
	return pid;
}

/**
 * Report the supplementary groups the peer of a socket pretends to
 * have, if it is a process of this PRoot that set them, as answer to
 * the getsockopt(2) of @tracee with the arguments @args.  D-Bus hands
 * them to polkit, which checks them against its rules.
 */
static void handle_peergroups_exit_end(Tracee *tracee, const word_t args[5])
{
	word_t result = peek_reg(tracee, CURRENT, SYSARG_RESULT);
	socklen_t size;
	socklen_t needed;
	Config *peer_config;
	pid_t peer;

	/* ERANGE: the host's groups didn't fit, the pretended ones may.  */
	if ((int) result != 0 && (int) result != -ERANGE)
		return;

	peer = get_peer_pid(tracee, (int) args[0]);
	peer_config = peer != 0 ? get_fake_id_for_pid(peer) : NULL;
	if (peer_config == NULL || !peer_config->has_groups)
		return;

	if (read_data(tracee, &size, args[4], sizeof(size)) < 0)
		return;

	needed = peer_config->ngroups * sizeof(gid_t);
	if (size < needed) {
		poke_reg(tracee, SYSARG_RESULT, (word_t) -ERANGE);
	}
	else {
		if (needed != 0
		    && write_data(tracee, args[3], peer_config->groups, needed) < 0)
			return;
		poke_reg(tracee, SYSARG_RESULT, 0);
	}
	(void) write_data(tracee, args[4], &needed, sizeof(needed));
}

int handle_getsockopt_exit_end(Tracee *tracee) {
	word_t cred_addr;
	/* sockfd, level, optname, optval, optlen.  */
	word_t args[5];

	if (get_socket_syscall_args(tracee, PR_getsockopt, SYS_GETSOCKOPT, args, 5)
	    && args[1] == SOL_SOCKET && args[2] == SO_PEERGROUPS) {
		handle_peergroups_exit_end(tracee, args);
		return 0;
	}

	if (peek_reg(tracee, CURRENT, SYSARG_RESULT) == 0
	    && is_peercred_getsockopt(tracee, &cred_addr)) {
		struct ucred cred;
		int status = read_data(tracee, &cred, cred_addr, sizeof(struct ucred));
		if (status) return 0;
		Config *peer_config = get_fake_id_for_pid(cred.pid);
		/* A peer under another PRoot instance (or none) that runs
		 * as our real uid is the same user: report it with this
		 * tracee's own fake ids, as the tracee's getuid() does.  */
		if (peer_config == NULL && cred.uid == getuid())
			peer_config = get_fake_id_for_pid(tracee->pid);
		if (peer_config == NULL) return 0;
		cred.uid = peer_config->euid;
		cred.gid = peer_config->egid;
		write_data(tracee, cred_addr, &cred, sizeof(struct ucred));
	}
	return 0;
}
