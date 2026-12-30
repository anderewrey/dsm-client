// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

//! Android-only initialization.
//!
//! Certificate trust is decided by Android's own trust manager (`rustls-platform-verifier`).
//! That verifier calls into the JVM, so the app must hand it a `Context` once, before any
//! network call: `DsmAndroid.init(context)` on the Kotlin side (see `bindings/kotlin/`).

use jni::errors::ThrowRuntimeExAndDefault;
use jni::objects::{JClass, JObject};
use jni::{EnvUnowned, jni_mangle};

#[jni_mangle("io.github.anderewrey.dsmclient.DsmAndroid")]
pub fn init<'caller>(
    mut unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    context: JObject<'caller>,
) {
    unowned_env
        .with_env(|env| rustls_platform_verifier::android::init_with_env(env, context))
        .resolve::<ThrowRuntimeExAndDefault>();
}
