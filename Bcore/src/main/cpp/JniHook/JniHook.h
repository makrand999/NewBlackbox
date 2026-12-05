



#ifndef VIRTUAL_APP_JNIHOOK_H
#define VIRTUAL_APP_JNIHOOK_H

#include "ArtMethod.h"

#define HOOK_JNI(ret, func, ...) \
  ret (*orig_##func)(__VA_ARGS__); \
  ret new_##func(__VA_ARGS__)

class JniHook {
public:
    static void InitJniHook(JNIEnv *env, int api_level);
    static void HookJniFun(JNIEnv *env, const char *class_name, const char *method_name, const char *sign, void * new_fun, void ** orig_fun,
                           bool is_static);
    static void HookJniFun(JNIEnv *env, jobject java_method, void *new_fun, void **orig_fun, bool is_static);
    static bool IsCriticalNative(JNIEnv *env, const char *class_name, const char *method_name, const char *sign, bool is_static);
    static void *GetNativeMethodAddress(JNIEnv *env, const char *class_name, const char *method_name, const char *sign, bool is_static);
    static unsigned int GetArtMethodSize();
    static int GetArtMethodFlagsOffset();
    static int GetArtMethodNativeOffset();
    static int GetApiLevel();
    static void *GetExecutableArtMethod(JNIEnv *env, jobject executable);
    static bool SetExecutableArtMethod(JNIEnv *env, jobject executable, void *artMethod);
    static void *GetGenericJniTrampoline(JNIEnv *env);
};

#endif 
