import CoreImage.CIFilterBuiltins
import CryptoKit
import Foundation
import Security

enum Failure: Error { case identity, framing, file }

extension Data {
  var hex: String { map { String(format: "%02x", $0) }.joined() }
  var framed: Data {
    var n = UInt32(count).bigEndian
    return Data(bytes: &n, count: 4) + self
  }
}

// Minimal DER for a self-signed P-256 leaf. The app stores the matching key and DER together in its private container.
private func der(_ tag: UInt8, _ bytes: Data) -> Data {
  let n = bytes.count
  let length: [UInt8] =
    n < 128 ? [UInt8(n)] : n < 256 ? [129, UInt8(n)] : [130, UInt8(n >> 8), UInt8(n & 255)]
  return Data([tag] + length) + bytes
}

final class Credentials {
  private var used = false

  // The listener serializes all attempts on the main queue.
  func consume(_ value: String?, at now: ContinuousClock.Instant = .now) -> Bool {
    guard !used, now < expires, value == token else { return false }
    used = true
    return true
  }

  func payload(host: String, port: UInt16) -> String {
    "xfer2|\(host)|\(port)|\(fingerprint)|\(token)"
  }

  func code(host: String, port: UInt16) -> CGImage? {
    let filter = CIFilter.qrCodeGenerator()
    filter.message = Data(payload(host: host, port: port).utf8)
    filter.correctionLevel = "M"
    guard let image = filter.outputImage else { return nil }
    return image.cgImage ?? CIContext().createCGImage(image, from: image.extent)
  }

  let identity: SecIdentity
  let fingerprint: String
  private(set) var token = ""
  private(set) var expires = ContinuousClock.now

  func rotate() {
    used = false
    expires = .now + .seconds(300)
    token = Self.random()
  }

  static func random() -> String {
    SymmetricKey(size: .bits256).withUnsafeBytes { Data($0).hex }
  }

  private struct Saved: Codable {
    let key: Data
    let certificate: Data
  }

  init(storage: URL? = nil) throws {
    let signing: P256.Signing.PrivateKey
    let bytes: Data
    if let storage, FileManager.default.fileExists(atPath: storage.path) {
      let saved = try JSONDecoder().decode(Saved.self, from: Data(contentsOf: storage))
      signing = try P256.Signing.PrivateKey(rawRepresentation: saved.key)
      bytes = saved.certificate
    } else {
      signing = P256.Signing.PrivateKey()
      bytes = try Self.certificate(signing)
      if let storage {
        let saved = Saved(key: signing.rawRepresentation, certificate: bytes)
        let data = try JSONEncoder().encode(saved)
        guard
          FileManager.default.createFile(
            atPath: storage.path, contents: data,
            attributes: [.posixPermissions: 0o600])
        else { throw Failure.identity }
      }
    }
    let attrs =
      [
        kSecAttrKeyType: kSecAttrKeyTypeECSECPrimeRandom, kSecAttrKeyClass: kSecAttrKeyClassPrivate,
        kSecAttrKeySizeInBits: 256,
      ] as CFDictionary
    guard let key = SecKeyCreateWithData(signing.x963Representation as CFData, attrs, nil) else {
      throw Failure.identity
    }
    guard let cert = SecCertificateCreateWithData(nil, bytes as CFData),
      let id = SecIdentityCreate(nil, cert, key)
    else { throw Failure.identity }
    identity = id
    fingerprint = Data(SHA256.hash(data: bytes)).hex
    rotate()
  }

  private static func certificate(_ signing: P256.Signing.PrivateKey) throws -> Data {
    let point = signing.publicKey.x963Representation

    let algorithm = der(48, der(6, Data([42, 134, 72, 206, 61, 4, 3, 2])))
    let name = der(48, der(49, der(48, der(6, Data([85, 4, 3])) + der(12, Data("Xfer".utf8)))))
    let fmt = DateFormatter()
    fmt.locale = Locale(identifier: "en_US_POSIX")
    fmt.timeZone = TimeZone(secondsFromGMT: 0)
    fmt.dateFormat = "yyMMddHHmmss'Z'"
    func date(_ offset: Double) -> Data {
      der(23, Data(fmt.string(from: Date(timeIntervalSinceNow: offset)).utf8))
    }
    let spki = der(
      48,
      der(
        48,
        der(6, Data([42, 134, 72, 206, 61, 2, 1])) + der(6, Data([42, 134, 72, 206, 61, 3, 1, 7])))
        + der(3, Data([0]) + point))
    let serial = der(2, Data([1]) + Data(SHA256.hash(data: point).prefix(15)))
    let body = der(
      48, serial + algorithm + name + der(48, date(-300) + date(20 * 365 * 86400)) + name + spki)
    let signature = try signing.signature(for: body).derRepresentation
    return der(48, body + algorithm + der(3, Data([0]) + signature))
  }
}

// Signatures bind the phone key to this Mac and this one TLS connection's challenge.
func verifiedPhone(_ hello: [String: Any], pin: String, nonce: String) -> String? {
  guard hello["v"] as? Int == 2, let key = hello["key"] as? String,
    let bytes = Data(base64Encoded: key),
    let phone = try? P256.Signing.PublicKey(derRepresentation: bytes),
    let proof = hello["proof"] as? String, let signature = Data(base64Encoded: proof),
    let parsed = try? P256.Signing.ECDSASignature(derRepresentation: signature),
    phone.isValidSignature(parsed, for: Data("xfer2|\(pin)|\(nonce)".utf8))
  else { return nil }
  return Data(SHA256.hash(data: phone.x963Representation)).hex
}
