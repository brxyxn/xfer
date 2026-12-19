import Foundation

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
    second.channel.continuation.yield(["type": "result", "ok": true])
    while second.messages.count < 4 { await Task.yield() }
    precondition(
      b.transfers[0].state == .sent && b.transfers[1].state == .failed("Can’t read file"))
    precondition(b.transfers[2].state == .sending)
    second.channel.continuation.yield(["type": "reject", "reason": "Full"])
    while b.transfers[2].state == .sending { await Task.yield() }
    precondition(b.transfers[2].state == .failed("Full"))
    replacement.channel.continuation.yield(["type": "result", "ok": true])
    while replacement.messages.count < 4 { await Task.yield() }
    a.cancel(retry)
    replacement.channel.continuation.yield(["type": "accept"])
    while replacement.messages.count < 5 { await Task.yield() }
    precondition(replacement.messages.last?["type"] as? String == "cancel")
    replacement.channel.continuation.yield(["type": "result", "ok": false])
    while retry.state != .cancelled { await Task.yield() }
    precondition(a.online && b.online && resumed.state == .sent)
    a.reset()
    b.reset()
    await two.value
    await reconnect.value
    print("Independent transfers and same-device reconnection verified")
  }
}
