#ifndef BLACKBOX_ART_JAVA_HOOK_H
#define BLACKBOX_ART_JAVA_HOOK_H

#include <jni.h>
#include <cstdint>

namespace ArtJavaHook {

int hookMethod(JNIEnv *env,
               jobject targetMember,
               jclass declaringClass,
               jobject stubMethod,
               jboolean isStatic,
               jboolean isConstructor,
               jstring methodName,
               jstring jniSig,
               jstring shortyJstr,
               jobjectArray outBackup);

bool unhookSlot(JNIEnv *env, int slot);

void clearAll(JNIEnv *env);

} // namespace ArtJavaHook

#endif // BLACKBOX_ART_JAVA_HOOK_H
