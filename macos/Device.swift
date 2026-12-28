import CryptoKit
import Network
import SwiftUI

@MainActor final class Transfer: ObservableObject, Identifiable {
  enum State: Equatable {
    case queued, sending, cancelling, verifying, sent
    case failed(String)
    case cancelled
  }
  let id = UUID()
  let url: URL
  fileprivate(set) var recipient: String?
  @Published fileprivate(set) var state = State.queued
  @Published fileprivate(set) var progress = 0.0
  @Published fileprivate(set) var rate = ""

  init(_ url: URL) { self.url = url }
}

@MainActor final class Device: ObservableObject, Identifiable {
  let id: String
  @Published var peer: String
  @Published var online = false
  @Published private(set) var transfers = [Transfer]()
  @Published var receiving = false
  @Published var received = ""
  @Published private(set) var receiveResults = [String]()

  func finishReceive(_ message: String) {
    received = ""
    receiveResults = Array(([message] + receiveResults).prefix(10))
  }
  var paused = false
  private var current: (any DeviceConnection)?
  @Published private(set) var active: Transfer?
  private var source: Source?
  @Published private(set) var note = ""

  init(id: String, name: String) {
    self.id = id
    peer = name
  }

  func reset(_ message: String = "") {
    online = false
    current?.close()
    current = nil
    if let active {
      active.state = active.state == .cancelling ? .cancelled : .failed("Interrupted")
    }
    active = nil
    source = nil
    note = message
  }

  func connect(_ w: any DeviceConnection, mac: String) async throws {
    reset()
    paused = false
    current = w
    w.onLoss { [weak self, weak w] in
      guard let self, let w, self.current === w else { return }
      self.reset("Network lost.")
    }

    do {
      try await w.send(["type": "paired", "mac": mac])
      guard current === w else { return }
      online = true
      advance()
      while current === w {
        let answer = try await w.message()
        guard current === w, let active else { throw Failure.framing }
        if answer["type"] as? String == "reject" {
          finish(.failed(answer["reason"] as? String ?? "Phone declined file"))
          continue
        }
        do {
          guard answer["type"] as? String == "accept", let source else { throw Failure.framing }
          try await stream(source, w, active)
        }
        guard current === w else { return }
        self.source = nil
        if active.state != .cancelling { active.state = .verifying }
        let result = try await w.message()
        guard current === w, result["type"] as? String == "result" else { throw Failure.framing }
        if result["ok"] as? Bool == true {
          active.recipient = peer
          finish(.sent)
        } else {
          finish(.failed(result["reason"] as? String ?? "Transfer failed"))
        }
      }
    } catch {
      if current === w { reset("Connection lost.") }
      throw error
    }
  }

  func enqueue(_ urls: [URL]) {
    guard online else { return }
    transfers.append(contentsOf: urls.map(Transfer.init))
    advance()
  }

  func cancel(_ item: Transfer) {
    switch item.state {
    case .queued: item.state = .cancelled
    case .sending: item.state = .cancelling
    default: break
    }
  }

  func dismiss(_ item: Transfer) {
    switch item.state {
    case .sent, .failed, .cancelled: transfers.removeAll { $0 === item }
    default: break
    }
  }

  func retry(_ item: Transfer) {
    guard online, transfers.contains(where: { $0 === item }) else { return }
    switch item.state {
    case .failed, .cancelled:
      dismiss(item)
      enqueue([item.url])
    default: break
    }
  }

  private func finish(_ outcome: Transfer.State) {
    guard let active else { return }
    active.state = active.state == .cancelling && outcome != .sent ? .cancelled : outcome
    self.active = nil
    source = nil
    advance()
  }

  // Only the head owns a file handle. Wait for its rejection or final receipt
  // before offering the next file on this connection.
  private func advance() {
    guard online, let w = current, active == nil else { return }
    for item in transfers where item.state == .queued {
      do {
        let input = try Source(item.url)
        source = input
        active = item
        item.state = .sending
        Task {
          guard current === w else { return }
          do {
            try await w.send([
              "type": "offer", "name": item.url.lastPathComponent, "size": input.size,
            ])
          } catch { if current === w { reset("Disconnected.") } }
        }
        return
      } catch { item.state = .failed("Can’t read file") }
    }
  }

  private func stream(_ input: Source, _ w: any DeviceConnection, _ item: Transfer) async throws {
    let activity = ProcessInfo.processInfo.beginActivity(
      options: .userInitiated, reason: "Sending file")
    defer { ProcessInfo.processInfo.endActivity(activity) }
    var hash = SHA256()
    var count: UInt64 = 0
    let start = ProcessInfo.processInfo.systemUptime
    var updated = start
    var failed = false
    while count < input.size && item.state == .sending && current === w {
      let data: Data
      do { data = try await input.next(Int(min(262144, input.size - count))) } catch {
        failed = true
        break
      }
      hash.update(data: data)
      try await w.write(data)
      guard current === w else { return }
      count += UInt64(data.count)
      let now = ProcessInfo.processInfo.systemUptime
      if now - updated > 0.15 || count == input.size {
        updated = now
        let speed = Double(count) / max(0.001, now - start)
        item.progress = Double(count) / Double(input.size)
        item.rate = String(
          format: "%.1f MB/s · %.0f s left", speed / 1e6, Double(input.size - count) / speed)
      }
    }
    guard current === w else { return }
    try await w.write(Data())
    guard current === w else { return }
    if failed || item.state == .cancelling {
      try await w.send(["type": "cancel", "reason": failed ? "File unavailable" : "Cancelled"])
    } else {
      item.state = .verifying
      try await w.send(["type": "end", "sha256": Data(hash.finalize()).hex])
    }
  }
}
