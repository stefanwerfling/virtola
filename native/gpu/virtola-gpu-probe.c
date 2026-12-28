/*
 * Tells whether Vulkan works in the machine on the phone's GPU: run by
 * GpuBridge.kt before a machine boots with Turnip (VK_ICD_FILENAMES set to
 * it), when the GPU, the kernel or Turnip changed since the last time.
 *
 * That the device files are there does not mean the driver works: an
 * Adreno that Turnip does not know, or a kernel whose KGSL lacks what it
 * needs, fails only when used. So this goes as far as the desktop would:
 * it creates an instance and a device, and has the GPU fill a buffer,
 * whose contents it then checks.
 *
 * Then it tries, each on its own, what more the desktop builds on; a
 * failure there leaves the others and Turnip itself standing:
 *   external_memory  GPU memory shared as a dma-buf: exported, imported
 *                    again and read (DRI3 buffers, VA-API surfaces,
 *                    Firefox's video frames)
 *   drm_modifiers    an image of the screen's format with a DRM format
 *                    modifier, exported (what DRI3 passes the X server)
 *   sync             timeline semaphores, and a semaphore exported as a
 *                    sync_file (waiting across programs)
 *
 * With --ubwc <seconds> it instead tests, for that long, what went wrong
 * on the a740 (native/turnip/ubwc-flag-hint.patch): an image the GPU
 * keeps compressed (UBWC) is cleared and one pixel of it copied to a
 * buffer, over and over, as Zink does for glClear and glReadPixels. With
 * a TP_UBWC_FLAG_HINT other than the phone's own driver uses, some copies
 * read 0,0,0,0, every 30 s or so when that driver has run. GpuProbe runs
 * it in the background with the setting the machine started with, and
 * tells "ubwc":{"frames":...,"zero_reads":...,"wrong_reads":...} which to
 * keep.
 *
 * Prints one JSON object on stdout, e.g.
 *   {"ok":true,"device":"Turnip Adreno (TM) 740","driver":"turnip Mesa driver",
 *    "driver_info":"Mesa 26.1.6","api":"1.4.354","vendor":20803,"device_id":...,
 *    "extensions":{...},"fill_ms":1.2,
 *    "checks":{"external_memory":{"ok":true,"cpu_map":true},
 *              "drm_modifiers":{"ok":true,"count":3,"linear":true,"modifier":"0x..."},
 *              "sync":{"ok":true,"timeline":true,"sync_fd":true}}}
 *   {"ok":false,"step":"vkCreateDevice","result":-3}
 * and exits with 0 if Vulkan works (whatever the checks say), else 1.
 */
#define VK_NO_PROTOTYPES
#include <vulkan/vulkan.h>

#include <dlfcn.h>
#include <poll.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <time.h>
#include <unistd.h>

#define WORDS 16384u
#define PATTERN 0xC0FFEE11u
#define SHARED_PATTERN 0x5EA5ED00u
#define FENCE_TIMEOUT_NS 5000000000ull
#define IMAGE_SIZE 256u
/* The --ubwc test's image (as WebGL's) and the pixel it reads. */
#define UBWC_SIZE 1024u
#define UBWC_PIXEL 500u
/* Times of the first failures kept, in seconds from the start. */
#define UBWC_TIMES 16

static PFN_vkGetInstanceProcAddr get_instance_proc;

/* Writes s as a JSON string. */
static void json_string(const char *s) {
    putchar('"');
    for (; *s; s++) {
        unsigned char c = (unsigned char)*s;
        if (c == '"' || c == '\\') printf("\\%c", c);
        else if (c < 0x20) printf("\\u%04x", c);
        else putchar(c);
    }
    putchar('"');
}

static int fail(const char *step, VkResult result) {
    printf("{\"ok\":false,\"step\":");
    json_string(step);
    printf(",\"result\":%d}\n", (int)result);
    return 1;
}

static double now_ms(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1e3 + t.tv_nsec / 1e6;
}

/* The extensions the desktop's OpenGL (Zink) and DRI3 buffer sharing use. */
static const char *const WATCHED[] = {
    "VK_KHR_external_memory_fd",
    "VK_EXT_external_memory_dma_buf",
    "VK_EXT_image_drm_format_modifier",
    "VK_KHR_timeline_semaphore",
    "VK_EXT_robustness2",
    "VK_KHR_external_semaphore_fd",
};
#define N_WATCHED (sizeof(WATCHED) / sizeof(WATCHED[0]))
enum { EXT_MEMORY_FD, EXT_DMA_BUF, EXT_MODIFIER, EXT_TIMELINE, EXT_ROBUSTNESS2, EXT_SEMAPHORE_FD };
/* Enabled when there; the modifier extension needs the image format list. */
static const char *const ENABLED[] = {
    "VK_KHR_external_memory_fd",
    "VK_EXT_external_memory_dma_buf",
    "VK_EXT_image_drm_format_modifier",
    "VK_KHR_image_format_list",
    "VK_KHR_external_semaphore_fd",
};

/* --- Everything the checks need -------------------------------------------- */

static struct {
    VkPhysicalDevice gpu;
    VkDevice device;
    VkQueue queue;
    uint32_t family;
    int has[N_WATCHED];
    int timeline_feature;
    int dynamic_rendering;
    VkPhysicalDeviceMemoryProperties memory;
    PFN_vkGetDeviceProcAddr get_device_proc;
    PFN_vkGetPhysicalDeviceFormatProperties2 format_properties2;
    PFN_vkGetPhysicalDeviceExternalSemaphoreProperties semaphore_properties;
} vk;

#define DEV(name) ((PFN_##name)vk.get_device_proc(vk.device, #name))

/* One check's answer, as JSON members after "ok" (see check_*). */
struct answer {
    int ok;
    char why[160];
    char extra[256];
};

static void why(struct answer *a, const char *fmt, ...) {
    va_list args;
    va_start(args, fmt);
    vsnprintf(a->why, sizeof(a->why), fmt, args);
    va_end(args);
    a->ok = 0;
}

