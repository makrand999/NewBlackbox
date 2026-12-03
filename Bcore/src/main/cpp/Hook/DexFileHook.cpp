#include "DexFileHook.h"
#include <IO.h>
#include <BoxCore.h>
#include "UnixFileSystemHook.h"
#import "JniHook/JniHook.h"
#include <sys/stat.h>

HOOK_JNI(jobject, openDexFileNative, JNIEnv *env, jobject obj,jstring sourceName, jstring outputName, jint flags,jobject loader, jobject elements) {
    jstring redirectedSource = sourceName;
    if (sourceName != nullptr) {
        redirectedSource = IO::redirectPath(env, sourceName);
        if (redirectedSource != nullptr) {
            const char *sourceNameC = env->GetStringUTFChars(redirectedSource, nullptr);
            if (sourceNameC != nullptr) {
                ALOGD("openDexFileNative: %s", sourceNameC);
                if (strstr(sourceNameC, "/blackbox/") != nullptr) {
                    DexFileHook::setFileReadonly(sourceNameC);
                }
                env->ReleaseStringUTFChars(redirectedSource, sourceNameC);
            }
        }
    }
    jstring redirectedOutput = outputName != nullptr ? IO::redirectPath(env, outputName) : nullptr;
    return orig_openDexFileNative(env, obj, redirectedSource, redirectedOutput, flags, loader, elements);
}


void DexFileHook::init(JNIEnv *env) {
    if (BoxCore::getApiLevel() >= __ANDROID_API_U__) {
        const char *clazz = "dalvik/system/DexFile";
        JniHook::HookJniFun(env, clazz, "openDexFileNative", "(Ljava/lang/String;Ljava/lang/String;ILjava/lang/ClassLoader;[Ldalvik/system/DexPathList$Element;)Ljava/lang/Object;", (void *) new_openDexFileNative,
                            (void **) (&orig_openDexFileNative), true);
    }
}

void DexFileHook::setFileReadonly(const char* filePath) {
    struct stat fileStat;

    
    if (stat(filePath, &fileStat) != 0) {
        ALOGD("DexFileHook::setFileReadonly: %s not found", filePath);
        return;
    }

    if ((fileStat.st_mode & (S_IWUSR | S_IWGRP | S_IWOTH)) == 0) {
        return;
    }

    if (chmod(filePath, fileStat.st_mode & ~(S_IWUSR | S_IWGRP | S_IWOTH)) != 0) {
        ALOGD("DexFileHook::setFileReadonly: chmod failed for %s", filePath);
    } else {
        ALOGD("DexFileHook::setFileReadonly: chmod read-only ok for %s", filePath);
    }
}
