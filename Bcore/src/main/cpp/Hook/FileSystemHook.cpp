#include "FileSystemHook.h"
#include "IO.h"
#include "Log.h"
#include "PltHook.h"
#include "Utils/AntiDetection.h"
#include "Utils/RawSyscall.h"

#include <cstring>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <linux/stat.h>
#include <mutex>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string>
#include <sys/stat.h>
#include <sys/statfs.h>
#include <sys/statvfs.h>
#include <sys/syscall.h>
#include <sys/uio.h>
#include <unistd.h>

namespace {

thread_local bool t_in_hook = false;

struct HookGuard {
    bool active;
    HookGuard() : active(!t_in_hook) {
        if (active) {
            t_in_hook = true;
        }
    }
    ~HookGuard() {
        if (active) {
            t_in_hook = false;
        }
    }
};

bool isBlockedOverlay(const char *pathname) {
    if (!pathname) {
        return false;
    }
    return strstr(pathname, "resource-cache")
            || strstr(pathname, "@idmap")
            || strstr(pathname, ".frro")
            || strstr(pathname, "systemui")
            || strstr(pathname, "data@resource-cache@");
}

bool isBlockedPathWithErrno(const char *pathname, int dirfd, int &errnoOut) {
    errnoOut = ENOENT;
    if (!pathname) {
        return false;
    }
    if (t_in_hook) {
        return isBlockedOverlay(pathname);
    }
    HookGuard guard;
    char resolvedBuf[PATH_MAX];
    const char *checkPath = pathname;
    if (pathname[0] != '/' && pathname[0] != '\0' && dirfd != AT_FDCWD && dirfd >= 0) {
        checkPath = IO::resolveAtPathSafe(dirfd, pathname, resolvedBuf, sizeof(resolvedBuf));
    }
    if (isBlockedOverlay(checkPath)) {
        return true;
    }
    if (checkPath[0] != '/') {
        return false;
    }
    if (AntiDetection::isBlockedPath(checkPath) || IO::isDirectHostProbe(checkPath)) {
        return true;
    }
    int procErr = 0;
    if (IO::isProcBlockedEntry(checkPath, dirfd, procErr)) {
        errnoOut = procErr;
        return true;
    }
    return false;
}

bool isBlockedPath(const char *pathname, int dirfd = AT_FDCWD) {
    int err = ENOENT;
    if (isBlockedPathWithErrno(pathname, dirfd, err)) {
        errno = err;
        return true;
    }
    return false;
}

const char *redirectAbsOrPass(const char *pathname, std::string &scratch) {
    if (!pathname || pathname[0] != '/' || t_in_hook) {
        return pathname;
    }
    HookGuard guard;
    return IO::redirectPath(pathname, scratch);
}

const char *redirectAtOrPass(int dirfd, const char *pathname, std::string &scratch, std::string *resolvedOut = nullptr) {
    if (!pathname || t_in_hook) {
        return pathname;
    }
    if (pathname[0] == '/') {
        if (resolvedOut) {
            *resolvedOut = pathname;
        }
        return redirectAbsOrPass(pathname, scratch);
    }
    if (dirfd == AT_FDCWD || dirfd < 0 || pathname[0] == '\0') {
        return pathname;
    }
    HookGuard guard;
    char resolvedBuf[PATH_MAX];
    const char *full = IO::resolveAtPathSafe(dirfd, pathname, resolvedBuf, sizeof(resolvedBuf));
    if (full == pathname || full[0] != '/') {
        return pathname;
    }
    if (resolvedOut) {
        *resolvedOut = full;
    }
    char redirBuf[PATH_MAX];
    const char *mapped = IO::redirectPathSafe(full, redirBuf, sizeof(redirBuf));
    if (mapped != full) {
        scratch = mapped;
        return scratch.c_str();
    }
    return pathname;
}

constexpr size_t kMaxTrackedProcDirs = 64;
std::mutex gProcDirMutex;
DIR *gTrackedProcDirs[kMaxTrackedProcDirs]{};

bool isProcRootDirPath(const char *path) {
    if (!path) return false;
    return strcmp(path, "/proc") == 0 || strcmp(path, "/proc/") == 0 || strcmp(path, "/proc/.") == 0;
}

void trackProcDir(DIR *dirp) {
    if (!dirp) return;
    std::lock_guard<std::mutex> lock(gProcDirMutex);
    for (DIR *existing : gTrackedProcDirs) {
        if (existing == dirp) return;
    }
    for (DIR *&slot : gTrackedProcDirs) {
        if (slot == nullptr) {
            slot = dirp;
            return;
        }
    }
}

void untrackProcDir(DIR *dirp) {
    if (!dirp) return;
    std::lock_guard<std::mutex> lock(gProcDirMutex);
    for (DIR *&slot : gTrackedProcDirs) {
        if (slot == dirp) {
            slot = nullptr;
            return;
        }
    }
}

bool isTrackedProcDir(DIR *dirp) {
    if (!dirp) return false;
    std::lock_guard<std::mutex> lock(gProcDirMutex);
    for (DIR *existing : gTrackedProcDirs) {
        if (existing == dirp) return true;
    }
    return false;
}

template <typename StatT>
void spoofStatUid(StatT *statbuf) {
    if (!statbuf) return;
    int hostUid = IO::getHostUid();
    int virtUid = IO::getVirtualUid();
    if (hostUid > 0 && virtUid > 0) {
        if (static_cast<int>(statbuf->st_uid) == hostUid) {
            statbuf->st_uid = static_cast<decltype(statbuf->st_uid)>(virtUid);
        }
        if (static_cast<int>(statbuf->st_gid) == hostUid) {
            statbuf->st_gid = static_cast<decltype(statbuf->st_gid)>(virtUid);
        }
    }
}

void spoofStatxUid(struct statx *sx) {
    if (!sx) return;
    int hostUid = IO::getHostUid();
    int virtUid = IO::getVirtualUid();
    if (hostUid > 0 && virtUid > 0) {
        if (static_cast<int>(sx->stx_uid) == hostUid) {
            sx->stx_uid = static_cast<__u32>(virtUid);
        }
        if (static_cast<int>(sx->stx_gid) == hostUid) {
            sx->stx_gid = static_cast<__u32>(virtUid);
        }
    }
}

int (*orig_open)(const char *pathname, int flags, ...) = nullptr;
int (*orig_open64)(const char *pathname, int flags, ...) = nullptr;
int (*orig_open_2)(const char *pathname, int flags) = nullptr;
int (*orig_openat)(int dirfd, const char *pathname, int flags, ...) = nullptr;
int (*orig_openat64)(int dirfd, const char *pathname, int flags, ...) = nullptr;
int (*orig_openat_2)(int dirfd, const char *pathname, int flags) = nullptr;
FILE *(*orig_fopen)(const char *pathname, const char *mode) = nullptr;
FILE *(*orig_fopen64)(const char *pathname, const char *mode) = nullptr;
FILE *(*orig_freopen)(const char *pathname, const char *mode, FILE *stream) = nullptr;
FILE *(*orig_freopen64)(const char *pathname, const char *mode, FILE *stream) = nullptr;
int (*orig_access)(const char *pathname, int mode) = nullptr;
int (*orig_faccessat)(int dirfd, const char *pathname, int mode, int flags) = nullptr;
int (*orig_stat)(const char *pathname, struct stat *statbuf) = nullptr;
int (*orig_stat64)(const char *pathname, struct stat64 *statbuf) = nullptr;
int (*orig_lstat)(const char *pathname, struct stat *statbuf) = nullptr;
int (*orig_lstat64)(const char *pathname, struct stat64 *statbuf) = nullptr;
int (*orig_fstat)(int fd, struct stat *statbuf) = nullptr;
int (*orig_fstat64)(int fd, struct stat64 *statbuf) = nullptr;
int (*orig_fstatat)(int dirfd, const char *pathname, struct stat *statbuf, int flags) = nullptr;
int (*orig_fstatat64)(int dirfd, const char *pathname, struct stat64 *statbuf, int flags) = nullptr;
int (*orig_statx)(int dirfd, const char *pathname, int flags, unsigned int mask, struct statx *statxbuf) = nullptr;
int (*orig_mkdir)(const char *pathname, mode_t mode) = nullptr;
int (*orig_mkdirat)(int dirfd, const char *pathname, mode_t mode) = nullptr;
int (*orig_rmdir)(const char *pathname) = nullptr;
int (*orig_unlink)(const char *pathname) = nullptr;
int (*orig_unlinkat)(int dirfd, const char *pathname, int flags) = nullptr;
int (*orig_remove)(const char *pathname) = nullptr;
int (*orig_rename)(const char *oldpath, const char *newpath) = nullptr;
int (*orig_renameat)(int olddirfd, const char *oldpath, int newdirfd, const char *newpath) = nullptr;
int (*orig_renameat2)(int olddirfd, const char *oldpath, int newdirfd, const char *newpath, unsigned int flags) = nullptr;
int (*orig_link)(const char *oldpath, const char *newpath) = nullptr;
int (*orig_linkat)(int olddirfd, const char *oldpath, int newdirfd, const char *newpath, int flags) = nullptr;
int (*orig_symlink)(const char *target, const char *linkpath) = nullptr;
int (*orig_symlinkat)(const char *target, int newdirfd, const char *linkpath) = nullptr;
ssize_t (*orig_readlink)(const char *pathname, char *buf, size_t bufsiz) = nullptr;
ssize_t (*orig_readlink_chk)(const char *pathname, char *buf, size_t len, size_t buflen) = nullptr;
ssize_t (*orig_readlinkat)(int dirfd, const char *pathname, char *buf, size_t bufsiz) = nullptr;
ssize_t (*orig_readlinkat_chk)(int dirfd, const char *pathname, char *buf, size_t len, size_t buflen) = nullptr;
int (*orig_chmod)(const char *pathname, mode_t mode) = nullptr;
int (*orig_fchmodat)(int dirfd, const char *pathname, mode_t mode, int flags) = nullptr;
int (*orig_truncate)(const char *pathname, off_t length) = nullptr;
int (*orig_truncate64)(const char *pathname, off64_t length) = nullptr;
int (*orig_chdir)(const char *pathname) = nullptr;
DIR *(*orig_opendir)(const char *name) = nullptr;
DIR *(*orig_fdopendir)(int fd) = nullptr;
struct dirent *(*orig_readdir)(DIR *dirp) = nullptr;
struct dirent64 *(*orig_readdir64)(DIR *dirp) = nullptr;
int (*orig_closedir)(DIR *dirp) = nullptr;
int (*orig_scandir)(const char *dirp, struct dirent ***namelist,
                    int (*filter)(const struct dirent *),
                    int (*compar)(const struct dirent **, const struct dirent **)) = nullptr;
int (*orig_scandir64)(const char *dirp, struct dirent64 ***namelist,
                      int (*filter)(const struct dirent64 *),
                      int (*compar)(const struct dirent64 **, const struct dirent64 **)) = nullptr;
int (*orig_statfs)(const char *path, struct statfs *buf) = nullptr;
int (*orig_statfs64)(const char *path, struct statfs64 *buf) = nullptr;
int (*orig_statvfs)(const char *path, struct statvfs *buf) = nullptr;
char *(*orig_realpath)(const char *path, char *resolved_path) = nullptr;
char *(*orig_getcwd)(char *buf, size_t size) = nullptr;
uid_t (*orig_getuid)(void) = nullptr;
uid_t (*orig_geteuid)(void) = nullptr;
int (*orig_getresuid)(uid_t *ruid, uid_t *euid, uid_t *suid) = nullptr;
int (*orig_mincore)(void *addr, size_t length, unsigned char *vec) = nullptr;
ssize_t (*orig_process_vm_readv)(pid_t pid, const struct iovec *local_iov, unsigned long liovcnt,
                                 const struct iovec *remote_iov, unsigned long riovcnt, unsigned long flags) = nullptr;

int new_open(const char *pathname, int flags, ...) {
    if (isBlockedPath(pathname)) {
        return -1;
    }
    std::string scratch;
    const char *effective = redirectAbsOrPass(pathname, scratch);
    bool hasMode = (flags & O_CREAT) != 0;
#ifdef O_TMPFILE
    if ((flags & O_TMPFILE) == O_TMPFILE) {
        hasMode = true;
    }
#endif
    if (hasMode) {
        va_list args;
        va_start(args, flags);
        mode_t mode = static_cast<mode_t>(va_arg(args, int));
        va_end(args);
        return orig_open(effective, flags, mode);
    }
    return orig_open(effective, flags);
}

int new_open64(const char *pathname, int flags, ...) {
    if (isBlockedPath(pathname)) {
        return -1;
    }
    std::string scratch;
    const char *effective = redirectAbsOrPass(pathname, scratch);
    bool hasMode = (flags & O_CREAT) != 0;
#ifdef O_TMPFILE
    if ((flags & O_TMPFILE) == O_TMPFILE) {
        hasMode = true;
    }
#endif
    if (hasMode) {
        va_list args;
        va_start(args, flags);
        mode_t mode = static_cast<mode_t>(va_arg(args, int));
        va_end(args);
        return orig_open64(effective, flags, mode);
    }
    return orig_open64(effective, flags);
}

int new_open_2(const char *pathname, int flags) {
    if (isBlockedPath(pathname)) {
        return -1;
    }
    std::string scratch;
    return orig_open_2(redirectAbsOrPass(pathname, scratch), flags);
}

int new_openat(int dirfd, const char *pathname, int flags, ...) {
    if (isBlockedPath(pathname, dirfd)) {
        return -1;
    }
    std::string scratch;
    const char *effective = redirectAtOrPass(dirfd, pathname, scratch);
    bool hasMode = (flags & O_CREAT) != 0;
#ifdef O_TMPFILE
    if ((flags & O_TMPFILE) == O_TMPFILE) {
        hasMode = true;
    }
#endif
    if (hasMode) {
        va_list args;
        va_start(args, flags);
        mode_t mode = static_cast<mode_t>(va_arg(args, int));
        va_end(args);
        return orig_openat(dirfd, effective, flags, mode);
    }
    return orig_openat(dirfd, effective, flags);
}

int new_openat64(int dirfd, const char *pathname, int flags, ...) {
    if (isBlockedPath(pathname, dirfd)) {
        return -1;
    }
    std::string scratch;
    const char *effective = redirectAtOrPass(dirfd, pathname, scratch);
    bool hasMode = (flags & O_CREAT) != 0;
#ifdef O_TMPFILE
    if ((flags & O_TMPFILE) == O_TMPFILE) {
        hasMode = true;
    }
#endif
    if (hasMode) {
        va_list args;
        va_start(args, flags);
        mode_t mode = static_cast<mode_t>(va_arg(args, int));
        va_end(args);
        return orig_openat64(dirfd, effective, flags, mode);
    }
    return orig_openat64(dirfd, effective, flags);
}

int new_openat_2(int dirfd, const char *pathname, int flags) {
    if (isBlockedPath(pathname, dirfd)) {
        return -1;
    }
    std::string scratch;
    return orig_openat_2(dirfd, redirectAtOrPass(dirfd, pathname, scratch), flags);
}

FILE *new_fopen(const char *pathname, const char *mode) {
    if (isBlockedPath(pathname)) {
        return nullptr;
    }
    std::string scratch;
    return orig_fopen(redirectAbsOrPass(pathname, scratch), mode);
}

FILE *new_fopen64(const char *pathname, const char *mode) {
    if (isBlockedPath(pathname)) {
        return nullptr;
    }
    std::string scratch;
    return orig_fopen64(redirectAbsOrPass(pathname, scratch), mode);
}

FILE *new_freopen(const char *pathname, const char *mode, FILE *stream) {
    if (isBlockedPath(pathname)) {
        return nullptr;
    }
    std::string scratch;
    return orig_freopen(redirectAbsOrPass(pathname, scratch), mode, stream);
}

FILE *new_freopen64(const char *pathname, const char *mode, FILE *stream) {
    if (isBlockedPath(pathname)) {
        return nullptr;
    }
    std::string scratch;
    return orig_freopen64(redirectAbsOrPass(pathname, scratch), mode, stream);
}

int new_access(const char *pathname, int mode) {
    if (isBlockedPath(pathname)) {
        return -1;
    }
    std::string scratch;
    return orig_access(redirectAbsOrPass(pathname, scratch), mode);
}

int new_faccessat(int dirfd, const char *pathname, int mode, int flags) {
    if (isBlockedPath(pathname, dirfd)) {
        return -1;
    }
    std::string scratch;
    return orig_faccessat(dirfd, redirectAtOrPass(dirfd, pathname, scratch), mode, flags);
}

int new_stat(const char *pathname, struct stat *statbuf) {
    if (isBlockedPath(pathname)) {
        return -1;
    }
    std::string scratch;
    int ret = orig_stat(redirectAbsOrPass(pathname, scratch), statbuf);
    if (ret == 0) spoofStatUid(statbuf);
    return ret;
}

int new_stat64(const char *pathname, struct stat64 *statbuf) {
    if (isBlockedPath(pathname)) {
        return -1;
    }
    std::string scratch;
    int ret = orig_stat64(redirectAbsOrPass(pathname, scratch), statbuf);
    if (ret == 0) spoofStatUid(statbuf);
    return ret;
}

int new_lstat(const char *pathname, struct stat *statbuf) {
    if (isBlockedPath(pathname)) {
        return -1;
    }
    std::string scratch;
    int ret = orig_lstat(redirectAbsOrPass(pathname, scratch), statbuf);
    if (ret == 0) spoofStatUid(statbuf);
    return ret;
}

int new_lstat64(const char *pathname, struct stat64 *statbuf) {
    if (isBlockedPath(pathname)) {
        return -1;
    }
    std::string scratch;
    int ret = orig_lstat64(redirectAbsOrPass(pathname, scratch), statbuf);
    if (ret == 0) spoofStatUid(statbuf);
    return ret;
}

int new_fstat(int fd, struct stat *statbuf) {
    int ret = orig_fstat(fd, statbuf);
    if (ret == 0) spoofStatUid(statbuf);
    return ret;
}

int new_fstat64(int fd, struct stat64 *statbuf) {
    int ret = orig_fstat64(fd, statbuf);
    if (ret == 0) spoofStatUid(statbuf);
    return ret;
}

int new_fstatat(int dirfd, const char *pathname, struct stat *statbuf, int flags) {
    if (isBlockedPath(pathname, dirfd)) {
        return -1;
    }
    std::string scratch;
    int ret = orig_fstatat(dirfd, redirectAtOrPass(dirfd, pathname, scratch), statbuf, flags);
    if (ret == 0) spoofStatUid(statbuf);
    return ret;
}

int new_fstatat64(int dirfd, const char *pathname, struct stat64 *statbuf, int flags) {
    if (isBlockedPath(pathname, dirfd)) {
        return -1;
    }
    std::string scratch;
    int ret = orig_fstatat64(dirfd, redirectAtOrPass(dirfd, pathname, scratch), statbuf, flags);
    if (ret == 0) spoofStatUid(statbuf);
    return ret;
}

int new_statx(int dirfd, const char *pathname, int flags, unsigned int mask, struct statx *statxbuf) {
    if (isBlockedPath(pathname, dirfd)) {
        return -1;
    }
    std::string scratch;
    int ret = orig_statx(dirfd, redirectAtOrPass(dirfd, pathname, scratch), flags, mask, statxbuf);
    if (ret == 0) spoofStatxUid(statxbuf);
    return ret;
}

int new_mkdir(const char *pathname, mode_t mode) {
    std::string scratch;
    return orig_mkdir(redirectAbsOrPass(pathname, scratch), mode);
}

int new_mkdirat(int dirfd, const char *pathname, mode_t mode) {
    std::string scratch;
    return orig_mkdirat(dirfd, redirectAtOrPass(dirfd, pathname, scratch), mode);
}

int new_rmdir(const char *pathname) {
    std::string scratch;
    return orig_rmdir(redirectAbsOrPass(pathname, scratch));
}

int new_unlink(const char *pathname) {
    std::string scratch;
    return orig_unlink(redirectAbsOrPass(pathname, scratch));
}

int new_unlinkat(int dirfd, const char *pathname, int flags) {
    std::string scratch;
    return orig_unlinkat(dirfd, redirectAtOrPass(dirfd, pathname, scratch), flags);
}

int new_remove(const char *pathname) {
    std::string scratch;
    return orig_remove(redirectAbsOrPass(pathname, scratch));
}

int new_rename(const char *oldpath, const char *newpath) {
    std::string scratch1;
    std::string scratch2;
    return orig_rename(
            redirectAbsOrPass(oldpath, scratch1),
            redirectAbsOrPass(newpath, scratch2));
}

int new_renameat(int olddirfd, const char *oldpath, int newdirfd, const char *newpath) {
    std::string scratch1;
    std::string scratch2;
    return orig_renameat(
            olddirfd, redirectAtOrPass(olddirfd, oldpath, scratch1),
            newdirfd, redirectAtOrPass(newdirfd, newpath, scratch2));
}

int new_renameat2(int olddirfd, const char *oldpath, int newdirfd, const char *newpath, unsigned int flags) {
    std::string scratch1;
    std::string scratch2;
    return orig_renameat2(
            olddirfd, redirectAtOrPass(olddirfd, oldpath, scratch1),
            newdirfd, redirectAtOrPass(newdirfd, newpath, scratch2), flags);
}

int new_link(const char *oldpath, const char *newpath) {
    std::string scratch1;
    std::string scratch2;
    return orig_link(
            redirectAbsOrPass(oldpath, scratch1),
            redirectAbsOrPass(newpath, scratch2));
}

int new_linkat(int olddirfd, const char *oldpath, int newdirfd, const char *newpath, int flags) {
    std::string scratch1;
    std::string scratch2;
    return orig_linkat(
            olddirfd, redirectAtOrPass(olddirfd, oldpath, scratch1),
            newdirfd, redirectAtOrPass(newdirfd, newpath, scratch2), flags);
}

int new_symlink(const char *target, const char *linkpath) {
    std::string scratch1;
    std::string scratch2;
    return orig_symlink(
            redirectAbsOrPass(target, scratch1),
            redirectAbsOrPass(linkpath, scratch2));
}

int new_symlinkat(const char *target, int newdirfd, const char *linkpath) {
    std::string scratch1;
    std::string scratch2;
    return orig_symlinkat(
            redirectAbsOrPass(target, scratch1),
            newdirfd,
            redirectAtOrPass(newdirfd, linkpath, scratch2));
}

ssize_t copyMappedReadlink(const char *mapped, char *buf, size_t bufsiz) {
    size_t mappedLen = strlen(mapped);
    size_t outLen = mappedLen < bufsiz ? mappedLen : bufsiz;
    memcpy(buf, mapped, outLen);
    return static_cast<ssize_t>(outLen);
}

ssize_t reverseMapReadlinkBuf(const char *pathname, ssize_t ret, char *buf, size_t bufsiz) {
    if (ret <= 0 || buf == nullptr || bufsiz == 0 || t_in_hook) {
        return ret;
    }
    size_t copyLen = static_cast<size_t>(ret);
    if (copyLen >= PATH_MAX) {
        return ret;
    }
    char temp[PATH_MAX];
    memcpy(temp, buf, copyLen);
    temp[copyLen] = '\0';
    HookGuard guard;
    std::string scratch;
    const char *mapped = IO::reverseMapPath(temp, scratch);
    if (mapped != temp) {
        return copyMappedReadlink(mapped, buf, bufsiz);
    }
    bool isMapFilesDir = false;
    if (IO::isProcFdPath(pathname) || IO::isProcMapFilesPath(pathname, isMapFilesDir)) {
        std::string linkerClean;
        if (IO::rewriteLinkerPath(temp, linkerClean)) {
            return copyMappedReadlink(linkerClean.c_str(), buf, bufsiz);
        }
        if (IO::shouldHideLinkerPath(temp)) {
            errno = ENOENT;
            return -1;
        }
    }
    return ret;
}

ssize_t new_readlink(const char *pathname, char *buf, size_t bufsiz) {
    if (isBlockedPath(pathname)) {
        return -1;
    }
    std::string scratch;
    ssize_t ret = orig_readlink(redirectAbsOrPass(pathname, scratch), buf, bufsiz);
    return reverseMapReadlinkBuf(pathname, ret, buf, bufsiz);
}

ssize_t new_readlink_chk(const char *pathname, char *buf, size_t len, size_t buflen) {
    if (isBlockedPath(pathname)) {
        return -1;
    }
    std::string scratch;
    ssize_t ret = orig_readlink_chk(redirectAbsOrPass(pathname, scratch), buf, len, buflen);
    return reverseMapReadlinkBuf(pathname, ret, buf, len);
}

ssize_t new_readlinkat(int dirfd, const char *pathname, char *buf, size_t bufsiz) {
    if (isBlockedPath(pathname, dirfd)) {
        return -1;
    }
    std::string scratch;
    std::string resolved;
    const char *effective = redirectAtOrPass(dirfd, pathname, scratch, &resolved);
    ssize_t ret = orig_readlinkat(dirfd, effective, buf, bufsiz);
    const char *checkPath = !resolved.empty() ? resolved.c_str() : pathname;
    return reverseMapReadlinkBuf(checkPath, ret, buf, bufsiz);
}

ssize_t new_readlinkat_chk(int dirfd, const char *pathname, char *buf, size_t len, size_t buflen) {
    if (isBlockedPath(pathname, dirfd)) {
        return -1;
    }
    std::string scratch;
    std::string resolved;
    const char *effective = redirectAtOrPass(dirfd, pathname, scratch, &resolved);
    ssize_t ret = orig_readlinkat_chk(dirfd, effective, buf, len, buflen);
    const char *checkPath = !resolved.empty() ? resolved.c_str() : pathname;
    return reverseMapReadlinkBuf(checkPath, ret, buf, len);
}

int new_chmod(const char *pathname, mode_t mode) {
    std::string scratch;
    return orig_chmod(redirectAbsOrPass(pathname, scratch), mode);
}

int new_fchmodat(int dirfd, const char *pathname, mode_t mode, int flags) {
    std::string scratch;
    return orig_fchmodat(dirfd, redirectAtOrPass(dirfd, pathname, scratch), mode, flags);
}

int new_truncate(const char *pathname, off_t length) {
    std::string scratch;
    return orig_truncate(redirectAbsOrPass(pathname, scratch), length);
}

int new_truncate64(const char *pathname, off64_t length) {
    std::string scratch;
    return orig_truncate64(redirectAbsOrPass(pathname, scratch), length);
}

int new_chdir(const char *pathname) {
    std::string scratch;
    return orig_chdir(redirectAbsOrPass(pathname, scratch));
}

DIR *new_opendir(const char *name) {
    if (isBlockedPath(name)) {
        return nullptr;
    }
    std::string scratch;
    const char *effective = redirectAbsOrPass(name, scratch);
    DIR *d = orig_opendir(effective);
    if (d && isProcRootDirPath(effective)) {
        trackProcDir(d);
    }
    return d;
}

DIR *new_fdopendir(int fd) {
    DIR *d = orig_fdopendir ? orig_fdopendir(fd) : nullptr;
    if (d && fd >= 0 && !t_in_hook) {
        HookGuard guard;
        char resolvedBuf[PATH_MAX];
        const char *full = IO::resolveAtPathSafe(fd, ".", resolvedBuf, sizeof(resolvedBuf));
        if (full != nullptr && isProcRootDirPath(full)) {
            trackProcDir(d);
        }
    }
    return d;
}

struct dirent *new_readdir(DIR *dirp) {
    if (!orig_readdir) return nullptr;
    bool tracked = isTrackedProcDir(dirp);
    for (;;) {
        struct dirent *entry = orig_readdir(dirp);
        if (!entry || !tracked || t_in_hook) {
            return entry;
        }
        HookGuard guard;
        if (!IO::shouldHideProcPid(entry->d_name)) {
            return entry;
        }
    }
}

struct dirent64 *new_readdir64(DIR *dirp) {
    if (!orig_readdir64) return nullptr;
    bool tracked = isTrackedProcDir(dirp);
    for (;;) {
        struct dirent64 *entry = orig_readdir64(dirp);
        if (!entry || !tracked || t_in_hook) {
            return entry;
        }
        HookGuard guard;
        if (!IO::shouldHideProcPid(entry->d_name)) {
            return entry;
        }
    }
}

int new_closedir(DIR *dirp) {
    untrackProcDir(dirp);
    return orig_closedir ? orig_closedir(dirp) : 0;
}

template <typename DirentT>
int filterProcScandirList(const char *dirPath, DirentT ***namelist, int ret) {
    if (ret <= 0 || !namelist || !*namelist || !isProcRootDirPath(dirPath) || t_in_hook) {
        return ret;
    }
    HookGuard guard;
    int kept = 0;
    for (int i = 0; i < ret; ++i) {
        DirentT *e = (*namelist)[i];
        if (e && IO::shouldHideProcPid(e->d_name)) {
            free(e);
        } else {
            (*namelist)[kept++] = e;
        }
    }
    return kept;
}

int new_scandir(const char *dirp, struct dirent ***namelist,
                int (*filter)(const struct dirent *),
                int (*compar)(const struct dirent **, const struct dirent **)) {
    if (isBlockedPath(dirp)) {
        return -1;
    }
    std::string scratch;
    const char *effective = redirectAbsOrPass(dirp, scratch);
    int ret = orig_scandir(effective, namelist, filter, compar);
    return filterProcScandirList(effective, namelist, ret);
}

int new_scandir64(const char *dirp, struct dirent64 ***namelist,
                  int (*filter)(const struct dirent64 *),
                  int (*compar)(const struct dirent64 **, const struct dirent64 **)) {
    if (isBlockedPath(dirp)) {
        return -1;
    }
    std::string scratch;
    const char *effective = redirectAbsOrPass(dirp, scratch);
    int ret = orig_scandir64(effective, namelist, filter, compar);
    return filterProcScandirList(effective, namelist, ret);
}

int new_statfs(const char *path, struct statfs *buf) {
    std::string scratch;
    return orig_statfs(redirectAbsOrPass(path, scratch), buf);
}

int new_statfs64(const char *path, struct statfs64 *buf) {
    std::string scratch;
    return orig_statfs64(redirectAbsOrPass(path, scratch), buf);
}

int new_statvfs(const char *path, struct statvfs *buf) {
    std::string scratch;
    return orig_statvfs(redirectAbsOrPass(path, scratch), buf);
}

char *new_realpath(const char *path, char *resolved_path) {
    if (isBlockedPath(path)) {
        return nullptr;
    }
    std::string scratch;
    const char *effective = redirectAbsOrPass(path, scratch);
    char *res = orig_realpath(effective, resolved_path);
    if (res != nullptr && path != nullptr && !t_in_hook) {
        HookGuard guard;
        std::string revScratch;
        const char *mappedBack = IO::reverseMapPath(res, revScratch);
        if (mappedBack != res) {
            if (resolved_path == nullptr) {
                char *dup = strdup(mappedBack);
                if (dup != nullptr) {
                    free(res);
                    return dup;
                }
            } else {
                strncpy(resolved_path, mappedBack, PATH_MAX - 1);
                resolved_path[PATH_MAX - 1] = '\0';
            }
        }
    }
    return res;
}

char *new_getcwd(char *buf, size_t size) {
    char *res = orig_getcwd(buf, size);
    if (res != nullptr && !t_in_hook) {
        HookGuard guard;
        std::string revScratch;
        const char *mappedBack = IO::reverseMapPath(res, revScratch);
        if (mappedBack != res) {
            if (buf == nullptr) {
                char *dup = strdup(mappedBack);
                if (dup != nullptr) {
                    free(res);
                    return dup;
                }
            } else if (size > 0) {
                strncpy(buf, mappedBack, size - 1);
                buf[size - 1] = '\0';
            }
        }
    }
    return res;
}

uid_t new_getuid(void) {
    int virtUid = IO::getVirtualUid();
    if (virtUid > 0) {
        return static_cast<uid_t>(virtUid);
    }
    return orig_getuid ? orig_getuid() : 0;
}

uid_t new_geteuid(void) {
    int virtUid = IO::getVirtualUid();
    if (virtUid > 0) {
        return static_cast<uid_t>(virtUid);
    }
    return orig_geteuid ? orig_geteuid() : 0;
}

int new_getresuid(uid_t *ruid, uid_t *euid, uid_t *suid) {
    int ret = orig_getresuid ? orig_getresuid(ruid, euid, suid) : -1;
    int virtUid = IO::getVirtualUid();
    if (ret == 0 && virtUid > 0) {
        if (ruid) *ruid = static_cast<uid_t>(virtUid);
        if (euid) *euid = static_cast<uid_t>(virtUid);
        if (suid) *suid = static_cast<uid_t>(virtUid);
    }
    return ret;
}

int new_mincore(void *addr, size_t length, unsigned char *vec) {
    if (IO::overlapsHiddenRange(reinterpret_cast<uintptr_t>(addr), length)) {
        errno = ENOMEM;
        return -1;
    }
    return orig_mincore ? orig_mincore(addr, length, vec) : -1;
}

ssize_t new_process_vm_readv(pid_t pid, const struct iovec *local_iov, unsigned long liovcnt,
                             const struct iovec *remote_iov, unsigned long riovcnt, unsigned long flags) {
    bool selfTarget = (pid == getpid() || pid == static_cast<pid_t>(RawSyscall::syscall6(__NR_gettid)));
    if (selfTarget && remote_iov != nullptr && riovcnt > 0 && riovcnt <= 1024) {
        for (unsigned long i = 0; i < riovcnt; ++i) {
            if (IO::overlapsHiddenRange(reinterpret_cast<uintptr_t>(remote_iov[i].iov_base), remote_iov[i].iov_len)) {
                errno = EFAULT;
                return -1;
            }
        }
    }
    return orig_process_vm_readv
           ? orig_process_vm_readv(pid, local_iov, liovcnt, remote_iov, riovcnt, flags)
           : -1;
}

} // namespace

