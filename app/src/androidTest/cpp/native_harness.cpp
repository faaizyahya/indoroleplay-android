#include <jni.h>

#include <atomic>

extern "C" int irp_dependency_value();

namespace {
constexpr jint kStateStopped = 0;
constexpr jint kStateReady = 1;
constexpr jint kStatePartiallyInitialized = 2;
constexpr jint kAlreadyInitialized = 1;
constexpr jint kSyntheticInitFailure = -7;

std::atomic<jint> state{kStateStopped};
std::atomic<jint> initializeCalls{0};
std::atomic<jint> effectiveShutdownCalls{0};
std::atomic<jboolean> dependencyAvailableDuringJniOnLoad{JNI_FALSE};

jboolean nativeDependencyLoadOrderOk(JNIEnv*, jclass) {
    return dependencyAvailableDuringJniOnLoad.load();
}

jint nativeDependencyValue(JNIEnv*, jclass) {
    return irp_dependency_value();
}

jint nativeInitialize(JNIEnv*, jclass, jboolean failAfterPartialSetup) {
    jint expected = kStateStopped;
    if (!state.compare_exchange_strong(expected, kStatePartiallyInitialized)) {
        return expected == kStateReady ? kAlreadyInitialized : kSyntheticInitFailure;
    }
    initializeCalls.fetch_add(1);
    if (failAfterPartialSetup == JNI_TRUE) return kSyntheticInitFailure;
    state.store(kStateReady);
    return JNI_OK;
}

jint nativeState(JNIEnv*, jclass) { return state.load(); }
jint nativeInitializeCalls(JNIEnv*, jclass) { return initializeCalls.load(); }
jint nativeEffectiveShutdownCalls(JNIEnv*, jclass) { return effectiveShutdownCalls.load(); }

jint nativeResetForTest(JNIEnv*, jclass) {
    if (state.load() != kStateStopped) return kSyntheticInitFailure;
    initializeCalls.store(0);
    effectiveShutdownCalls.store(0);
    return JNI_OK;
}

jint nativeShutdown(JNIEnv*, jclass) {
    jint previous = state.exchange(kStateStopped);
    if (previous != kStateStopped) effectiveShutdownCalls.fetch_add(1);
    return JNI_OK;
}

jboolean nativeSendCallback(JNIEnv* env, jclass, jobject callback, jint eventCode) {
    if (callback == nullptr) return JNI_FALSE;
    jclass callbackClass = env->GetObjectClass(callback);
    if (callbackClass == nullptr) return JNI_FALSE;
    jmethodID method = env->GetMethodID(callbackClass, "onHarnessEvent", "(ILjava/lang/String;)V");
    if (method == nullptr) return JNI_FALSE;
    jstring payload = env->NewStringUTF("synthetic-native-callback");
    if (payload == nullptr) return JNI_FALSE;
    env->CallVoidMethod(callback, method, eventCode, payload);
    env->DeleteLocalRef(payload);
    return env->ExceptionCheck() ? JNI_FALSE : JNI_TRUE;
}

JNINativeMethod methods[] = {
    {const_cast<char*>("nativeDependencyLoadOrderOk"), const_cast<char*>("()Z"),
            reinterpret_cast<void*>(nativeDependencyLoadOrderOk)},
    {const_cast<char*>("nativeDependencyValue"), const_cast<char*>("()I"),
            reinterpret_cast<void*>(nativeDependencyValue)},
    {const_cast<char*>("nativeInitialize"), const_cast<char*>("(Z)I"),
            reinterpret_cast<void*>(nativeInitialize)},
    {const_cast<char*>("nativeState"), const_cast<char*>("()I"),
            reinterpret_cast<void*>(nativeState)},
    {const_cast<char*>("nativeInitializeCalls"), const_cast<char*>("()I"),
            reinterpret_cast<void*>(nativeInitializeCalls)},
    {const_cast<char*>("nativeEffectiveShutdownCalls"), const_cast<char*>("()I"),
            reinterpret_cast<void*>(nativeEffectiveShutdownCalls)},
    {const_cast<char*>("nativeResetForTest"), const_cast<char*>("()I"),
            reinterpret_cast<void*>(nativeResetForTest)},
    {const_cast<char*>("nativeShutdown"), const_cast<char*>("()I"),
            reinterpret_cast<void*>(nativeShutdown)},
    {const_cast<char*>("nativeSendCallback"),
            const_cast<char*>("(Lid/indoroleplay/android/nativeharness/NativeHarnessJni$Callback;I)Z"),
            reinterpret_cast<void*>(nativeSendCallback)}
};
} // namespace

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {
    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    dependencyAvailableDuringJniOnLoad.store(irp_dependency_value() == 42 ? JNI_TRUE : JNI_FALSE);
    jclass bridge = env->FindClass("id/indoroleplay/android/nativeharness/NativeHarnessJni");
    if (bridge == nullptr) return JNI_ERR;
    const jint count = static_cast<jint>(sizeof(methods) / sizeof(methods[0]));
    jint result = env->RegisterNatives(bridge, methods, count);
    env->DeleteLocalRef(bridge);
    return result == JNI_OK ? JNI_VERSION_1_6 : JNI_ERR;
}
