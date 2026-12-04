#ifndef BLACKBOX_STACKTRACEHOOK_H
#define BLACKBOX_STACKTRACEHOOK_H

#include "BaseHook.h"
#include <jni.h>

class StackTraceHook : public BaseHook {
public:
    static void init(JNIEnv *env);
    static bool isCallerBlackBox(JNIEnv *env);
};

#endif
