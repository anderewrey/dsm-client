// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

// Compiled together with the generated bindings and run on macOS. Started by bindings/smoke.sh.
import Foundation

// The constants of FakeDsm (crates/mock-nas).
let account = "user1"
let password = "p&ss=w+rd %é"
let device = "test-phone"
let otp = "123456"

final class MemoryStore: SecretStore, @unchecked Sendable {
    private let lock = NSLock()
    private var values: [String: String] = [:]
    var keys: Set<String> { lock.withLock { Set(values.keys) } }
    func get(key: String) throws -> String? { lock.withLock { values[key] } }
    func set(key: String, value: String) throws { lock.withLock { values[key] = value } }
    func remove(key: String) throws { _ = lock.withLock { values.removeValue(forKey: key) } }
}

final class Lines: Logger, @unchecked Sendable {
    private let lock = NSLock()
    private var lines: [String] = []
    private var onMain = false
    var all: [String] { lock.withLock { lines } }
    var sawMainThread: Bool { lock.withLock { onMain } }
    func log(level: LogLevel, message: String) {
        let main = pthread_main_np() != 0
        lock.withLock {
            lines.append(message)
            if main { onMain = true }
        }
    }
}

func ok(_ what: String, _ condition: Bool) {
    guard condition else {
        print("FAILED  \(what)")
        exit(1)
    }
    print("ok  \(what)")
}

func expect(_ what: String, _ matches: (DsmError) -> Bool, _ call: () async throws -> Void) async {
    do {
        try await call()
        ok("\(what): no error thrown", false)
    } catch let error as DsmError {
        ok("\(what): \(error)", matches(error))
    } catch {
        ok("\(what): unexpected \(error)", false)
    }
}

let url = ProcessInfo.processInfo.environment["MOCK_URL"]!
let store = MemoryStore()
let lines = Lines()

await expect("http is refused", { if case .InvalidUrl = $0 { true } else { false } }) {
    _ = try DsmClient(nas: "http://nas", secrets: nil, logger: nil)
}

let first = try DsmClient(nas: url, secrets: store, logger: lines)
await expect("neither an address nor an ID", { if case .InvalidUrl = $0 { true } else { false } }) {
    _ = try DsmClient(nas: "no id", secrets: nil, logger: nil)
}
ok("a QuickConnect ID waits for a call", try DsmClient(nas: "my-nas", secrets: nil, logger: nil).route() == nil)
ok("an address without https", try DsmClient(nas: "nas.example.com:5001", secrets: nil, logger: nil).route() == .direct)
ok("discover", try await first.discover().audioStationApiCount == 27)
ok("route", first.route() == .direct)
first.networkChanged()
await expect("no session", { if case .LoginRequired = $0 { true } else { false } }) {
    _ = try await first.listAlbums(offset: 0, limit: 1)
}
await expect("new device", { if case .OtpRequired = $0 { true } else { false } }) {
    try await first.login(account: account, password: password, deviceName: device, otpCode: nil, remember: true)
}
try await first.login(account: account, password: password, deviceName: device, otpCode: otp, remember: true)
ok("albums", try await first.listAlbums(offset: 0, limit: 3).total == 720)

let second = try DsmClient(nas: url, secrets: store, logger: lines)
ok("resume after a restart", try await second.resume())
ok("a folder", try await first.listFolder(folderId: "dir_514", offset: 11, limit: 3).songs.first?.fileSize == 3107331)
ok("every song", try await first.listAllSongs(offset: 0, limit: 3).total == 7642)
ok("artists", try await first.listArtists(offset: 0, limit: 3).total == 2)
ok("a cover", try first.coverUrl(of: .folder(id: "dir_485")).contains("getfoldercover&id=dir_485"))
ok("a playlist", try await first.listPlaylistSongs(playlistId: "playlist_shared_normal/3", offset: 0, limit: 10).total == 4)
let before = try second.streamUrl(songId: "music_1")
_ = try await second.listSongs(album: "end session 105", albumArtist: "", offset: 0, limit: 1)
ok("session ended and renewed", try await second.listAlbums(offset: 0, limit: 1).total == 720)
ok("new stream url", try second.streamUrl(songId: "music_1") != before)
ok("the log says so", lines.all.contains("session renewed after code 105"))
try await second.logout()
ok("logout keeps the device token only", store.keys == ["device-token/\(account)"])

// UniFFI's Swift bindings do not forward the cancellation of a Task (0.33: "Cancellation not
// supported yet"): the request goes on until it ends by itself. When this check fails, UniFFI
// supports it: expect "dropped before completion" instead, as the Kotlin test does.
let slow = try DsmClient(nas: url + "/slow", secrets: nil, logger: lines)
let task = Task { try await slow.discover() }
try await Task.sleep(nanoseconds: 500_000_000)
task.cancel()
_ = await task.result
ok("known limit: cancelling a Task does not stop the request",
   !lines.all.contains("discover: dropped before completion"))

ok("callbacks never run on the main thread", !lines.sawMainThread)
let log = lines.all.joined(separator: "\n")
ok("no secret in the log", [password, otp, "REDACTED-TOKEN", "SID-"].allSatisfy { !log.contains($0) })
