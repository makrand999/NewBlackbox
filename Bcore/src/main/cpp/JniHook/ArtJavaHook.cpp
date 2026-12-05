#include "ArtJavaHook.h"
#include "ArtMethod.h"
#include "JniHook.h"
#include "Log.h"

#include <atomic>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

namespace {

constexpr int kMaxJavaHookSlots = 64;

struct JavaHookSlot {
    bool active = false;
    void *targetArt = nullptr;
    void *stubArt = nullptr;
    bool isStatic = false;
    bool isConstructor = false;
    std::string shorty;
    std::vector<uint8_t> origBytes;
};

struct DispatchSlotCopy {
    bool active = false;
    bool isStatic = false;
    std::string shorty;
};

std::mutex gSlotsMutex;
JavaHookSlot gSlots[kMaxJavaHookSlots];

struct JniBoxCache {
    bool inited = false;
    jclass bridgeCls = nullptr;
    jmethodID dispatchMid = nullptr;
    jclass stubsCls = nullptr;
    jmethodID templateMid = nullptr;

    jclass boolCls = nullptr;
    jmethodID boolBox = nullptr;
    jmethodID boolUnbox = nullptr;

    jclass byteCls = nullptr;
    jmethodID byteBox = nullptr;
    jmethodID byteUnbox = nullptr;

    jclass charCls = nullptr;
    jmethodID charBox = nullptr;
    jmethodID charUnbox = nullptr;

    jclass shortCls = nullptr;
    jmethodID shortBox = nullptr;
    jmethodID shortUnbox = nullptr;

    jclass intCls = nullptr;
    jmethodID intBox = nullptr;
    jmethodID intUnbox = nullptr;

    jclass longCls = nullptr;
    jmethodID longBox = nullptr;
    jmethodID longUnbox = nullptr;

    jclass floatCls = nullptr;
    jmethodID floatBox = nullptr;
    jmethodID floatUnbox = nullptr;

    jclass doubleCls = nullptr;
    jmethodID doubleBox = nullptr;
    jmethodID doubleUnbox = nullptr;

    jclass objectCls = nullptr;
    jclass numberCls = nullptr;
    jmethodID numIntVal = nullptr;
    jmethodID numLongVal = nullptr;
    jmethodID numFloatVal = nullptr;
    jmethodID numDoubleVal = nullptr;
};

std::mutex gCacheMutex;
JniBoxCache gCache;

bool CacheClassAndMethods(JNIEnv *env,
                          const char *name,
                          jclass &outCls,
                          const char *boxSig,
                          jmethodID &outBox,
                          const char *unboxName,
                          const char *unboxSig,
                          jmethodID &outUnbox) {
    jclass local = env->FindClass(name);
    if (!local) {
        env->ExceptionClear();
        return false;
    }
    outCls = reinterpret_cast<jclass>(env->NewGlobalRef(local));
    outBox = env->GetStaticMethodID(local, "valueOf", boxSig);
    outUnbox = env->GetMethodID(local, unboxName, unboxSig);
    env->DeleteLocalRef(local);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return false;
    }
    return outCls && outBox && outUnbox;
}

