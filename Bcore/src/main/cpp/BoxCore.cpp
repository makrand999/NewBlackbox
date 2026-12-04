



#include "BoxCore.h"
#include "Log.h"
#include "IO.h"
#include <fcntl.h>
#include <jni.h>
#include <JniHook/JniHook.h>
#include <Hook/VMClassLoaderHook.h>
#include <Hook/UnixFileSystemHook.h>
#include <Hook/FileSystemHook.h>
#include <Hook/BinderHook.h>
#include <Hook/DexFileHook.h>
#include <Hook/RuntimeHook.h>
#include <Hook/LinkerHook.h>
#include <Hook/PltHook.h>
#include <Hook/SeccompHook.h>
#include <Hook/StackTraceHook.h>
#include "Utils/AntiDetection.h"
#include "Utils/HexDump.h"
#include "hidden_api.h"

struct {
    JavaVM *vm;
    jclass NativeCoreClass;
    jmethodID getCallingUidId;
    jmethodID redirectPathString;
    jmethodID redirectPathFile;
    jmethodID loadEmptyDex;
    jmethodID loadEmptyDexL;
    int api_level;
} VMEnv;

static std::atomic<int> gHostUid{0};
static std::atomic<int> gVirtualUid{0};
static std::atomic<bool> gUseKernelUid{false};
static std::atomic<bool> sCoreInitialized{false};
static std::atomic<bool> sIoEnabled{false};


JNIEnv *getEnv() {
    JNIEnv *env;
    VMEnv.vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    return env;
}

JNIEnv *ensureEnvCreated() {
    JNIEnv *env = getEnv();
    if (env == NULL) {
        VMEnv.vm->AttachCurrentThread(&env, NULL);
    }
    return env;
}

void BoxCore::updateBinderUidConfig(int hostUid, int virtualUid, bool useKernelUid) {
    gHostUid.store(hostUid, std::memory_order_relaxed);
    gVirtualUid.store(virtualUid, std::memory_order_relaxed);
    gUseKernelUid.store(useKernelUid, std::memory_order_relaxed);
    IO::configureUidSpoof(hostUid, virtualUid);
}

int BoxCore::resolveCallingUid(int origCallingUid) {
    if (gUseKernelUid.load(std::memory_order_relaxed)) {
        return origCallingUid;
    }
    if (origCallingUid >= 0 && origCallingUid < 10000) {
        return origCallingUid;
    }
    int hostUid = gHostUid.load(std::memory_order_relaxed);
    int virtualUid = gVirtualUid.load(std::memory_order_relaxed);
    if (hostUid > 0 && origCallingUid == hostUid && virtualUid > 0) {
        return virtualUid;
    }
    return origCallingUid;
}

int BoxCore::getCallingUid(JNIEnv *env, int orig) {
    if (env != nullptr) {
        return resolveCallingUid(orig);
    }
    return resolveCallingUid(orig);
}

jstring BoxCore::redirectPathString(JNIEnv *env, jstring path) {
    env = ensureEnvCreated();
    return (jstring) env->CallStaticObjectMethod(VMEnv.NativeCoreClass, VMEnv.redirectPathString, path);
}

jobject BoxCore::redirectPathFile(JNIEnv *env, jobject path) {
    env = ensureEnvCreated();
    return env->CallStaticObjectMethod(VMEnv.NativeCoreClass, VMEnv.redirectPathFile, path);
}

jlongArray BoxCore::loadEmptyDex(JNIEnv *env) {
    env = ensureEnvCreated();
    return (jlongArray) env->CallStaticObjectMethod(VMEnv.NativeCoreClass, VMEnv.loadEmptyDex);
}

int BoxCore::getApiLevel() {
    return VMEnv.api_level;
}

JavaVM *BoxCore::getJavaVM() {
    return VMEnv.vm;
}

