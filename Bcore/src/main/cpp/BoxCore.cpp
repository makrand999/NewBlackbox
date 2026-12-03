



#include "BoxCore.h"
#include "Log.h"
#include "IO.h"
#include <jni.h>
#include <JniHook/JniHook.h>
#include <Hook/VMClassLoaderHook.h>
#include <Hook/UnixFileSystemHook.h>
#include <Hook/FileSystemHook.h>
#include <Hook/BinderHook.h>
#include <Hook/DexFileHook.h>
#include <Hook/RuntimeHook.h>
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
    VMClassLoaderHook::init(env);

    BinderHook::init(env);
    DexFileHook::init(env);
}

void hideXposed(JNIEnv *env, jclass clazz) {
    ALOGD("set hideXposed");
    VMClassLoaderHook::hideXposed();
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

void addIORule(JNIEnv *env, jclass clazz, jstring target_path,
               jstring relocate_path) {
    ALOGD("set addIORule");
    if (target_path == nullptr || relocate_path == nullptr) {
        return;
    }
    const char *target = env->GetStringUTFChars(target_path, nullptr);
    const char *relocate = env->GetStringUTFChars(relocate_path, nullptr);
    if (target != nullptr && relocate != nullptr) {
        IO::addRule(target, relocate);
    }
    if (target != nullptr) {
        env->ReleaseStringUTFChars(target_path, target);
    }
    if (relocate != nullptr) {
        env->ReleaseStringUTFChars(relocate_path, relocate);
    }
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
        {"addIORule",                  "(Ljava/lang/String;Ljava/lang/String;)V", (void *) addIORule},
        {"enableIO",                   "()V",                                     (void *) enableIO},
        {"init",                       "(I)V",                                    (void *) init},
        {"updateBinderUidConfig",      "(IIZ)V",                                  (void *) nativeUpdateBinderUidConfig},
        {"nativeGetKernelCallingUid",  "()I",                                     (void *) nativeGetKernelCallingUid},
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