#ifndef FAKE_ID0_PROC_STATUS_H
#define FAKE_ID0_PROC_STATUS_H

#include <linux/limits.h>  /* PATH_MAX, */

#include "tracee/tracee.h"

void fake_proc_status(Tracee *tracee, char path[PATH_MAX]);

#endif /* FAKE_ID0_PROC_STATUS_H */