static void extra(struct answer *a, const char *fmt, ...) {
    size_t n = strlen(a->extra);
    va_list args;
    va_start(args, fmt);
    vsnprintf(a->extra + n, sizeof(a->extra) - n, fmt, args);
    va_end(args);
}

static void print_answer(const char *name, const struct answer *a) {
    printf("\"%s\":{\"ok\":%s", name, a->ok ? "true" : "false");
    if (!a->ok) {
        printf(",\"why\":");
        json_string(a->why);
    }
    printf("%s}", a->extra);
}

/* A memory type allowed by bits with the flags; UINT32_MAX if none. */
static uint32_t memory_type(uint32_t bits, VkMemoryPropertyFlags flags) {
    for (uint32_t i = 0; i < vk.memory.memoryTypeCount; i++)
        if ((bits & (1u << i)) && (vk.memory.memoryTypes[i].propertyFlags & flags) == flags) return i;
    return UINT32_MAX;
}

/* Records with record(), submits, and waits; signals the semaphores given. */
static VkResult run_on_gpu(void (*record)(VkCommandBuffer, void *), void *data, const VkSubmitInfo *chain) {
    VkCommandPool pool;
    VkCommandPoolCreateInfo pool_info = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
        .queueFamilyIndex = vk.family,
    };
    VkResult r = DEV(vkCreateCommandPool)(vk.device, &pool_info, NULL, &pool);
    if (r != VK_SUCCESS) return r;
    VkCommandBufferAllocateInfo cmd_info = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
        .commandPool = pool,
        .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY,
        .commandBufferCount = 1,
    };
    VkCommandBuffer cmd;
    VkFence fence = VK_NULL_HANDLE;
    if ((r = DEV(vkAllocateCommandBuffers)(vk.device, &cmd_info, &cmd)) != VK_SUCCESS) goto out;
    VkCommandBufferBeginInfo begin = { .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO };
    DEV(vkBeginCommandBuffer)(cmd, &begin);
    if (record) record(cmd, data);
    if ((r = DEV(vkEndCommandBuffer)(cmd)) != VK_SUCCESS) goto out;
    VkFenceCreateInfo fence_info = { .sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO };
    if ((r = DEV(vkCreateFence)(vk.device, &fence_info, NULL, &fence)) != VK_SUCCESS) goto out;
    VkSubmitInfo submit = chain ? *chain : (VkSubmitInfo){ .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO };
    submit.commandBufferCount = 1;
    submit.pCommandBuffers = &cmd;
    if ((r = DEV(vkQueueSubmit)(vk.queue, 1, &submit, fence)) != VK_SUCCESS) goto out;
    r = DEV(vkWaitForFences)(vk.device, 1, &fence, VK_TRUE, FENCE_TIMEOUT_NS);
out:
    if (fence) DEV(vkDestroyFence)(vk.device, fence, NULL);
    DEV(vkDestroyCommandPool)(vk.device, pool, NULL);
    return r;
}

struct fill { VkBuffer buffer; uint32_t value; };

static void record_fill(VkCommandBuffer cmd, void *data) {
    struct fill *f = data;
    DEV(vkCmdFillBuffer)(cmd, f->buffer, 0, VK_WHOLE_SIZE, f->value);
}

/* A buffer of WORDS words whose memory may be a dma-buf. */
static VkResult shareable_buffer(VkBuffer *buffer) {
    VkExternalMemoryBufferCreateInfo external = {
        .sType = VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_BUFFER_CREATE_INFO,
        .handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT,
    };
    VkBufferCreateInfo info = {
        .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
        .pNext = &external,
        .size = WORDS * 4,
        .usage = VK_BUFFER_USAGE_TRANSFER_DST_BIT | VK_BUFFER_USAGE_TRANSFER_SRC_BIT,
    };
    return DEV(vkCreateBuffer)(vk.device, &info, NULL, buffer);
}

/* --- external_memory ------------------------------------------------------- */

