



#include <jni.h>
#include "JniHook.h"
#include "Log.h"
#include "ArtMethod.h"

static struct {
    int api_level;
    unsigned int art_field_size;
    int art_field_flags_offset;

    unsigned int art_method_size;
    int art_method_flags_offset;
    int art_method_native_offset;

    int class_flags_offset;

    jclass method_utils_class;
    jmethodID get_method_desc_id;
    jmethodID get_method_declaring_class_id;
    jmethodID get_method_name_id;

} HookEnv;

static const char *GetMethodDesc(JNIEnv *env, jobject javaMethod) {
    auto desc = reinterpret_cast<jstring>(env->CallStaticObjectMethod(HookEnv.method_utils_class,
                                                                      HookEnv.get_method_desc_id,
                                                                      javaMethod));
    return env->GetStringUTFChars(desc, JNI_FALSE);
}

static const char *GetMethodDeclaringClass(JNIEnv *env, jobject javaMethod) {
    auto desc = reinterpret_cast<jstring>(env->CallStaticObjectMethod(HookEnv.method_utils_class,
                                                                      HookEnv.get_method_declaring_class_id,
                                                                      javaMethod));
    return env->GetStringUTFChars(desc, JNI_FALSE);
}

static const char *GetMethodName(JNIEnv *env, jobject javaMethod) {
    auto desc = reinterpret_cast<jstring>(env->CallStaticObjectMethod(HookEnv.method_utils_class,
                                                                      HookEnv.get_method_name_id,
                                                                      javaMethod));
    return env->GetStringUTFChars(desc, JNI_FALSE);
}

inline static uint32_t GetAccessFlags(const char *art_method) {
    return *reinterpret_cast<const uint32_t *>(art_method + HookEnv.art_method_flags_offset);
}

inline static bool SetAccessFlags(char *art_method, uint32_t flags) {
    *reinterpret_cast<uint32_t *>(art_method + HookEnv.art_method_flags_offset) = flags;
    return true;
}

inline static bool AddAccessFlag(char *art_method, uint32_t flag) {
    uint32_t old_flag = GetAccessFlags(art_method);
    uint32_t new_flag = old_flag | flag;
    return new_flag != old_flag && SetAccessFlags(art_method, new_flag);
}

inline static bool ClearAccessFlag(char *art_method, uint32_t flag) {
    uint32_t old_flag = GetAccessFlags(art_method);
    uint32_t new_flag = old_flag & ~flag;
    return new_flag != old_flag && SetAccessFlags(art_method, new_flag);
}

inline static bool HasAccessFlag(char *art_method, uint32_t flag) {
    uint32_t flags = GetAccessFlags(art_method);
    ALOGD("AccessFlag:flags = 0x%x,flag = 0x%x",flags,flag);
    return (flags & flag) == flag;
}


inline static bool IsNativeMethod(char *art_method) {
    try {
        return HasAccessFlag(art_method, kAccNative);
    } catch (...) {
        ALOGD("NativeCore: Error checking native method flag, assuming not native");
        return false;
    }
}

inline static bool ClearFastNativeFlag(char *art_method) {
    
    return HookEnv.api_level < __ANDROID_API_P__ && ClearAccessFlag(art_method, kAccFastNative);
}

inline static uint32_t GetFieldAccessFlags(const char *art_field) {
    return *reinterpret_cast<const uint32_t *>(art_field + HookEnv.art_field_flags_offset);
}

inline static bool SetFieldAccessFlags(char *art_field, uint32_t flags) {
    *reinterpret_cast<uint32_t *>(art_field + HookEnv.art_field_flags_offset) = flags;
    return true;
}

inline static bool AddFieldAccessFlag(char *art_field, uint32_t flag) {
    uint32_t old_flag = GetFieldAccessFlags(art_field);
    uint32_t new_flag = old_flag | flag;
    return new_flag != old_flag && SetFieldAccessFlags(art_field, new_flag);
}

inline static bool ClearFieldAccessFlag(char *art_field, uint32_t flag) {
    uint32_t old_flag = GetFieldAccessFlags(art_field);
    uint32_t new_flag = old_flag & ~flag;
    return new_flag != old_flag && SetFieldAccessFlags(art_field, new_flag);
}

