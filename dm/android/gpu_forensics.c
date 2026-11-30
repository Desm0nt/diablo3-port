// [D3] GPU loss forensics: see gpu_forensics.h (issues #39 / #49, test build).
#include "gpu_forensics.h"
#include <vulkan/vulkan.h>
#include <dirent.h>
#include <errno.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/syscall.h>
#include <time.h>
#include <unistd.h>

static inline uint64_t now_ns(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return (uint64_t)t.tv_sec * 1000000000ull + (uint64_t)t.tv_nsec; }

int dm_gfr_on(void) {
    static int on = -1;
    if (on < 0) { const char *e = getenv("DM_GFX_FORENSICS"); on = e && *e ? atoi(e) != 0 : 1; }
    return on;
}

// ---- the event ring (writers: any thread, lock-free; the dump tolerates a torn entry)
typedef struct { uint64_t ns, a, b; uint32_t tid; uint32_t kind; } gfr_ev;
enum { GFR_N = 4096 };
static gfr_ev g_ev[GFR_N];
static _Atomic uint32_t g_ev_n;
void dm_gfr_note(int kind, uint64_t a, uint64_t b) {
    if (!dm_gfr_on()) return;
    const uint32_t i = atomic_fetch_add_explicit(&g_ev_n, 1, memory_order_relaxed) % GFR_N;
    gfr_ev *e = &g_ev[i];
    e->kind = 0; e->ns = now_ns(); e->a = a; e->b = b; e->tid = (uint32_t)syscall(SYS_gettid);
    __atomic_store_n(&e->kind, (uint32_t)kind, __ATOMIC_RELEASE);
}

// ---- the wrappers (behind the trampoline table, see vk_driver.c dm_vk_resolve)
static PFN_vkQueueSubmit r_submit; static PFN_vkQueuePresentKHR r_present; static PFN_vkAcquireNextImageKHR r_acquire;
static PFN_vkResetCommandPool r_pool_reset; static PFN_vkFreeMemory r_free; static PFN_vkAllocateMemory r_alloc;
static PFN_vkDestroyImage r_dimage; static PFN_vkDestroyBuffer r_dbuffer; static PFN_vkDestroyImageView r_dview;
static PFN_vkDeviceWaitIdle r_dev_idle; static PFN_vkQueueWaitIdle r_queue_idle;

static VkResult VKAPI_CALL w_submit(VkQueue q, uint32_t n, const VkSubmitInfo *si, VkFence f) {
    uint32_t cbs = 0; for (uint32_t i = 0; i < n; i++) cbs += si[i].commandBufferCount;
    const VkResult r = r_submit(q, n, si, f);
    dm_gfr_note(GFR_SUBMIT, cbs | (uint64_t)(uint32_t)r << 32, (uint64_t)f);
    return r;
}
static VkResult VKAPI_CALL w_present(VkQueue q, const VkPresentInfoKHR *pi) {
    const VkResult r = r_present(q, pi);
    dm_gfr_note(GFR_PRESENT, (uint32_t)r, pi && pi->swapchainCount ? pi->pImageIndices[0] : ~0u);
    return r;
}
static VkResult VKAPI_CALL w_acquire(VkDevice d, VkSwapchainKHR s, uint64_t t, VkSemaphore sem, VkFence f, uint32_t *idx) {
    const VkResult r = r_acquire(d, s, t, sem, f, idx);
    dm_gfr_note(GFR_ACQUIRE, (uint32_t)r, idx ? *idx : ~0u);
    return r;
}
static VkResult VKAPI_CALL w_pool_reset(VkDevice d, VkCommandPool p, VkCommandPoolResetFlags fl) {
    const VkResult r = r_pool_reset(d, p, fl);
    dm_gfr_note(GFR_POOL_RESET, (uint64_t)p, (uint32_t)r);
    return r;
}
static void VKAPI_CALL w_free(VkDevice d, VkDeviceMemory m, const VkAllocationCallbacks *a) { dm_gfr_note(GFR_FREE_MEM, (uint64_t)m, 0); r_free(d, m, a); }
static VkResult VKAPI_CALL w_alloc(VkDevice d, const VkMemoryAllocateInfo *ai, const VkAllocationCallbacks *a, VkDeviceMemory *m) {
    const VkResult r = r_alloc(d, ai, a, m);
    dm_gfr_note(GFR_ALLOC_MEM, ai ? ai->allocationSize : 0, r == VK_SUCCESS && m ? (uint64_t)*m : 0);
    return r;
}
static void VKAPI_CALL w_dimage(VkDevice d, VkImage o, const VkAllocationCallbacks *a) { dm_gfr_note(GFR_DESTROY_IMAGE, (uint64_t)o, 0); r_dimage(d, o, a); }
static void VKAPI_CALL w_dbuffer(VkDevice d, VkBuffer o, const VkAllocationCallbacks *a) { dm_gfr_note(GFR_DESTROY_BUFFER, (uint64_t)o, 0); r_dbuffer(d, o, a); }
static void VKAPI_CALL w_dview(VkDevice d, VkImageView o, const VkAllocationCallbacks *a) { dm_gfr_note(GFR_DESTROY_VIEW, (uint64_t)o, 0); r_dview(d, o, a); }
static VkResult VKAPI_CALL w_dev_idle(VkDevice d) { const VkResult r = r_dev_idle(d); dm_gfr_note(GFR_IDLE_WAIT, (uint32_t)r, 0); return r; }
static VkResult VKAPI_CALL w_queue_idle(VkQueue q) { const VkResult r = r_queue_idle(q); dm_gfr_note(GFR_IDLE_WAIT, (uint32_t)r, 1); return r; }

