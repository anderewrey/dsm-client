// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

//! Against a fake DSM that answers as the File Station guide says: nothing here is captured.

use dsm_core::{Client, Credentials, DsmError, SecondFactor, Secret};
use dsm_filestation::{file_url, list_files};
use mock_nas::FakeDsm;

#[tokio::test]
async fn lists_and_reads_a_playlist_file() {
    let (nas, dsm) = FakeDsm::start().await;
    let apis = [dsm_filestation::APIS, dsm_audiostation::APIS].concat();
    let client = Client::new(&nas.url(), &apis, None, None).unwrap();
    let credentials = Credentials {
        account: FakeDsm::ACCOUNT.to_owned(),
        password: Secret::new(FakeDsm::PASSWORD),
        device_name: FakeDsm::DEVICE_NAME.to_owned(),
        second_factor: SecondFactor::Otp(Secret::new(FakeDsm::OTP)),
    };
    client.login(&credentials).await.unwrap();

    let folder = "/music/REDACTED-LIB_DIR-2";
    let files = list_files(&client, folder, "*.m3u,*.pls").await.unwrap();
    assert_eq!(files.len(), 1);
    assert_eq!(files[0].name, "a \"b\".m3u");
    assert_eq!(files[0].path, format!("{folder}/a \"b\".m3u"));
    assert_eq!(files[0].size(), Some(FakeDsm::PLAYLIST_FILE.len() as u64));
    assert!(
        list_files(&client, folder, "*.txt")
            .await
            .unwrap()
            .is_empty()
    );

    // Quotes inside the JSON, inside the query.
    let url = file_url(&client, &files[0].path).unwrap();
    assert!(
        url.contains("path=%5B%22%2Fmusic%2FREDACTED-LIB_DIR-2%2Fa%20%5C%22b%5C%22.m3u%22%5D&mode=%22open%22&_sid="),
        "{url}"
    );

    dsm.deny("SYNO.FileStation.List");
    let refused = list_files(&client, folder, "*.m3u").await;
    assert!(matches!(refused, Err(DsmError::PermissionDenied { .. })));
    // The music goes on.
    assert!(
        dsm_audiostation::list_folder(&client, None, 0, 3)
            .await
            .is_ok()
    );
    assert_eq!(dsm.logins().len(), 1);
}
