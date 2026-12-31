import CryptoKit
import Network
import SwiftUI

struct LAN: Equatable {
  let interface: NWInterface
  let host: String
}

func localNetwork(_ path: NWPath) -> LAN? {
  var head: UnsafeMutablePointer<ifaddrs>?
  guard getifaddrs(&head) == 0 else { return nil }
  defer { freeifaddrs(head) }
  var node = head
  var hosts = [String: String]()
  while let entry = node?.pointee {
    node = entry.ifa_next
    guard let addr = entry.ifa_addr, addr.pointee.sa_family == AF_INET else { continue }
    var buf = [CChar](repeating: 0, count: Int(INET_ADDRSTRLEN))
    if getnameinfo(
      addr, socklen_t(addr.pointee.sa_len), &buf, socklen_t(buf.count), nil, 0, NI_NUMERICHOST) == 0
    {
      hosts[String(cString: entry.ifa_name)] = String(cString: buf)
    }
  }
  return path.availableInterfaces.filter { [.wifi, .wiredEthernet].contains($0.type) }.compactMap {
    interface in hosts[interface.name].map { LAN(interface: interface, host: $0) }
  }.first
}

@MainActor final class Sender: ObservableObject {
  @Published private(set) var diagnostics = Diagnostics()
  @Published var qr: NSImage?
  @Published var selectedID: String?
  var selected: Device? { devices.first { $0.id == selectedID } ?? devices.first }
  @Published var devices = [Device]()
  @Published var note = ""
  let receiveFolder = ReceiveFolder()
  static var defaultName: String { Host.current().localizedName ?? "Mac" }
  /// The name phones show for this Mac. Empty means the system name.
  @Published private(set) var deviceName =
    UserDefaults.standard.string(forKey: "deviceName") ?? ""
  private var uploads = [String: Wire]()
  private var keys: Credentials?
  private var refresh: Task<Void, Never>?
  private var wantsCode = false
  private let monitor = NWPathMonitor()
  private var listener: NWListener?
  private var candidates = [ObjectIdentifier: Wire]()
  private var lan: LAN?
  private var listenerPin: String?
  private var generation = UUID()
  func setDiagnostics(_ enabled: Bool) {
    diagnostics.setEnabled(enabled)
    guard enabled else { return }
    if let lan, let port = listener?.port, let listenerPin {
      recordListener(lan, port, listenerPin)
    } else {
      diagnostics.add("Waiting for listener")
    }
  }

  private func recordListener(_ lan: LAN, _ port: NWEndpoint.Port, _ pin: String) {
    diagnostics.add(
      "Listening on \(lan.host):\(port.rawValue) via \(lan.interface.name) · pin \(pin)")
  }

  init() {

    let names = UserDefaults.standard.dictionary(forKey: "phones") as? [String: String] ?? [:]
    devices = names.map { Device(id: $0.key, name: $0.value) }.sorted { $0.peer < $1.peer }
    wantsCode = devices.isEmpty
    monitor.pathUpdateHandler = { path in
      Task { @MainActor in
        if self.lan != localNetwork(path) || self.listener == nil { self.reset() }
      }
    }
    monitor.start(queue: .main)
  }

  func save() {
    UserDefaults.standard.set(
      Dictionary(uniqueKeysWithValues: devices.map { ($0.id, $0.peer) }), forKey: "phones")
  }

  func setDeviceName(_ name: String) {
    let name = String(name.trimmingCharacters(in: .whitespacesAndNewlines).prefix(60))
    guard name != deviceName else { return }
    deviceName = name
    UserDefaults.standard.set(name, forKey: "deviceName")
    // Phones learn the name when they connect and reconnect by themselves after a drop.
    // One with a transfer in progress gets it on its next connection instead.
    for device in devices where device.online && device.active == nil { device.reset() }
  }

  func forget(_ device: Device) {
    disconnect(device)
    devices.removeAll { $0 === device }
    if selectedID == device.id { selectedID = devices.first(where: { $0.online })?.id }
    save()
    if devices.isEmpty { showCode() }
  }

  func disconnect(_ device: Device) {
    uploads[device.id]?.close()
    device.reset()
  }

  func hideCode() {
    wantsCode = false
    refresh?.cancel()
    qr = nil
  }

  func showCode() {
    wantsCode = true
    guard let keys, let lan, let port = listener?.port else { return }
    refresh?.cancel()
    keys.rotate()
    qr = keys.code(host: lan.host, port: port.rawValue).map { NSImage(cgImage: $0, size: .zero) }
    refresh = Task { [weak self] in
      do { try await Task.sleep(until: keys.expires, clock: .continuous) } catch { return }
      self?.showCode()
    }
  }

