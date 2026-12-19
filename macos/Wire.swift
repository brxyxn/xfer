import CryptoKit
import Foundation
import Network

typealias Message = [String: Any]

protocol DeviceConnection: AnyObject {
  func message() async throws -> Message
  func send(_ message: Message) async throws
  func write(_ bytes: Data) async throws
  func close()
  func onLoss(_ action: @escaping @MainActor () -> Void)
}

final class Wire: DeviceConnection {
  func close() {
    socket.viabilityUpdateHandler = nil
    socket.cancel()
  }

  func onLoss(_ action: @escaping @MainActor () -> Void) {
    socket.viabilityUpdateHandler = { good in
      if !good { MainActor.assumeIsolated { action() } }
    }
  }

  let socket: NWConnection
  var label: String { socket.endpoint.debugDescription }
  init(_ socket: NWConnection) { self.socket = socket }
  func read(_ n: Int) async throws -> Data {
    try await withCheckedThrowingContinuation { continuation in
      socket.receive(minimumIncompleteLength: n, maximumLength: n) { data, _, _, error in
        if let error {
          continuation.resume(throwing: error)
        } else if let data, data.count == n {
          continuation.resume(returning: data)
        } else {
          continuation.resume(throwing: Failure.framing)
        }
      }
    }
  }
  func message() async throws -> Message {
    let n = try await read(4).reduce(0) { ($0 << 8) | Int($1) }
    guard (1...8192).contains(n),
      let m = try JSONSerialization.jsonObject(with: await read(n)) as? Message
    else { throw Failure.framing }
    return m
  }
  func write(_ bytes: Data) async throws {
    try await withCheckedThrowingContinuation { (c: CheckedContinuation<Void, Error>) in
      socket.send(
        content: bytes.framed,
        completion: .contentProcessed { error in
          if let error { c.resume(throwing: error) } else { c.resume() }
        })
    }
  }
  func send(_ message: Message) async throws {
    try await write(JSONSerialization.data(withJSONObject: message))
  }
}

final class Source {
  let url: URL
  let scoped: Bool
  let file: FileHandle
  let size: UInt64
  init(_ path: URL) throws {
    url = path
    scoped = path.startAccessingSecurityScopedResource()
    do {
      guard try path.resourceValues(forKeys: [.isRegularFileKey]).isRegularFile == true else {
        throw Failure.file
      }
      file = try FileHandle(forReadingFrom: path)
      size = try file.seekToEnd()
      try file.seek(toOffset: 0)
    } catch {
      if scoped { path.stopAccessingSecurityScopedResource() }
      throw error
    }
  }
  deinit {
    try? file.close()
    if scoped { url.stopAccessingSecurityScopedResource() }
  }
  func next(_ length: Int) async throws -> Data {
    guard let bytes = try file.read(upToCount: length), !bytes.isEmpty else { throw Failure.file }
    return bytes
  }
}
