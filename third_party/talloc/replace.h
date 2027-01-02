/*
 * Stands in for Samba's lib/replace and the config.h its build (waf)
 * writes, so that talloc.c builds on its own, for Android's bionic and for
 * glibc. Only what talloc.c uses.
 */
#ifndef VIRTOLA_TALLOC_REPLACE_H
#define VIRTOLA_TALLOC_REPLACE_H

#include <errno.h>
#include <limits.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#define TALLOC_BUILD_VERSION_MAJOR 2
#define TALLOC_BUILD_VERSION_MINOR 5
#define TALLOC_BUILD_VERSION_RELEASE 0

#define HAVE_CONSTRUCTOR_ATTRIBUTE 1
#define HAVE_INTPTR_T 1
#define HAVE_VA_COPY 1
#define HAVE_SYS_AUXV_H 1
#define HAVE_GETAUXVAL 1

#ifndef MIN
#define MIN(a, b) ((a) < (b) ? (a) : (b))
#endif

/* C23's memset_explicit, which neither libc offers to all versions: a
 * memset the compiler may not drop. */
static inline void *talloc_memset_explicit(void *s, int c, size_t n)
{
	memset(s, c, n);
	__asm__ __volatile__("" : : "r"(s) : "memory");
	return s;
}
#define memset_explicit talloc_memset_explicit

#endif