bool EnsureCache(JNIEnv *env) {
    std::lock_guard<std::mutex> lock(gCacheMutex);
    if (gCache.inited) return true;
    if (!env) return false;

    jclass bridgeLocal = env->FindClass("top/niunaijun/blackbox/bridge/scripts/GuestJavaHookBridge");
    if (!bridgeLocal) {
        env->ExceptionClear();
        ALOGE("ArtJavaHook: GuestJavaHookBridge class not found");
        return false;
    }
    gCache.bridgeCls = reinterpret_cast<jclass>(env->NewGlobalRef(bridgeLocal));
    gCache.dispatchMid = env->GetStaticMethodID(
            bridgeLocal,
            "onHookTriggered",
            "(ILjava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;");
    env->DeleteLocalRef(bridgeLocal);
    if (env->ExceptionCheck() || !gCache.dispatchMid) {
        env->ExceptionClear();
        ALOGE("ArtJavaHook: onHookTriggered method not found");
        return false;
    }

    jclass stubsLocal = env->FindClass("top/niunaijun/blackbox/bridge/scripts/ArtHookStubs");
    if (!stubsLocal) {
        env->ExceptionClear();
        ALOGE("ArtJavaHook: ArtHookStubs class not found");
        return false;
    }
    gCache.stubsCls = reinterpret_cast<jclass>(env->NewGlobalRef(stubsLocal));
    gCache.templateMid = env->GetStaticMethodID(stubsLocal, "backupTemplate", "()V");
    env->DeleteLocalRef(stubsLocal);
    if (env->ExceptionCheck() || !gCache.templateMid) {
        env->ExceptionClear();
        ALOGE("ArtJavaHook: backupTemplate method not found");
        return false;
    }

    jclass objLocal = env->FindClass("java/lang/Object");
    gCache.objectCls = objLocal ? reinterpret_cast<jclass>(env->NewGlobalRef(objLocal)) : nullptr;
    if (objLocal) env->DeleteLocalRef(objLocal);

    jclass numLocal = env->FindClass("java/lang/Number");
    if (numLocal) {
        gCache.numberCls = reinterpret_cast<jclass>(env->NewGlobalRef(numLocal));
        gCache.numIntVal = env->GetMethodID(numLocal, "intValue", "()I");
        gCache.numLongVal = env->GetMethodID(numLocal, "longValue", "()J");
        gCache.numFloatVal = env->GetMethodID(numLocal, "floatValue", "()F");
        gCache.numDoubleVal = env->GetMethodID(numLocal, "doubleValue", "()D");
        env->DeleteLocalRef(numLocal);
    }
    if (env->ExceptionCheck()) env->ExceptionClear();

    bool ok = gCache.objectCls != nullptr;
    ok &= CacheClassAndMethods(env, "java/lang/Boolean", gCache.boolCls, "(Z)Ljava/lang/Boolean;",
                               gCache.boolBox, "booleanValue", "()Z", gCache.boolUnbox);
    ok &= CacheClassAndMethods(env, "java/lang/Byte", gCache.byteCls, "(B)Ljava/lang/Byte;",
                               gCache.byteBox, "byteValue", "()B", gCache.byteUnbox);
    ok &= CacheClassAndMethods(env, "java/lang/Character", gCache.charCls, "(C)Ljava/lang/Character;",
                               gCache.charBox, "charValue", "()C", gCache.charUnbox);
    ok &= CacheClassAndMethods(env, "java/lang/Short", gCache.shortCls, "(S)Ljava/lang/Short;",
                               gCache.shortBox, "shortValue", "()S", gCache.shortUnbox);
    ok &= CacheClassAndMethods(env, "java/lang/Integer", gCache.intCls, "(I)Ljava/lang/Integer;",
                               gCache.intBox, "intValue", "()I", gCache.intUnbox);
    ok &= CacheClassAndMethods(env, "java/lang/Long", gCache.longCls, "(J)Ljava/lang/Long;",
                               gCache.longBox, "longValue", "()J", gCache.longUnbox);
    ok &= CacheClassAndMethods(env, "java/lang/Float", gCache.floatCls, "(F)Ljava/lang/Float;",
                               gCache.floatBox, "floatValue", "()F", gCache.floatUnbox);
    ok &= CacheClassAndMethods(env, "java/lang/Double", gCache.doubleCls, "(D)Ljava/lang/Double;",
                               gCache.doubleBox, "doubleValue", "()D", gCache.doubleUnbox);

    gCache.inited = ok;
    return ok;
}