static void *GetArtMethod(JNIEnv *env, jclass clazz, jmethodID methodId, bool is_static) {
    if (HookEnv.api_level >= __ANDROID_API_Q__) {
        jclass executable = env->FindClass("java/lang/reflect/Executable");
        jfieldID artId = env->GetFieldID(executable, "artMethod", "J");
        jobject method = env->ToReflectedMethod(clazz, methodId, is_static ? JNI_TRUE : JNI_FALSE);
        jlong artPtr = env->GetLongField(method, artId);
        env->DeleteLocalRef(method);
        env->DeleteLocalRef(executable);
        return reinterpret_cast<void *>(artPtr);
    } else {
        return methodId;
    }
}

static void *GetFieldMethod(JNIEnv *env, jobject field) {
    if (HookEnv.api_level >= __ANDROID_API_Q__) {
        jclass fieldClass = env->FindClass("java/lang/reflect/Field");
        jmethodID getArtField = env->GetMethodID(fieldClass, "getArtField", "()J");
        jlong artFieldPtr = env->CallLongMethod(field, getArtField);
        env->DeleteLocalRef(fieldClass);
        return reinterpret_cast<void *>(artFieldPtr);
    } else {
        return env->FromReflectedField(field);
    }
}

bool JniHook::IsCriticalNative(JNIEnv *env, const char *class_name, const char *method_name, const char *sign, bool is_static) {
    if (HookEnv.art_method_native_offset == 0 || HookEnv.art_method_flags_offset == 0) {
        return false;
    }
    jclass clazz = env->FindClass(class_name);
    if (!clazz) {
        env->ExceptionClear();
        return false;
    }
    jmethodID method = is_static ? env->GetStaticMethodID(clazz, method_name, sign)
                                 : env->GetMethodID(clazz, method_name, sign);
    if (!method) {
        env->ExceptionClear();
        env->DeleteLocalRef(clazz);
        return false;
    }
    auto artMethod = reinterpret_cast<char *>(GetArtMethod(env, clazz, method, is_static));
    env->DeleteLocalRef(clazz);
    if (!artMethod) {
        return false;
    }
    uint32_t flags = GetAccessFlags(artMethod);
    return (flags & kAccCriticalNative) != 0;
}

bool CheckFlags(void *artMethod) {
    char *method = static_cast<char *>(artMethod);
    
    
    try {
        if (!HasAccessFlag(method, kAccNative)) {
            ALOGD("Method is not native, skipping hook");
            return false;
        }
        ClearFastNativeFlag(method);
        return true;
    } catch (...) {
        ALOGD("Error checking method flags, assuming not native");
        return false;
    }
}

void JniHook::HookJniFun(JNIEnv *env, jobject java_method, void *new_fun,
                         void **orig_fun, bool is_static) {
    const char *class_name = GetMethodDeclaringClass(env, java_method);
    const char *method_name = GetMethodName(env, java_method);
    const char *sign = GetMethodDesc(env, java_method);
    HookJniFun(env, class_name, method_name, sign, new_fun, orig_fun, is_static);
}

void
JniHook::HookJniFun(JNIEnv *env, const char *class_name, const char *method_name, const char *sign,
                    void *new_fun, void **orig_fun, bool is_static) {
    if (HookEnv.art_method_native_offset == 0 || HookEnv.art_method_flags_offset == 0) {
        return;
    }
    jclass clazz = env->FindClass(class_name);
    if (!clazz) {
        ALOGD("findClass fail: %s %s", class_name, method_name);
        env->ExceptionClear();
        return;
    }
    jmethodID method = nullptr;
    if (is_static) {
        method = env->GetStaticMethodID(clazz, method_name, sign);
    } else {
        method = env->GetMethodID(clazz, method_name, sign);
    }
    if (!method) {
        env->ExceptionClear();
        env->DeleteLocalRef(clazz);
        ALOGD("get method id fail: %s %s", class_name, method_name);
        return;
    }
    JNINativeMethod gMethods[] = {
            {method_name, sign, (void *) new_fun},
    };

    auto artMethod = reinterpret_cast<uintptr_t *>(GetArtMethod(env, clazz, method, is_static));
    if (!CheckFlags(artMethod)) {
        env->DeleteLocalRef(clazz);
        ALOGD("Skipping hook for non-native method: %s.%s", class_name, method_name);
        return;
    }
    *orig_fun = reinterpret_cast<void *>(artMethod[HookEnv.art_method_native_offset]);
    if (env->RegisterNatives(clazz, gMethods, 1) < 0) {
        env->ExceptionClear();
        env->DeleteLocalRef(clazz);
        ALOGE("jni hook error. class: %s, method: %s", class_name, method_name);
        return;
    }
    
    if (HookEnv.api_level == __ANDROID_API_O__ || HookEnv.api_level == __ANDROID_API_O_MR1__) {
        AddAccessFlag((char *) artMethod, kAccFastNative);
    }
    env->DeleteLocalRef(clazz);
    ALOGD("register class: %s, method: %s success!", class_name, method_name);
}

