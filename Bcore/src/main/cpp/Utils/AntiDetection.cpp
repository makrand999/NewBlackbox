#include "AntiDetection.h"

#include <atomic>
#include <cstring>

namespace {

std::atomic<bool> g_hide_root{false};
std::atomic<bool> g_hide_xposed{false};

const char *const kRootBlockedPaths[] = {
    "/system/xbin/su",
    "/system/bin/su",
    "/sbin/su",
    "/su/bin/su",
    "/system/sd/xbin/su",
    "/system/bin/failsafe/su",
    "/system/app/Superuser.apk",
    "/system/app/SuperSU.apk",
    "/system/etc/init.d/99SuperSUDaemon",
    "/system/xbin/daemonsu",
    "/system/xbin/sugote",
    "/system/bin/sugote-mksh",
    "/system/xbin/sugote-mksh",
    "/data/local/xbin/su",
    "/data/local/bin/su",
    "/data/local/tmp/su",
    "/data/local/su",
    "/system/bin/magisk",
    "/system/xbin/magisk",
    "/sbin/magisk",
    "/data/adb/magisk",
    "/data/adb/modules",
    nullptr
};

const char *const kXposedBlockedPaths[] = {
    "/system/xposed.prop",
    "/system/framework/XposedBridge.jar",
    "/data/data/de.robv.android.xposed.installer",
    "/data/data/org.meowcat.edxposed.manager",
    "/data/data/top.canyie.dreamland.manager",
    "/data/adb/lspd",
    nullptr
};

const char *const kVirtualContainerBlockedPaths[] = {
    "/data/virtual",
    "/data/data/io.va.exposed",
    "/data/data/com.lody.virtual",
    "/data/data/com.excelliance.dualaid",
    "/data/data/com.lbe.parallel",
    "/data/data/com.dual.dualspace",
    "/data/data/com.ludashi.superboost",
    "/data/data/top.niunaijun.blackboxa",
    nullptr
};

bool isSafeProcOrSocketPath(const char *path) {
    return strstr(path, "/proc/net/") != nullptr
            || strstr(path, "/dev/socket/") != nullptr;
}

bool matchesBlockedList(const char *path, const char *const *list) {
    for (int i = 0; list[i] != nullptr; ++i) {
        if (strstr(path, list[i]) != nullptr) {
            return true;
        }
    }
    return false;
}

} // namespace

void AntiDetection::setHideRoot(bool enabled) {
    g_hide_root.store(enabled, std::memory_order_relaxed);
}

void AntiDetection::setHideXposed(bool enabled) {
    g_hide_xposed.store(enabled, std::memory_order_relaxed);
}

bool AntiDetection::isHideRoot() {
    return g_hide_root.load(std::memory_order_relaxed);
}

bool AntiDetection::isHideXposed() {
    return g_hide_xposed.load(std::memory_order_relaxed);
}

bool AntiDetection::isBlockedPath(const char *path) {
    if (!path || path[0] != '/' || isSafeProcOrSocketPath(path)) {
        return false;
    }
    if (matchesBlockedList(path, kVirtualContainerBlockedPaths)) {
        return true;
    }
    if (g_hide_root.load(std::memory_order_relaxed) && matchesBlockedList(path, kRootBlockedPaths)) {
        return true;
    }
    if (g_hide_xposed.load(std::memory_order_relaxed) && matchesBlockedList(path, kXposedBlockedPaths)) {
        return true;
    }
    return false;
}