extern "C" {
#define DECL_TRAMP(n) void art_hook_slot_##n();
DECL_TRAMP(0)  DECL_TRAMP(1)  DECL_TRAMP(2)  DECL_TRAMP(3)
DECL_TRAMP(4)  DECL_TRAMP(5)  DECL_TRAMP(6)  DECL_TRAMP(7)
DECL_TRAMP(8)  DECL_TRAMP(9)  DECL_TRAMP(10) DECL_TRAMP(11)
DECL_TRAMP(12) DECL_TRAMP(13) DECL_TRAMP(14) DECL_TRAMP(15)
DECL_TRAMP(16) DECL_TRAMP(17) DECL_TRAMP(18) DECL_TRAMP(19)
DECL_TRAMP(20) DECL_TRAMP(21) DECL_TRAMP(22) DECL_TRAMP(23)
DECL_TRAMP(24) DECL_TRAMP(25) DECL_TRAMP(26) DECL_TRAMP(27)
DECL_TRAMP(28) DECL_TRAMP(29) DECL_TRAMP(30) DECL_TRAMP(31)
DECL_TRAMP(32) DECL_TRAMP(33) DECL_TRAMP(34) DECL_TRAMP(35)
DECL_TRAMP(36) DECL_TRAMP(37) DECL_TRAMP(38) DECL_TRAMP(39)
DECL_TRAMP(40) DECL_TRAMP(41) DECL_TRAMP(42) DECL_TRAMP(43)
DECL_TRAMP(44) DECL_TRAMP(45) DECL_TRAMP(46) DECL_TRAMP(47)
DECL_TRAMP(48) DECL_TRAMP(49) DECL_TRAMP(50) DECL_TRAMP(51)
DECL_TRAMP(52) DECL_TRAMP(53) DECL_TRAMP(54) DECL_TRAMP(55)
DECL_TRAMP(56) DECL_TRAMP(57) DECL_TRAMP(58) DECL_TRAMP(59)
DECL_TRAMP(60) DECL_TRAMP(61) DECL_TRAMP(62) DECL_TRAMP(63)
#undef DECL_TRAMP
}

using SlotFn = void (*)();
const SlotFn kSlotTrampolines[kMaxJavaHookSlots] = {
#define REF_TRAMP(n) &art_hook_slot_##n,
    REF_TRAMP(0)  REF_TRAMP(1)  REF_TRAMP(2)  REF_TRAMP(3)
    REF_TRAMP(4)  REF_TRAMP(5)  REF_TRAMP(6)  REF_TRAMP(7)
    REF_TRAMP(8)  REF_TRAMP(9)  REF_TRAMP(10) REF_TRAMP(11)
    REF_TRAMP(12) REF_TRAMP(13) REF_TRAMP(14) REF_TRAMP(15)
    REF_TRAMP(16) REF_TRAMP(17) REF_TRAMP(18) REF_TRAMP(19)
    REF_TRAMP(20) REF_TRAMP(21) REF_TRAMP(22) REF_TRAMP(23)
    REF_TRAMP(24) REF_TRAMP(25) REF_TRAMP(26) REF_TRAMP(27)
    REF_TRAMP(28) REF_TRAMP(29) REF_TRAMP(30) REF_TRAMP(31)
    REF_TRAMP(32) REF_TRAMP(33) REF_TRAMP(34) REF_TRAMP(35)
    REF_TRAMP(36) REF_TRAMP(37) REF_TRAMP(38) REF_TRAMP(39)
    REF_TRAMP(40) REF_TRAMP(41) REF_TRAMP(42) REF_TRAMP(43)
    REF_TRAMP(44) REF_TRAMP(45) REF_TRAMP(46) REF_TRAMP(47)
    REF_TRAMP(48) REF_TRAMP(49) REF_TRAMP(50) REF_TRAMP(51)
    REF_TRAMP(52) REF_TRAMP(53) REF_TRAMP(54) REF_TRAMP(55)
    REF_TRAMP(56) REF_TRAMP(57) REF_TRAMP(58) REF_TRAMP(59)
    REF_TRAMP(60) REF_TRAMP(61) REF_TRAMP(62) REF_TRAMP(63)
#undef REF_TRAMP
};

