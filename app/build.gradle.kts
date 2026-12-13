import java.util.Properties
import java.io.File

plugins {
    id("com.android.application")
}

val engineIntegrationPath = providers.gradleProperty("indoroleplayEngineIntegrationDir").orNull
    ?: error("Set -PindoroleplayEngineIntegrationDir to the android-integration directory of the pinned engine checkout")
val engineIntegrationCandidate = File(engineIntegrationPath)
require(engineIntegrationCandidate.isAbsolute) {
    "indoroleplayEngineIntegrationDir must be an absolute path for reproducible source resolution"
}
val engineIntegrationDir = engineIntegrationCandidate.canonicalFile
require(File(engineIntegrationDir, "java/id/indoroleplay/android/GameDataManager.java").isFile
        && File(engineIntegrationDir, "androidTest/id/indoroleplay/android/GameDataManagerSafInstrumentationTest.java").isFile) {
    "Engine integration checkout is incomplete or has no SAF importer sources/tests: $engineIntegrationDir"
}
val androidSdkRoot = System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT")
    ?: error("ANDROID_HOME or ANDROID_SDK_ROOT must identify the installed SDK")

val runtimeRoot = providers.gradleProperty("indoroleplayRuntimeDir").orNull?.let { value ->
    val candidate = File(value)
    require(candidate.isAbsolute) {
        "indoroleplayRuntimeDir must be an absolute path to a runtime package root"
    }
    candidate.canonicalFile
}
val runtimeAbiDirectory = runtimeRoot?.resolve("arm64-v8a")

// Original test-only JNI libraries are built and packaged only into the instrumentation APK.
// They never participate in main APK native-library merge or production runtime validation.
val nativeHarnessAbi = "arm64-v8a"
val nativeHarnessNdkVersion = "26.3.11579264"
val nativeHarnessCmakeVersion = "3.22.1"
val nativeHarnessNdk = File(androidSdkRoot, "ndk/$nativeHarnessNdkVersion")
val nativeHarnessCmake = File(androidSdkRoot, "cmake/$nativeHarnessCmakeVersion/bin/cmake")
val nativeHarnessSource = file("src/androidTest/cpp")
val nativeHarnessBuild = layout.buildDirectory.dir("nativeHarness/cmake")
val nativeHarnessOutput = layout.buildDirectory.dir("nativeHarness/output/$nativeHarnessAbi")
val nativeHarnessJniLibs = layout.buildDirectory.dir("generated/nativeHarness/jniLibs")

val signingPropertiesFile = rootProject.file(".local/indoroleplay-signing.properties")
val signingProperties = Properties().apply {
    if (signingPropertiesFile.isFile) signingPropertiesFile.inputStream().use { load(it) }
}

