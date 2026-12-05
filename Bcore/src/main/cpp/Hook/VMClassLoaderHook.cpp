#include <cstring>
#include "VMClassLoaderHook.h"
#include "StackTraceHook.h"
#include "JniHook/JniHook.h"

namespace {

bool hideXposedClass = false;

bool startsWith(const char *str, const char *prefix) {
    if (!str || !prefix) {
        return false;
    }
    return strncmp(str, prefix, strlen(prefix)) == 0;
}

bool isXposedClassName(const char *name) {
    return strstr(name, "de/robv/android/xposed/") != nullptr
            || strstr(name, "me/weishu/epic") != nullptr
            || strstr(name, "me/weishu/exposed") != nullptr
            || strstr(name, "de.robv.android") != nullptr
            || strstr(name, "me.weishu.epic") != nullptr
            || strstr(name, "me.weishu.exposed") != nullptr;
}

bool isBlackBoxClassName(const char *name) {
    if (startsWith(name, "top/niunaijun/blackbox/test/")
            || startsWith(name, "top.niunaijun.blackbox.test.")) {
        return false;
    }
    return startsWith(name, "top/niunaijun/blackbox/")
            || startsWith(name, "top.niunaijun.blackbox.")
            || startsWith(name, "top/niunaijun/blackreflection/")
            || startsWith(name, "top.niunaijun.blackreflection.")
            || startsWith(name, "top/niunaijun/jnihook/")
            || startsWith(name, "top.niunaijun.jnihook.")
            || startsWith(name, "black/android/")
            || startsWith(name, "black.android.")
            || startsWith(name, "black/libcore/")
            || startsWith(name, "black.libcore.")
            || startsWith(name, "black/dalvik/")
            || startsWith(name, "black.dalvik.")
            || startsWith(name, "black/com/")
            || startsWith(name, "black.com.")
            || startsWith(name, "black/java/")
            || startsWith(name, "black.java.");
}

bool isProxyComponentClassName(const char *name) {
    return startsWith(name, "top/niunaijun/blackbox/proxy/")
            || startsWith(name, "top.niunaijun.blackbox.proxy.");
}

bool shouldHideClassForCaller(JNIEnv *env, jstring name) {
    if (name == nullptr) {
        return false;
    }
    const char *nameC = env->GetStringUTFChars(name, nullptr);
    if (nameC == nullptr) {
        return false;
    }
    bool hide = false;
    if (hideXposedClass && isXposedClassName(nameC)) {
        hide = true;
    } else if (isBlackBoxClassName(nameC)) {
        if (isProxyComponentClassName(nameC)) {
            hide = !StackTraceHook::isCallerBlackBoxOrFrameworkComponent(env);
        } else {
            hide = !StackTraceHook::isCallerBlackBox(env);
        }
    }
    env->ReleaseStringUTFChars(name, nameC);
    return hide;
}

void throwClassNotFound(JNIEnv *env, jstring name) {
    jclass exCls = env->FindClass("java/lang/ClassNotFoundException");
    if (exCls == nullptr) {
        env->ExceptionClear();
        return;
    }
    const char *msg = name != nullptr ? env->GetStringUTFChars(name, nullptr) : nullptr;
    env->ThrowNew(exCls, msg != nullptr ? msg : "Class not found");
    if (msg != nullptr) {
        env->ReleaseStringUTFChars(name, msg);
    }
    env->DeleteLocalRef(exCls);
}

} // namespace

HOOK_JNI(jobject, findLoadedClass, JNIEnv *env, jobject obj, jobject class_loader, jstring name) {
    if (shouldHideClassForCaller(env, name)) {
        return nullptr;
    }
    return orig_findLoadedClass(env, obj, class_loader, name);
}

HOOK_JNI(jobject, classForName, JNIEnv *env, jclass clazz, jstring name, jboolean initialize, jobject loader) {
    if (shouldHideClassForCaller(env, name)) {
        throwClassNotFound(env, name);
        return nullptr;
    }
    return orig_classForName(env, clazz, name, initialize, loader);
}

HOOK_JNI(jobject, defineClassNative, JNIEnv *env, jclass clazz, jstring name, jobject loader, jobject cookie, jobject dexFile) {
    if (shouldHideClassForCaller(env, name)) {
        return nullptr;
    }
    return orig_defineClassNative(env, clazz, name, loader, cookie, dexFile);
}

void VMClassLoaderHook::init(JNIEnv *env) {
    JniHook::HookJniFun(
            env,
            "java/lang/VMClassLoader",
            "findLoadedClass",
            "(Ljava/lang/ClassLoader;Ljava/lang/String;)Ljava/lang/Class;",
            reinterpret_cast<void *>(new_findLoadedClass),
            reinterpret_cast<void **>(&orig_findLoadedClass),
            true);

    JniHook::HookJniFun(
            env,
            "java/lang/Class",
            "classForName",
            "(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;",
            reinterpret_cast<void *>(new_classForName),
            reinterpret_cast<void **>(&orig_classForName),
            true);

    JniHook::HookJniFun(
            env,
            "dalvik/system/DexFile",
            "defineClassNative",
            "(Ljava/lang/String;Ljava/lang/ClassLoader;Ljava/lang/Object;Ldalvik/system/DexFile;)Ljava/lang/Class;",
            reinterpret_cast<void *>(new_defineClassNative),
            reinterpret_cast<void **>(&orig_defineClassNative),
            true);
}

void VMClassLoaderHook::hideXposed() {
    hideXposedClass = true;
}