__attribute__((section (".mytext")))  JNICALL void native_offset
        (JNIEnv *env, jclass obj) {
}

__attribute__((section (".mytext")))  JNICALL void native_offset2
        (JNIEnv *env, jclass obj) {
}

__attribute__((section (".mytext")))  JNICALL void set_method_accessible
        (JNIEnv *env, jclass obj, jclass clazz, jobject method) {
    if (HookEnv.art_method_flags_offset == 0 || method == nullptr) {
        return;
    }
    char *art_method = nullptr;
    if (HookEnv.api_level >= __ANDROID_API_Q__) {
        jclass executable = env->FindClass("java/lang/reflect/Executable");
        jfieldID artId = env->GetFieldID(executable, "artMethod", "J");
        art_method = reinterpret_cast<char *>(env->GetLongField(method, artId));
        env->DeleteLocalRef(executable);
    } else {
        art_method = reinterpret_cast<char *>(env->FromReflectedMethod(method));
    }
    if (!art_method) {
        return;
    }
    AddAccessFlag(art_method, kAccPublic);
    if (HookEnv.api_level >= __ANDROID_API_Q__) {
        AddAccessFlag(art_method, kAccPublicApi);
    }
}

__attribute__((section (".mytext")))  JNICALL void set_field_accessible
        (JNIEnv *env, jclass obj, jclass clazz, jobject field) {
    if (HookEnv.art_field_flags_offset == 0) {
        return;
    }
    char *artField = static_cast<char *>(GetFieldMethod(env, field));
    AddFieldAccessFlag(artField, kAccPublic);
    if (HookEnv.api_level >= __ANDROID_API_Q__) {
        AddFieldAccessFlag(artField, kAccPublicApi);
    }
    ClearFieldAccessFlag(artField, kAccFinal);
}

void registerNative(JNIEnv *env) {
    jclass clazz = env->FindClass("top/niunaijun/jnihook/jni/JniHook");
    JNINativeMethod gMethods[] = {
            {"nativeOffset",  "()V",                                            (void *) native_offset},
            {"nativeOffset2", "()V",                                            (void *) native_offset2},
            {"setAccessible", "(Ljava/lang/Class;Ljava/lang/reflect/Method;)V", (void *) set_method_accessible},
            {"setAccessible", "(Ljava/lang/Class;Ljava/lang/reflect/Field;)V",  (void *) set_field_accessible},
    };
    if (env->RegisterNatives(clazz, gMethods, sizeof(gMethods) / sizeof(gMethods[0])) < 0) {
        ALOGE("jni register error.");
    }
}

