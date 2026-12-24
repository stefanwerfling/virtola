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
 * Prints one JSON object on stdout, e.g.
 *   {"ok":true,"device":"Turnip Adreno (TM) 740","driver":"turnip Mesa driver",
 *    "driver_info":"Mesa 25.2.8","api":"1.3.335","vendor":20803,"device_id":...,
 *    "extensions":{...},"fill_ms":1.2}
 *   {"ok":false,"step":"vkCreateDevice","result":-3}
 * and exits with 0 if it works, else 1.
 */
#define VK_NO_PROTOTYPES
#include <vulkan/vulkan.h>

#include <dlfcn.h>
#include <stdio.h>
#include <string.h>
#include <time.h>

#define WORDS 16384u
#define PATTERN 0xC0FFEE11u
#define FENCE_TIMEOUT_NS 5000000000ull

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

#define INSTANCE_FN(name) PFN_##name name = (PFN_##name)get_instance_proc(instance, #name)
#define DEVICE_FN(name) PFN_##name name = (PFN_##name)vkGetDeviceProcAddr(device, #name)

/* The extensions the desktop's OpenGL (Zink) and DRI3 buffer sharing use. */
static const char *const WATCHED[] = {
    "VK_KHR_external_memory_fd",
    "VK_EXT_external_memory_dma_buf",
    "VK_EXT_image_drm_format_modifier",
    "VK_KHR_timeline_semaphore",
    "VK_EXT_robustness2",
};