void *dm_gfr_wrap(const char *name, void *real) {
    if (!real || !name || !dm_gfr_on()) return real;
#define W(fn, slot, wrapper) if (!strcmp(name, #fn)) { slot = (PFN_##fn)real; return (void *)wrapper; }
    W(vkQueueSubmit, r_submit, w_submit) W(vkQueuePresentKHR, r_present, w_present) W(vkAcquireNextImageKHR, r_acquire, w_acquire)
    W(vkResetCommandPool, r_pool_reset, w_pool_reset) W(vkFreeMemory, r_free, w_free) W(vkAllocateMemory, r_alloc, w_alloc)
    W(vkDestroyImage, r_dimage, w_dimage) W(vkDestroyBuffer, r_dbuffer, w_dbuffer) W(vkDestroyImageView, r_dview, w_dview)
    W(vkDeviceWaitIdle, r_dev_idle, w_dev_idle) W(vkQueueWaitIdle, r_queue_idle, w_queue_idle)
#undef W
    return real;
}

// ---- KGSL: the reset status of every context this process owns (msm_kgsl.h: IOCTL_KGSL_DEVICE_GETPROPERTY, KGSL_PROP_GPU_RESET_STAT)
struct gfr_kgsl_getprop { unsigned int type; void *value; size_t sizebytes; };
#define GFR_KGSL_GETPROPERTY _IOWR(0x09, 0x2, struct gfr_kgsl_getprop)
enum { GFR_PROP_GPU_RESET_STAT = 0x9 };   // msm_kgsl.h KGSL_PROP_GPU_RESET_STAT
// gpu_floor.c: its pulse's own descriptor and context (fd -1 when it has none)
__attribute__((weak)) void dm_gpu_floor_kgsl_ctx(int *fd, unsigned *ctx);
static const char *reset_name(unsigned v) {
    return v == 0 ? "no reset" : v == 1 ? "GUILTY (this context faulted or hung the GPU)" : v == 2 ? "innocent (reset by another context's fault)" : v == 3 ? "unknown reset" : "?";
}
static void kgsl_report(void (*log)(const char *fmt, ...)) {
    int ffd = -1; unsigned fctx = 0; if (dm_gpu_floor_kgsl_ctx) dm_gpu_floor_kgsl_ctx(&ffd, &fctx);
    DIR *d = opendir("/proc/self/fd"); if (!d) { log("NVN forensics kgsl: /proc/self/fd not readable (%d)", errno); return; }
    struct dirent *de; char path[64], to[64]; int fds = 0, ctxs = 0;
    while ((de = readdir(d))) {
        const int fd = atoi(de->d_name); if (fd <= 2) continue;
        snprintf(path, sizeof path, "/proc/self/fd/%d", fd); const ssize_t n = readlink(path, to, sizeof to - 1); if (n <= 0) continue; to[n] = 0;
        if (strncmp(to, "/dev/kgsl-3d", 12)) continue;
        ++fds;
        for (unsigned id = 1; id < 4096; id++) {
            unsigned v = id; struct gfr_kgsl_getprop g = {GFR_PROP_GPU_RESET_STAT, &v, sizeof v};
            if (ioctl(fd, GFR_KGSL_GETPROPERTY, &g) < 0) continue;   // -EINVAL: not a context of this descriptor
            ++ctxs;
            log("NVN forensics kgsl: fd %d context %u%s: %s", fd, id, fd == ffd && id == fctx ? " (gpu-floor pulse)" : "", reset_name(v));
        }
    }
    closedir(d);
    log("NVN forensics kgsl: %d descriptor(s), %d context(s) queried (Turnip may have read and cleared its own queue's status already)", fds, ctxs);
}

