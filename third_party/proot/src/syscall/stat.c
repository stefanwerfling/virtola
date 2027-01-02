/* -*- c-set-style: "K&R"; c-basic-offset: 8 -*-
 *
 * This file is part of PRoot.
 *
 * This program is free software; you can redistribute it and/or
 * modify it under the terms of the GNU General Public License as
 * published by the Free Software Foundation; either version 2 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU
 * General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program; if not, write to the Free Software
 * Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston, MA
 * 02110-1301 USA.
 */

/*
 * fake_id0 and link2symlink adjust what stat(2) and statx(2) report
 * -- the owner, the number of links -- at the exit stage of these
 * syscalls.  That stage is a second stop of the tracee, which costs
 * about as much as the first one, and programs make lots of these
 * calls: looking up icons, Linux Mint's Software Manager makes some
 * 750000 while it builds its cache.  So PRoot makes the call itself
 * at the enter stage, on the host path it has just translated, lets
 * the extensions adjust the result, writes it to the tracee and
 * voids the syscall: no exit stage follows.
 *
 * Only where this spares that stage (with seccomp, and an avoider the
 * kernel cancels), and only where the result is the kernel's own:
 * paths under /proc are left to the kernel, since PRoot itself is not
 * the process that "self" and "thread-self" name there.
 *
 * The directories that fake_id0 opened up for root on the way (see
 * override_permissions()) get their mode back at the next stop of the
 * tracee, rather than at the exit stage, as after any syscall that has
 * none.
 */

#include <errno.h>        /* E*, */
#include <fcntl.h>        /* AT_*, */
#include <stdio.h>        /* snprintf(3), */
#include <stdlib.h>       /* getenv(3), */
#include <string.h>       /* strncmp(3), */
#include <unistd.h>       /* syscall(2), */
#include <sys/stat.h>     /* fstatat(2), */
#include <sys/syscall.h>  /* SYS_statx, */
#include <sys/uio.h>      /* process_vm_writev(2), */

#include "syscall/stat.h"
#include "syscall/syscall.h"
#include "syscall/sysnum.h"
#include "tracee/statx.h"
#include "tracee/mem.h"
#include "tracee/reg.h"
#include "tracee/abi.h"
#include "extension/extension.h"
#include "path/path.h"
#include "build.h"          /* HAVE_PROCESS_VM, */

/* What the result of a stat_*() helper below means, besides 0 or
 * -errno: the kernel had better make this call.  */
#define LEAVE_TO_KERNEL 1

/**
 * Whether this was turned off for debugging (PROOT_NO_STAT_AT_ENTER
 * set), to compare with the kernel doing every call.
 */
static bool turned_off(void)
{
	static int value = -1;

	if (value < 0)
		value = (getenv("PROOT_NO_STAT_AT_ENTER") != NULL);
	return value != 0;
}

/**
 * Read the path that the enter stage of the current syscall of
 * @tracee translated, and that @reg points to now, into @host_path.
 * This returns 0, or LEAVE_TO_KERNEL when the kernel had better look
 * the path up itself.
 */
static int get_host_path(Tracee *tracee, Reg reg, char host_path[PATH_MAX])
{
	/* Since Linux 6.11, AT_EMPTY_PATH accepts a null path.  */
	if (peek_reg(tracee, ORIGINAL, reg) == 0)
		return LEAVE_TO_KERNEL;

	if (read_path(tracee, host_path, peek_reg(tracee, CURRENT, reg)) < 0)
		return LEAVE_TO_KERNEL;

	/* The empty path: the descriptor itself, or ENOENT.  A relative
	 * path: not translated.  */
	if (host_path[0] != '\0' && host_path[0] != '/')
		return LEAVE_TO_KERNEL;

	/* PRoot is not the process "/proc/self" names, nor
	 * "/proc/thread-self", nor "/proc/net".  */
	if (strncmp(host_path, "/proc/", strlen("/proc/")) == 0)
		return LEAVE_TO_KERNEL;

	return 0;
}

/**
 * Put the name of the descriptor @fd of @tracee in @link, the one
 * that stat(2) follows to the file itself, whatever it is (pipe,
 * socket, deleted file, ...).
 */