static void check_external_memory(struct answer *a) {
    a->ok = 1;
    if (!vk.has[EXT_MEMORY_FD] || !vk.has[EXT_DMA_BUF])
        return why(a, "no %s", vk.has[EXT_MEMORY_FD] ? WATCHED[EXT_DMA_BUF] : WATCHED[EXT_MEMORY_FD]);
    VkBuffer source, imported = VK_NULL_HANDLE;
    VkDeviceMemory source_mem = VK_NULL_HANDLE, imported_mem = VK_NULL_HANDLE;
    int fd = -1, view = -1;
    VkResult r;
    if ((r = shareable_buffer(&source)) != VK_SUCCESS) return why(a, "vkCreateBuffer (%d)", r);
    VkMemoryRequirements need;
    DEV(vkGetBufferMemoryRequirements)(vk.device, source, &need);
    VkExportMemoryAllocateInfo export = {
        .sType = VK_STRUCTURE_TYPE_EXPORT_MEMORY_ALLOCATE_INFO,
        .handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT,
    };
    VkMemoryAllocateInfo alloc = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
        .pNext = &export,
        .allocationSize = need.size,
        .memoryTypeIndex = memory_type(need.memoryTypeBits, 0),
    };
    if ((r = DEV(vkAllocateMemory)(vk.device, &alloc, NULL, &source_mem)) != VK_SUCCESS) {
        why(a, "exportable memory (%d)", r);
        goto out;
    }
    DEV(vkBindBufferMemory)(vk.device, source, source_mem, 0);
    struct fill f = { source, SHARED_PATTERN };
    if ((r = run_on_gpu(record_fill, &f, NULL)) != VK_SUCCESS) {
        why(a, "filling it (%d)", r);
        goto out;
    }
    VkMemoryGetFdInfoKHR get = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_GET_FD_INFO_KHR,
        .memory = source_mem,
        .handleType = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT,
    };
    if ((r = DEV(vkGetMemoryFdKHR)(vk.device, &get, &fd)) != VK_SUCCESS || fd < 0) {
        why(a, "vkGetMemoryFdKHR (%d)", r);
        goto out;
    }
    off_t size = lseek(fd, 0, SEEK_END);
    extra(a, ",\"dma_buf_size\":%lld", (long long)size);
    if (size >= 0 && (uint64_t)size < WORDS * 4) {
        why(a, "the dma-buf has %lld bytes, not %u", (long long)size, WORDS * 4);
        goto out;
    }
    /* What another program (the X server, a video player) sees with the CPU. */
    view = dup(fd);
    volatile uint32_t *cpu = mmap(NULL, WORDS * 4, PROT_READ, MAP_SHARED, view, 0);
    int cpu_map = cpu != MAP_FAILED;
    extra(a, ",\"cpu_map\":%s", cpu_map && cpu[0] == SHARED_PATTERN && cpu[WORDS - 1] == SHARED_PATTERN
                                    ? "true" : "false");
    if (cpu_map) munmap((void *)cpu, WORDS * 4);

    /* Imported again, as a second program would: the same words. */
    VkMemoryFdPropertiesKHR props = { .sType = VK_STRUCTURE_TYPE_MEMORY_FD_PROPERTIES_KHR };
    if ((r = DEV(vkGetMemoryFdPropertiesKHR)(vk.device, VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT, fd,
                                             &props)) != VK_SUCCESS) {
        why(a, "vkGetMemoryFdPropertiesKHR (%d)", r);
        goto out;
    }
    if ((r = shareable_buffer(&imported)) != VK_SUCCESS) {
        why(a, "vkCreateBuffer (%d)", r);
        goto out;
    }
    DEV(vkGetBufferMemoryRequirements)(vk.device, imported, &need);
    const VkMemoryPropertyFlags readable = VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
    uint32_t type = memory_type(need.memoryTypeBits & props.memoryTypeBits, readable);
    if (type == UINT32_MAX) {
        why(a, "no memory type to import it into that the CPU can read");
        goto out;
    }
    VkImportMemoryFdInfoKHR import = {
        .sType = VK_STRUCTURE_TYPE_IMPORT_MEMORY_FD_INFO_KHR,
        .handleType = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT,
        .fd = fd,
    };
    alloc.pNext = &import;
    alloc.memoryTypeIndex = type;
    if ((r = DEV(vkAllocateMemory)(vk.device, &alloc, NULL, &imported_mem)) != VK_SUCCESS) {
        why(a, "importing the dma-buf (%d)", r);
        goto out;
    }
    fd = -1; /* the memory owns it now */
    DEV(vkBindBufferMemory)(vk.device, imported, imported_mem, 0);
    volatile uint32_t *words;
    if ((r = DEV(vkMapMemory)(vk.device, imported_mem, 0, WORDS * 4, 0, (void **)&words)) != VK_SUCCESS) {
        why(a, "mapping the imported memory (%d)", r);
        goto out;
    }
    uint32_t wrong = 0;
    for (uint32_t i = 0; i < WORDS; i++) wrong += words[i] != SHARED_PATTERN;
    if (wrong) why(a, "the imported memory holds other data (%u words)", wrong);
out:
    if (fd >= 0) close(fd);
    if (view >= 0) close(view);
    if (imported) DEV(vkDestroyBuffer)(vk.device, imported, NULL);
    if (imported_mem) DEV(vkFreeMemory)(vk.device, imported_mem, NULL);
    DEV(vkDestroyBuffer)(vk.device, source, NULL);
    if (source_mem) DEV(vkFreeMemory)(vk.device, source_mem, NULL);
}

/* --- drm_modifiers --------------------------------------------------------- */