void FileSystemHook::init() {
    ALOGD("FileSystemHook: Registering native libc PLT hooks");
    int count = 0;
    auto reg = [&](const char *sym, void *rep, auto *origPtr) {
        if (PltHook::registerHook("libc.so", sym, rep, reinterpret_cast<void **>(origPtr))) {
            ++count;
        }
    };

    reg("open", (void *) new_open, &orig_open);
    reg("open64", (void *) new_open64, &orig_open64);
    reg("__open_2", (void *) new_open_2, &orig_open_2);
    reg("openat", (void *) new_openat, &orig_openat);
    reg("openat64", (void *) new_openat64, &orig_openat64);
    reg("__openat_2", (void *) new_openat_2, &orig_openat_2);
    reg("fopen", (void *) new_fopen, &orig_fopen);
    reg("fopen64", (void *) new_fopen64, &orig_fopen64);
    reg("freopen", (void *) new_freopen, &orig_freopen);
    reg("freopen64", (void *) new_freopen64, &orig_freopen64);
    reg("access", (void *) new_access, &orig_access);
    reg("faccessat", (void *) new_faccessat, &orig_faccessat);
    reg("stat", (void *) new_stat, &orig_stat);
    reg("stat64", (void *) new_stat64, &orig_stat64);
    reg("lstat", (void *) new_lstat, &orig_lstat);
    reg("lstat64", (void *) new_lstat64, &orig_lstat64);
    reg("fstat", (void *) new_fstat, &orig_fstat);
    reg("fstat64", (void *) new_fstat64, &orig_fstat64);
    reg("fstatat", (void *) new_fstatat, &orig_fstatat);
    reg("fstatat64", (void *) new_fstatat64, &orig_fstatat64);
    reg("statx", (void *) new_statx, &orig_statx);
    reg("mkdir", (void *) new_mkdir, &orig_mkdir);
    reg("mkdirat", (void *) new_mkdirat, &orig_mkdirat);
    reg("rmdir", (void *) new_rmdir, &orig_rmdir);
    reg("unlink", (void *) new_unlink, &orig_unlink);
    reg("unlinkat", (void *) new_unlinkat, &orig_unlinkat);
    reg("remove", (void *) new_remove, &orig_remove);
    reg("rename", (void *) new_rename, &orig_rename);
    reg("renameat", (void *) new_renameat, &orig_renameat);
    reg("renameat2", (void *) new_renameat2, &orig_renameat2);
    reg("link", (void *) new_link, &orig_link);
    reg("linkat", (void *) new_linkat, &orig_linkat);
    reg("symlink", (void *) new_symlink, &orig_symlink);
    reg("symlinkat", (void *) new_symlinkat, &orig_symlinkat);
    reg("readlink", (void *) new_readlink, &orig_readlink);
    reg("__readlink_chk", (void *) new_readlink_chk, &orig_readlink_chk);
    reg("readlinkat", (void *) new_readlinkat, &orig_readlinkat);
    reg("__readlinkat_chk", (void *) new_readlinkat_chk, &orig_readlinkat_chk);
    reg("chmod", (void *) new_chmod, &orig_chmod);
    reg("fchmodat", (void *) new_fchmodat, &orig_fchmodat);
    reg("truncate", (void *) new_truncate, &orig_truncate);
    reg("truncate64", (void *) new_truncate64, &orig_truncate64);
    reg("chdir", (void *) new_chdir, &orig_chdir);
    reg("opendir", (void *) new_opendir, &orig_opendir);
    reg("fdopendir", (void *) new_fdopendir, &orig_fdopendir);
    reg("readdir", (void *) new_readdir, &orig_readdir);
    reg("readdir64", (void *) new_readdir64, &orig_readdir64);
    reg("closedir", (void *) new_closedir, &orig_closedir);
    reg("scandir", (void *) new_scandir, &orig_scandir);
    reg("scandir64", (void *) new_scandir64, &orig_scandir64);
    reg("statfs", (void *) new_statfs, &orig_statfs);
    reg("statfs64", (void *) new_statfs64, &orig_statfs64);
    reg("statvfs", (void *) new_statvfs, &orig_statvfs);
    reg("realpath", (void *) new_realpath, &orig_realpath);
    reg("getcwd", (void *) new_getcwd, &orig_getcwd);
    reg("getuid", (void *) new_getuid, &orig_getuid);
    reg("geteuid", (void *) new_geteuid, &orig_geteuid);
    reg("getresuid", (void *) new_getresuid, &orig_getresuid);
    reg("mincore", (void *) new_mincore, &orig_mincore);
    reg("process_vm_readv", (void *) new_process_vm_readv, &orig_process_vm_readv);

    ALOGD("FileSystemHook: Registered %d libc PLT hooks", count);
}
