#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <link.h>
#include <setjmp.h>
#include <signal.h>
#include <stdint.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/statfs.h>
#include <sys/syscall.h>
#include <sys/system_properties.h>
#include <sys/uio.h>
#include <sys/xattr.h>
#include <unistd.h>

static sigjmp_buf g_segv_jmp;
static volatile sig_atomic_t g_in_probe = 0;

static void guest_segv_handler(int sig, siginfo_t *info, void *uctx) {
    (void) sig;
    (void) info;
    (void) uctx;
    if (g_in_probe) {
        g_in_probe = 0;
        siglongjmp(g_segv_jmp, 1);
    }
}

static int read_fd_checks_clean(int fd) {
    if (fd < 0) return -1;
    char buf[4096];
    ssize_t total = 0;
    int leaked = 0;
    for (;;) {
        ssize_t n = read(fd, buf, sizeof(buf) - 1);
        if (n <= 0) break;
        buf[n] = '\0';
        total += n;
        if (strstr(buf, "libblackbox.so") != NULL || strstr(buf, "/blackbox/") != NULL) {
            leaked = 1;
        }
    }
    close(fd);
    if (total <= 0) return -2;
    return leaked ? 0 : 1;
}

static int dl_iter_cb(struct dl_phdr_info *info, size_t size, void *data) {
    (void) size;
    int *leaked = (int *) data;
    if (info && info->dlpi_name) {
        if (strstr(info->dlpi_name, "libblackbox.so") != NULL
                || strstr(info->dlpi_name, "/blackbox/") != NULL) {
            *leaked = 1;
        }
    }
    return 0;
}

JNIEXPORT jint JNICALL
Java_top_niunaijun_blackboxa_gms_SfiNativeProbe_probeProcMapsPlt(JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    int fd = open("/proc/self/maps", O_RDONLY);
    return read_fd_checks_clean(fd);
}

JNIEXPORT jint JNICALL
Java_top_niunaijun_blackboxa_gms_SfiNativeProbe_probeProcMem(JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    errno = 0;
    int fd = open("/proc/self/mem", O_RDONLY);
    if (fd >= 0) {
        close(fd);
        return 0;
    }
    return errno;
}

JNIEXPORT jint JNICALL
Java_top_niunaijun_blackboxa_gms_SfiNativeProbe_probeSyscallOpenatMaps(JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    int fd = (int) syscall(__NR_openat, AT_FDCWD, "/proc/self/maps", O_RDONLY, 0);
    return read_fd_checks_clean(fd);
}

JNIEXPORT jint JNICALL
Java_top_niunaijun_blackboxa_gms_SfiNativeProbe_probeDlsymOpenat(JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    typedef int (*openat_fn_t)(int, const char *, int, ...);
    openat_fn_t fn = (openat_fn_t) dlsym(RTLD_DEFAULT, "openat");
    if (!fn) return -3;
    int fd = fn(AT_FDCWD, "/proc/self/maps", O_RDONLY, 0);
    return read_fd_checks_clean(fd);
}

JNIEXPORT jint JNICALL
Java_top_niunaijun_blackboxa_gms_SfiNativeProbe_probeMemorySyscalls(JNIEnv *env, jclass clazz, jlong addr) {
    (void) env;
    (void) clazz;
    void *p = (void *) (uintptr_t) addr;
    size_t ps = (size_t) sysconf(_SC_PAGESIZE);
    if (ps == 0) ps = 4096;

    int mask = 0;
    unsigned char vec[4] = {0};
    if (mincore(p, ps, vec) != 0) {
        mask |= 1;
    }
    if (msync(p, ps, MS_ASYNC) != 0) {
        mask |= 2;
    }
    if (madvise(p, ps, MADV_WILLNEED) != 0) {
        mask |= 4;
    }
    char localBuf[16] = {0};
    struct iovec liov = {localBuf, sizeof(localBuf)};
    struct iovec riov = {p, sizeof(localBuf)};
    if (process_vm_readv(getpid(), &liov, 1, &riov, 1, 0) < 0) {
        mask |= 8;
    }
    return mask;
}

