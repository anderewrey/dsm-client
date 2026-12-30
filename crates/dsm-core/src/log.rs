// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

//! Logging hook implemented by the app. dsm-core never logs secrets through it.

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum LogLevel {
    Debug,
    Info,
    Warn,
    Error,
}

/// Receives log lines. Called from whatever thread runs the request.
pub trait Logger: Send + Sync {
    fn log(&self, level: LogLevel, message: &str);
}