void JniHook::InitJniHook(JNIEnv *env, int api_level) {
    static bool sJniInited = false;
    if (sJniInited) {
        return;
    }
    sJniInited = true;

    registerNative(env);
    HookEnv.api_level = api_level;

    jclass clazz = env->FindClass("top/niunaijun/jnihook/jni/JniHook");
    if (!clazz) {
        env->ExceptionClear();
        ALOGE("init jni hook error. JniHook class not found!");
        return;
    }
    jmethodID nativeOffsetId = env->GetStaticMethodID(clazz, "nativeOffset", "()V");
    jmethodID nativeOffset2Id = env->GetStaticMethodID(clazz, "nativeOffset2", "()V");

    jfieldID nativeOffsetFieldId = env->GetStaticFieldID(clazz, "NATIVE_OFFSET", "I");
    jfieldID nativeOffsetField2Id = env->GetStaticFieldID(clazz, "NATIVE_OFFSET_2", "I");

    jobject reflectedField1 = env->ToReflectedField(clazz, nativeOffsetFieldId, JNI_TRUE);
    jobject reflectedField2 = env->ToReflectedField(clazz, nativeOffsetField2Id, JNI_TRUE);
    void *nativeOffsetField = GetFieldMethod(env, reflectedField1);
    void *nativeOffsetField2 = GetFieldMethod(env, reflectedField2);
    env->DeleteLocalRef(reflectedField1);
    env->DeleteLocalRef(reflectedField2);
    HookEnv.art_field_size = static_cast<unsigned int>(
            reinterpret_cast<uintptr_t>(nativeOffsetField2) - reinterpret_cast<uintptr_t>(nativeOffsetField));

    void *nativeOffset = GetArtMethod(env, clazz, nativeOffsetId, true);
    void *nativeOffset2 = GetArtMethod(env, clazz, nativeOffset2Id, true);
    env->DeleteLocalRef(clazz);
    HookEnv.art_method_size = static_cast<unsigned int>(
            reinterpret_cast<uintptr_t>(nativeOffset2) - reinterpret_cast<uintptr_t>(nativeOffset));

    size_t ptr_count = HookEnv.art_method_size / sizeof(uintptr_t);
    auto artMethod = reinterpret_cast<uintptr_t *>(nativeOffset);
    size_t ptr_idx = 0;
    for (ptr_idx = 0; ptr_idx < ptr_count; ++ptr_idx) {
        if (reinterpret_cast<void *>(artMethod[ptr_idx]) == native_offset) {
            HookEnv.art_method_native_offset = static_cast<int>(ptr_idx);
            break;
        }
    }
    if (ptr_idx >= ptr_count) {
        HookEnv.art_method_native_offset = 0;
        ALOGE("init jni hook error. art_method_native_offset not found!");
        return;
    }

    uint32_t expected1 = kAccPublic | kAccStatic | kAccFinal | kAccNative;
    uint32_t expected2 = kAccPublic | kAccStatic | kAccNative;
    uint32_t methodMask = expected1;
    char *start = reinterpret_cast<char *>(nativeOffset);
    char *start2 = reinterpret_cast<char *>(nativeOffset2);
    size_t method_u32_count = HookEnv.art_method_size / sizeof(uint32_t);
    size_t method_idx = 1;
    for (method_idx = 1; method_idx < method_u32_count; ++method_idx) {
        uint32_t off = static_cast<uint32_t>(method_idx * sizeof(uint32_t));
        uint32_t v1 = *reinterpret_cast<uint32_t *>(start + off);
        uint32_t v2 = *reinterpret_cast<uint32_t *>(start2 + off);
        if ((v1 & methodMask) == expected1 && (v2 & methodMask) == expected2) {
            HookEnv.art_method_flags_offset = static_cast<int>(off);
            break;
        }
    }
    if (method_idx >= method_u32_count) {
        ALOGE("init jni hook error. art_method_flags_offset not found!");
        HookEnv.art_method_native_offset = 0;
        HookEnv.art_method_flags_offset = 0;
        return;
    }

    uint32_t fieldMask = kAccPublic | kAccStatic | kAccFinal;
    char *fieldStart = reinterpret_cast<char *>(nativeOffsetField);
    char *fieldStart2 = reinterpret_cast<char *>(nativeOffsetField2);
    size_t field_u32_count = HookEnv.art_field_size / sizeof(uint32_t);
    size_t field_idx = 1;
    for (field_idx = 1; field_idx < field_u32_count; ++field_idx) {
        uint32_t off = static_cast<uint32_t>(field_idx * sizeof(uint32_t));
        uint32_t v1 = *reinterpret_cast<uint32_t *>(fieldStart + off);
        uint32_t v2 = *reinterpret_cast<uint32_t *>(fieldStart2 + off);
        if (v1 == v2 && (v1 & fieldMask) == fieldMask) {
            HookEnv.art_field_flags_offset = static_cast<int>(off);
            break;
        }
    }
    if (field_idx >= field_u32_count) {
        ALOGE("init jni hook error. art_field_flags_offset not found!");
        HookEnv.art_method_native_offset = 0;
        HookEnv.art_method_flags_offset = 0;
        HookEnv.art_field_flags_offset = 0;
        return;
    }

    jclass methodUtilsLocal = env->FindClass("top/niunaijun/jnihook/MethodUtils");
    if (methodUtilsLocal) {
        HookEnv.method_utils_class = reinterpret_cast<jclass>(env->NewGlobalRef(methodUtilsLocal));
        env->DeleteLocalRef(methodUtilsLocal);
        HookEnv.get_method_desc_id = env->GetStaticMethodID(HookEnv.method_utils_class, "getDesc",
                                                            "(Ljava/lang/reflect/Method;)Ljava/lang/String;");
        HookEnv.get_method_declaring_class_id = env->GetStaticMethodID(HookEnv.method_utils_class,
                                                                       "getDeclaringClass",
                                                                       "(Ljava/lang/reflect/Method;)Ljava/lang/String;");
        HookEnv.get_method_name_id = env->GetStaticMethodID(HookEnv.method_utils_class, "getMethodName",
                                                            "(Ljava/lang/reflect/Method;)Ljava/lang/String;");
    }
}

