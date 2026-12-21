/*
 * Turnip built for an Android app (the X server, native/xserver) instead
 * of for the platform: Mesa still calls a few platform functions wherever
 * it runs on Android, for system properties and for AHardwareBuffer and
 * gralloc images, which the X server does not use. These answer "none".
 * Next to this, cutils/trace.h and android/sync.h stand in for platform
 * headers the NDK does not have.
 */
#include <stddef.h>

/* No system properties: Mesa's options keep their defaults. */
int
property_get(const char *key, char *value, const char *default_value)
{
    size_t n = 0;

    if (default_value)
        for (; default_value[n] && n < 91; n++)
            value[n] = default_value[n];
    value[n] = 0;
    return (int) n;
}

const void *
AHardwareBuffer_getNativeHandle(const void *buffer)
{
    return NULL;
}

void *
vk_android_get_ugralloc(void)
{
    return NULL;
}

/* VK_ERROR_FEATURE_NOT_PRESENT */
int
vk_android_import_anb(void *device, const void *info, const void *alloc, void *image)
{
    return -8;
}

int
vk_android_get_anb_layout(const void *info, void *out, void *layouts, int max_planes)
{
    return -8;
}