android {
    namespace = "id.indoroleplay.android"
    compileSdk = 37

    defaultConfig {
        applicationId = "id.indoroleplay.android"
        // Provisional: Phase 3.2.12 A1 proposed API 26 but owner confirmation is pending.
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0-synthetic"
        testInstrumentationRunner = "android.test.InstrumentationTestRunner"

        ndk {
            abiFilters.add("arm64-v8a")
        }
    }

    if (signingPropertiesFile.isFile) {
        signingConfigs.create("indoRoleplayDebug") {
            storeFile = rootProject.file(signingProperties.getProperty("storeFile"))
            storePassword = signingProperties.getProperty("storePassword")
            keyAlias = signingProperties.getProperty("keyAlias")
            keyPassword = signingProperties.getProperty("keyPassword")
        }
        buildTypes.getByName("debug").signingConfig = signingConfigs.getByName("indoRoleplayDebug")
    }

    sourceSets.getByName("main").java.apply {
        srcDir("../host/runtimebridge")
        srcDir("../host/androidsurface")
        srcDir("../host/nativeruntime")
        srcDir(File(engineIntegrationDir, "java"))
    }
    if (runtimeAbiDirectory != null) {
        sourceSets.getByName("main").jniLibs.srcDir(runtimeAbiDirectory)
    }
    sourceSets.getByName("androidTest").java.srcDir(File(engineIntegrationDir, "androidTest"))
    sourceSets.getByName("androidTest").jniLibs.srcDir(nativeHarnessJniLibs.get().asFile)

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

val configureAndroidTestNativeHarness = tasks.register<Exec>("configureAndroidTestNativeHarness") {
    inputs.dir(nativeHarnessSource)
    outputs.file(nativeHarnessBuild.map { it.file("Makefile") })
    doFirst {
        require(nativeHarnessCmake.isFile) {
            "Android test JNI harness requires CMake $nativeHarnessCmakeVersion at $nativeHarnessCmake"
        }
        require(File(nativeHarnessNdk, "build/cmake/android.toolchain.cmake").isFile) {
            "Android test JNI harness requires NDK $nativeHarnessNdkVersion at $nativeHarnessNdk"
        }
    }
    commandLine(
        nativeHarnessCmake.absolutePath,
        "-S", nativeHarnessSource.absolutePath,
        "-B", nativeHarnessBuild.get().asFile.absolutePath,
        "-DCMAKE_TOOLCHAIN_FILE=${File(nativeHarnessNdk, "build/cmake/android.toolchain.cmake").absolutePath}",
        "-DANDROID_ABI=$nativeHarnessAbi",
        "-DANDROID_PLATFORM=android-26",
        "-DANDROID_STL=c++_static",
        "-DCMAKE_BUILD_TYPE=Debug",
        "-DCMAKE_LIBRARY_OUTPUT_DIRECTORY=${nativeHarnessOutput.get().asFile.absolutePath}"
    )
}

val buildAndroidTestNativeHarness = tasks.register<Exec>("buildAndroidTestNativeHarness") {
    dependsOn(configureAndroidTestNativeHarness)
    inputs.dir(nativeHarnessSource)
    outputs.dir(nativeHarnessOutput)
    commandLine(nativeHarnessCmake.absolutePath, "--build", nativeHarnessBuild.get().asFile.absolutePath,
        "--config", "Debug")
}

val stageAndroidTestNativeHarness = tasks.register<Sync>("stageAndroidTestNativeHarness") {
    dependsOn(buildAndroidTestNativeHarness)
    val output = nativeHarnessOutput.get().asFile
    from(output.resolve("libirp_jni_dependency.so"))
    from(output.resolve("libirp_jni_harness.so"))
    from(output.resolve("libirp_missing_dependency_probe.so"))
    from(output.resolve("libirp_missing_jni_symbol.so"))
    from(output.resolve("libirp_jni_load_failure.so"))
    into(nativeHarnessJniLibs.map { it.dir(nativeHarnessAbi) })
    doLast {
        val staged = destinationDir.listFiles()?.map { it.name }?.toSet().orEmpty()
        val expected = setOf(
            "libirp_jni_dependency.so",
            "libirp_jni_harness.so",
            "libirp_missing_dependency_probe.so",
            "libirp_missing_jni_symbol.so",
            "libirp_jni_load_failure.so"
        )
        check(staged == expected) { "Unexpected Android test JNI fixture set: $staged" }
        check("libirp_missing_provider.so" !in staged) {
            "The intentionally omitted dependency provider must never be packaged"
        }
    }
}

tasks.configureEach {
    if (name.contains("DebugAndroidTest")
            && (name.endsWith("JniLibFolders") || name.endsWith("NativeLibs"))) {
        dependsOn(stageAndroidTestNativeHarness)
    }
}

tasks.withType<org.gradle.api.tasks.compile.JavaCompile>().configureEach {
    exclude(
        "**/RuntimeBridgeContractTest.java",
        "**/SurfaceLifetimeRegistryTest.java",
        "**/SurfaceTeardownControllerTest.java",
        "**/RuntimeDependencyPackageTest.java"
    )
}

if (runtimeAbiDirectory != null) {
    val validatorClasses = layout.buildDirectory.dir("runtime-dependency-validator")
    val compileRuntimeDependencyValidator = tasks.register<JavaCompile>("compileRuntimeDependencyValidator") {
        source(rootProject.file("host/nativeruntime/RuntimeDependencyPackage.java"))
        classpath = files()
        destinationDirectory.set(validatorClasses)
        options.release.set(17)
    }
    val validateRuntimeDependencyPackage = tasks.register<JavaExec>("validateRuntimeDependencyPackage") {
        dependsOn(compileRuntimeDependencyValidator)
        classpath = files(validatorClasses)
        mainClass.set("host.nativeruntime.RuntimeDependencyPackage")
        args(runtimeAbiDirectory.absolutePath)
    }
    tasks.configureEach {
        if (name.startsWith("merge") && name.endsWith("NativeLibs")) {
            dependsOn(validateRuntimeDependencyPackage)
        }
    }
}

dependencies {
    androidTestCompileOnly(files(
        File(androidSdkRoot, "platforms/android-37.0/optional/android.test.base.jar"),
        File(androidSdkRoot, "platforms/android-37.0/optional/android.test.runner.jar")
    ))
}
