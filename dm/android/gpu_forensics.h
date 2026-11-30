// [D3] GPU loss forensics (issues #39 / #49: VK_ERROR_DEVICE_LOST on Turnip / Adreno 650, no VK_EXT_device_fault report).
// DM_GFX_FORENSICS (default 1 in the test build, 0 off). Three parts, all printed once at the fatal (xbg_fatalf with a device-lost text):
//   - a ring of the last 4096 GPU-side host events with their thread and time: every vkQueueSubmit, vkQueuePresentKHR,
//     vkAcquireNextImageKHR, vkResetCommandPool, vkFreeMemory, vkDestroyImage / Buffer / ImageView, vkDeviceWaitIdle / QueueWaitIdle, and
//     the gpu-floor pulse (a raw KGSL command on its own kernel context); the dump shows the last 3 s before the fatal, oldest first;
//   - the kernel's verdict per KGSL context (KGSL_PROP_GPU_RESET_STAT on every context each /dev/kgsl-3d* descriptor of this process
//     owns: none / GUILTY / innocent / unknown reset; Turnip may already have read and cleared its own queue's), the gpu-floor context
//     named as such;
//   - (in the engine, DM_GFX_CRUMBS, on in the test build) the GPU progress markers: the last finished pass and the first unfinished one.
// vk_driver.c dm_vk_resolve: every resolved slot also goes through dm_gfr_wrap (outermost, after dm_venc_wrap).
#pragma once
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif
enum { GFR_SUBMIT = 1, GFR_PRESENT, GFR_ACQUIRE, GFR_POOL_RESET, GFR_FREE_MEM, GFR_DESTROY_IMAGE, GFR_DESTROY_BUFFER, GFR_DESTROY_VIEW,
       GFR_IDLE_WAIT, GFR_PULSE, GFR_ALLOC_MEM };
int dm_gfr_on(void);
void dm_gfr_note(int kind, uint64_t a, uint64_t b);
void *dm_gfr_wrap(const char *name, void *real);
// The fatal's report (any thread, once per process); log = the engine's log callback.
void dm_gfr_fatal(void (*log)(const char *fmt, ...));
#ifdef __cplusplus
}
#endif
