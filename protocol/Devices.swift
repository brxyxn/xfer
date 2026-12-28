import Foundation
import CryptoKit

// Use the real file stream and per-device state with in-memory phone endpoints.
final class Phone: DeviceConnection {
  let channel = AsyncStream<Message>.makeStream()
  lazy var replies = channel.stream.makeAsyncIterator()
  var messages = [Message]()
  var data = Data()
  func send(_ message: Message) async throws { await MainActor.run { messages.append(message) } }
  func write(_ bytes: Data) async throws { data.append(bytes) }
  func message() async throws -> Message {
    guard let reply = await replies.next() else { throw Failure.framing }
    return reply
  }
  func close() { channel.continuation.finish() }
  func onLoss(_ action: @escaping @MainActor () -> Void) {}
}

@main struct Check {
  @MainActor static func main() async throws {
    let a = Device(id: "a", name: "Pixel")
    let b = Device(id: "b", name: "Pixel")
    let first = Phone()
    let second = Phone()
    let replacement = Phone()
    let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: url) }
    let bytes = Data(repeating: 1, count: 262150)
    try bytes.write(to: url)
    let one = Task { try? await a.connect(first, mac: "Mac") }
    let two = Task { try? await b.connect(second, mac: "Mac") }
    while !a.online || !b.online { await Task.yield() }
    a.enqueue([url, url])
    b.enqueue([url, url, url.deletingLastPathComponent(), url])
    let interrupted = a.transfers[0]
    let resumed = a.transfers[1]
    let cancelled = b.transfers[1]
    b.cancel(cancelled)
    precondition(cancelled.state == .cancelled)
    b.dismiss(cancelled)
    while first.messages.count < 2 || second.messages.count < 2 { await Task.yield() }
    let reconnect = Task { try? await a.connect(replacement, mac: "Mac") }
    await one.value
    while replacement.messages.count < 2 { await Task.yield() }
    precondition(interrupted.state == .failed("Interrupted") && resumed.state == .sending)
    precondition(b.transfers[0].state == .sending && b.online)
    a.retry(interrupted)
    let retry = a.transfers[1]
    precondition(retry.state == .queued)
    second.channel.continuation.yield(["type": "accept"])
    replacement.channel.continuation.yield(["type": "accept"])
    while replacement.messages.count < 3 || second.messages.count < 3 { await Task.yield() }
    precondition(first.data.isEmpty && second.data == bytes && replacement.data == bytes)
    precondition(resumed.progress == 1 && resumed.state == .verifying && retry.state == .queued)
    b.peer = "Work Pixel"
    second.channel.continuation.yield(["type": "result", "ok": true])
    while second.messages.count < 4 { await Task.yield() }
    precondition(
      b.transfers[0].state == .sent && b.transfers[1].state == .failed("Can’t read file"))
    precondition(b.transfers[2].state == .sending)
    second.channel.continuation.yield(["type": "reject", "reason": "Full"])
    while b.transfers[2].state == .sending { await Task.yield() }
    precondition(b.transfers[2].state == .failed("Full"))
    b.peer = "Renamed Pixel"
    precondition(b.transfers[0].recipient == "Work Pixel" && b.transfers[2].recipient == nil)
    replacement.channel.continuation.yield(["type": "result", "ok": true])
    while replacement.messages.count < 4 { await Task.yield() }
    a.cancel(retry)
    replacement.channel.continuation.yield(["type": "accept"])
    while replacement.messages.count < 5 { await Task.yield() }
    precondition(replacement.messages.last?["type"] as? String == "cancel")
    replacement.channel.continuation.yield(["type": "result", "ok": false])
    while retry.state != .cancelled { await Task.yield() }
    precondition(a.online && b.online && resumed.state == .sent)
    precondition(resumed.recipient == "Pixel" && retry.recipient == nil)
    try await checkUploads(a)
    a.reset()
    b.reset()
    await two.value
    await reconnect.value
    print("Independent transfers and same-device reconnection verified")
  }
}

private final class UploadPhone: UploadConnection {
  var controls: [Message]
  var chunks: [Data]
  var replies: [Message] = []
  init(_ controls: [Message], _ chunks: [Data]) {
    self.controls = controls
    self.chunks = chunks
  }
  func send(_ message: Message) async throws { replies.append(message) }
  func message() async throws -> Message {
    guard !controls.isEmpty else { throw Failure.framing }
    return controls.removeFirst()
  }
  func read(_ n: Int) async throws -> Data {
    guard !chunks.isEmpty, chunks[0].count == n else { throw Failure.framing }
    return chunks.removeFirst()
  }
}

@MainActor private func checkUploads(_ device: Device) async throws {
  let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
  try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: false)
  defer { try? FileManager.default.removeItem(at: directory) }
  let body = Data("abc".utf8)
  let offer: Message = ["type": "offer", "name": "../file.txt", "size": Int64(body.count)]
  let end: Message = ["type": "end", "sha256": Data(SHA256.hash(data: body)).hex]
  let corrupt: Message = ["type": "end", "sha256": "bad"]
  let chunks = [Data([0, 0, 0, 3]), body, Data(repeating: 0, count: 4)]
  let phone = UploadPhone([offer, end, offer, end, offer, corrupt, ["type": "done"]],
                          chunks + chunks + chunks)
  try await receiveUpload(phone, device: device, directory: directory)
  let published = try FileManager.default.contentsOfDirectory(atPath: directory.path)
  precondition(Set(published) == ["_file.txt", "_file (1).txt"])
  let received = try Data(contentsOf: directory.appendingPathComponent("_file.txt"))
  precondition(received == body && device.online)
  let results = phone.replies.filter { $0["type"] as? String == "result" }
  precondition(results.compactMap { $0["ok"] as? Bool } == [true, true, false])
  for bytes in [Data([0, 0, 0, 4]), Data([0, 0, 0, 3])] {
    let interrupted = UploadPhone([offer], [bytes])
    do {
      try await receiveUpload(interrupted, device: device, directory: directory)
      preconditionFailure("Expected excess bytes or interrupted body")
    } catch Failure.framing {}
    let remaining = try FileManager.default.contentsOfDirectory(atPath: directory.path)
    precondition(Set(remaining) == Set(published))
  }
  print("Upload verification, publication, and interrupted file cleanup verified")
}