void UnboxResult(JNIEnv *env, char retShorty, jobject result, uint64_t *outGpr, uint64_t *outFpr, bool separateFpr) {
    if (retShorty == 'V') {
        if (result) env->DeleteLocalRef(result);
        return;
    }
    if (retShorty == 'L' || retShorty == '[') {
        *outGpr = reinterpret_cast<uint64_t>(result);
        // Caller (ART generic JNI trampoline) owns the returned jobject local ref.
        return;
    }
    if (!result) {
        *outGpr = 0;
        if (separateFpr && outFpr) *outFpr = 0;
        return;
    }

    switch (retShorty) {
        case 'Z': {
            jboolean v = JNI_FALSE;
            if (env->IsInstanceOf(result, gCache.boolCls)) {
                v = env->CallBooleanMethod(result, gCache.boolUnbox);
            } else if (gCache.numberCls && env->IsInstanceOf(result, gCache.numberCls)) {
                v = env->CallIntMethod(result, gCache.numIntVal) != 0 ? JNI_TRUE : JNI_FALSE;
            }
            *outGpr = (v == JNI_TRUE) ? 1ULL : 0ULL;
            break;
        }
        case 'B': {
            jbyte v = 0;
            if (env->IsInstanceOf(result, gCache.byteCls)) {
                v = env->CallByteMethod(result, gCache.byteUnbox);
            } else if (gCache.numberCls && env->IsInstanceOf(result, gCache.numberCls)) {
                v = static_cast<jbyte>(env->CallIntMethod(result, gCache.numIntVal));
            }
            *outGpr = static_cast<uint64_t>(static_cast<int64_t>(v));
            break;
        }
        case 'C': {
            jchar v = 0;
            if (env->IsInstanceOf(result, gCache.charCls)) {
                v = env->CallCharMethod(result, gCache.charUnbox);
            } else if (gCache.numberCls && env->IsInstanceOf(result, gCache.numberCls)) {
                v = static_cast<jchar>(env->CallIntMethod(result, gCache.numIntVal));
            }
            *outGpr = static_cast<uint64_t>(v);
            break;
        }
        case 'S': {
            jshort v = 0;
            if (env->IsInstanceOf(result, gCache.shortCls)) {
                v = env->CallShortMethod(result, gCache.shortUnbox);
            } else if (gCache.numberCls && env->IsInstanceOf(result, gCache.numberCls)) {
                v = static_cast<jshort>(env->CallIntMethod(result, gCache.numIntVal));
            }
            *outGpr = static_cast<uint64_t>(static_cast<int64_t>(v));
            break;
        }
        case 'I': {
            jint v = 0;
            if (env->IsInstanceOf(result, gCache.intCls)) {
                v = env->CallIntMethod(result, gCache.intUnbox);
            } else if (gCache.numberCls && env->IsInstanceOf(result, gCache.numberCls)) {
                v = env->CallIntMethod(result, gCache.numIntVal);
            }
            *outGpr = static_cast<uint64_t>(static_cast<int64_t>(v));
            break;
        }
        case 'J': {
            jlong v = 0;
            if (env->IsInstanceOf(result, gCache.longCls)) {
                v = env->CallLongMethod(result, gCache.longUnbox);
            } else if (gCache.numberCls && env->IsInstanceOf(result, gCache.numberCls)) {
                v = env->CallLongMethod(result, gCache.numLongVal);
            }
            *outGpr = static_cast<uint64_t>(v);
            break;
        }
        case 'F': {
            jfloat v = 0.0f;
            if (env->IsInstanceOf(result, gCache.floatCls)) {
                v = env->CallFloatMethod(result, gCache.floatUnbox);
            } else if (gCache.numberCls && env->IsInstanceOf(result, gCache.numberCls)) {
                v = env->CallFloatMethod(result, gCache.numFloatVal);
            }
            uint32_t bits = 0;
            memcpy(&bits, &v, sizeof(bits));
            if (separateFpr && outFpr) {
                *outFpr = static_cast<uint64_t>(bits);
            } else {
                *outGpr = static_cast<uint64_t>(bits);
            }
            break;
        }
        case 'D': {
            jdouble v = 0.0;
            if (env->IsInstanceOf(result, gCache.doubleCls)) {
                v = env->CallDoubleMethod(result, gCache.doubleUnbox);
            } else if (gCache.numberCls && env->IsInstanceOf(result, gCache.numberCls)) {
                v = env->CallDoubleMethod(result, gCache.numDoubleVal);
            }
            uint64_t bits = 0;
            memcpy(&bits, &v, sizeof(bits));
            if (separateFpr && outFpr) {
                *outFpr = bits;
            } else {
                *outGpr = bits;
            }
            break;
        }
        default:
            break;
    }

    if (env->ExceptionCheck()) {
        // Unbox error leaves pending exception untouched for ART.
    }
    env->DeleteLocalRef(result);
}

DispatchSlotCopy LoadDispatchSlot(uint32_t slot) {
    DispatchSlotCopy copy;
    if (slot >= static_cast<uint32_t>(kMaxJavaHookSlots)) return copy;
    std::lock_guard<std::mutex> lock(gSlotsMutex);
    const JavaHookSlot &s = gSlots[slot];
    copy.active = s.active;
    copy.isStatic = s.isStatic;
    copy.shorty = s.shorty;
    return copy;
}

} // namespace