void nativeHook(JNIEnv *env) {
    BaseHook::init(env);
    UnixFileSystemHook::init(env);
    FileSystemHook::init();
    LinkerHook::init();
    SeccompHook::registerPltHooks();
    PltHook::applyAll();
    IO::refreshHiddenRanges();
    SeccompHook::init();
    StackTraceHook::init(env);
    VMClassLoaderHook::init(env);

    BinderHook::init(env);
    DexFileHook::init(env);
}

void hideXposed(JNIEnv *env, jclass clazz) {
    ALOGD("set hideXposed");
    VMClassLoaderHook::hideXposed();
    AntiDetection::setHideXposed(true);
}

void init(JNIEnv *env, jobject clazz, jint api_level) {
    ALOGD("NativeCore init.");
    VMEnv.api_level = api_level;
    if (sCoreInitialized.exchange(true)) {
        return;
    }
    jclass localCoreClass = env->FindClass(VMCORE_CLASS);
    VMEnv.NativeCoreClass = (jclass) env->NewGlobalRef(localCoreClass);
    env->DeleteLocalRef(localCoreClass);
    VMEnv.getCallingUidId = env->GetStaticMethodID(VMEnv.NativeCoreClass, "getCallingUid", "(I)I");
    VMEnv.redirectPathString = env->GetStaticMethodID(VMEnv.NativeCoreClass, "redirectPath",
                                                      "(Ljava/lang/String;)Ljava/lang/String;");
    VMEnv.redirectPathFile = env->GetStaticMethodID(VMEnv.NativeCoreClass, "redirectPath",
                                                    "(Ljava/io/File;)Ljava/io/File;");
    VMEnv.loadEmptyDex = env->GetStaticMethodID(VMEnv.NativeCoreClass, "loadEmptyDex",
                                                "()[J");

    JniHook::InitJniHook(env, api_level);
}

void addIOAccessRule(JNIEnv *env, jclass clazz, jstring target_path,
                     jstring relocate_path, jstring access_path) {
    ALOGD("set addIORule");
    if (target_path == nullptr || relocate_path == nullptr || access_path == nullptr) {
        return;
    }
    const char *target = env->GetStringUTFChars(target_path, nullptr);
    const char *relocate = env->GetStringUTFChars(relocate_path, nullptr);
    const char *access = env->GetStringUTFChars(access_path, nullptr);
    if (target != nullptr && relocate != nullptr && access != nullptr) {
        IO::addRule(target, relocate, access);
    }
    if (target != nullptr) {
        env->ReleaseStringUTFChars(target_path, target);
    }
    if (relocate != nullptr) {
        env->ReleaseStringUTFChars(relocate_path, relocate);
    }
    if (access != nullptr) {
        env->ReleaseStringUTFChars(access_path, access);
    }
}

void addBlackIORule(JNIEnv *env, jclass clazz, jstring path) {
    if (path == nullptr) {
        return;
    }
    const char *raw = env->GetStringUTFChars(path, nullptr);
    if (raw != nullptr) {
        IO::addBlackRule(raw);
        env->ReleaseStringUTFChars(path, raw);
    }
}

void configureProcSpoof(
        JNIEnv *env,
        jclass clazz,
        jstring host_pkg,
        jstring guest_pkg,
        jstring proc_dir,
        jstring real_data_dir,
        jstring virtual_data_dir) {
    const char *hostPkg = host_pkg ? env->GetStringUTFChars(host_pkg, nullptr) : nullptr;
    const char *guestPkg = guest_pkg ? env->GetStringUTFChars(guest_pkg, nullptr) : nullptr;
    const char *procDir = proc_dir ? env->GetStringUTFChars(proc_dir, nullptr) : nullptr;
    const char *realData = real_data_dir ? env->GetStringUTFChars(real_data_dir, nullptr) : nullptr;
    const char *virtData = virtual_data_dir ? env->GetStringUTFChars(virtual_data_dir, nullptr) : nullptr;

    IO::configureProcSpoof(hostPkg, guestPkg, procDir, realData, virtData);

    if (hostPkg) env->ReleaseStringUTFChars(host_pkg, hostPkg);
    if (guestPkg) env->ReleaseStringUTFChars(guest_pkg, guestPkg);
    if (procDir) env->ReleaseStringUTFChars(proc_dir, procDir);
    if (realData) env->ReleaseStringUTFChars(real_data_dir, realData);
    if (virtData) env->ReleaseStringUTFChars(virtual_data_dir, virtData);
}

