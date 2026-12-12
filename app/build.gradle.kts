import java.util.Properties
import java.io.File

plugins {
    id("com.android.application")
}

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
        srcDir("../../indoroleplay-gta-android-engine/android-integration/java")
    }
    sourceSets.getByName("androidTest").java.srcDir(
        "../../indoroleplay-gta-android-engine/android-integration/androidTest"
    )

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

tasks.withType<org.gradle.api.tasks.compile.JavaCompile>().configureEach {
    exclude(
        "**/RuntimeBridgeContractTest.java",
        "**/SurfaceLifetimeRegistryTest.java",
        "**/SurfaceTeardownControllerTest.java"
    )
}

dependencies {
    androidTestCompileOnly(files(
        File(androidSdkRoot, "platforms/android-37.0/optional/android.test.base.jar"),
        File(androidSdkRoot, "platforms/android-37.0/optional/android.test.runner.jar")
    ))
}
