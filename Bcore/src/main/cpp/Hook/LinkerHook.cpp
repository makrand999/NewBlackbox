#include "LinkerHook.h"
#include "IO.h"
#include "Log.h"
#include "PltHook.h"
#include "Utils/AntiDetection.h"
#include "xdl.h"

#include <android/dlext.h>
#include <algorithm>
#include <cstring>
#include <dlfcn.h>
#include <link.h>
#include <mutex>
#include <string>
#include <unordered_set>

namespace {

int (*orig_dl_iterate_phdr)(int (*callback)(struct dl_phdr_info *, size_t, void *), void *data) = nullptr;
int (*orig_dladdr)(const void *addr, Dl_info *info) = nullptr;
void *(*orig_dlopen)(const char *filename, int flags) = nullptr;
void *(*orig_android_dlopen_ext)(const char *filename, int flags, const android_dlextinfo *extinfo) = nullptr;
void *(*loader_dlopen)(const char *filename, int flags, const void *caller_addr) = nullptr;
void *(*loader_android_dlopen_ext)(const char *filename, int flags, const android_dlextinfo *extinfo, const void *caller_addr) = nullptr;

thread_local bool t_in_linker_refresh = false;

struct IterateFilterContext {
    int (*user_cb)(struct dl_phdr_info *, size_t, void *);
    void *user_data;
};

int filteredIterateCallback(struct dl_phdr_info *info, size_t size, void *arg) {
    auto *ctx = reinterpret_cast<IterateFilterContext *>(arg);
    if (!ctx || !ctx->user_cb) {
        return 0;
    }
    if (info != nullptr && info->dlpi_name != nullptr && info->dlpi_name[0] != '\0') {
        if (IO::shouldHideLinkerPath(info->dlpi_name)) {
            return 0;
        }
        std::string cleanName;
        if (IO::rewriteLinkerPath(info->dlpi_name, cleanName)) {
            struct dl_phdr_info copy{};
            memcpy(&copy, info, std::min(size, sizeof(copy)));
            copy.dlpi_name = cleanName.c_str();
            return ctx->user_cb(&copy, size, ctx->user_data);
        }
    }
    return ctx->user_cb(info, size, ctx->user_data);
}

const char *internCleanLinkerPath(const std::string &path) {
    static std::mutex sInternMutex;
    static std::unordered_set<std::string> sInternedPaths;
    std::lock_guard<std::mutex> lock(sInternMutex);
    auto res = sInternedPaths.insert(path);
    return res.first->c_str();
}

void refreshAfterDlopen() {
    if (t_in_linker_refresh) {
        return;
    }
    t_in_linker_refresh = true;
    PltHook::applyAll();
    IO::refreshHiddenRanges();
    t_in_linker_refresh = false;
}

int new_dl_iterate_phdr(int (*callback)(struct dl_phdr_info *, size_t, void *), void *data) {
    if (!orig_dl_iterate_phdr) {
        return 0;
    }
    if (!callback) {
        return orig_dl_iterate_phdr(callback, data);
    }
    IterateFilterContext ctx{callback, data};
    return orig_dl_iterate_phdr(filteredIterateCallback, &ctx);
}

int new_dladdr(const void *addr, Dl_info *info) {
    if (!orig_dladdr) {
        return 0;
    }
    int ret = orig_dladdr(addr, info);
    if (ret != 0 && info != nullptr && info->dli_fname != nullptr) {
        if (IO::shouldHideLinkerPath(info->dli_fname)) {
            memset(info, 0, sizeof(*info));
            return 0;
        }
        std::string cleanName;
        if (IO::rewriteLinkerPath(info->dli_fname, cleanName)) {
            info->dli_fname = internCleanLinkerPath(cleanName);
        }
    }
    return ret;
}

bool isDisallowedDlopenPath(const char *filename) {
    return filename != nullptr && filename[0] == '/'
            && (AntiDetection::isBlockedPath(filename) || IO::isDirectHostProbe(filename));
}

void *new_dlopen(const char *filename, int flags) {
    if (!orig_dlopen && !loader_dlopen) {
        return nullptr;
    }
    if (isDisallowedDlopenPath(filename)) {
        return nullptr;
    }
    const void *caller = __builtin_return_address(0);
    std::string scratch;
    const char *effective = (filename != nullptr && filename[0] == '/')
            ? IO::redirectPath(filename, scratch)
            : filename;
    void *handle = loader_dlopen
            ? loader_dlopen(effective, flags, caller)
            : orig_dlopen(effective, flags);
    if (handle != nullptr) {
        refreshAfterDlopen();
    }
    return handle;
}

void *new_android_dlopen_ext(const char *filename, int flags, const android_dlextinfo *extinfo) {
    if (!orig_android_dlopen_ext && !loader_android_dlopen_ext) {
        return nullptr;
    }
    if (isDisallowedDlopenPath(filename)) {
        return nullptr;
    }
    const void *caller = __builtin_return_address(0);
    std::string scratch;
    const char *effective = (filename != nullptr && filename[0] == '/')
            ? IO::redirectPath(filename, scratch)
            : filename;
    void *handle = loader_android_dlopen_ext
            ? loader_android_dlopen_ext(effective, flags, extinfo, caller)
            : orig_android_dlopen_ext(effective, flags, extinfo);
    if (handle != nullptr) {
        refreshAfterDlopen();
    }
    return handle;
}

void resolveLoaderFunctions() {
#if defined(__aarch64__)
    const char *const kLinkerNames[] = {"ld-android.so", "linker64"};
#else
    const char *const kLinkerNames[] = {"ld-android.so", "linker"};
#endif
    for (const char *linkerName : kLinkerNames) {
        void *linkerHandle = xdl_open(linkerName, XDL_DEFAULT);
        if (!linkerHandle) {
            continue;
        }
        // Only resolve from an ELF matching our own guest ABI (never host x86_64 linker64).
        if (!loader_dlopen) {
            loader_dlopen = reinterpret_cast<decltype(loader_dlopen)>(
                    xdl_sym(linkerHandle, "__loader_dlopen", nullptr));
            if (!loader_dlopen) {
                loader_dlopen = reinterpret_cast<decltype(loader_dlopen)>(
                        xdl_dsym(linkerHandle, "__loader_dlopen", nullptr));
            }
        }
        if (!loader_android_dlopen_ext) {
            loader_android_dlopen_ext = reinterpret_cast<decltype(loader_android_dlopen_ext)>(
                    xdl_sym(linkerHandle, "__loader_android_dlopen_ext", nullptr));
            if (!loader_android_dlopen_ext) {
                loader_android_dlopen_ext = reinterpret_cast<decltype(loader_android_dlopen_ext)>(
                        xdl_dsym(linkerHandle, "__loader_android_dlopen_ext", nullptr));
            }
        }
        xdl_close(linkerHandle);
        if (loader_dlopen && loader_android_dlopen_ext) {
            break;
        }
    }
    // Safety: on Houdini, ld-android.so lives in guest space (< 0x500000000000); reject host x86_64 pointers.
#if defined(__aarch64__)
    if (reinterpret_cast<uintptr_t>(loader_dlopen) >= 0x700000000000ULL) {
        loader_dlopen = nullptr;
    }
    if (reinterpret_cast<uintptr_t>(loader_android_dlopen_ext) >= 0x700000000000ULL) {
        loader_android_dlopen_ext = nullptr;
    }
#endif
}

void registerWithFallback(const char *symbol, void *replacement, void **origOut, int &count) {
    if (PltHook::registerHook("libdl.so", symbol, replacement, origOut)
            || PltHook::registerHook("libc.so", symbol, replacement, origOut)) {
        ++count;
    }
}

} // namespace

void LinkerHook::init() {
    resolveLoaderFunctions();
    int count = 0;
    registerWithFallback("dl_iterate_phdr", reinterpret_cast<void *>(new_dl_iterate_phdr),
                         reinterpret_cast<void **>(&orig_dl_iterate_phdr), count);
    registerWithFallback("dladdr", reinterpret_cast<void *>(new_dladdr),
                         reinterpret_cast<void **>(&orig_dladdr), count);
    registerWithFallback("dlopen", reinterpret_cast<void *>(new_dlopen),
                         reinterpret_cast<void **>(&orig_dlopen), count);
    registerWithFallback("android_dlopen_ext", reinterpret_cast<void *>(new_android_dlopen_ext),
                         reinterpret_cast<void **>(&orig_android_dlopen_ext), count);
    if (orig_dl_iterate_phdr != nullptr) {
        PltHook::setRawDlIteratePhdr(orig_dl_iterate_phdr);
    }
    ALOGD("LinkerHook: Registered %d dynamic linker PLT hooks", count);
}