extern "C" void ArtHookDispatchArm64(
        uint32_t slot,
        const uint64_t *gpr,
        const uint64_t *fpr,
        const uint64_t *stackArgs,
        uint64_t *outRet) {
    JNIEnv *env = reinterpret_cast<JNIEnv *>(gpr[0]);
    if (!env || !gCache.inited) return;

    DispatchSlotCopy info = LoadDispatchSlot(slot);
    if (!info.active || info.shorty.empty()) return;

    jobject thizOrNull = info.isStatic ? nullptr : reinterpret_cast<jobject>(gpr[1]);
    int paramCount = static_cast<int>(info.shorty.size()) - 1;
    jobjectArray argsArray = env->NewObjectArray(paramCount, gCache.objectCls, nullptr);
    if (!argsArray) return;

    int gprIdx = 2;
    int fprIdx = 0;
    int stackIdx = 0;
    for (int i = 0; i < paramCount; ++i) {
        char p = info.shorty[i + 1];
        jobject boxed = nullptr;
        bool isTempLocal = true;

        if (p == 'F') {
            uint64_t bits = (fprIdx < 8) ? fpr[fprIdx++] : stackArgs[stackIdx++];
            jfloat fv = 0.0f;
            memcpy(&fv, &bits, sizeof(fv));
            boxed = env->CallStaticObjectMethod(gCache.floatCls, gCache.floatBox, fv);
        } else if (p == 'D') {
            uint64_t bits = (fprIdx < 8) ? fpr[fprIdx++] : stackArgs[stackIdx++];
            jdouble dv = 0.0;
            memcpy(&dv, &bits, sizeof(dv));
            boxed = env->CallStaticObjectMethod(gCache.doubleCls, gCache.doubleBox, dv);
        } else {
            uint64_t raw = (gprIdx < 8) ? gpr[gprIdx++] : stackArgs[stackIdx++];
            switch (p) {
                case 'Z':
                    boxed = env->CallStaticObjectMethod(gCache.boolCls, gCache.boolBox,
                                                        (raw & 1ULL) ? JNI_TRUE : JNI_FALSE);
                    break;
                case 'B':
                    boxed = env->CallStaticObjectMethod(gCache.byteCls, gCache.byteBox,
                                                        static_cast<jbyte>(static_cast<int8_t>(raw & 0xFFULL)));
                    break;
                case 'C':
                    boxed = env->CallStaticObjectMethod(gCache.charCls, gCache.charBox,
                                                        static_cast<jchar>(raw & 0xFFFFULL));
                    break;
                case 'S':
                    boxed = env->CallStaticObjectMethod(gCache.shortCls, gCache.shortBox,
                                                        static_cast<jshort>(static_cast<int16_t>(raw & 0xFFFFULL)));
                    break;
                case 'I':
                    boxed = env->CallStaticObjectMethod(gCache.intCls, gCache.intBox,
                                                        static_cast<jint>(static_cast<int32_t>(raw & 0xFFFFFFFFULL)));
                    break;
                case 'J':
                    boxed = env->CallStaticObjectMethod(gCache.longCls, gCache.longBox,
                                                        static_cast<jlong>(raw));
                    break;
                default:
                    boxed = reinterpret_cast<jobject>(raw);
                    isTempLocal = false;
                    break;
            }
        }
        if (boxed != nullptr) {
            env->SetObjectArrayElement(argsArray, i, boxed);
            if (isTempLocal) env->DeleteLocalRef(boxed);
        }
        if (env->ExceptionCheck()) {
            env->DeleteLocalRef(argsArray);
            return;
        }
    }

    jobject result = env->CallStaticObjectMethod(
            gCache.bridgeCls,
            gCache.dispatchMid,
            static_cast<jint>(slot),
            thizOrNull,
            argsArray);
    env->DeleteLocalRef(argsArray);

    if (env->ExceptionCheck()) {
        // Leave pending Java exception for ART generic JNI epilogue.
        if (result) env->DeleteLocalRef(result);
        outRet[0] = 0;
        outRet[1] = 0;
        return;
    }

    UnboxResult(env, info.shorty[0], result, &outRet[0], &outRet[1], true);
}

