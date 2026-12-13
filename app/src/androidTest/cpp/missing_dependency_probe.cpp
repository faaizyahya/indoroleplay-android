#include <jni.h>

extern "C" int irp_missing_provider_value();

extern "C" JNIEXPORT jint JNICALL
Java_id_indoroleplay_android_nativeharness_NativeMissingDependencyProbe_nativeCall(JNIEnv*, jclass) {
    return irp_missing_provider_value();
}
