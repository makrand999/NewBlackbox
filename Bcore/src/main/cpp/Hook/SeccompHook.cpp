#include "SeccompHook.h"
#include "IO.h"
#include "Log.h"
#include "PltHook.h"
#include "Utils/AntiDetection.h"
#include "Utils/RawSyscall.h"

#include <atomic>
#include <cstddef>
#include <cstring>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <linux/stat.h>
#include <signal.h>
#include <sys/prctl.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/uio.h>
#include <sys/utsname.h>
#include <ucontext.h>
#include <unistd.h>
#include <vector>

#ifndef SYS_SECCOMP
#define SYS_SECCOMP 1
#endif

#ifndef SECCOMP_RET_TRAP
#define SECCOMP_RET_TRAP 0x00030000U
#endif

#ifndef SECCOMP_RET_ALLOW
#define SECCOMP_RET_ALLOW 0x7fff0000U
#endif

namespace {

int (*orig_sigaction)(int signum, const struct sigaction *act, struct sigaction *oldact) = nullptr;
int (*orig_sigaction64)(int signum, const struct sigaction64 *act, struct sigaction64 *oldact) = nullptr;
bool g_seccomp_active = false;
struct sigaction g_prev_sigsys{};
std::atomic<bool> g_has_prev_sigsys{false};

int new_sigaction(int signum, const struct sigaction *act, struct sigaction *oldact) {
    if (g_seccomp_active && signum == SIGSYS) {
        if (oldact) {
            memset(oldact, 0, sizeof(*oldact));
        }
        return 0;
    }
    return orig_sigaction ? orig_sigaction(signum, act, oldact) : -1;
}

int new_sigaction64(int signum, const struct sigaction64 *act, struct sigaction64 *oldact) {
    if (g_seccomp_active && signum == SIGSYS) {
        if (oldact) {
            memset(oldact, 0, sizeof(*oldact));
        }
        return 0;
    }
    return orig_sigaction64 ? orig_sigaction64(signum, act, oldact) : -1;
}

struct ExecRange {
    uintptr_t start;
    uintptr_t end;
};

bool isNativeArmDevice() {
    struct utsname u{};
    if (uname(&u) != 0) {
        return false;
    }
#if defined(__aarch64__)
    if (strcmp(u.machine, "aarch64") != 0) {
        return false;
    }
    if (RawSyscall::syscall6(__NR_faccessat, AT_FDCWD, reinterpret_cast<long>("/system/lib64/libhoudini.so"), F_OK, 0) == 0) {
        return false;
    }
    return true;
#elif defined(__arm__)
    if (strncmp(u.machine, "arm", 3) != 0) {
        return false;
    }
    if (RawSyscall::syscall6(__NR_faccessat, AT_FDCWD, reinterpret_cast<long>("/system/lib/libhoudini.so"), F_OK, 0) == 0) {
        return false;
    }
    return true;
#else
    return false;
#endif
}

bool endsWithPathComponent(const char *path, size_t pathLen, const char *suffix) {
    size_t sLen = strlen(suffix);
    if (pathLen < sLen) return false;
    if (memcmp(path + pathLen - sLen, suffix, sLen) != 0) return false;
    return pathLen == sLen || path[pathLen - sLen - 1] == '/';
}

bool parseHexAddr(const char *s, size_t len, uintptr_t &out, size_t &consumed) {
    uintptr_t val = 0;
    size_t i = 0;
    while (i < len) {
        unsigned char c = static_cast<unsigned char>(s[i]);
        uintptr_t d;
        if (c >= '0' && c <= '9') d = c - '0';
        else if (c >= 'a' && c <= 'f') d = 10 + (c - 'a');
        else if (c >= 'A' && c <= 'F') d = 10 + (c - 'A');
        else break;
        val = (val << 4) | d;
        ++i;
    }
    if (i == 0) return false;
    out = val;
    consumed = i;
    return true;
}

std::vector<ExecRange> collectTrustedExecRanges() {
    std::vector<ExecRange> ranges;
    int fd = static_cast<int>(RawSyscall::syscall6(
            __NR_openat, AT_FDCWD, reinterpret_cast<long>("/proc/self/maps"), O_RDONLY | O_CLOEXEC, 0));
    if (fd < 0) {
        return ranges;
    }

    char readBuf[4096];
    char lineBuf[2048];
    size_t linePos = 0;
    bool skipLong = false;

    auto handleLine = [&](const char *line, size_t len) {
        if (ranges.size() >= 16) return;
        const char *sp = static_cast<const char *>(memchr(line, ' ', len));
        if (!sp || static_cast<size_t>(sp + 4 - line) > len) return;
        if (sp[3] != 'x') return;

        const char *slash = static_cast<const char *>(memchr(line, '/', len));
        if (!slash) return;
        size_t pathLen = len - static_cast<size_t>(slash - line);
        if (!endsWithPathComponent(slash, pathLen, "libc.so")
                && !endsWithPathComponent(slash, pathLen, "libblackbox.so")
                && !endsWithPathComponent(slash, pathLen, "linker64")
                && !endsWithPathComponent(slash, pathLen, "linker")) {
            return;
        }
        uintptr_t start = 0;
        uintptr_t end = 0;
        size_t c1 = 0, c2 = 0;
        if (!parseHexAddr(line, len, start, c1) || c1 >= len || line[c1] != '-') return;
        if (!parseHexAddr(line + c1 + 1, len - (c1 + 1), end, c2) || end <= start) return;

        if (!ranges.empty() && ranges.back().end == start) {
            ranges.back().end = end;
        } else {
            ranges.push_back(ExecRange{start, end});
        }
    };

    for (;;) {
        long n = RawSyscall::syscall6(__NR_read, fd, reinterpret_cast<long>(readBuf), sizeof(readBuf));
        if (n == -EINTR) continue;
        if (n <= 0) break;
        for (long i = 0; i < n; ++i) {
            char c = readBuf[i];
            if (c == '\n') {
                if (!skipLong) handleLine(lineBuf, linePos);
                linePos = 0;
                skipLong = false;
            } else if (!skipLong) {
                if (linePos < sizeof(lineBuf) - 1) {
                    lineBuf[linePos++] = c;
                } else {
                    skipLong = true;
                }
            }
        }
    }
    if (linePos > 0 && !skipLong) {
        handleLine(lineBuf, linePos);
    }
    RawSyscall::syscall6(__NR_close, fd);
    return ranges;
}

enum class CopyPathStatus {
    kOk,
    kFault,
    kTooLong,
};

bool pipeTransferChunk(int rfd, int wfd, uintptr_t src, uintptr_t dst, size_t len) {
    size_t off = 0;
    while (off < len) {
        size_t chunk = len - off;
        if (chunk > 4096) chunk = 4096;
        long w;
        do {
            w = RawSyscall::syscall6(__NR_write, wfd, static_cast<long>(src + off), static_cast<long>(chunk));
        } while (w == -EINTR);
        if (w <= 0) {
            return false;
        }
        size_t rOff = 0;
        while (rOff < static_cast<size_t>(w)) {
            long r;
            do {
                r = RawSyscall::syscall6(__NR_read, rfd, static_cast<long>(dst + off + rOff),
                                         static_cast<long>(static_cast<size_t>(w) - rOff));
            } while (r == -EINTR);
            if (r <= 0) {
                return false;
            }
            rOff += static_cast<size_t>(r);
        }
        off += static_cast<size_t>(w);
    }
    return true;
}

bool readUserBytes(uintptr_t userPtr, void *dst, size_t len) {
    if (len == 0) {
        return true;
    }
    if (userPtr == 0 || dst == nullptr) {
        return false;
    }
    int pfd[2] = {-1, -1};
    if (RawSyscall::syscall6(__NR_pipe2, reinterpret_cast<long>(pfd), O_NONBLOCK | O_CLOEXEC) != 0) {
        return false;
    }
    bool ok = pipeTransferChunk(pfd[0], pfd[1], userPtr, reinterpret_cast<uintptr_t>(dst), len);
    RawSyscall::syscall6(__NR_close, pfd[0]);
    RawSyscall::syscall6(__NR_close, pfd[1]);
    return ok;
}

bool writeUserBytes(uintptr_t userPtr, const void *src, size_t len) {
    if (len == 0) {
        return true;
    }
    if (userPtr == 0 || src == nullptr) {
        return false;
    }
    int pfd[2] = {-1, -1};
    if (RawSyscall::syscall6(__NR_pipe2, reinterpret_cast<long>(pfd), O_NONBLOCK | O_CLOEXEC) != 0) {
        return false;
    }
    bool ok = pipeTransferChunk(pfd[0], pfd[1], reinterpret_cast<uintptr_t>(src), userPtr, len);
    RawSyscall::syscall6(__NR_close, pfd[0]);
    RawSyscall::syscall6(__NR_close, pfd[1]);
    return ok;
}

CopyPathStatus copyUserPath(uintptr_t userPtr, char *out, size_t cap) {
    if (userPtr == 0 || out == nullptr || cap == 0) {
        return CopyPathStatus::kFault;
    }
    int pfd[2] = {-1, -1};
    if (RawSyscall::syscall6(__NR_pipe2, reinterpret_cast<long>(pfd), O_NONBLOCK | O_CLOEXEC) != 0) {
        return CopyPathStatus::kFault;
    }
    CopyPathStatus status = CopyPathStatus::kTooLong;
    size_t off = 0;
    while (off < cap) {
        size_t pageRem = 4096 - ((userPtr + off) & 4095);
        size_t chunk = cap - off;
        if (chunk > pageRem) chunk = pageRem;
        if (!pipeTransferChunk(pfd[0], pfd[1], userPtr + off, reinterpret_cast<uintptr_t>(out + off), chunk)) {
            status = CopyPathStatus::kFault;
            break;
        }
        if (memchr(out + off, '\0', chunk) != nullptr) {
            status = CopyPathStatus::kOk;
            break;
        }
        off += chunk;
    }
    RawSyscall::syscall6(__NR_close, pfd[0]);
    RawSyscall::syscall6(__NR_close, pfd[1]);
    return status;
}

bool isBlockedSafe(const char *path, int dirfd, int &errnoOut) {
    errnoOut = 0;
    if (!path) {
        return false;
    }
    if (AntiDetection::isBlockedPath(path)) {
        errnoOut = ENOENT;
        return true;
    }
    if (IO::isDirectHostProbe(path)) {
        errnoOut = ENOENT;
        return true;
    }
    if (IO::isProcBlockedEntry(path, dirfd, errnoOut)) {
        return true;
    }
    return false;
}

bool spoofStatUidBuf(struct stat64 *sb) {
    if (!sb) return false;
    int hostUid = IO::getHostUid();
    int virtUid = IO::getVirtualUid();
    bool changed = false;
    if (hostUid > 0 && virtUid > 0) {
        if (static_cast<int>(sb->st_uid) == hostUid) {
            sb->st_uid = static_cast<uid_t>(virtUid);
            changed = true;
        }
        if (static_cast<int>(sb->st_gid) == hostUid) {
            sb->st_gid = static_cast<gid_t>(virtUid);
            changed = true;
        }
    }
    return changed;
}

#if defined(__NR_statx)
bool spoofStatxUidBuf(struct statx *sx) {
    if (!sx) return false;
    int hostUid = IO::getHostUid();
    int virtUid = IO::getVirtualUid();
    bool changed = false;
    if (hostUid > 0 && virtUid > 0) {
        if (static_cast<int>(sx->stx_uid) == hostUid) {
            sx->stx_uid = static_cast<__u32>(virtUid);
            changed = true;
        }
        if (static_cast<int>(sx->stx_gid) == hostUid) {
            sx->stx_gid = static_cast<__u32>(virtUid);
            changed = true;
        }
    }
    return changed;
}
#endif

enum class SeccompAtStatus {
    kOk,
    kFault,
    kTooLong,
    kBlocked,
};

SeccompAtStatus prepareAtPath(
        int dirfd,
        uintptr_t userPathPtr,
        char (&localPath)[PATH_MAX],
        char (&resolvedBuf)[PATH_MAX],
        char (&scratch)[PATH_MAX],
        bool checkBlock,
        long &effPtrOut,
        const char *&checkPathOut,
        int &blockedErrOut) {
    CopyPathStatus st = copyUserPath(userPathPtr, localPath, sizeof(localPath));
    if (st == CopyPathStatus::kFault) {
        return SeccompAtStatus::kFault;
    }
    if (st == CopyPathStatus::kTooLong) {
        effPtrOut = static_cast<long>(userPathPtr);
        checkPathOut = nullptr;
        return SeccompAtStatus::kTooLong;
    }
    const char *full = (localPath[0] != '/' && localPath[0] != '\0' && dirfd != AT_FDCWD && dirfd >= 0)
            ? IO::resolveAtPathSafe(dirfd, localPath, resolvedBuf, sizeof(resolvedBuf))
            : localPath;
    checkPathOut = full;
    if (checkBlock && isBlockedSafe(full, dirfd, blockedErrOut)) {
        return SeccompAtStatus::kBlocked;
    }
    const char *mapped = IO::redirectPathSafe(full, scratch, sizeof(scratch));
    effPtrOut = (mapped != full)
            ? reinterpret_cast<long>(mapped)
            : reinterpret_cast<long>(localPath);
    return SeccompAtStatus::kOk;
}

long handleSimplePathAt(
        long nr, long a0, long a1, long a2, long a3, long a4, long a5,
        bool checkBlock, char (&localPath)[PATH_MAX], char (&resolvedBuf)[PATH_MAX], char (&scratch)[PATH_MAX]) {
    long effPtr = a1;
    const char *checkPath = nullptr;
    int blockedErr = 0;
    SeccompAtStatus st = prepareAtPath(
            static_cast<int>(a0), static_cast<uintptr_t>(a1),
            localPath, resolvedBuf, scratch, checkBlock,
            effPtr, checkPath, blockedErr);
    if (st == SeccompAtStatus::kFault) {
        return -EFAULT;
    }
    if (st == SeccompAtStatus::kBlocked) {
        return -blockedErr;
    }
    return RawSyscall::syscall6(nr, a0, effPtr, a2, a3, a4, a5);
}

__attribute__((noinline))
long handleTrappedSyscall(long nr, long a0, long a1, long a2, long a3, long a4, long a5) {
    char localPath[PATH_MAX];
    char resolvedBuf[PATH_MAX];
    char scratch[PATH_MAX];
    long effPtr = a1;
    const char *checkPath = nullptr;
    int blockedErr = 0;

    switch (nr) {
        case __NR_openat:
#ifdef __NR_openat2
        case __NR_openat2:
#endif
        case __NR_faccessat:
#ifdef __NR_faccessat2
        case __NR_faccessat2:
#endif
            return handleSimplePathAt(nr, a0, a1, a2, a3, a4, a5, true, localPath, resolvedBuf, scratch);

#if defined(__NR_newfstatat)
        case __NR_newfstatat:
#elif defined(__NR_fstatat64)
        case __NR_fstatat64:
#endif
        {
            SeccompAtStatus st = prepareAtPath(
                    static_cast<int>(a0), static_cast<uintptr_t>(a1),
                    localPath, resolvedBuf, scratch, true,
                    effPtr, checkPath, blockedErr);
            if (st == SeccompAtStatus::kFault) return -EFAULT;
            if (st == SeccompAtStatus::kBlocked) return -blockedErr;
            long ret = RawSyscall::syscall6(nr, a0, effPtr, a2, a3, a4, a5);
            if (ret == 0 && a2 != 0) {
                struct stat64 sb{};
                if (!readUserBytes(static_cast<uintptr_t>(a2), &sb, sizeof(sb))) {
                    return -EFAULT;
                }
                if (spoofStatUidBuf(&sb)) {
                    if (!writeUserBytes(static_cast<uintptr_t>(a2), &sb, sizeof(sb))) {
                        return -EFAULT;
                    }
                }
            }
            return ret;
        }
#ifdef __NR_statx
        case __NR_statx: {
            SeccompAtStatus st = prepareAtPath(
                    static_cast<int>(a0), static_cast<uintptr_t>(a1),
                    localPath, resolvedBuf, scratch, true,
                    effPtr, checkPath, blockedErr);
            if (st == SeccompAtStatus::kFault) return -EFAULT;
            if (st == SeccompAtStatus::kBlocked) return -blockedErr;
            long ret = RawSyscall::syscall6(nr, a0, effPtr, a2, a3, a4, a5);
            if (ret == 0 && a4 != 0) {
                struct statx sx{};
                if (!readUserBytes(static_cast<uintptr_t>(a4), &sx, sizeof(sx))) {
                    return -EFAULT;
                }
                if (spoofStatxUidBuf(&sx)) {
                    if (!writeUserBytes(static_cast<uintptr_t>(a4), &sx, sizeof(sx))) {
                        return -EFAULT;
                    }
                }
            }
            return ret;
        }
#endif
        case __NR_readlinkat: {
            SeccompAtStatus st = prepareAtPath(
                    static_cast<int>(a0), static_cast<uintptr_t>(a1),
                    localPath, resolvedBuf, scratch, true,
                    effPtr, checkPath, blockedErr);
            if (st == SeccompAtStatus::kFault) return -EFAULT;
            if (st == SeccompAtStatus::kBlocked) return -blockedErr;
            long ret = RawSyscall::syscall6(nr, a0, effPtr, a2, a3, a4, a5);
            if (ret > 0 && a2 != 0 && a3 > 0) {
                size_t copyLen = static_cast<size_t>(ret);
                size_t bufsiz = static_cast<size_t>(a3);
                if (copyLen < PATH_MAX) {
                    char temp[PATH_MAX];
                    if (!readUserBytes(static_cast<uintptr_t>(a2), temp, copyLen)) {
                        return -EFAULT;
                    }
                    temp[copyLen] = '\0';
                    char rev[PATH_MAX];
                    if (IO::reverseMapPathSafe(temp, rev, sizeof(rev))) {
                        size_t revLen = strlen(rev);
                        size_t outLen = revLen < bufsiz ? revLen : bufsiz;
                        if (!writeUserBytes(static_cast<uintptr_t>(a2), rev, outLen)) {
                            return -EFAULT;
                        }
                        return static_cast<long>(outLen);
                    }
                    bool isDir = false;
                    if (st == SeccompAtStatus::kOk && checkPath != nullptr
                            && (IO::isProcFdPath(checkPath) || IO::isProcMapFilesPath(checkPath, isDir))) {
                        if (IO::rewriteLinkerPathSafe(temp, rev, sizeof(rev))) {
                            size_t revLen = strlen(rev);
                            size_t outLen = revLen < bufsiz ? revLen : bufsiz;
                            if (!writeUserBytes(static_cast<uintptr_t>(a2), rev, outLen)) {
                                return -EFAULT;
                            }
                            return static_cast<long>(outLen);
                        }
                        if (IO::shouldHideLinkerPath(temp)) {
                            return -ENOENT;
                        }
                    }
                }
            }
            return ret;
        }
        case __NR_mkdirat:
        case __NR_unlinkat:
            return handleSimplePathAt(nr, a0, a1, a2, a3, a4, a5, false, localPath, resolvedBuf, scratch);

        case __NR_renameat:
#ifdef __NR_renameat2
        case __NR_renameat2:
#endif
        {
            long effOld = a1;
            const char *checkOld = nullptr;
            SeccompAtStatus st1 = prepareAtPath(
                    static_cast<int>(a0), static_cast<uintptr_t>(a1),
                    localPath, resolvedBuf, scratch, false,
                    effOld, checkOld, blockedErr);
            if (st1 == SeccompAtStatus::kFault) return -EFAULT;

            char localPath2[PATH_MAX];
            char resolvedBuf2[PATH_MAX];
            char scratch2[PATH_MAX];
            long effNew = a3;
            const char *checkNew = nullptr;
            SeccompAtStatus st2 = prepareAtPath(
                    static_cast<int>(a2), static_cast<uintptr_t>(a3),
                    localPath2, resolvedBuf2, scratch2, false,
                    effNew, checkNew, blockedErr);
            if (st2 == SeccompAtStatus::kFault) return -EFAULT;
            return RawSyscall::syscall6(nr, a0, effOld, a2, effNew, a4, a5);
        }
#if defined(__NR_getuid)
        case __NR_getuid:
#endif
#if defined(__NR_geteuid)
        case __NR_geteuid:
#endif
#if defined(__NR_getuid32)
        case __NR_getuid32:
#endif
#if defined(__NR_geteuid32)
        case __NR_geteuid32:
#endif
        {
            int virtUid = IO::getVirtualUid();
            if (virtUid > 0) {
                return virtUid;
            }
            return RawSyscall::syscall6(nr, a0, a1, a2, a3, a4, a5);
        }
#if defined(__NR_getresuid)
        case __NR_getresuid:
#endif
#if defined(__NR_getresuid32)
        case __NR_getresuid32:
#endif
        {
            long ret = RawSyscall::syscall6(nr, a0, a1, a2, a3, a4, a5);
            int virtUid = IO::getVirtualUid();
            if (ret == 0 && virtUid > 0) {
                uid_t v = static_cast<uid_t>(virtUid);
                if (a0 != 0 && !writeUserBytes(static_cast<uintptr_t>(a0), &v, sizeof(v))) return -EFAULT;
                if (a1 != 0 && !writeUserBytes(static_cast<uintptr_t>(a1), &v, sizeof(v))) return -EFAULT;
                if (a2 != 0 && !writeUserBytes(static_cast<uintptr_t>(a2), &v, sizeof(v))) return -EFAULT;
            }
            return ret;
        }
        case __NR_mincore: {
            if (IO::overlapsHiddenRange(static_cast<uintptr_t>(a0), static_cast<size_t>(a1))) {
                return -ENOMEM;
            }
            return RawSyscall::syscall6(nr, a0, a1, a2, a3, a4, a5);
        }
        case __NR_process_vm_readv: {
            pid_t targetPid = static_cast<pid_t>(a0);
            bool selfTarget = (targetPid == getpid() || targetPid == static_cast<pid_t>(RawSyscall::syscall6(__NR_gettid)));
            unsigned long riovCnt = static_cast<unsigned long>(a4);
            if (selfTarget && riovCnt > 0 && riovCnt <= 1024) {
                if (a3 == 0) {
                    return -EFAULT;
                }
                constexpr size_t kBatch = 64;
                struct iovec iovBatch[kBatch];
                unsigned long checked = 0;
                while (checked < riovCnt) {
                    size_t batchCount = static_cast<size_t>(riovCnt - checked);
                    if (batchCount > kBatch) batchCount = kBatch;
                    uintptr_t remotePtr = static_cast<uintptr_t>(a3) + checked * sizeof(struct iovec);
                    if (!readUserBytes(remotePtr, iovBatch, batchCount * sizeof(struct iovec))) {
                        return -EFAULT;
                    }
                    for (size_t i = 0; i < batchCount; ++i) {
                        if (IO::overlapsHiddenRange(reinterpret_cast<uintptr_t>(iovBatch[i].iov_base), iovBatch[i].iov_len)) {
                            return -EFAULT;
                        }
                    }
                    checked += batchCount;
                }
            }
            return RawSyscall::syscall6(nr, a0, a1, a2, a3, a4, a5);
        }
        case __NR_rt_sigaction: {
            if (static_cast<int>(a0) == SIGSYS) {
                size_t sigsetSz = (a3 > 0 && static_cast<unsigned long>(a3) <= 16)
                        ? static_cast<size_t>(a3)
                        : sizeof(sigset_t);
                size_t kActSz = 3 * sizeof(long) + sigsetSz;
                if (kActSz > 64) kActSz = 64;
                if (a1 != 0) {
                    char actProbe[64];
                    if (!readUserBytes(static_cast<uintptr_t>(a1), actProbe, kActSz)) {
                        return -EFAULT;
                    }
                }
                if (a2 != 0) {
                    char zeros[64]{};
                    if (!writeUserBytes(static_cast<uintptr_t>(a2), zeros, kActSz)) {
                        return -EFAULT;
                    }
                }
                return 0;
            }
            return RawSyscall::syscall6(nr, a0, a1, a2, a3, a4, a5);
        }
        default:
            return RawSyscall::syscall6(nr, a0, a1, a2, a3, a4, a5);
    }
}

void forwardNonSeccompSigsys(int sig, siginfo_t *info, void *uctx) {
    if (g_has_prev_sigsys.load(std::memory_order_acquire)) {
        if ((g_prev_sigsys.sa_flags & SA_SIGINFO) != 0 && g_prev_sigsys.sa_sigaction != nullptr) {
            g_prev_sigsys.sa_sigaction(sig, info, uctx);
            return;
        }
        if (g_prev_sigsys.sa_handler == SIG_IGN) {
            return;
        }
        if (g_prev_sigsys.sa_handler != SIG_DFL && g_prev_sigsys.sa_handler != nullptr) {
            g_prev_sigsys.sa_handler(sig);
            return;
        }
    }
    struct sigaction dfl{};
    dfl.sa_handler = SIG_DFL;
    sigemptyset(&dfl.sa_mask);
    if (orig_sigaction) {
        orig_sigaction(SIGSYS, &dfl, nullptr);
    } else {
        RawSyscall::syscall6(__NR_rt_sigaction, SIGSYS, reinterpret_cast<long>(&dfl), 0, sizeof(sigset_t));
    }
    sigset_t unblk{};
    sigemptyset(&unblk);
    sigaddset(&unblk, SIGSYS);
    RawSyscall::syscall6(__NR_rt_sigprocmask, SIG_UNBLOCK, reinterpret_cast<long>(&unblk), 0, sizeof(sigset_t));
    long pid = RawSyscall::syscall6(__NR_getpid);
    long tid = RawSyscall::syscall6(__NR_gettid);
    RawSyscall::syscall6(__NR_tgkill, pid, tid, SIGSYS);
}

void sigsysHandler(int sig, siginfo_t *info, void *uctx) {
    if (!info || info->si_code != SYS_SECCOMP || !uctx) {
        forwardNonSeccompSigsys(sig, info, uctx);
        return;
    }
    auto *uc = reinterpret_cast<ucontext_t *>(uctx);
#if defined(__aarch64__)
    long nr = static_cast<long>(uc->uc_mcontext.regs[8]);
    long ret = handleTrappedSyscall(
            nr,
            static_cast<long>(uc->uc_mcontext.regs[0]),
            static_cast<long>(uc->uc_mcontext.regs[1]),
            static_cast<long>(uc->uc_mcontext.regs[2]),
            static_cast<long>(uc->uc_mcontext.regs[3]),
            static_cast<long>(uc->uc_mcontext.regs[4]),
            static_cast<long>(uc->uc_mcontext.regs[5]));
    uc->uc_mcontext.regs[0] = static_cast<uint64_t>(ret);
#elif defined(__arm__)
    long nr = static_cast<long>(uc->uc_mcontext.arm_r7);
    long ret = handleTrappedSyscall(
            nr,
            static_cast<long>(uc->uc_mcontext.arm_r0),
            static_cast<long>(uc->uc_mcontext.arm_r1),
            static_cast<long>(uc->uc_mcontext.arm_r2),
            static_cast<long>(uc->uc_mcontext.arm_r3),
            static_cast<long>(uc->uc_mcontext.arm_r4),
            static_cast<long>(uc->uc_mcontext.arm_r5));
    uc->uc_mcontext.arm_r0 = static_cast<unsigned long>(ret);
#endif
}

std::vector<sock_filter> buildSeccompFilter(const std::vector<ExecRange> &trustedRanges) {
    std::vector<sock_filter> prog;

#if defined(__aarch64__)
    constexpr uint32_t kExpectedArch = AUDIT_ARCH_AARCH64;
#elif defined(__arm__)
    constexpr uint32_t kExpectedArch = AUDIT_ARCH_ARM;
#else
    constexpr uint32_t kExpectedArch = 0;
#endif

    // Check architecture; if mismatch, allow immediately.
    prog.push_back(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, arch)));
    prog.push_back(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, kExpectedArch, 1, 0));
    prog.push_back(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW));

    std::vector<size_t> allowPatchOffsets;

    // Load syscall number.
    prog.push_back(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)));

    static const uint32_t kTrappedSyscalls[] = {
        __NR_openat,
#ifdef __NR_openat2
        __NR_openat2,
#endif
        __NR_faccessat,
#ifdef __NR_faccessat2
        __NR_faccessat2,
#endif
#ifdef __NR_newfstatat
        __NR_newfstatat,
#endif
#ifdef __NR_fstatat64
        __NR_fstatat64,
#endif
#ifdef __NR_statx
        __NR_statx,
#endif
        __NR_readlinkat,
        __NR_mkdirat,
        __NR_unlinkat,
        __NR_renameat,
#ifdef __NR_renameat2
        __NR_renameat2,
#endif
#ifdef __NR_getuid
        __NR_getuid,
#endif
#ifdef __NR_geteuid
        __NR_geteuid,
#endif
#ifdef __NR_getuid32
        __NR_getuid32,
#endif
#ifdef __NR_geteuid32
        __NR_geteuid32,
#endif
#ifdef __NR_getresuid
        __NR_getresuid,
#endif
#ifdef __NR_getresuid32
        __NR_getresuid32,
#endif
        __NR_mincore,
        __NR_process_vm_readv,
        __NR_rt_sigaction,
    };

    std::vector<size_t> inspectPcPatchOffsets;
    for (uint32_t nr : kTrappedSyscalls) {
        prog.push_back(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, nr, 0, 0));
        inspectPcPatchOffsets.push_back(prog.size() - 1);
    }
    // Not in trapped list -> ALLOW.
    prog.push_back(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW));

    size_t inspectPcStart = prog.size();
    for (size_t idx : inspectPcPatchOffsets) {
        prog[idx].jt = static_cast<__u8>(inspectPcStart - (idx + 1));
    }

    constexpr uint32_t kIpLoOff = static_cast<uint32_t>(offsetof(struct seccomp_data, instruction_pointer));
    constexpr uint32_t kIpHiOff = kIpLoOff + 4;

    for (const ExecRange &r : trustedRanges) {
        uint64_t start64 = static_cast<uint64_t>(r.start);
        uint64_t end64 = static_cast<uint64_t>(r.end);
        uint32_t startHi = static_cast<uint32_t>(start64 >> 32);
        uint32_t startLo = static_cast<uint32_t>(start64 & 0xFFFFFFFFU);
        uint32_t endHi = static_cast<uint32_t>(end64 >> 32);
        uint32_t endLo = static_cast<uint32_t>(end64 & 0xFFFFFFFFU);

        // 0: ld ip_hi
        prog.push_back(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, kIpHiOff));
        // 1: jgt startHi -> upperCheck (+3), else fallthrough
        prog.push_back(BPF_JUMP(BPF_JMP | BPF_JGT | BPF_K, startHi, 3, 0));
        // 2: jeq startHi -> loCheck (+0), else -> nextRange (+7)
        prog.push_back(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, startHi, 0, 7));
        // 3: ld ip_lo
        prog.push_back(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, kIpLoOff));
        // 4: jge startLo -> upperCheck (+0), else -> nextRange (+5)
        prog.push_back(BPF_JUMP(BPF_JMP | BPF_JGE | BPF_K, startLo, 0, 5));
        // 5: ld ip_hi
        prog.push_back(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, kIpHiOff));
        // 6: jge endHi -> eqCheck (+0), else -> ALLOW
        prog.push_back(BPF_JUMP(BPF_JMP | BPF_JGE | BPF_K, endHi, 0, 0));
        allowPatchOffsets.push_back(prog.size() - 1);
        // 7: jeq endHi -> loCheck (+0), else -> nextRange (+2)
        prog.push_back(BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, endHi, 0, 2));
        // 8: ld ip_lo
        prog.push_back(BPF_STMT(BPF_LD | BPF_W | BPF_ABS, kIpLoOff));
        // 9: jge endLo -> nextRange (+0), else -> ALLOW
        prog.push_back(BPF_JUMP(BPF_JMP | BPF_JGE | BPF_K, endLo, 0, 0));
        allowPatchOffsets.push_back(prog.size() - 1);
    }

    // Untrusted PC -> TRAP.
    prog.push_back(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP));

    size_t allowIdx = prog.size();
    prog.push_back(BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW));

    // Patch allow jumps inside range checks (all < 255 instructions).
    for (size_t pIdx : allowPatchOffsets) {
        size_t diff = allowIdx - (pIdx + 1);
        if (diff > 255) {
            ALOGE("SeccompHook: BPF jump overflow (%zu)", diff);
            return {};
        }
        prog[pIdx].jf = static_cast<__u8>(diff);
    }

    return prog;
}

} // namespace

