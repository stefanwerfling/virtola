/* Mesa traces through the platform's libcutils, which apps cannot use: no
   tracing. See ../stubs.c. */
#pragma once
#define ATRACE_TAG_GRAPHICS 0
#define atrace_begin(tag, name) ((void) 0)
#define atrace_end(tag) ((void) 0)
#define atrace_init() ((void) 0)
#define atrace_is_tag_enabled(tag) 0