static int fd_link(const Tracee *tracee, int fd, char link[64])
{
	int status;

	if (fd < 0)
		return -EBADF;

	status = snprintf(link, 64, "/proc/%d/fd/%d", tracee->pid, fd);
	if (status < 0 || status >= 64)
		return LEAVE_TO_KERNEL;
	return 0;
}

/**
 * Turn the errno of a stat(2) on the link of a descriptor into what
 * the tracee would get from the kernel.
 */
static int fd_link_error(int error)
{
	/* No such descriptor.  */
	if (error == ENOENT)
		return -EBADF;

	/* PRoot may not look at it (it should), and so on.  */
	return LEAVE_TO_KERNEL;
}

/**
 * Write the @size bytes at @buffer to @address in the memory of
 * @tracee, as the kernel would: this fails with EFAULT where the tracee
 * can't write, read-only memory included.  write_data() would turn to
 * PTRACE_POKEDATA then, which writes there and, failing the first time
 * it is used, takes the kernel for one where it is broken, see
 * ptrace_pokedata_or_via_stub().  This returns 0, -EFAULT or
 * LEAVE_TO_KERNEL.
 */
static int write_result(const Tracee *tracee, word_t address, const void *buffer, size_t size)
{
#if defined(HAVE_PROCESS_VM)
	struct iovec local = { .iov_base = (void *) buffer, .iov_len = size };
	struct iovec remote = { .iov_base = (void *) address, .iov_len = size };
	ssize_t written;

	written = process_vm_writev(tracee->pid, &local, 1, &remote, 1, 0);
	if (written == (ssize_t) size)
		return 0;
	if (written >= 0 || errno == EFAULT)
		return -EFAULT;
#else
	(void) tracee; (void) address; (void) buffer; (void) size;
#endif
	return LEAVE_TO_KERNEL;
}

/**
 * newfstatat(2) (fstatat64 for PRoot on arm64) and fstat(2) of @tracee,
 * whose number is @sysnum, into @state.  This returns 0, -errno or LEAVE_TO_KERNEL.
 */
static int stat_at_enter(Tracee *tracee, Sysnum sysnum, struct stat_syscall_state *state)
{
	char link[64];
	word_t flags;
	int status;
	int fd;

	if (sysnum == PR_fstat) {
		fd = (int) peek_reg(tracee, CURRENT, SYSARG_1);
		flags = AT_EMPTY_PATH;
		state->host_path[0] = '\0';
	}
	else {
		fd = (int) peek_reg(tracee, CURRENT, SYSARG_1);
		flags = peek_reg(tracee, CURRENT, SYSARG_4);

		/* The kernel's EINVAL.  */
		if ((flags & ~(AT_SYMLINK_NOFOLLOW | AT_NO_AUTOMOUNT | AT_EMPTY_PATH)) != 0)
			return LEAVE_TO_KERNEL;

		status = get_host_path(tracee, SYSARG_2, state->host_path);
		if (status != 0)
			return status;
	}

	/* A path.  */
	if (state->host_path[0] != '\0' || (flags & AT_EMPTY_PATH) == 0) {
		state->fd = -1;
		if (fstatat(AT_FDCWD, state->host_path, &state->stat_buf, flags) < 0)
			return -errno;
		return 0;
	}

	/* A descriptor; AT_FDCWD has turned into "." by now.  */
	state->fd = fd;
	status = fd_link(tracee, fd, link);
	if (status != 0)
		return status;
	if (stat(link, &state->stat_buf) < 0)
		return fd_link_error(errno);
	return 0;
}

/**
 * statx(2) of @tracee into @state.  This returns 0, -errno or
 * LEAVE_TO_KERNEL.
 */
