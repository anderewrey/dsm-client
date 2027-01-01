// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

plugins {
    id("com.android.application") version "8.13.0"
    id("org.jetbrains.kotlin.android") version "2.2.20"
}

// The library, built by build-library.sh.
val library = file("library")

// The Android part of the certificate verifier must have the version of the Rust crate.
val verifierVersion: String = library.resolve("Cargo.lock").let { lock ->
    if (!lock.exists()) error("dsm-client is not built: run ./build-library.sh")
    lock.readLines().dropWhile { it.trim() != "name = \"rustls-platform-verifier-android\"" }
        .first { it.startsWith("version = ") }.substringAfter('"').substringBefore('"')
}

fun setting(name: String) = providers.gradleProperty(name).get()

android {
    namespace = "io.github.anderewrey.dsmclient.app"
    compileSdk = 36

    defaultConfig {
        // Never to change: it is in what the players keep of each folder. With another one it is another app, where the user
        // logs in, picks the folders and scans them all over again.
        applicationId = "io.github.anderewrey.dsmclient"
        minSdk = 28 // The Kotlin bindings call Reference.reachabilityFence.
        targetSdk = 36
        versionCode = System.getenv("GITHUB_RUN_NUMBER")?.toInt() ?: 1
        versionName = "0.1.$versionCode"
        testInstrumentationRunner = "io.github.anderewrey.dsmclient.app.TestRunner"
        resValue("string", "app_name", setting("appName"))
        // Which code wrote a shared log.
        resValue("string", "commit", System.getenv("GITHUB_SHA")?.take(7) ?: "local")
    }

    // The key never comes near the repository. Without it, the release APK is built unsigned.
    val keystore = System.getenv("APP_KEYSTORE").orEmpty()
    if (keystore.isNotEmpty()) {
        signingConfigs.create("release") {
            storeFile = file(keystore)
            storePassword = System.getenv("APP_KEYSTORE_PASSWORD")
            keyAlias = "dsm-client"
            keyPassword = System.getenv("APP_KEYSTORE_PASSWORD")
        }
        buildTypes.getByName("release").signingConfig = signingConfigs.getByName("release")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin.compilerOptions.jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17

    sourceSets.getByName("main") {
        jniLibs.srcDir(library.resolve("jniLibs"))
        // SENSITIVE when on: the log then tells the real names of folders and files. See PlayerTrace.
        val trace = if (setting("tracePlayers").toBoolean()) "traceOn" else "traceOff"
        kotlin.srcDirs("src/main/kotlin", library.resolve("kotlin"), "src/$trace/kotlin")
    }

    // Lint cannot see that UniFFI only uses Cleaner where Android has it.
    lint.disable += "NewApi"

    // The tests run on the computer. The classes of Android give neutral values there, or do their work under Robolectric, which
    // then needs the resources of the app.
    testOptions.unitTests.isReturnDefaultValues = true
    testOptions.unitTests.isIncludeAndroidResources = true
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    // For dsm-client: UniFFI's bindings, and the certificate verifier.
    implementation("net.java.dev.jna:jna:5.17.0@aar")
    implementation("org.rustls:rustls-platform-verifier:$verifierVersion")

    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.robolectric:robolectric:4.18.1")

    // In an emulator: emulator/test.sh.
    androidTestImplementation("junit:junit:4.13.2")
}
