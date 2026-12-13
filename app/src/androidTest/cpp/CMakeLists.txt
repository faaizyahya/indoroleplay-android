cmake_minimum_required(VERSION 3.22.1)
project(indoroleplay_android_test_jni LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_VISIBILITY_PRESET hidden)
set(CMAKE_VISIBILITY_INLINES_HIDDEN ON)

# These project-owned fixtures exist only to test Android's instrumentation class loader and JNI.
add_library(irp_jni_dependency SHARED dependency.cpp)
set_target_properties(irp_jni_dependency PROPERTIES OUTPUT_NAME "irp_jni_dependency")

add_library(irp_jni_harness SHARED native_harness.cpp)
target_link_libraries(irp_jni_harness PRIVATE irp_jni_dependency)
set_target_properties(irp_jni_harness PROPERTIES OUTPUT_NAME "irp_jni_harness")

# This provider is a build-time dependency only. Gradle intentionally omits its .so from the test APK.
add_library(irp_missing_provider SHARED missing_provider.cpp)
set_target_properties(irp_missing_provider PROPERTIES OUTPUT_NAME "irp_missing_provider")

add_library(irp_missing_dependency_probe SHARED missing_dependency_probe.cpp)
target_link_libraries(irp_missing_dependency_probe PRIVATE irp_missing_provider)
set_target_properties(irp_missing_dependency_probe PROPERTIES OUTPUT_NAME "irp_missing_dependency_probe")

# Loads successfully, but intentionally has no Java native method matching the test probe.
add_library(irp_missing_jni_symbol SHARED missing_jni_symbol.cpp)
set_target_properties(irp_missing_jni_symbol PROPERTIES OUTPUT_NAME "irp_missing_jni_symbol")

# Deliberately rejects JNI_OnLoad so tests can observe a loader failure without an engine runtime.
add_library(irp_jni_load_failure SHARED jni_load_failure.cpp)
set_target_properties(irp_jni_load_failure PROPERTIES OUTPUT_NAME "irp_jni_load_failure")