  func reset() {
    refresh?.cancel()
    keys = nil
    for device in devices { disconnect(device) }
    generation = UUID()
    listener?.cancel()
    listener = nil
    listenerPin = nil
    for w in candidates.values { w.socket.cancel() }
    candidates.removeAll()
    qr = nil
    note = ""
    lan = localNetwork(monitor.currentPath)
    guard let lan else {
      diagnostics.add("No local IPv4 address")
      note = "Connect to Wi-Fi or Ethernet, then retry."
      return
    }
    let epoch = generation
    do {

      let dir = try FileManager.default.url(
        for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true)
      let keys = try Credentials(storage: dir.appendingPathComponent("Xfer-identity.json"))
      self.keys = keys
      let tls = NWProtocolTLS.Options()
      guard let id = sec_identity_create(keys.identity) else { throw Failure.identity }
      sec_protocol_options_set_local_identity(tls.securityProtocolOptions, id)
      sec_protocol_options_set_min_tls_protocol_version(tls.securityProtocolOptions, .TLSv13)
      let tcp = NWProtocolTCP.Options()
      tcp.enableKeepalive = true
      tcp.keepaliveIdle = 20
      tcp.keepaliveInterval = 5
      tcp.keepaliveCount = 3
      tcp.connectionDropTime = 45
      let params = NWParameters(tls: tls, tcp: tcp)
      // Advertise the LAN address in the QR, but let Network.framework bind
      // the wildcard IPv4 listener on the selected interface only.
      params.requiredInterface = lan.interface
      (params.defaultProtocolStack.internetProtocol as? NWProtocolIP.Options)?.version = .v4
      let server = try NWListener(using: params)
      listener = server
      server.service = NWListener.Service(
        name: "Xfer-" + keys.fingerprint.prefix(24), type: "_xfer._tcp")
      server.stateUpdateHandler = { [weak server] state in
        MainActor.assumeIsolated {
          guard epoch == self.generation else { return }
          switch state {
          case .ready:
            guard let port = server?.port else { return }
            let pin = String(keys.fingerprint.prefix(12))
            self.listenerPin = pin
            self.recordListener(lan, port, pin)
            self.note = ""
            if self.wantsCode { self.showCode() }
          case .failed(let error), .waiting(let error):
            self.diagnostics.add("Listener · \(Diagnostics.describe(error))")
            self.note = "Allow incoming connections and local network access, then retry."
          default: break
          }
        }
      }
      server.newConnectionHandler = { socket in
        MainActor.assumeIsolated {
          guard epoch == self.generation, self.candidates.count < 4 else {
            self.diagnostics.add("Incoming connection declined · listener busy or replaced")
            socket.cancel()
            return
          }
          let w = Wire(socket)
          self.candidates[ObjectIdentifier(w)] = w
          self.diagnostics.add("\(w.label) · incoming TCP connection")
          socket.stateUpdateHandler = { [weak w] state in
            MainActor.assumeIsolated {
              guard let w, self.generation == epoch,
                self.candidates[ObjectIdentifier(w)] != nil
              else { return }
              switch state {
              case .ready: self.diagnostics.add("\(w.label) · TLS ready")
              case .waiting(let error), .failed(let error):
                self.diagnostics.add("\(w.label) · \(Diagnostics.describe(error))")
              default: break
              }
            }
          }
          socket.start(queue: .main)
          DispatchQueue.main.asyncAfter(deadline: .now() + 10) {
            if self.candidates.removeValue(forKey: ObjectIdentifier(w)) != nil {
              self.diagnostics.add("\(w.label) · pairing timeout after 10 s")
              socket.cancel()
            }
          }
          Task { await self.authorize(w, keys, epoch) }
        }
      }
      server.start(queue: .main)
    } catch {
      diagnostics.add("Startup · \(Diagnostics.describe(error))")
      note = "Couldn’t start secure sharing. Retry."
    }
  }

  private func authorize(_ w: Wire, _ keys: Credentials, _ epoch: UUID) async {
    let candidate = ObjectIdentifier(w)
    defer {
      candidates.removeValue(forKey: candidate)
      w.socket.cancel()
    }
    do {
      let nonce = Credentials.random()
      try await w.send(["type": "challenge", "nonce": nonce, "upload": true])
      let hello = try await w.message()
      guard epoch == generation, candidates.removeValue(forKey: candidate) != nil,
        let id = verifiedPhone(hello, pin: keys.fingerprint, nonce: nonce)
      else { return }
      let known = devices.first { $0.id == id }
      let device: Device
      switch hello["type"] as? String {
      case "pair":
        guard qr != nil, keys.consume(hello["token"] as? String) else {
          try await w.send(["type": "expired"])
          return
        }
        hideCode()
        if let known {
          device = known
        } else {
          let name = String((hello["device"] as? String ?? "").prefix(60)).trimmingCharacters(
            in: .whitespacesAndNewlines)
          device = Device(id: id, name: name.isEmpty ? "Android" : name)
          devices.append(device)
          save()
        }
      case "upload":
        guard let known else { try await w.send(["type": "forgotten"]); return }
        guard !known.paused else { try await w.send(["type": "paused"]); return }
        guard uploads[id] == nil else { try await w.send(["type": "busy"]); return }
        uploads[id] = w
        defer { uploads.removeValue(forKey: id) }
        try await receiveUpload(w, device: known, folder: receiveFolder)
        return
      case "resume":
        guard let known else {
          try await w.send(["type": "forgotten"])
          return
        }
        guard !known.paused || hello["manual"] as? Bool == true else {
          try await w.send(["type": "paused"])
          return
        }
        device = known
      default: return
      }
      diagnostics.add("\(w.label) · authorized")
      if selectedID == nil || hello["type"] as? String == "pair" { selectedID = id }
      try await device.connect(w, mac: deviceName.isEmpty ? Self.defaultName : deviceName)
    } catch {
      diagnostics.add("\(w.label) · \(Diagnostics.describe(error))")
    }
  }
}
