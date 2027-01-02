#include <limits.h>        /* INT_MAX, */
#include <linux/limits.h>  /* PATH_MAX, */
#include <stdio.h>         /* FILE, fopen(3), getline(3), fprintf(3), */
#include <stdlib.h>        /* strtol(3), free(3), */
#include <string.h>        /* strncmp(3), strcmp(3), strncpy(3), */
#include <talloc.h>        /* talloc_get_type_abort, */

#include "extension/extension.h"
#include "extension/fake_id0/config.h"
#include "extension/fake_id0/proc_status.h"
#include "path/temp.h"
#include "tracee/tracee.h"

/**
 * Return the process whose ids the host @path shows if it is
 * /proc/<pid>/status or /proc/<pid>/task/<tid>/status, otherwise 0.
 * "self" and "thread-self" are the calling thread of @tracee: its
 * ids are the same as its process's.
 */
static pid_t status_pid(const Tracee *tracee, const char *path)
{
	const char *start;
	char *end;
	long pid;

	if (strncmp(path, "/proc/", 6) != 0)
		return 0;
	start = path + 6;

	if (strncmp(start, "self/", 5) == 0) {
		pid = tracee->pid;
		end = (char *) start + 4;
	}
	else if (strncmp(start, "thread-self/", 12) == 0) {
		pid = tracee->pid;
		end = (char *) start + 11;
	}
	else {
		pid = strtol(start, &end, 10);
		if (end == start || pid <= 0 || pid > INT_MAX)
			return 0;
	}

	if (strncmp(end, "/task/", 6) == 0) {
		start = end + 6;
		pid = strtol(start, &end, 10);
		if (end == start || pid <= 0 || pid > INT_MAX)
			return 0;
	}

	return strcmp(end, "/status") == 0 ? (pid_t) pid : 0;
}

/**
 * Make @tracee open a copy of /proc/<pid>/status that shows the ids
 * the process pretends to have, if @path is that file for a process
 * of this PRoot: @path becomes the copy then.  The kernel shows the
 * app's Android user, and daemons read the user of who calls them
 * from there (polkit, aptkit), not from the socket.
 */
void fake_proc_status(Tracee *tracee, char path[PATH_MAX])
{
	const char *new_path;
	Extension *extension;
	Tracee *target;
	Config *config;
	char *line = NULL;
	size_t size = 0;
	FILE *real;
	FILE *fake;
	pid_t pid;
	int status;

	pid = status_pid(tracee, path);
	if (pid == 0)
		return;

	target = get_tracee(tracee, pid, false);
	if (target == NULL)
		return;

	extension = get_extension(target, fake_id0_callback);
	if (extension == NULL)
		return;
	config = talloc_get_type_abort(extension->config, Config);

	real = fopen(path, "r");
	if (real == NULL)
		return;

	new_path = create_temp_file(tracee->ctx, "status");
	fake = new_path != NULL ? fopen(new_path, "w") : NULL;
	if (fake == NULL) {
		fclose(real);
		return;
	}

	while (getline(&line, &size, real) > 0) {
		if (strncmp(line, "Uid:", 4) == 0)
			fprintf(fake, "Uid:\t%u\t%u\t%u\t%u\n", config->ruid,
				config->euid, config->suid, config->fsuid);
		else if (strncmp(line, "Gid:", 4) == 0)
			fprintf(fake, "Gid:\t%u\t%u\t%u\t%u\n", config->rgid,
				config->egid, config->sgid, config->fsgid);
		else if (strncmp(line, "Groups:", 7) == 0 && config->has_groups) {
			size_t i;

			fputs("Groups:", fake);
			for (i = 0; i < config->ngroups; i++)
				fprintf(fake, "%s%u", i == 0 ? "\t" : " ", config->groups[i]);
			fputs(i == 0 ? "\t\n" : " \n", fake);
		}
		else
			fputs(line, fake);
	}
	free(line);
	fclose(real);

	status = ferror(fake);
	if (fclose(fake) != 0 || status != 0)
		return;

	strncpy(path, new_path, PATH_MAX - 1);
	path[PATH_MAX - 1] = '\0';
}
