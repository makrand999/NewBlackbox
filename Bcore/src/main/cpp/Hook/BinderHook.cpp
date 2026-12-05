



#include "BinderHook.h"
#include <BoxCore.h>
#include "JniHook/JniHook.h"
#include "Utils/SfiAudit.h"

#include <atomic>

static jint (*orig_getCallingUid_jni)(JNIEnv *env, jclass clazz) = nullptr;
static jint (*orig_getCallingUid_critical)() = nullptr;
static bool sIsCriticalNative = false;

static void auditBinderUidRewrite(int origUid, int resolvedUid) {
    if (resolvedUid == origUid || !SfiAudit::isEnabled()) {
        return;
    }
    static std::atomic<uint32_t> sLogCount{0};
    uint32_t n = sLogCount.fetch_add(1, std::memory_order_relaxed) + 1;
    // Log first 16 rewrites and powers of two thereafter so high-frequency Binder IPC cannot flood the ring buffer.
    if (n <= 16 || (n & (n - 1)) == 0) {
        SfiAudit::recordEvent(
                SfiLayer::kBinder,
                SfiCategory::kBinderUid,
                SfiAction::kSpoofed,
                SfiSeverity::kInfo,
                0,
                -1,
                static_cast<uintptr_t>(origUid),
                static_cast<size_t>(resolvedUid),
                "Binder.getCallingUid",
                "uid_spoofed");
    }
}

static jint new_getCallingUid_jni(JNIEnv *env, jclass clazz) {
    int orig = orig_getCallingUid_jni(env, clazz);
    int resolved = BoxCore::resolveCallingUid(orig);
    auditBinderUidRewrite(orig, resolved);
    return resolved;
}

static jint new_getCallingUid_critical() {
    int orig = orig_getCallingUid_critical();
    int resolved = BoxCore::resolveCallingUid(orig);
    auditBinderUidRewrite(orig, resolved);
    return resolved;
}

void BinderHook::init(JNIEnv *env) {
    const char *clazz = "android/os/Binder";
    sIsCriticalNative = BoxCore::getApiLevel() >= __ANDROID_API_Q__ ||
                        JniHook::IsCriticalNative(env, clazz, "getCallingUid", "()I", true);
    if (sIsCriticalNative) {
        JniHook::HookJniFun(env, clazz, "getCallingUid", "()I", (void *) new_getCallingUid_critical,
                            (void **) (&orig_getCallingUid_critical), true);
    } else {
        JniHook::HookJniFun(env, clazz, "getCallingUid", "()I", (void *) new_getCallingUid_jni,
                            (void **) (&orig_getCallingUid_jni), true);
    }
}

int BinderHook::callOrigGetCallingUid(JNIEnv *env) {
    if (sIsCriticalNative && orig_getCallingUid_critical != nullptr) {
        return orig_getCallingUid_critical();
    }
    if (!sIsCriticalNative && orig_getCallingUid_jni != nullptr) {
        jclass binderClass = env->FindClass("android/os/Binder");
        if (!binderClass) {
            env->ExceptionClear();
            return -1;
        }
        jint res = orig_getCallingUid_jni(env, binderClass);
        env->DeleteLocalRef(binderClass);
        return res;
    }
    jclass binderClass = env->FindClass("android/os/Binder");
    if (!binderClass) {
        env->ExceptionClear();
        return -1;
    }
    jmethodID mid = env->GetStaticMethodID(binderClass, "getCallingUid", "()I");
    jint res = mid ? env->CallStaticIntMethod(binderClass, mid) : -1;
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        res = -1;
    }
    env->DeleteLocalRef(binderClass);
    return res;
}