JNIEXPORT jboolean JNICALL
Java_top_niunaijun_blackboxa_gms_SfiNativeProbe_probeLinkerEnum(JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    int leaked = 0;
    dl_iterate_phdr(dl_iter_cb, &leaked);
    return leaked == 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_top_niunaijun_blackboxa_gms_SfiNativeProbe_probeRawReadTripwire(JNIEnv *env, jclass clazz, jlong tripwireAddr) {
    (void) env;
    (void) clazz;
    if (tripwireAddr == 0) return JNI_FALSE;

    struct sigaction sa;
    struct sigaction oldSa;
    memset(&sa, 0, sizeof(sa));
    memset(&oldSa, 0, sizeof(oldSa));
    sa.sa_sigaction = guest_segv_handler;
    sigemptyset(&sa.sa_mask);
    sa.sa_flags = SA_SIGINFO;

    if (sigaction(SIGSEGV, &sa, &oldSa) != 0) {
        return JNI_FALSE;
    }

    jboolean caught = JNI_FALSE;
    if (sigsetjmp(g_segv_jmp, 1) == 0) {
        g_in_probe = 1;
        volatile uint8_t val = *(volatile uint8_t *) (uintptr_t) tripwireAddr;
        (void) val;
        g_in_probe = 0;
    } else {
        caught = JNI_TRUE;
    }

    sigaction(SIGSEGV, &oldSa, NULL);
    return caught;
}

__attribute__((noinline))
static int probe_leak_inner(const char *path) {
    int fd = open(path, O_RDONLY);
    if (fd >= 0) {
        close(fd);
    }
    return fd;
}

__attribute__((noinline))
static int probe_leak_outer(const char *path) {
    volatile int sink = probe_leak_inner(path);
    return sink;
}

JNIEXPORT jint JNICALL
Java_top_niunaijun_blackboxa_gms_SfiNativeProbe_probeCriticalHostLeak(JNIEnv *env, jclass clazz, jstring pathStr) {
    (void) clazz;
    if (!pathStr) return -1;
    const char *path = (*env)->GetStringUTFChars(env, pathStr, NULL);
    if (!path) return -1;
    int rc = probe_leak_outer(path);
    (*env)->ReleaseStringUTFChars(env, pathStr, path);
    return rc;
}

JNIEXPORT jstring JNICALL
Java_top_niunaijun_blackboxa_gms_SfiNativeProbe_probeSystemProperty(JNIEnv *env, jclass clazz, jstring keyStr) {
    (void) clazz;
    if (!keyStr) return (*env)->NewStringUTF(env, "");
    const char *key = (*env)->GetStringUTFChars(env, keyStr, NULL);
    if (!key) return (*env)->NewStringUTF(env, "");
    char val[PROP_VALUE_MAX];
    memset(val, 0, sizeof(val));
    __system_property_get(key, val);
    (*env)->ReleaseStringUTFChars(env, keyStr, key);
    return (*env)->NewStringUTF(env, val);
}

JNIEXPORT jint JNICALL
Java_top_niunaijun_blackboxa_gms_SfiNativeProbe_probeGetppid(JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    return (jint) getppid();
}

JNIEXPORT jstring JNICALL
Java_top_niunaijun_blackboxa_gms_SfiNativeProbe_probeSelinuxAttr(JNIEnv *env, jclass clazz) {
    (void) clazz;
    int fd = open("/proc/self/attr/current", O_RDONLY);
    if (fd < 0) return (*env)->NewStringUTF(env, "");
    char buf[256];
    ssize_t n = read(fd, buf, sizeof(buf) - 1);
    close(fd);
    if (n <= 0) return (*env)->NewStringUTF(env, "");
    buf[n] = '\0';
    return (*env)->NewStringUTF(env, buf);
}

JNIEXPORT jint JNICALL
Java_top_niunaijun_blackboxa_gms_SfiNativeProbe_probeGetxattr(JNIEnv *env, jclass clazz, jstring pathStr, jstring attrStr) {
    (void) clazz;
    if (!pathStr || !attrStr) return -1;
    const char *path = (*env)->GetStringUTFChars(env, pathStr, NULL);
    const char *attr = (*env)->GetStringUTFChars(env, attrStr, NULL);
    if (!path || !attr) {
        if (path) (*env)->ReleaseStringUTFChars(env, pathStr, path);
        if (attr) (*env)->ReleaseStringUTFChars(env, attrStr, attr);
        return -1;
    }
    char buf[128];
    ssize_t n = getxattr(path, attr, buf, sizeof(buf));
    (*env)->ReleaseStringUTFChars(env, pathStr, path);
    (*env)->ReleaseStringUTFChars(env, attrStr, attr);
    return (jint) n;
}

JNIEXPORT jlong JNICALL
Java_top_niunaijun_blackboxa_gms_SfiNativeProbe_probeStatfs(JNIEnv *env, jclass clazz, jstring pathStr) {
    (void) clazz;
    if (!pathStr) return -1;
    const char *path = (*env)->GetStringUTFChars(env, pathStr, NULL);
    if (!path) return -1;
    struct statfs sfs;
    memset(&sfs, 0, sizeof(sfs));
    int rc = statfs(path, &sfs);
    (*env)->ReleaseStringUTFChars(env, pathStr, path);
    if (rc != 0) return -1;
    return (jlong) sfs.f_type;
}

JNIEXPORT jboolean JNICALL
Java_top_niunaijun_blackboxa_gms_SfiNativeProbe_probeDladdrClean(JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    Dl_info info;
    memset(&info, 0, sizeof(info));
    int ok = dladdr((const void *) &dl_iter_cb, &info);
    if (ok == 0 || !info.dli_fname) return JNI_TRUE;
    return (strstr(info.dli_fname, "libblackbox.so") == NULL
            && strstr(info.dli_fname, "/blackbox/") == NULL)
            ? JNI_TRUE
            : JNI_FALSE;
}