int main(void) {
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
        .apiVersion = VK_API_VERSION_1_1,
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
    INSTANCE_FN(vkGetPhysicalDeviceQueueFamilyProperties);
    INSTANCE_FN(vkGetPhysicalDeviceMemoryProperties);
    INSTANCE_FN(vkEnumerateDeviceExtensionProperties);
    INSTANCE_FN(vkCreateDevice);
    INSTANCE_FN(vkGetDeviceProcAddr);

    uint32_t count = 1;
    VkPhysicalDevice gpu = VK_NULL_HANDLE;
    r = vkEnumeratePhysicalDevices(instance, &count, &gpu);
    if ((r != VK_SUCCESS && r != VK_INCOMPLETE) || count == 0) return fail("vkEnumeratePhysicalDevices", r);

    VkPhysicalDeviceProperties props;
    vkGetPhysicalDeviceProperties(gpu, &props);
    VkPhysicalDeviceDriverProperties driver = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRIVER_PROPERTIES };
    if (props.apiVersion >= VK_API_VERSION_1_2 && vkGetPhysicalDeviceProperties2) {
        VkPhysicalDeviceProperties2 props2 = { .sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2, .pNext = &driver };
        vkGetPhysicalDeviceProperties2(gpu, &props2);
    }

    VkExtensionProperties extensions[512];
    uint32_t extension_count = 512;
    vkEnumerateDeviceExtensionProperties(gpu, NULL, &extension_count, extensions);
    int has[sizeof(WATCHED) / sizeof(WATCHED[0])] = { 0 };
    for (uint32_t i = 0; i < extension_count; i++)
        for (size_t w = 0; w < sizeof(WATCHED) / sizeof(WATCHED[0]); w++)
            if (!strcmp(extensions[i].extensionName, WATCHED[w])) has[w] = 1;

    VkQueueFamilyProperties families[16];
    uint32_t family_count = 16;
    vkGetPhysicalDeviceQueueFamilyProperties(gpu, &family_count, families);
    uint32_t family = UINT32_MAX;
    for (uint32_t i = 0; i < family_count && family == UINT32_MAX; i++)
        if (families[i].queueFlags & VK_QUEUE_GRAPHICS_BIT) family = i;
    if (family == UINT32_MAX) return fail("no graphics queue", VK_ERROR_FEATURE_NOT_PRESENT);

    float priority = 1.0f;
    VkDeviceQueueCreateInfo queue_info = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO,
        .queueFamilyIndex = family,
        .queueCount = 1,
        .pQueuePriorities = &priority,
    };
    VkDeviceCreateInfo device_info = {
        .sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO,
        .queueCreateInfoCount = 1,
        .pQueueCreateInfos = &queue_info,
    };
    VkDevice device;
    r = vkCreateDevice(gpu, &device_info, NULL, &device);
    if (r != VK_SUCCESS) return fail("vkCreateDevice", r);

    DEVICE_FN(vkGetDeviceQueue);
    DEVICE_FN(vkCreateBuffer);
    DEVICE_FN(vkGetBufferMemoryRequirements);
    DEVICE_FN(vkAllocateMemory);
    DEVICE_FN(vkBindBufferMemory);
    DEVICE_FN(vkMapMemory);
    DEVICE_FN(vkCreateCommandPool);
    DEVICE_FN(vkAllocateCommandBuffers);
    DEVICE_FN(vkBeginCommandBuffer);
    DEVICE_FN(vkCmdFillBuffer);
    DEVICE_FN(vkEndCommandBuffer);
    DEVICE_FN(vkCreateFence);
    DEVICE_FN(vkQueueSubmit);
    DEVICE_FN(vkWaitForFences);
    DEVICE_FN(vkDestroyDevice);

    VkQueue queue;
    vkGetDeviceQueue(device, family, 0, &queue);

    /* A buffer the CPU can read, filled by the GPU. */
    VkBufferCreateInfo buffer_info = {
        .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
        .size = WORDS * 4,
        .usage = VK_BUFFER_USAGE_TRANSFER_DST_BIT,
    };
    VkBuffer buffer;
    if ((r = vkCreateBuffer(device, &buffer_info, NULL, &buffer)) != VK_SUCCESS) return fail("vkCreateBuffer", r);
    VkMemoryRequirements need;
    vkGetBufferMemoryRequirements(device, buffer, &need);
    VkPhysicalDeviceMemoryProperties memory;
    vkGetPhysicalDeviceMemoryProperties(gpu, &memory);
    const VkMemoryPropertyFlags wanted = VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
    uint32_t type = UINT32_MAX;
    for (uint32_t i = 0; i < memory.memoryTypeCount && type == UINT32_MAX; i++)
        if ((need.memoryTypeBits & (1u << i)) && (memory.memoryTypes[i].propertyFlags & wanted) == wanted) type = i;
    if (type == UINT32_MAX) return fail("no host-visible memory", VK_ERROR_FEATURE_NOT_PRESENT);
    VkMemoryAllocateInfo alloc = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
        .allocationSize = need.size,
        .memoryTypeIndex = type,
    };
    VkDeviceMemory mem;
    if ((r = vkAllocateMemory(device, &alloc, NULL, &mem)) != VK_SUCCESS) return fail("vkAllocateMemory", r);
    if ((r = vkBindBufferMemory(device, buffer, mem, 0)) != VK_SUCCESS) return fail("vkBindBufferMemory", r);
    volatile uint32_t *words;
    if ((r = vkMapMemory(device, mem, 0, WORDS * 4, 0, (void **)&words)) != VK_SUCCESS) return fail("vkMapMemory", r);
    for (uint32_t i = 0; i < WORDS; i++) words[i] = 0;

    VkCommandPoolCreateInfo pool_info = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
        .queueFamilyIndex = family,
    };
    VkCommandPool pool;
    if ((r = vkCreateCommandPool(device, &pool_info, NULL, &pool)) != VK_SUCCESS) return fail("vkCreateCommandPool", r);
    VkCommandBufferAllocateInfo cmd_info = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
        .commandPool = pool,
        .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY,
        .commandBufferCount = 1,
    };
    VkCommandBuffer cmd;
    if ((r = vkAllocateCommandBuffers(device, &cmd_info, &cmd)) != VK_SUCCESS)
        return fail("vkAllocateCommandBuffers", r);
    VkCommandBufferBeginInfo begin = { .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO };
    vkBeginCommandBuffer(cmd, &begin);
    vkCmdFillBuffer(cmd, buffer, 0, VK_WHOLE_SIZE, PATTERN);
    if ((r = vkEndCommandBuffer(cmd)) != VK_SUCCESS) return fail("vkEndCommandBuffer", r);

    VkFenceCreateInfo fence_info = { .sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO };
    VkFence fence;
    if ((r = vkCreateFence(device, &fence_info, NULL, &fence)) != VK_SUCCESS) return fail("vkCreateFence", r);
    VkSubmitInfo submit = {
        .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
        .commandBufferCount = 1,
        .pCommandBuffers = &cmd,
    };
    double started = now_ms();
    if ((r = vkQueueSubmit(queue, 1, &submit, fence)) != VK_SUCCESS) return fail("vkQueueSubmit", r);
    r = vkWaitForFences(device, 1, &fence, VK_TRUE, FENCE_TIMEOUT_NS);
    if (r != VK_SUCCESS) return fail(r == VK_TIMEOUT ? "the GPU did not finish (timeout)" : "vkWaitForFences", r);
    double fill_ms = now_ms() - started;

    uint32_t wrong = 0;
    for (uint32_t i = 0; i < WORDS; i++) wrong += words[i] != PATTERN;
    if (wrong) {
        printf("{\"ok\":false,\"step\":\"the GPU wrote wrong data\",\"result\":0,\"wrong_words\":%u}\n", wrong);
        return 1;
    }

    printf("{\"ok\":true,\"device\":");
    json_string(props.deviceName);
    printf(",\"driver\":");
    json_string(driver.driverName);
    printf(",\"driver_info\":");
    json_string(driver.driverInfo);
    printf(",\"api\":\"%u.%u.%u\",\"vendor\":%u,\"device_id\":%u,\"extensions\":{", VK_API_VERSION_MAJOR(props.apiVersion),
           VK_API_VERSION_MINOR(props.apiVersion), VK_API_VERSION_PATCH(props.apiVersion), props.vendorID,
           props.deviceID);
    for (size_t w = 0; w < sizeof(WATCHED) / sizeof(WATCHED[0]); w++)
        printf("%s\"%s\":%s", w ? "," : "", WATCHED[w], has[w] ? "true" : "false");
    printf("},\"extension_count\":%u,\"fill_ms\":%.2f}\n", extension_count, fill_ms);
    vkDestroyDevice(device, NULL);
    return 0;
}