extern "C" void ArtHookDispatchArm32(
        uint32_t slot,
        const uint32_t *gpr,
        const uint32_t *stackArgs,
        uint64_t *outRet) {
    JNIEnv *env = reinterpret_cast<JNIEnv *>(gpr[0]);
    if (!env || !gCache.inited) return;

    DispatchSlotCopy info = LoadDispatchSlot(slot);
    if (!info.active || info.shorty.empty()) return;

    jobject thizOrNull = info.isStatic ? nullptr : reinterpret_cast<jobject>(gpr[1]);
    int paramCount = static_cast<int>(info.shorty.size()) - 1;
    jobjectArray argsArray = env->NewObjectArray(paramCount, gCache.objectCls, nullptr);
    if (!argsArray) return;

    auto nextWord = [&](int idx) -> uint32_t {
        return (idx < 4) ? gpr[idx] : stackArgs[idx - 4];
    };

    int wordIdx = 2;
    for (int i = 0; i < paramCount; ++i) {
        char p = info.shorty[i + 1];
        jobject boxed = nullptr;
        bool isTempLocal = true;

        if (p == 'J' || p == 'D') {
            if ((wordIdx & 1) != 0) wordIdx++;
            uint64_t lo = nextWord(wordIdx);
            uint64_t hi = nextWord(wordIdx + 1);
            wordIdx += 2;
            uint64_t bits = (hi << 32) | lo;
            if (p == 'J') {
                boxed = env->CallStaticObjectMethod(gCache.longCls, gCache.longBox, static_cast<jlong>(bits));
            } else {
                jdouble dv = 0.0;
                memcpy(&dv, &bits, sizeof(dv));
                boxed = env->CallStaticObjectMethod(gCache.doubleCls, gCache.doubleBox, dv);
            }
        } else {
            uint32_t raw = nextWord(wordIdx++);
            switch (p) {
                case 'Z':
                    boxed = env->CallStaticObjectMethod(gCache.boolCls, gCache.boolBox,
                                                        (raw & 1U) ? JNI_TRUE : JNI_FALSE);
                    break;
                case 'B':
                    boxed = env->CallStaticObjectMethod(gCache.byteCls, gCache.byteBox,
                                                        static_cast<jbyte>(static_cast<int8_t>(raw & 0xFFU)));
                    break;
                case 'C':
                    boxed = env->CallStaticObjectMethod(gCache.charCls, gCache.charBox,
                                                        static_cast<jchar>(raw & 0xFFFFU));
                    break;
                case 'S':
                    boxed = env->CallStaticObjectMethod(gCache.shortCls, gCache.shortBox,
                                                        static_cast<jshort>(static_cast<int16_t>(raw & 0xFFFFU)));
                    break;
                case 'I':
                    boxed = env->CallStaticObjectMethod(gCache.intCls, gCache.intBox,
                                                        static_cast<jint>(static_cast<int32_t>(raw)));
                    break;
                case 'F': {
                    jfloat fv = 0.0f;
                    memcpy(&fv, &raw, sizeof(fv));
                    boxed = env->CallStaticObjectMethod(gCache.floatCls, gCache.floatBox, fv);
                    break;
                }
                default:
                    boxed = reinterpret_cast<jobject>(static_cast<uintptr_t>(raw));
                    isTempLocal = false;
                    break;
            }
        }
        if (boxed != nullptr) {
            env->SetObjectArrayElement(argsArray, i, boxed);
            if (isTempLocal) env->DeleteLocalRef(boxed);
        }
        if (env->ExceptionCheck()) {
            env->DeleteLocalRef(argsArray);
            return;
        }
    }

    jobject result = env->CallStaticObjectMethod(
            gCache.bridgeCls,
            gCache.dispatchMid,
            static_cast<jint>(slot),
            thizOrNull,
            argsArray);
    env->DeleteLocalRef(argsArray);

    if (env->ExceptionCheck()) {
        if (result) env->DeleteLocalRef(result);
        *outRet = 0;
        return;
    }

    UnboxResult(env, info.shorty[0], result, outRet, nullptr, false);
}

