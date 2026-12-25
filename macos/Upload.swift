import CryptoKit
import SwiftUI

@MainActor final class ReceiveFolder: ObservableObject {
  private let key = "receiveFolderBookmark"
  @Published var label = UserDefaults.standard.data(forKey: "receiveFolderBookmark") == nil
    ? "Downloads/Xfer" : "Custom folder"
  @Published var error = ""

  func choose() {
    let panel = NSOpenPanel()
    panel.canChooseFiles = false
    panel.canChooseDirectories = true
    guard panel.runModal() == .OK, let url = panel.url else { return }
    do {
      let data = try url.bookmarkData(options: .withSecurityScope)
      UserDefaults.standard.set(data, forKey: key)
      label = url.path
      error = ""
    } catch { self.error = "Couldn’t save folder access." }
  }

  func useDefault() {
    UserDefaults.standard.removeObject(forKey: key)
    label = "Downloads/Xfer"
    error = ""
  }

  func access() throws -> (URL, Bool) {
    if let data = UserDefaults.standard.data(forKey: key) {
      var stale = false
      let url = try URL(resolvingBookmarkData: data, options: [.withSecurityScope, .withoutUI],
                        relativeTo: nil, bookmarkDataIsStale: &stale)
      guard url.startAccessingSecurityScopedResource() else { throw Failure.file }
      if stale, let refreshed = try? url.bookmarkData(options: .withSecurityScope) {
        UserDefaults.standard.set(refreshed, forKey: key)
      }
      label = url.path
      return (url, true)
    }
    let downloads = try FileManager.default.url(for: .downloadsDirectory, in: .userDomainMask,
                                                appropriateFor: nil, create: false)
    let url = downloads.appendingPathComponent("Xfer", isDirectory: true)
    try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
    return (url, false)
  }

  func open() {
    do {
      let (url, scoped) = try access()
      defer { if scoped { url.stopAccessingSecurityScopedResource() } }
      error = NSWorkspace.shared.open(url) ? "" : "Couldn’t open the receive folder."
    } catch { self.error = "Choose the receive folder again or use the default." }
  }
}

struct ReceiveFolderSettings: View {
  @ObservedObject var folder: ReceiveFolder
  var body: some View {
    Section("Receive folder") {
      Text(folder.label).lineLimit(1)
      HStack {
        Button("Choose Folder…") { folder.choose() }
        Button("Use Default") { folder.useDefault() }
        Button("Open Receive Folder") { folder.open() }
      }
      if !folder.error.isEmpty { Text(folder.error) }
    }
  }
}

protocol UploadConnection {
  func send(_ message: Message) async throws
  func message() async throws -> Message
  func read(_ n: Int) async throws -> Data
}

extension Wire: UploadConnection {}

@MainActor func receiveUpload(_ wire: any UploadConnection, device: Device, folder: ReceiveFolder) async throws {
  let directory: URL
  let scoped: Bool
  do { (directory, scoped) = try folder.access() }
  catch {
    let reason = "Open Mac settings and choose the receive folder again or use the default."
    folder.error = reason
    try await wire.send(["type": "unavailable", "reason": reason])
    return
  }
  defer { if scoped { directory.stopAccessingSecurityScopedResource() } }
  try await receiveUpload(wire, device: device, directory: directory)
}

@MainActor func receiveUpload(_ wire: any UploadConnection, device: Device, directory: URL) async throws {
  device.receiving = true
  defer { device.receiving = false }
  try await wire.send(["type": "uploadReady"])
  while true {
    let offer = try await wire.message()
    if offer["type"] as? String == "done" { return }
    guard offer["type"] as? String == "offer", let raw = offer["name"] as? String,
          let size = offer["size"] as? Int64, size >= 0 else { throw Failure.framing }
    let cleaned = raw.unicodeScalars.map {
      CharacterSet.controlCharacters.contains($0) || "/\\:".unicodeScalars.contains($0) ? "_" : String($0)
    }.joined().trimmingCharacters(in: CharacterSet.whitespacesAndNewlines.union(CharacterSet(charactersIn: ".")))
    let name = cleaned.isEmpty ? "received" : String(decoding: cleaned.utf8.prefix(180), as: UTF8.self)
    let temp = directory.appendingPathComponent(".xfer-\(UUID().uuidString).partial")
    guard FileManager.default.createFile(atPath: temp.path, contents: nil,
          attributes: [.posixPermissions: 0o600]) else {
      try await wire.send(["type": "reject", "reason": "Cannot write to the receive folder."])
      continue
    }
    defer { try? FileManager.default.removeItem(at: temp) }
    guard let file = try? FileHandle(forWritingTo: temp) else {
      try await wire.send(["type": "reject", "reason": "Cannot open the temporary file."])
      continue
    }
    defer { try? file.close() }
    device.received = "Receiving \(name)…"
    var finished = false
    defer { if !finished { device.finishReceive("Interrupted · \(name)") } }
    try await wire.send(["type": "accept"])
    var hash = SHA256()
    var count: Int64 = 0
    var writeFailed = false
    var updated = Date.distantPast
    while true {
      let length = try await wire.read(4).reduce(0) { ($0 << 8) | Int($1) }
      if length == 0 { break }
      guard length <= 262144, length <= size - count else { throw Failure.framing }
      let bytes = try await wire.read(length)
      count += Int64(length)
      hash.update(data: bytes)
      do { if !writeFailed { try file.write(contentsOf: bytes) } }
      catch { writeFailed = true }
      if Date().timeIntervalSince(updated) > 0.2 {
        updated = Date()
        device.received = "Receiving \(name) · \(Int(Double(count) / Double(max(1, size)) * 100))%"
      }
    }
    let end = try await wire.message()
    var reason = ""
    switch end["type"] as? String {
    case "cancel": reason = "Cancelled or Android could not read the file."
    case "end":
      if writeFailed { reason = "Write failed. Check Mac storage." }
      else if count != size || Data(hash.finalize()).hex != end["sha256"] as? String {
        reason = "File verification failed."
      }
    default: throw Failure.framing
    }
    if reason.isEmpty {
      do {
        try file.synchronize()
        try file.close()
        try publishUpload(temp, name: name, in: directory)
      } catch { reason = "Couldn’t save the file. Check the receive folder and free storage." }
    }
    finished = true
    device.finishReceive(reason.isEmpty ? "Received \(name)" : "\(name) · \(reason)")
    try await wire.send(["type": "result", "ok": reason.isEmpty, "reason": reason])
  }
}

func publishUpload(_ temp: URL, name: String, in directory: URL) throws {
  let ext = (name as NSString).pathExtension
  let stem = (name as NSString).deletingPathExtension
  for index in 0..<10000 {
    let candidate = index == 0 ? name : "\(stem) (\(index))" + (ext.isEmpty ? "" : ".\(ext)")
    let target = directory.appendingPathComponent(candidate)
    if renamex_np(temp.path, target.path, UInt32(RENAME_EXCL)) == 0 { return }
    guard errno == EEXIST else { throw Failure.file }
  }
  throw Failure.file
}
