import CryptoKit
import Network
import SwiftUI

@MainActor final class Device: ObservableObject, Identifiable {
  let id: String
  @Published var peer: String
  @Published var online = false
  @Published var targeted = false
  @Published var renaming = false
  @Published var draft = ""
  var paused = false
  private var current: (any DeviceConnection)?
  private var busy = false
  private var cancelled = false
  @Published var pending: URL?
  @Published var retry: URL?
  @Published var note = ""
  @Published var progress = 0.0
  @Published var rate = ""
  @Published var awaitingResult = false

  init(id: String, name: String) {
    self.id = id
    peer = name
  }

  func reset(_ message: String = "") {
    online = false
    targeted = false
    current?.close()
    current = nil
    if busy {
      retry = pending
      pending = nil
    }
    busy = false
    awaitingResult = false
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
      while current === w {
        let answer = try await w.message()
        guard current === w, busy, let url = pending else { throw Failure.framing }
        if answer["type"] as? String == "reject" {
          finish(answer["reason"] as? String ?? "Phone declined file", false)
          continue
        }
        do {
          guard answer["type"] as? String == "accept", let source else { throw Failure.framing }
          try await stream(source, w)
        }
        guard current === w else { return }
        self.source = nil
        awaitingResult = true
        rate = cancelled ? "Cancelling…" : "Verifying on Android…"
        let result = try await w.message()
        guard current === w, result["type"] as? String == "result" else { throw Failure.framing }
        let ok = result["ok"] as? Bool == true
        finish(
          ok
            ? "Sent \(url.lastPathComponent)" : result["reason"] as? String ?? "Transfer cancelled",
          ok)
      }
    } catch {
      if current === w { reset("Connection lost.") }
      throw error
    }
  }

  private var source: Source?
  func select(_ url: URL) {
    guard online, pending == nil else { return }
    pending = url
    retry = nil
    progress = 0
    rate = ""
    note = ""
    offer()
  }
  func cancel() {
    if busy {
      cancelled = true
      rate = "Cancelling…"
    } else {
      pending = nil
    }
  }
  private func finish(_ message: String, _ success: Bool) {
    note = message
    retry = success ? nil : pending
    pending = nil
    source = nil
    busy = false
    awaitingResult = false
  }
  private func offer() {
    guard let url = pending, let w = current, !peer.isEmpty, !busy else { return }
    do {
      let input = try Source(url)
      source = input
      busy = true
      cancelled = false
      Task {
        do {
          try await w.send(["type": "offer", "name": url.lastPathComponent, "size": input.size])
        } catch { if current === w { reset("Disconnected.") } }
      }
    } catch { finish("Can’t read file. Choose an available local file.", false) }
  }
  private func stream(_ input: Source, _ w: any DeviceConnection) async throws {
    let activity = ProcessInfo.processInfo.beginActivity(
      options: .userInitiated, reason: "Sending file")
    defer { ProcessInfo.processInfo.endActivity(activity) }
    var hash = SHA256()
    var count: UInt64 = 0
    let start = ProcessInfo.processInfo.systemUptime
    var updated = start
    var failed = false
    while count < input.size && !cancelled && current === w {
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
        progress = Double(count) / Double(input.size)
        rate = String(
          format: "%.1f MB/s · %.0f s left", speed / 1e6, Double(input.size - count) / speed)
      }
    }
    try await w.write(Data())
    if failed || cancelled {
      try await w.send(["type": "cancel", "reason": failed ? "File unavailable" : "Cancelled"])
    } else {
      try await w.send(["type": "end", "sha256": Data(hash.finalize()).hex])
    }
  }
}