namespace ArtJavaHook {

int hookMethod(JNIEnv *env,
               jobject targetMember,
               jclass declaringClass,
               jobject stubMethod,
               jboolean isStatic,
               jboolean isConstructor,
               jstring methodNameJstr,
               jstring jniSigJstr,
               jstring shortyJstr,
               jobjectArray outBackup) {
    if (!env || !targetMember || !declaringClass || !stubMethod || !methodNameJstr || !jniSigJstr || !shortyJstr || !outBackup) {
        return -1;
    }
    if (!EnsureCache(env)) return -1;

    unsigned int artSize = JniHook::GetArtMethodSize();
    int flagsOffset = JniHook::GetArtMethodFlagsOffset();
    int nativeOffset = JniHook::GetArtMethodNativeOffset();
    if (artSize == 0 || flagsOffset <= 0 || nativeOffset <= 0 ||
        static_cast<unsigned int>((nativeOffset + 2) * sizeof(uintptr_t)) > artSize) {
        ALOGE("ArtJavaHook: JniHook offsets invalid (size=%u flags=%d native=%d)",
              artSize, flagsOffset, nativeOffset);
        return -1;
    }

    void *genericJni = JniHook::GetGenericJniTrampoline(env);
    if (!genericJni) {
        ALOGE("ArtJavaHook: failed to resolve art_quick_generic_jni_trampoline");
        return -1;
    }

    void *targetArt = JniHook::GetExecutableArtMethod(env, targetMember);
    void *stubArt = JniHook::GetExecutableArtMethod(env, stubMethod);
    if (!targetArt || !stubArt || targetArt == stubArt) {
        ALOGE("ArtJavaHook: invalid target=%p stub=%p", targetArt, stubArt);
        return -1;
    }

    uint32_t origFlags = *reinterpret_cast<uint32_t *>(
            reinterpret_cast<char *>(targetArt) + flagsOffset);
    if ((origFlags & kAccAbstract) != 0) {
        ALOGE("ArtJavaHook: cannot hook abstract method");
        return -1;
    }

    const char *shortyChars = env->GetStringUTFChars(shortyJstr, nullptr);
    if (!shortyChars || shortyChars[0] == '\0') {
        if (shortyChars) env->ReleaseStringUTFChars(shortyJstr, shortyChars);
        return -1;
    }
    std::string shorty(shortyChars);
    env->ReleaseStringUTFChars(shortyJstr, shortyChars);

    std::lock_guard<std::mutex> lock(gSlotsMutex);
    int slot = -1;
    for (int i = 0; i < kMaxJavaHookSlots; ++i) {
        if (gSlots[i].active && gSlots[i].targetArt == targetArt) {
            return i;
        }
        if (!gSlots[i].active && slot < 0) {
            slot = i;
        }
    }
    if (slot < 0) {
        ALOGE("ArtJavaHook: all %d slots exhausted", kMaxJavaHookSlots);
        return -1;
    }

    jobject backupReflected = nullptr;
    if (isConstructor == JNI_TRUE) {
        backupReflected = env->ToReflectedMethod(
                gCache.stubsCls, gCache.templateMid, JNI_TRUE);
    } else {
        jmethodID mid = env->FromReflectedMethod(targetMember);
        if (!mid || env->ExceptionCheck()) {
            env->ExceptionClear();
            return -1;
        }
        backupReflected = env->ToReflectedMethod(
                declaringClass, mid, isStatic == JNI_TRUE ? JNI_TRUE : JNI_FALSE);
    }
    if (!backupReflected || env->ExceptionCheck()) {
        env->ExceptionClear();
        return -1;
    }

    JavaHookSlot &s = gSlots[slot];
    auto rawTarget = reinterpret_cast<const uint8_t *>(targetArt);
    s.origBytes.assign(rawTarget, rawTarget + artSize);
    memcpy(stubArt, targetArt, artSize);

    if (isStatic == JNI_FALSE) {
        uint32_t backupFlags = (origFlags & ~(kAccPublic | kAccProtected | kAccConstructor)) | kAccPrivate;
        *reinterpret_cast<uint32_t *>(
                reinterpret_cast<char *>(stubArt) + flagsOffset) = backupFlags;
    }

    if (!JniHook::SetExecutableArtMethod(env, backupReflected, stubArt)) {
        env->DeleteLocalRef(backupReflected);
        return -1;
    }
    env->SetObjectArrayElement(outBackup, 0, backupReflected);
    env->DeleteLocalRef(backupReflected);

    s.targetArt = targetArt;
    s.stubArt = stubArt;
    s.isStatic = (isStatic == JNI_TRUE);
    s.isConstructor = (isConstructor == JNI_TRUE);
    s.shorty = shorty;
    s.active = true;

    auto targetPtrs = reinterpret_cast<uintptr_t *>(targetArt);
    uint32_t hookedFlags =
            (origFlags & ~(kAccFastNative | kAccCriticalNative | kAccNterpInvokeFastPathFlag))
            | kAccNative;

    targetPtrs[nativeOffset] = reinterpret_cast<uintptr_t>(kSlotTrampolines[slot]);
    std::atomic_thread_fence(std::memory_order_seq_cst);
    targetPtrs[nativeOffset + 1] = reinterpret_cast<uintptr_t>(genericJni);
    std::atomic_thread_fence(std::memory_order_seq_cst);
    *reinterpret_cast<uint32_t *>(
            reinterpret_cast<char *>(targetArt) + flagsOffset) = hookedFlags;
    std::atomic_thread_fence(std::memory_order_seq_cst);

    const char *mName = env->GetStringUTFChars(methodNameJstr, nullptr);
    const char *mSig = env->GetStringUTFChars(jniSigJstr, nullptr);
    if (mName && mSig) {
        JNINativeMethod gnm{mName, mSig, reinterpret_cast<void *>(kSlotTrampolines[slot])};
        if (env->RegisterNatives(declaringClass, &gnm, 1) < 0) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            ALOGD("ArtJavaHook: RegisterNatives fallback for %s %s", mName, mSig);
        } else {
            targetPtrs[nativeOffset + 1] = reinterpret_cast<uintptr_t>(genericJni);
            *reinterpret_cast<uint32_t *>(
                    reinterpret_cast<char *>(targetArt) + flagsOffset) = hookedFlags;
            std::atomic_thread_fence(std::memory_order_seq_cst);
        }
    }
    if (mName) env->ReleaseStringUTFChars(methodNameJstr, mName);
    if (mSig) env->ReleaseStringUTFChars(jniSigJstr, mSig);