void configureStealthConfig(
        JNIEnv *env,
        jclass clazz,
        jstring virtual_root,
        jstring external_root,
        jboolean hide_root) {
    const char *virtRoot = virtual_root ? env->GetStringUTFChars(virtual_root, nullptr) : nullptr;
    const char *extRoot = external_root ? env->GetStringUTFChars(external_root, nullptr) : nullptr;
    IO::configureStealthPaths(virtRoot, extRoot);
    AntiDetection::setHideRoot(hide_root == JNI_TRUE);
    if (virtRoot) env->ReleaseStringUTFChars(virtual_root, virtRoot);
    if (extRoot) env->ReleaseStringUTFChars(external_root, extRoot);
}

jstring redirectProcPath(JNIEnv *env, jclass clazz, jstring path) {
    if (path == nullptr) {
        return nullptr;
    }
    const char *raw = env->GetStringUTFChars(path, nullptr);
    if (raw == nullptr) {
        return nullptr;
    }
    std::string spoofFile;
    bool matched = IO::isProcSpoofEntry(raw, spoofFile);
    env->ReleaseStringUTFChars(path, raw);
    if (!matched || spoofFile.empty()) {
        return nullptr;
    }
    return env->NewStringUTF(spoofFile.c_str());
}

jstring filterReadlinkTarget(JNIEnv *env, jclass clazz, jstring link_path, jstring target_path) {
    if (target_path == nullptr) {
        return nullptr;
    }
    const char *targetRaw = env->GetStringUTFChars(target_path, nullptr);
    if (targetRaw == nullptr) {
        return nullptr;
    }
    std::string scratch;
    const char *mapped = IO::reverseMapPath(targetRaw, scratch);
    if (mapped != targetRaw) {
        jstring out = env->NewStringUTF(mapped);
        env->ReleaseStringUTFChars(target_path, targetRaw);
        return out;
    }
    bool hideIfUnmapped = false;
    if (link_path != nullptr) {
        const char *linkRaw = env->GetStringUTFChars(link_path, nullptr);
        if (linkRaw != nullptr) {
            bool isDir = false;
            hideIfUnmapped = IO::isProcFdPath(linkRaw) || IO::isProcMapFilesPath(linkRaw, isDir);
            env->ReleaseStringUTFChars(link_path, linkRaw);
        }
    }
    if (hideIfUnmapped) {
        std::string linkerClean;
        if (IO::rewriteLinkerPath(targetRaw, linkerClean)) {
            jstring out = env->NewStringUTF(linkerClean.c_str());
            env->ReleaseStringUTFChars(target_path, targetRaw);
            return out;
        }
        if (IO::shouldHideLinkerPath(targetRaw)) {
            env->ReleaseStringUTFChars(target_path, targetRaw);
            return nullptr;
        }
    }
    env->ReleaseStringUTFChars(target_path, targetRaw);
    return target_path;
}

jboolean isPathBlockedForGuest(JNIEnv *env, jclass clazz, jstring path) {
    if (path == nullptr) {
        return JNI_FALSE;
    }
    const char *raw = env->GetStringUTFChars(path, nullptr);
    if (raw == nullptr) {
        return JNI_FALSE;
    }
    bool isMapFilesDir = false;
    int blockedErrno = 0;
    bool blocked = AntiDetection::isBlockedPath(raw)
            || IO::isDirectHostProbe(raw)
            || IO::isProcMapFilesPath(raw, isMapFilesDir)
            || IO::isProcBlockedEntry(raw, AT_FDCWD, blockedErrno);
    env->ReleaseStringUTFChars(path, raw);
    return blocked ? JNI_TRUE : JNI_FALSE;
}

