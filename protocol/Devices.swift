import Foundation

// Use the real file stream and per-device state with in-memory phone endpoints.
final class Phone: DeviceConnection {
  let channel = AsyncStream<Message>.makeStream()
  lazy var replies = channel.stream.makeAsyncIterator()
  var messages = [Message]()
  var data = Data()
  func send(_ message: Message) async throws { messages.append(message) }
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
    a.select(url)
    b.select(url)
    while first.messages.count < 2 || second.messages.count < 2 { await Task.yield() }
    let reconnect = Task { try? await a.connect(replacement, mac: "Mac") }
    await one.value
    while !a.online { await Task.yield() }
    precondition(a.retry == url && b.pending == url && b.online)
    a.select(url)
    while replacement.messages.count < 2 { await Task.yield() }
    second.channel.continuation.yield(["type": "accept"])
    replacement.channel.continuation.yield(["type": "accept"])
    while !a.awaitingResult || !b.awaitingResult { await Task.yield() }
    precondition(first.data.isEmpty && second.data == bytes && replacement.data == bytes)
    a.reset()
    second.channel.continuation.yield(["type": "result", "ok": true])
    while b.pending != nil { await Task.yield() }
    precondition(b.online && b.retry == nil && b.note.hasPrefix("Sent "))
    b.reset()
    await two.value
    await reconnect.value
    print("Independent transfers and same-device reconnection verified")
  }
}