// ---- the dump
static const char *kind_name(uint32_t k) {
    switch (k) {
    case GFR_SUBMIT: return "submit"; case GFR_PRESENT: return "present"; case GFR_ACQUIRE: return "acquire"; case GFR_POOL_RESET: return "pool reset";
    case GFR_FREE_MEM: return "free memory"; case GFR_ALLOC_MEM: return "alloc memory"; case GFR_DESTROY_IMAGE: return "destroy image";
    case GFR_DESTROY_BUFFER: return "destroy buffer"; case GFR_DESTROY_VIEW: return "destroy view"; case GFR_IDLE_WAIT: return "idle wait";
    case GFR_PULSE: return "gpu-floor pulse"; default: return "?";
    }
}
static void tname(uint32_t tid, char *out, size_t n) {
    char p[64]; snprintf(p, sizeof p, "/proc/self/task/%u/comm", tid); FILE *f = fopen(p, "r");
    if (!f || !fgets(out, (int)n, f)) snprintf(out, n, "?"); else out[strcspn(out, "\n")] = 0;
    if (f) fclose(f);
}
void dm_gfr_fatal(void (*log)(const char *fmt, ...)) {
    static _Atomic int once; if (!log || !dm_gfr_on() || atomic_exchange(&once, 1)) return;
    const uint64_t t = now_ns(); const uint32_t n = atomic_load(&g_ev_n);
    kgsl_report(log);
    // the window: the newest 360 events within the last 3 s, oldest first (runs of the same kind on one thread fold into one line + count)
    uint32_t first = n > GFR_N ? n - GFR_N : 0, start = n;
    while (start > first && t - g_ev[(start - 1) % GFR_N].ns < 3000000000ull && n - start < 360) start--;
    log("NVN forensics events: the last %u before the fatal (of %u since start; at most 3 s back); times in ms before it", n - start, n);
    struct { uint32_t tid; char name[20]; } names[32]; int nn = 0; int lines = 0;
    for (uint32_t i = start; i < n && lines < 400; ) {
        const gfr_ev e = g_ev[i % GFR_N]; uint32_t j = i + 1, rep = 1;
        while (j < n && rep < 100000) { const gfr_ev *x = &g_ev[j % GFR_N]; if (x->kind != e.kind || x->tid != e.tid || e.kind == GFR_SUBMIT || e.kind == GFR_PRESENT || e.kind == GFR_PULSE) break; rep++; j++; }
        const char *nm = "?"; for (int k = 0; k < nn; k++) if (names[k].tid == e.tid) nm = names[k].name;
        if (!strcmp(nm, "?") && nn < 32) { names[nn].tid = e.tid; tname(e.tid, names[nn].name, sizeof names[nn].name); nm = names[nn].name; nn++; }
        const double ms = (double)(int64_t)(t - e.ns) / 1e6;
        if (e.kind == GFR_SUBMIT) log("NVN forensics  -%8.2f ms %-15s %s: %u command buffer(s), result %d, fence %#llx", ms, nm, kind_name(e.kind), (unsigned)(e.a & 0xffffffffu), (int)(int32_t)(e.a >> 32), (unsigned long long)e.b);
        else if (e.kind == GFR_PRESENT || e.kind == GFR_ACQUIRE) log("NVN forensics  -%8.2f ms %-15s %s: result %d, image %u", ms, nm, kind_name(e.kind), (int)(int32_t)e.a, (unsigned)e.b);
        else if (e.kind == GFR_ALLOC_MEM) log("NVN forensics  -%8.2f ms %-15s %s%s: %llu bytes -> %#llx", ms, nm, kind_name(e.kind), rep > 1 ? " (first of a run)" : "", (unsigned long long)e.a, (unsigned long long)e.b);
        else log("NVN forensics  -%8.2f ms %-15s %s: %#llx%s", ms, nm, kind_name(e.kind), (unsigned long long)e.a, rep > 1 ? " (and more of the same, see the count)" : "");
        if (rep > 1) log("NVN forensics             x%u %s on this thread in a row", rep, kind_name(e.kind));
        lines++; i = j;
    }
    log("NVN forensics: end (DM_GFX_FORENSICS=0 turns this off)");
}