static int statx_at_enter(Tracee *tracee, struct statx_syscall_state *state)
{
	int fd = (int) peek_reg(tracee, CURRENT, SYSARG_1);
	word_t flags = peek_reg(tracee, CURRENT, SYSARG_3);
	word_t mask = peek_reg(tracee, CURRENT, SYSARG_4);
	const char *path = state->host_path;
	char link[64];
	long result;
	int status;

	/* The kernel's EINVAL.  */
	if ((flags & ~(AT_SYMLINK_NOFOLLOW | AT_NO_AUTOMOUNT | AT_EMPTY_PATH
		       | AT_STATX_SYNC_TYPE)) != 0
	    || (flags & AT_STATX_SYNC_TYPE) == AT_STATX_SYNC_TYPE)
		return LEAVE_TO_KERNEL;

	status = get_host_path(tracee, SYSARG_2, state->host_path);
	if (status != 0)
		return status;

	/* A descriptor; AT_FDCWD has turned into "." by now.  Its host
	 * path is for the extensions (the number of links).  */
	if (state->host_path[0] == '\0' && (flags & AT_EMPTY_PATH) != 0) {
		status = fd_link(tracee, fd, link);
		if (status != 0)
			return status;
		path = link;
		flags &= ~(AT_SYMLINK_NOFOLLOW | AT_EMPTY_PATH);
	}

	result = syscall(SYS_statx, AT_FDCWD, path, (int) flags, (unsigned int) mask,
			 &state->statx_buf);
	if (result < 0) {
		/* There's an emulation of a missing statx(2), see
		 * handle_statx_syscall().  */
		if (errno == ENOSYS || errno == EPERM)
			return LEAVE_TO_KERNEL;
		return path == link ? fd_link_error(errno) : -errno;
	}

	if (path == link && readlink_proc_pid_fd(tracee->pid, fd, state->host_path) < 0)
		return LEAVE_TO_KERNEL;

	state->updated_stats = true;
	return 0;
}

/**
 * Make the current syscall of @tracee, if it is one of the stat(2)
 * family, at the enter stage, see the top of this file.  @status is
 * what the translation of the syscall returned: an error is the
 * result already.  This returns whether the syscall is answered, and
 * voided then (or about to be, for an error).  The caller makes sure
 * that the kernel cancels this void syscall, so that its result stays.
 */
bool answer_stat_at_enter(Tracee *tracee, int status)
{
	struct statx_syscall_state statx_state;
	struct stat_syscall_state state;
	Sysnum sysnum = get_sysnum(tracee, ORIGINAL);
	const void *buffer;
	word_t address;
	size_t size;

	switch (sysnum) {
	case PR_fstat:
	case PR_fstatat64:  /* the name of newfstatat(2) on arm64 */
	case PR_newfstatat:
	case PR_statx:
		break;

	default:
		return false;
	}

	/* An extension changed the syscall or chained another one to it
	 * (ashmem_memfd), or the structure is not the one of PRoot.  */
	if (   get_sysnum(tracee, CURRENT) != sysnum
	    || tracee->chain.syscalls != NULL
	    || is_32on64_mode(tracee)
	    || turned_off())
		return false;

	/* No extension adjusts an error: its exit stage has nothing to
	 * do.  translate_syscall() voids the syscall.  */
	if (status < 0) {
		tracee->keep_sysnum_register = true;
		return true;
	}

	if (sysnum == PR_statx) {
		status = statx_at_enter(tracee, &statx_state);
		if (status == 0)
			status = notify_extensions(tracee, STATX_SYSCALL, (intptr_t) &statx_state, 0);
		address = peek_reg(tracee, ORIGINAL, SYSARG_5);
		buffer = &statx_state.statx_buf;
		size = sizeof(statx_state.statx_buf);
	}
	else {
		status = stat_at_enter(tracee, sysnum, &state);
		/* An extension that can't adjust this result returns an
		 * error, and the kernel makes the call.  */
		if (status == 0 && notify_extensions(tracee, STAT_SYSCALL, (intptr_t) &state, 0) < 0)
			status = LEAVE_TO_KERNEL;
		address = peek_reg(tracee, ORIGINAL, sysnum == PR_fstat ? SYSARG_2 : SYSARG_3);
		buffer = &state.stat_buf;
		size = sizeof(state.stat_buf);
	}

	if (status == 0)
		status = write_result(tracee, address, buffer, size);

	if (status == LEAVE_TO_KERNEL)
		return false;

	/* The path argument pointed to the translated path: the tracee
	 * gets its own back, as from the kernel, which changes no
	 * register but the result.  So does the syscall number, see
	 * push_specific_regs().  */
	if (sysnum != PR_fstat)
		poke_reg(tracee, SYSARG_2, peek_reg(tracee, ORIGINAL, SYSARG_2));
	set_sysnum(tracee, PR_void);
	poke_reg(tracee, SYSARG_RESULT, (word_t) status);
	tracee->keep_sysnum_register = true;
	return true;
}