static void check_drm_modifiers(struct answer *a) {
    a->ok = 1;
    if (!vk.has[EXT_MODIFIER] || !vk.has[EXT_DMA_BUF] || !vk.format_properties2)
        return why(a, "no %s", vk.has[EXT_MODIFIER] ? WATCHED[EXT_DMA_BUF] : WATCHED[EXT_MODIFIER]);
    /* The X screen's format (depth 24/32, BGRA in memory). */
    const VkFormat format = VK_FORMAT_B8G8R8A8_UNORM;
    VkDrmFormatModifierPropertiesEXT list[64];
    VkDrmFormatModifierPropertiesListEXT modifiers = {
        .sType = VK_STRUCTURE_TYPE_DRM_FORMAT_MODIFIER_PROPERTIES_LIST_EXT,
        .drmFormatModifierCount = 64,
        .pDrmFormatModifierProperties = list,
    };
    VkFormatProperties2 props = { .sType = VK_STRUCTURE_TYPE_FORMAT_PROPERTIES_2, .pNext = &modifiers };
    vk.format_properties2(vk.gpu, format, &props);
    /* Those an image to draw into and read from can have. */
    const VkFormatFeatureFlags wanted = VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BIT | VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT;
    uint64_t usable[64];
    uint32_t n = 0;
    int linear = 0;
    for (uint32_t i = 0; i < modifiers.drmFormatModifierCount && i < 64; i++) {
        if (list[i].drmFormatModifier == 0) linear = 1;
        if ((list[i].drmFormatModifierTilingFeatures & wanted) == wanted) usable[n++] = list[i].drmFormatModifier;
    }
    extra(a, ",\"count\":%u,\"usable\":%u,\"linear\":%s", modifiers.drmFormatModifierCount, n,
          linear ? "true" : "false");
    if (n == 0) return why(a, "no modifier to draw with in B8G8R8A8");

    VkImageDrmFormatModifierListCreateInfoEXT choice = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_DRM_FORMAT_MODIFIER_LIST_CREATE_INFO_EXT,
        .drmFormatModifierCount = n,
        .pDrmFormatModifiers = usable,
    };
    VkExternalMemoryImageCreateInfo external = {
        .sType = VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO,
        .pNext = &choice,
        .handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT,
    };
    VkImageCreateInfo info = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO,
        .pNext = &external,
        .imageType = VK_IMAGE_TYPE_2D,
        .format = format,
        .extent = { IMAGE_SIZE, IMAGE_SIZE, 1 },
        .mipLevels = 1,
        .arrayLayers = 1,
        .samples = VK_SAMPLE_COUNT_1_BIT,
        .tiling = VK_IMAGE_TILING_DRM_FORMAT_MODIFIER_EXT,
        .usage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT,
        .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED,
    };
    VkImage image;
    VkDeviceMemory mem = VK_NULL_HANDLE;
    VkResult r = DEV(vkCreateImage)(vk.device, &info, NULL, &image);
    if (r != VK_SUCCESS) return why(a, "an image with a modifier (%d)", r);
    VkMemoryRequirements need;
    DEV(vkGetImageMemoryRequirements)(vk.device, image, &need);
    VkMemoryDedicatedAllocateInfo dedicated = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO,
        .image = image,
    };
    VkExportMemoryAllocateInfo export = {
        .sType = VK_STRUCTURE_TYPE_EXPORT_MEMORY_ALLOCATE_INFO,
        .pNext = &dedicated,
        .handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT,
    };
    VkMemoryAllocateInfo alloc = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
        .pNext = &export,
        .allocationSize = need.size,
        .memoryTypeIndex = memory_type(need.memoryTypeBits, 0),
    };
    if ((r = DEV(vkAllocateMemory)(vk.device, &alloc, NULL, &mem)) != VK_SUCCESS) {
        why(a, "its memory (%d)", r);
        goto out;
    }
    if ((r = DEV(vkBindImageMemory)(vk.device, image, mem, 0)) != VK_SUCCESS) {
        why(a, "vkBindImageMemory (%d)", r);
        goto out;
    }
    VkImageDrmFormatModifierPropertiesEXT chosen = { .sType = VK_STRUCTURE_TYPE_IMAGE_DRM_FORMAT_MODIFIER_PROPERTIES_EXT };
    if ((r = DEV(vkGetImageDrmFormatModifierPropertiesEXT)(vk.device, image, &chosen)) != VK_SUCCESS) {
        why(a, "which modifier it got (%d)", r);
        goto out;
    }
    extra(a, ",\"modifier\":\"0x%llx\"", (unsigned long long)chosen.drmFormatModifier);
    VkMemoryGetFdInfoKHR get = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_GET_FD_INFO_KHR,
        .memory = mem,
        .handleType = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT,
    };
    int fd = -1;
    if ((r = DEV(vkGetMemoryFdKHR)(vk.device, &get, &fd)) != VK_SUCCESS || fd < 0) why(a, "exporting it (%d)", r);
    if (fd >= 0) close(fd);
out:
    DEV(vkDestroyImage)(vk.device, image, NULL);
    if (mem) DEV(vkFreeMemory)(vk.device, mem, NULL);
}

/* --- sync ------------------------------------------------------------------ */

static void check_sync(struct answer *a) {
    a->ok = 1;
    VkResult r;
    /* Timeline: signalled by the GPU, waited for by the CPU. */
    int timeline = 0;
    if (vk.timeline_feature) {
        VkSemaphoreTypeCreateInfo type = {
            .sType = VK_STRUCTURE_TYPE_SEMAPHORE_TYPE_CREATE_INFO,
            .semaphoreType = VK_SEMAPHORE_TYPE_TIMELINE,
        };
        VkSemaphoreCreateInfo info = { .sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO, .pNext = &type };
        VkSemaphore sem;
        if ((r = DEV(vkCreateSemaphore)(vk.device, &info, NULL, &sem)) == VK_SUCCESS) {
            uint64_t value = 2;
            VkTimelineSemaphoreSubmitInfo values = {
                .sType = VK_STRUCTURE_TYPE_TIMELINE_SEMAPHORE_SUBMIT_INFO,
                .signalSemaphoreValueCount = 1,
                .pSignalSemaphoreValues = &value,
            };
            VkSubmitInfo submit = {
                .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
                .pNext = &values,
                .signalSemaphoreCount = 1,
                .pSignalSemaphores = &sem,
            };
            VkSemaphoreWaitInfo wait = {
                .sType = VK_STRUCTURE_TYPE_SEMAPHORE_WAIT_INFO,
                .semaphoreCount = 1,
                .pSemaphores = &sem,
                .pValues = &value,
            };
            PFN_vkWaitSemaphores wait_semaphores = DEV(vkWaitSemaphores);
            if (!wait_semaphores) wait_semaphores = (PFN_vkWaitSemaphores)vk.get_device_proc(vk.device, "vkWaitSemaphoresKHR");
            if ((r = run_on_gpu(NULL, NULL, &submit)) == VK_SUCCESS && wait_semaphores &&
                (r = wait_semaphores(vk.device, &wait, FENCE_TIMEOUT_NS)) == VK_SUCCESS)
                timeline = 1;
            else
                why(a, "timeline semaphore (%d)", r);
            DEV(vkDestroySemaphore)(vk.device, sem, NULL);
        } else {
            why(a, "creating a timeline semaphore (%d)", r);
        }
    } else {
        why(a, "no timeline semaphores");
    }

    /* A semaphore the GPU signals, handed on as a sync_file. */
    int sync_fd = 0;
    VkPhysicalDeviceExternalSemaphoreInfo query = {
        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_SEMAPHORE_INFO,
        .handleType = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT,
    };
    VkExternalSemaphoreProperties props = { .sType = VK_STRUCTURE_TYPE_EXTERNAL_SEMAPHORE_PROPERTIES };
    if (vk.has[EXT_SEMAPHORE_FD] && vk.semaphore_properties) vk.semaphore_properties(vk.gpu, &query, &props);
    if (props.externalSemaphoreFeatures & VK_EXTERNAL_SEMAPHORE_FEATURE_EXPORTABLE_BIT) {
        VkExportSemaphoreCreateInfo export = {
            .sType = VK_STRUCTURE_TYPE_EXPORT_SEMAPHORE_CREATE_INFO,
            .handleTypes = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT,
        };
        VkSemaphoreCreateInfo info = { .sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO, .pNext = &export };
        VkSemaphore sem;
        if ((r = DEV(vkCreateSemaphore)(vk.device, &info, NULL, &sem)) == VK_SUCCESS) {
            VkSubmitInfo submit = {
                .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
                .signalSemaphoreCount = 1,
                .pSignalSemaphores = &sem,
            };
            VkSemaphoreGetFdInfoKHR get = {
                .sType = VK_STRUCTURE_TYPE_SEMAPHORE_GET_FD_INFO_KHR,
                .semaphore = sem,
                .handleType = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT,
            };
            int fd = -1;
            if ((r = run_on_gpu(NULL, NULL, &submit)) == VK_SUCCESS &&
                (r = DEV(vkGetSemaphoreFdKHR)(vk.device, &get, &fd)) == VK_SUCCESS) {
                /* -1 is allowed: already signalled, nothing to wait for. */
                struct pollfd p = { .fd = fd, .events = POLLIN };
                sync_fd = fd < 0 || poll(&p, 1, 1000) == 1;
                if (!sync_fd) why(a, "the sync_file never signalled");
                if (fd >= 0) close(fd);
            } else {
                why(a, "exporting a sync_file (%d)", r);
            }
            DEV(vkDestroySemaphore)(vk.device, sem, NULL);
        } else {
            why(a, "creating an exportable semaphore (%d)", r);
        }
    } else if (a->ok) {
        why(a, "semaphores cannot be exported as sync_file");
    }
    extra(a, ",\"timeline\":%s,\"sync_fd\":%s", timeline ? "true" : "false", sync_fd ? "true" : "false");
    a->ok = timeline && sync_fd;
}

