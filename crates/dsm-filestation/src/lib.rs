// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

//! The files that Audio Station does not show, such as `.m3u` playlists: only to list and read them.
//!
//! *Documented* by Synology's File Station API guide, no fixture yet (`spec/sources.md`).

use dsm_core::{Client, DsmError};
use serde::Deserialize;

const LIST: &str = "SYNO.FileStation.List";
const DOWNLOAD: &str = "SYNO.FileStation.Download";

/// The APIs used here, to be given to [`Client::new`].
pub const APIS: &[&str] = &[LIST, DOWNLOAD];

#[derive(Debug, Clone, PartialEq, Eq, Deserialize)]
pub struct File {
    pub name: String,
    /// From the shared folder, as Audio Station writes it too: `/music/…/name.m3u`.
    pub path: String,
    #[serde(default)]
    additional: Additional,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Deserialize)]
#[serde(default)]
struct Additional {
    size: Option<u64>,
}

impl File {
    /// Bytes.
    pub fn size(&self) -> Option<u64> {
        self.additional.size
    }
}

#[derive(Deserialize)]
struct FileList {
    files: Vec<File>,
}

/// Files directly in a folder whose name fits `pattern`, such as `*.m3u,*.pls`, whatever the case. All of them at once.
pub async fn list_files(
    client: &Client,
    folder_path: &str,
    pattern: &str,
) -> Result<Vec<File>, DsmError> {
    let (folder_path, pattern) = (json(folder_path), json(pattern));
    let list: FileList = client
        .call(
            LIST,
            2,
            "list",
            &[
                ("folder_path", &folder_path),
                ("pattern", &pattern),
                ("filetype", "\"file\""),
                ("additional", "[\"size\"]"),
                ("limit", "0"),
            ],
        )
        .await?;
    Ok(list.files)
}

/// URL of a file as it is on the NAS. **It contains the session id**: do not log it, store it or hand it to another app.
pub fn file_url(client: &Client, path: &str) -> Result<String, DsmError> {
    let paths = format!("[{}]", json(path));
    client
        .authenticated_url(
            DOWNLOAD,
            2,
            "download",
            &[("path", &paths), ("mode", "\"open\"")],
        )
        .map(String::from)
}

/// These APIs take their parameters as JSON.
fn json(value: &str) -> String {
    serde_json::Value::from(value).to_string()
}