void enableIO(JNIEnv *env, jclass clazz) {
    ALOGD("set enableIO");
    if (sIoEnabled.exchange(true)) {
        return;
    }
    IO::init(env);
    nativeHook(env);
}

void nativeUpdateBinderUidConfig(JNIEnv *env, jclass clazz, jint host_uid, jint virtual_uid, jboolean use_kernel_uid) {
    BoxCore::updateBinderUidConfig(host_uid, virtual_uid, use_kernel_uid == JNI_TRUE);
}

jint nativeGetKernelCallingUid(JNIEnv *env, jclass clazz) {
    return BinderHook::callOrigGetCallingUid(env);
}

void nativeRefreshPltHooks(JNIEnv *env, jclass clazz) {
    if (!sIoEnabled.load()) {
        return;
    }
    PltHook::applyAll();
    IO::refreshHiddenRanges();
}

bool disableHiddenApi(JNIEnv *env, jclass clazz) {
    ALOGD("set disableHiddenApi");
    if(!disable_hidden_api(env)){
        ALOGD("set disableHiddenApi Fail!!!");
        return false;
    }
    return true;
}

bool disableResourceLoading(JNIEnv *env, jclass clazz) {
    ALOGD("set disableResourceLoading");
    if(!disable_resource_loading()){
        ALOGD("set disableResourceLoading Fail!!!");
        return false;
    }
    return true;
}

static JNINativeMethod gMethods[] = {
        {"disableHiddenApi",           "()Z",                                     (void *) disableHiddenApi},
        {"disableResourceLoading",     "()Z",                                     (void *) disableResourceLoading},
        {"hideXposed",                 "()V",                                     (void *) hideXposed},
        {"addIOAccessRule",            "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V", (void *) addIOAccessRule},
        {"addBlackIORule",             "(Ljava/lang/String;)V",                   (void *) addBlackIORule},
        {"configureProcSpoof",         "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V", (void *) configureProcSpoof},
        {"configureStealthConfig",     "(Ljava/lang/String;Ljava/lang/String;Z)V", (void *) configureStealthConfig},
        {"redirectProcPath",           "(Ljava/lang/String;)Ljava/lang/String;",  (void *) redirectProcPath},
        {"filterReadlinkTarget",       "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;", (void *) filterReadlinkTarget},
        {"isPathBlockedForGuest",      "(Ljava/lang/String;)Z",                   (void *) isPathBlockedForGuest},
        {"enableIO",                   "()V",                                     (void *) enableIO},
        {"init",                       "(I)V",                                    (void *) init},
        {"updateBinderUidConfig",      "(IIZ)V",                                  (void *) nativeUpdateBinderUidConfig},
        {"nativeGetKernelCallingUid",  "()I",                                     (void *) nativeGetKernelCallingUid},
        {"refreshPltHooks",            "()V",                                     (void *) nativeRefreshPltHooks},
};

int registerNativeMethods(JNIEnv *env, const char *className,
                          JNINativeMethod *gMethods, int numMethods) {
    jclass clazz;
    clazz = env->FindClass(className);
    if (clazz == nullptr) {
        return JNI_FALSE;
    }
    if (env->RegisterNatives(clazz, gMethods, numMethods) < 0) {
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

int registerNatives(JNIEnv *env) {
    if (!registerNativeMethods(env, VMCORE_CLASS, gMethods,
                               sizeof(gMethods) / sizeof(gMethods[0])))
        return JNI_FALSE;
    return JNI_TRUE;
}

void registerMethod(JNIEnv *jenv) {
    registerNatives(jenv);
}

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    JNIEnv *env;
    VMEnv.vm = vm;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) {
        return JNI_EVERSION;
    }
    registerMethod(env);
    return JNI_VERSION_1_6;
}
