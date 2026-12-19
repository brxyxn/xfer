import Foundation
import Network

// Keep a small in-memory history. Never include QR payloads, filenames or peer messages.
struct Diagnostics {
  private(set) var events: [String] = []

  private let defaults: UserDefaults
  private(set) var enabled: Bool

  init(defaults: UserDefaults = .standard) {
    self.defaults = defaults
    enabled = defaults.bool(forKey: "connectionDiagnostics")
  }

  mutating func setEnabled(_ value: Bool) {
    enabled = value
    defaults.set(value, forKey: "connectionDiagnostics")
    if !value { events.removeAll() }
  }

  mutating func add(_ event: @autoclosure () -> String) {
    guard enabled else { return }
    let time = Date.now.formatted(.dateTime.hour().minute().second())
    events = Array((events + ["\(time)  \(event())"]).suffix(40))
  }

  static func describe(_ error: Error) -> String {
    if let network = error as? NWError {
      switch network {
      case .tls(let code): return "TLS error \(code)"
      case .posix(let code): return "POSIX \(code)"
      case .dns(let code): return "DNS error \(code)"
      default: return "Network error"
      }
    }
    if let failure = error as? Failure {
      switch failure {
      case .identity: return "Identity creation failed"
      case .framing: return "Incomplete or invalid frame"
      case .file: return "Source unavailable"
      }
    }
    return "Error \((error as NSError).code)"
  }
}
