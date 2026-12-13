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

val runtimeRoot = providers.gradleProperty("indoroleplayRuntimeDir").orNull?.let { value ->
    val candidate = File(value)
    require(candidate.isAbsolute) {
        "indoroleplayRuntimeDir must be an absolute path to a runtime package root"
    }
    candidate.canonicalFile
}
val runtimeAbiDirectory = runtimeRoot?.resolve("arm64-v8a")

val signingPropertiesFile = rootProject.file(".local/indoroleplay-signing.properties")
val androidSdkRoot = System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT")
    ?: error("ANDROID_HOME or ANDROID_SDK_ROOT must identify the installed SDK")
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

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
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