/* --- --ubwc ---------------------------------------------------------------- */

struct ubwc_frame {
    VkImage image;
    VkImageView view;
    VkBuffer buffer;
    VkClearColorValue color;
};

static void barrier(VkCommandBuffer cmd, VkImage image, VkImageLayout from, VkImageLayout to,
                    VkPipelineStageFlags src_stage, VkAccessFlags src, VkPipelineStageFlags dst_stage, VkAccessFlags dst) {
    VkImageMemoryBarrier b = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
        .srcAccessMask = src,
        .dstAccessMask = dst,
        .oldLayout = from,
        .newLayout = to,
        .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .image = image,
        .subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 },
    };
    DEV(vkCmdPipelineBarrier)(cmd, src_stage, dst_stage, 0, 0, NULL, 0, NULL, 1, &b);
}

/* Clear (in a render pass where there is dynamic rendering), then copy one pixel. */
static void record_ubwc(VkCommandBuffer cmd, const struct ubwc_frame *f) {
    VkImageLayout copy_from;
    if (vk.dynamic_rendering) {
        barrier(cmd, f->image, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                VK_PIPELINE_STAGE_TRANSFER_BIT, 0, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT);
        VkRenderingAttachmentInfo attachment = {
            .sType = VK_STRUCTURE_TYPE_RENDERING_ATTACHMENT_INFO,
            .imageView = f->view,
            .imageLayout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
            .loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR,
            .storeOp = VK_ATTACHMENT_STORE_OP_STORE,
            .clearValue = { .color = f->color },
        };
        VkRenderingInfo info = {
            .sType = VK_STRUCTURE_TYPE_RENDERING_INFO,
            .renderArea = { { 0, 0 }, { UBWC_SIZE, UBWC_SIZE } },
            .layerCount = 1,
            .colorAttachmentCount = 1,
            .pColorAttachments = &attachment,
        };
        PFN_vkCmdBeginRendering begin = DEV(vkCmdBeginRendering);
        PFN_vkCmdEndRendering end = DEV(vkCmdEndRendering);
        begin(cmd, &info);
        end(cmd);
        barrier(cmd, f->image, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
                VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_READ_BIT);
        copy_from = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
    } else {
        barrier(cmd, f->image, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                VK_PIPELINE_STAGE_TRANSFER_BIT, 0, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);
        VkImageSubresourceRange range = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 };
        DEV(vkCmdClearColorImage)(cmd, f->image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, &f->color, 1, &range);
        barrier(cmd, f->image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK_ACCESS_TRANSFER_READ_BIT);
        copy_from = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
    }
    VkBufferImageCopy region = {
        .imageSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 },
        .imageOffset = { UBWC_PIXEL, UBWC_PIXEL, 0 },
        .imageExtent = { 1, 1, 1 },
    };
    DEV(vkCmdCopyImageToBuffer)(cmd, f->image, copy_from, f->buffer, 1, &region);
    VkBufferMemoryBarrier host = {
        .sType = VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER,
        .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
        .dstAccessMask = VK_ACCESS_HOST_READ_BIT,
        .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .buffer = f->buffer,
        .size = VK_WHOLE_SIZE,
    };
    DEV(vkCmdPipelineBarrier)(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT, 0, 0, NULL, 1, &host, 0,
                              NULL);
}