    ALOGD("ArtJavaHook: hooked slot=%d target=%p stub=%p flags=0x%x->0x%x shorty=%s",
          slot, targetArt, stubArt, origFlags, hookedFlags, shorty.c_str());
    return slot;
}

bool unhookSlot(JNIEnv *, int slot) {
    if (slot < 0 || slot >= kMaxJavaHookSlots) return false;
    unsigned int artSize = JniHook::GetArtMethodSize();
    int flagsOffset = JniHook::GetArtMethodFlagsOffset();
    int nativeOffset = JniHook::GetArtMethodNativeOffset();
    if (artSize == 0 || flagsOffset <= 0 || nativeOffset <= 0) return false;

    std::lock_guard<std::mutex> lock(gSlotsMutex);
    JavaHookSlot &s = gSlots[slot];
    if (!s.active || !s.targetArt || s.origBytes.size() != artSize) {
        s.active = false;
        return false;
    }

    auto targetPtrs = reinterpret_cast<uintptr_t *>(s.targetArt);
    auto origPtrs = reinterpret_cast<const uintptr_t *>(s.origBytes.data());
    uint32_t origFlags = *reinterpret_cast<const uint32_t *>(s.origBytes.data() + flagsOffset);

    memcpy(s.targetArt, s.origBytes.data(), artSize);
    targetPtrs[nativeOffset] = origPtrs[nativeOffset];
    targetPtrs[nativeOffset + 1] = origPtrs[nativeOffset + 1];
    std::atomic_thread_fence(std::memory_order_seq_cst);
    *reinterpret_cast<uint32_t *>(
            reinterpret_cast<char *>(s.targetArt) + flagsOffset) = origFlags;
    std::atomic_thread_fence(std::memory_order_seq_cst);

    s.active = false;
    s.targetArt = nullptr;
    s.stubArt = nullptr;
    s.origBytes.clear();
    return true;
}

void clearAll(JNIEnv *env) {
    for (int i = 0; i < kMaxJavaHookSlots; ++i) {
        unhookSlot(env, i);
    }
}

} // namespace ArtJavaHook
