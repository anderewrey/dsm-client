// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

//! dsm-core: transport, discovery and session for the Synology DSM Web API.
//!
//! Unofficial; not affiliated with Synology. Pure Rust, no FFI concerns: the app-facing
//! surface lives in `dsm-ffi`.

mod auth;
mod client;
mod discovery;
mod envelope;
mod error;
mod log;
mod nas;
mod session;

pub use auth::{Credentials, SecondFactor, Secret};
pub use client::Client;
pub use discovery::{ApiInfo, ApiRegistry};
pub use error::DsmError;
pub use log::{LogLevel, Logger};
pub use nas::{Address, Locator, Nas, Route, Stage};
pub use session::{Session, SessionKeeper, Work};