/* Prints the --ubwc answer; 0 if it ran (whatever it found), else 1. */
static int test_ubwc(double seconds, const char *device_name) {
    VkResult r;
    /* An image as WebGL's: drawn into and read back, so Turnip compresses it. */
    VkImageCreateInfo info = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO,
        .imageType = VK_IMAGE_TYPE_2D,
        .format = VK_FORMAT_R8G8B8A8_UNORM,
        .extent = { UBWC_SIZE, UBWC_SIZE, 1 },
        .mipLevels = 1,
        .arrayLayers = 1,
        .samples = VK_SAMPLE_COUNT_1_BIT,
        .tiling = VK_IMAGE_TILING_OPTIMAL,
        .usage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT,
        .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED,
    };
    struct ubwc_frame f = { 0 };
    if ((r = DEV(vkCreateImage)(vk.device, &info, NULL, &f.image)) != VK_SUCCESS) return fail("ubwc: vkCreateImage", r);
    VkMemoryRequirements need;
    DEV(vkGetImageMemoryRequirements)(vk.device, f.image, &need);
    VkMemoryAllocateInfo alloc = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
        .allocationSize = need.size,
        .memoryTypeIndex = memory_type(need.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT),
    };
    if (alloc.memoryTypeIndex == UINT32_MAX) alloc.memoryTypeIndex = memory_type(need.memoryTypeBits, 0);
    VkDeviceMemory image_mem;
    if ((r = DEV(vkAllocateMemory)(vk.device, &alloc, NULL, &image_mem)) != VK_SUCCESS)
        return fail("ubwc: image memory", r);
    DEV(vkBindImageMemory)(vk.device, f.image, image_mem, 0);
    VkImageViewCreateInfo view_info = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO,
        .image = f.image,
        .viewType = VK_IMAGE_VIEW_TYPE_2D,
        .format = info.format,
        .subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 },
    };
    if ((r = DEV(vkCreateImageView)(vk.device, &view_info, NULL, &f.view)) != VK_SUCCESS)
        return fail("ubwc: vkCreateImageView", r);

    VkBufferCreateInfo buffer_info = {
        .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
        .size = 4,
        .usage = VK_BUFFER_USAGE_TRANSFER_DST_BIT,
    };
    if ((r = DEV(vkCreateBuffer)(vk.device, &buffer_info, NULL, &f.buffer)) != VK_SUCCESS)
        return fail("ubwc: vkCreateBuffer", r);
    DEV(vkGetBufferMemoryRequirements)(vk.device, f.buffer, &need);
    alloc.allocationSize = need.size;
    alloc.memoryTypeIndex =
        memory_type(need.memoryTypeBits, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
    VkDeviceMemory buffer_mem;
    if ((r = DEV(vkAllocateMemory)(vk.device, &alloc, NULL, &buffer_mem)) != VK_SUCCESS)
        return fail("ubwc: buffer memory", r);
    DEV(vkBindBufferMemory)(vk.device, f.buffer, buffer_mem, 0);
    volatile uint8_t *pixel;
    if ((r = DEV(vkMapMemory)(vk.device, buffer_mem, 0, 4, 0, (void **)&pixel)) != VK_SUCCESS)
        return fail("ubwc: vkMapMemory", r);

    /* Two colors in turn, each exact in 8 bits, so a stale read shows too. */
    static const uint8_t colors[2][4] = { { 51, 102, 153, 255 }, { 204, 153, 102, 255 } };
    VkCommandPoolCreateInfo pool_info = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
        .queueFamilyIndex = vk.family,
    };
    VkCommandPool pool;
    if ((r = DEV(vkCreateCommandPool)(vk.device, &pool_info, NULL, &pool)) != VK_SUCCESS)
        return fail("ubwc: vkCreateCommandPool", r);
    VkCommandBufferAllocateInfo cmd_info = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
        .commandPool = pool,
        .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY,
        .commandBufferCount = 2,
    };
    VkCommandBuffer cmds[2];
    if ((r = DEV(vkAllocateCommandBuffers)(vk.device, &cmd_info, cmds)) != VK_SUCCESS)
        return fail("ubwc: vkAllocateCommandBuffers", r);
    for (int i = 0; i < 2; i++) {
        for (int c = 0; c < 4; c++) f.color.float32[c] = colors[i][c] / 255.0f;
        VkCommandBufferBeginInfo begin = { .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO };
        DEV(vkBeginCommandBuffer)(cmds[i], &begin);
        record_ubwc(cmds[i], &f);
        if ((r = DEV(vkEndCommandBuffer)(cmds[i])) != VK_SUCCESS) return fail("ubwc: vkEndCommandBuffer", r);
    }
    VkFenceCreateInfo fence_info = { .sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO };
    VkFence fence;
    if ((r = DEV(vkCreateFence)(vk.device, &fence_info, NULL, &fence)) != VK_SUCCESS)
        return fail("ubwc: vkCreateFence", r);

    unsigned long long frames = 0, zeros = 0, wrong = 0;
    double times[UBWC_TIMES];
    unsigned kept = 0;
    double start = now_ms(), elapsed = 0;
    while ((elapsed = (now_ms() - start) / 1000) < seconds) {
        int i = frames & 1;
        VkSubmitInfo submit = { .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .commandBufferCount = 1, .pCommandBuffers = &cmds[i] };
        if ((r = DEV(vkQueueSubmit)(vk.queue, 1, &submit, fence)) != VK_SUCCESS) return fail("ubwc: vkQueueSubmit", r);
        if ((r = DEV(vkWaitForFences)(vk.device, 1, &fence, VK_TRUE, FENCE_TIMEOUT_NS)) != VK_SUCCESS)
            return fail("ubwc: the GPU did not finish", r);
        DEV(vkResetFences)(vk.device, 1, &fence);
        frames++;
        uint8_t got[4] = { pixel[0], pixel[1], pixel[2], pixel[3] };
        if (!memcmp(got, colors[i], 4)) continue;
        if (!got[0] && !got[1] && !got[2] && !got[3]) zeros++;
        else wrong++;
        if (kept < UBWC_TIMES) times[kept++] = elapsed;
    }

    const char *hint = getenv("TU_UBWC_FLAG_HINT");
    const char *debug = getenv("TU_DEBUG");
    printf("{\"ok\":true,\"device\":");
    json_string(device_name);
    printf(",\"ubwc\":{\"seconds\":%.0f,\"frames\":%llu,\"zero_reads\":%llu,\"wrong_reads\":%llu,\"clear\":\"%s\"",
           elapsed, frames, zeros, wrong, vk.dynamic_rendering ? "render_pass" : "clear_image");
    printf(",\"hint\":");
    json_string(hint ? hint : "default");
    printf(",\"tu_debug\":");
    json_string(debug ? debug : "");
    printf(",\"failure_times\":[");
    for (unsigned k = 0; k < kept; k++) printf("%s%.1f", k ? "," : "", times[k]);
    printf("]}}\n");
    return 0;
}