void SeccompHook::registerPltHooks() {
    // Chain through libsigchain.so first so ART's FaultManager (JIT null checks) is preserved.
    auto regSig = [](const char *sym, void *rep, auto *origPtr) {
        if (!PltHook::registerHook("libsigchain.so", sym, rep, reinterpret_cast<void **>(origPtr))) {
            PltHook::registerHook("libc.so", sym, rep, reinterpret_cast<void **>(origPtr));
        }
    };
    regSig("sigaction", reinterpret_cast<void *>(new_sigaction), &orig_sigaction);
    regSig("sigaction64", reinterpret_cast<void *>(new_sigaction64), &orig_sigaction64);
}

bool SeccompHook::init() {
    if (!isNativeArmDevice()) {
        ALOGD("SeccompHook: Skipping seccomp-BPF (non-native ABI or Houdini detected)");
        return false;
    }

    std::vector<ExecRange> trusted = collectTrustedExecRanges();
    if (trusted.empty()) {
        ALOGE("SeccompHook: No trusted exec ranges found; skipping seccomp");
        return false;
    }

    std::vector<sock_filter> filter = buildSeccompFilter(trusted);
    if (filter.empty()) {
        return false;
    }
    struct sock_fprog prog{};
    prog.len = static_cast<unsigned short>(filter.size());
    prog.filter = filter.data();

    auto callSigaction = [](int signum, const struct sigaction *act, struct sigaction *oldact) -> int {
        return orig_sigaction ? orig_sigaction(signum, act, oldact) : sigaction(signum, act, oldact);
    };

    struct sigaction prevSa{};
    if (callSigaction(SIGSYS, nullptr, &prevSa) == 0) {
        g_prev_sigsys = prevSa;
        g_has_prev_sigsys.store(true, std::memory_order_release);
    }

    struct sigaction sa{};
    sa.sa_sigaction = sigsysHandler;
    sigemptyset(&sa.sa_mask);
    sa.sa_flags = SA_SIGINFO | SA_RESTART;

    if (callSigaction(SIGSYS, &sa, &prevSa) != 0) {
        ALOGE("SeccompHook: Failed to install SIGSYS handler errno=%d", errno);
        g_has_prev_sigsys.store(false, std::memory_order_release);
        return false;
    }
    g_prev_sigsys = prevSa;
    g_has_prev_sigsys.store(true, std::memory_order_release);

    auto rollbackHandler = [&]() {
        callSigaction(SIGSYS, &prevSa, nullptr);
        g_has_prev_sigsys.store(false, std::memory_order_release);
    };

    if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) != 0) {
        ALOGE("SeccompHook: PR_SET_NO_NEW_PRIVS failed errno=%d", errno);
        rollbackHandler();
        return false;
    }
    if (prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, &prog) != 0) {
        ALOGE("SeccompHook: PR_SET_SECCOMP failed errno=%d", errno);
        rollbackHandler();
        return false;
    }

    g_seccomp_active = true;
    ALOGD("SeccompHook: Installed seccomp-BPF filter (%zu insns, %zu trusted ranges)",
          filter.size(), trusted.size());
    return true;
}
