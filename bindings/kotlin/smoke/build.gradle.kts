// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

// Compiles the generated bindings and runs them on the JVM. Started by bindings/smoke.sh.
plugins {
    kotlin("jvm") version "2.2.20"
    application
}

val generated = providers.environmentVariable("BINDINGS_DIR")
val library = providers.environmentVariable("LIBRARY_DIR")

kotlin { sourceSets["main"].kotlin.srcDir(generated) }

dependencies {
    implementation("net.java.dev.jna:jna:5.17.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
}

application {
    mainClass = "SmokeKt"
    applicationDefaultJvmArgs = listOf("-Djna.library.path=${library.get()}")
}
