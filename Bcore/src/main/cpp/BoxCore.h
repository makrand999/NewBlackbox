



#ifndef VIRTUALM_VMCORE_H
#define VIRTUALM_VMCORE_H

#include <jni.h>
#include <atomic>

#define VMCORE_CLASS "top/niunaijun/blackbox/core/NativeCore"

class BoxCore {
public:
    static JavaVM *getJavaVM();
    static int getApiLevel();
    static int getCallingUid(JNIEnv *env, int orig);
    static int resolveCallingUid(int origCallingUid);
    static void updateBinderUidConfig(int hostUid, int virtualUid, bool useKernelUid);
    static jstring redirectPathString(JNIEnv *env, jstring path);
    static jobject redirectPathFile(JNIEnv *env, jobject path);
    static jlongArray loadEmptyDex(JNIEnv *env);
};


#endif 