/* --- Vulkan itself --------------------------------------------------------- */

#define INSTANCE_FN(name) PFN_##name name = (PFN_##name)get_instance_proc(instance, #name)

int main(int argc, char **argv) {
    double ubwc_seconds = 0;
    if (argc == 3 && !strcmp(argv[1], "--ubwc")) {
        if (sscanf(argv[2], "%lf", &ubwc_seconds) != 1 || ubwc_seconds <= 0) ubwc_seconds = 0;
    }
    if (argc > 1 && ubwc_seconds <= 0) {
        fprintf(stderr, "usage: %s [--ubwc <seconds>]\n", argv[0]);
        return 2;
    }
    void *loader = dlopen("libvulkan.so.1", RTLD_NOW | RTLD_LOCAL);
    if (!loader) {
        printf("{\"ok\":false,\"step\":\"dlopen libvulkan.so.1\",\"result\":0}\n");
        return 1;
    }
    get_instance_proc = (PFN_vkGetInstanceProcAddr)dlsym(loader, "vkGetInstanceProcAddr");
    if (!get_instance_proc) return fail("vkGetInstanceProcAddr", VK_ERROR_INITIALIZATION_FAILED);

    VkInstance instance = VK_NULL_HANDLE;
    PFN_vkCreateInstance vkCreateInstance = (PFN_vkCreateInstance)get_instance_proc(NULL, "vkCreateInstance");
    VkApplicationInfo app = {
        .sType = VK_STRUCTURE_TYPE_APPLICATION_INFO,
        .pApplicationName = "virtola-gpu-probe",
        .apiVersion = VK_API_VERSION_1_3,
    };
    VkInstanceCreateInfo instance_info = {
        .sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO,
        .pApplicationInfo = &app,
    };
    VkResult r = vkCreateInstance(&instance_info, NULL, &instance);
    if (r != VK_SUCCESS) return fail("vkCreateInstance", r);

    INSTANCE_FN(vkEnumeratePhysicalDevices);
    INSTANCE_FN(vkGetPhysicalDeviceProperties);
    INSTANCE_FN(vkGetPhysicalDeviceProperties2);
    INSTANCE_FN(vkGetPhysicalDeviceFeatures2);
    INSTANCE_FN(vkGetPhysicalDeviceQueueFamilyProperties);
    INSTANCE_FN(vkGetPhysicalDeviceMemoryProperties);
    INSTANCE_FN(vkEnumerateDeviceExtensionProperties);
    INSTANCE_FN(vkCreateDevice);
    INSTANCE_FN(vkGetDeviceProcAddr);
    vk.get_device_proc = vkGetDeviceProcAddr;
    vk.format_properties2 =
        (PFN_vkGetPhysicalDeviceFormatProperties2)get_instance_proc(instance, "vkGetPhysicalDeviceFormatProperties2");
    vk.semaphore_properties = (PFN_vkGetPhysicalDeviceExternalSemaphoreProperties)get_instance_proc(
        instance, "vkGetPhysicalDeviceExternalSemaphoreProperties");

    uint32_t count = 1;
    r = vkEnumeratePhysicalDevices(instance, &count, &vk.gpu);
    if ((r != VK_SUCCESS && r != VK_INCOMPLETE) || count == 0) return fail("vkEnumeratePhysicalDevices", r);

    VkPhysicalDeviceProperties props;
    vkGetPhysicalDeviceProperties(vk.gpu, &props);
    VkPhysicalDeviceDriverProperties driver = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRIVER_PROPERTIES };
    if (props.apiVersion >= VK_API_VERSION_1_2 && vkGetPhysicalDeviceProperties2) {
        VkPhysicalDeviceProperties2 props2 = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2, .pNext = &driver };
        vkGetPhysicalDeviceProperties2(vk.gpu, &props2);
    }

    VkExtensionProperties extensions[512];
    uint32_t extension_count = 512;
    vkEnumerateDeviceExtensionProperties(vk.gpu, NULL, &extension_count, extensions);
    const char *enable[sizeof(ENABLED) / sizeof(ENABLED[0])];
    uint32_t enable_count = 0;
    for (uint32_t i = 0; i < extension_count; i++) {
        for (size_t w = 0; w < N_WATCHED; w++)
            if (!strcmp(extensions[i].extensionName, WATCHED[w])) vk.has[w] = 1;
        for (size_t e = 0; e < sizeof(ENABLED) / sizeof(ENABLED[0]); e++)
            if (!strcmp(extensions[i].extensionName, ENABLED[e])) enable[enable_count++] = ENABLED[e];
    }

    /* Timeline semaphores: core in Vulkan 1.2, but a feature to turn on. */
    /* Dynamic rendering (core in 1.3) for --ubwc's render pass clear. */
    VkPhysicalDeviceDynamicRenderingFeatures dynamic = {
        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DYNAMIC_RENDERING_FEATURES,
    };
    VkPhysicalDeviceTimelineSemaphoreFeatures timeline = {
        .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_TIMELINE_SEMAPHORE_FEATURES,
        .pNext = props.apiVersion >= VK_API_VERSION_1_3 ? &dynamic : NULL,
    };
    if (props.apiVersion >= VK_API_VERSION_1_2 && vkGetPhysicalDeviceFeatures2) {
        VkPhysicalDeviceFeatures2 features = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2, .pNext = &timeline };
        vkGetPhysicalDeviceFeatures2(vk.gpu, &features);
    }
    vk.timeline_feature = timeline.timelineSemaphore;
    vk.dynamic_rendering = dynamic.dynamicRendering;
    /* Only what is on goes into the chain. */
    timeline.pNext = vk.dynamic_rendering ? &dynamic : NULL;

    VkQueueFamilyProperties families[16];
    uint32_t family_count = 16;
    vkGetPhysicalDeviceQueueFamilyProperties(vk.gpu, &family_count, families);
    vk.family = UINT32_MAX;
    for (uint32_t i = 0; i < family_count && vk.family == UINT32_MAX; i++)
        if (families[i].queueFlags & VK_QUEUE_GRAPHICS_BIT) vk.family = i;
    if (vk.family == UINT32_MAX) return fail("no graphics queue", VK_ERROR_FEATURE_NOT_PRESENT);

    float priority = 1.0f;
    VkDeviceQueueCreateInfo queue_info = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO,
        .queueFamilyIndex = vk.family,
        .queueCount = 1,
        .pQueuePriorities = &priority,
    };
    VkDeviceCreateInfo device_info = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,
        .pNext = vk.timeline_feature ? (void *)&timeline : vk.dynamic_rendering ? (void *)&dynamic : NULL,
        .queueCreateInfoCount = 1,
        .pQueueCreateInfos = &queue_info,
        .enabledExtensionCount = enable_count,
        .ppEnabledExtensionNames = enable,
    };
    /* As the GPU offers them, for the report; vk.has becomes what is on. */
    int available[N_WATCHED];
    memcpy(available, vk.has, sizeof(available));
    r = vkCreateDevice(vk.gpu, &device_info, NULL, &vk.device);
    int plain_device = 0;
    if (r != VK_SUCCESS) {
        /* Without the extras, so they do not decide whether Vulkan works. */
        device_info.pNext = NULL;
        device_info.enabledExtensionCount = 0;
        vk.timeline_feature = 0;
        vk.dynamic_rendering = 0;
        memset(vk.has, 0, sizeof(vk.has));
        plain_device = 1;
        r = vkCreateDevice(vk.gpu, &device_info, NULL, &vk.device);
    }
    if (r != VK_SUCCESS) return fail("vkCreateDevice", r);
    DEV(vkGetDeviceQueue)(vk.device, vk.family, 0, &vk.queue);
    vkGetPhysicalDeviceMemoryProperties(vk.gpu, &vk.memory);

    /* A buffer the CPU can read, filled by the GPU. */
    VkBufferCreateInfo buffer_info = {
        .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
        .size = WORDS * 4,
        .usage = VK_BUFFER_USAGE_TRANSFER_DST_BIT,
    };
    VkBuffer buffer;
    if ((r = DEV(vkCreateBuffer)(vk.device, &buffer_info, NULL, &buffer)) != VK_SUCCESS) return fail("vkCreateBuffer", r);
    VkMemoryRequirements need;
    DEV(vkGetBufferMemoryRequirements)(vk.device, buffer, &need);
    uint32_t type = memory_type(need.memoryTypeBits, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
    if (type == UINT32_MAX) return fail("no host-visible memory", VK_ERROR_FEATURE_NOT_PRESENT);
    VkMemoryAllocateInfo alloc = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
        .allocationSize = need.size,
        .memoryTypeIndex = type,
    };
    VkDeviceMemory mem;
    if ((r = DEV(vkAllocateMemory)(vk.device, &alloc, NULL, &mem)) != VK_SUCCESS) return fail("vkAllocateMemory", r);
    if ((r = DEV(vkBindBufferMemory)(vk.device, buffer, mem, 0)) != VK_SUCCESS) return fail("vkBindBufferMemory", r);
    volatile uint32_t *words;
    if ((r = DEV(vkMapMemory)(vk.device, mem, 0, WORDS * 4, 0, (void **)&words)) != VK_SUCCESS)
        return fail("vkMapMemory", r);
    for (uint32_t i = 0; i < WORDS; i++) words[i] = 0;

    double started = now_ms();
    struct fill f = { buffer, PATTERN };
    r = run_on_gpu(record_fill, &f, NULL);
    if (r != VK_SUCCESS) return fail(r == VK_TIMEOUT ? "the GPU did not finish (timeout)" : "running on the GPU", r);
    double fill_ms = now_ms() - started;

    uint32_t wrong = 0;
    for (uint32_t i = 0; i < WORDS; i++) wrong += words[i] != PATTERN;
    if (wrong) {
        printf("{\"ok\":false,\"step\":\"the GPU wrote wrong data\",\"result\":0,\"wrong_words\":%u}\n", wrong);
        return 1;
    }

    if (ubwc_seconds > 0) return test_ubwc(ubwc_seconds, props.deviceName);

    /* Vulkan works; now what more there is, each on its own. */
    struct answer external = { 0 }, modifiers = { 0 }, sync = { 0 };
    check_external_memory(&external);
    check_drm_modifiers(&modifiers);
    check_sync(&sync);

    printf("{\"ok\":true,\"device\":");
    json_string(props.deviceName);
    printf(",\"driver\":");
    json_string(driver.driverName);
    printf(",\"driver_info\":");
    json_string(driver.driverInfo);
    printf(",\"api\":\"%u.%u.%u\",\"vendor\":%u,\"device_id\":%u,\"extensions\":{", VK_API_VERSION_MAJOR(props.apiVersion),
           VK_API_VERSION_MINOR(props.apiVersion), VK_API_VERSION_PATCH(props.apiVersion), props.vendorID,
           props.deviceID);
    for (size_t w = 0; w < N_WATCHED; w++)
        printf("%s\"%s\":%s", w ? "," : "", WATCHED[w], available[w] ? "true" : "false");
    printf("},\"extension_count\":%u,\"fill_ms\":%.2f", extension_count, fill_ms);
    if (plain_device) printf(",\"plain_device\":true");
    printf(",\"checks\":{");
    print_answer("external_memory", &external);
    putchar(',');
    print_answer("drm_modifiers", &modifiers);
    putchar(',');
    print_answer("sync", &sync);
    printf("}}\n");
    DEV(vkFreeMemory)(vk.device, mem, NULL);
    DEV(vkDestroyBuffer)(vk.device, buffer, NULL);
    DEV(vkDestroyDevice)(vk.device, NULL);
    return 0;
}
