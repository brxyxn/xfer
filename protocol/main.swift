import CoreImage
import CryptoKit
import Foundation
import Security

let location = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
defer { try? FileManager.default.removeItem(at: location) }
let keys = try Credentials(storage: location)
let restored = try Credentials(storage: location)
precondition(keys.fingerprint == restored.fingerprint && keys.token != restored.token)
var phones = Set<String>()
for _ in 0..<2 {
  var ids = Set<String>()
  for index in 0..<2 {
    let hello = try JSONSerialization.jsonObject(with: Data(readLine()!.utf8)) as! [String: Any]
    let nonce = String(repeating: String(index), count: 64)
    let pin = String(repeating: "a", count: 64)
    ids.insert(verifiedPhone(hello, pin: pin, nonce: nonce)!)
    precondition(verifiedPhone(hello, pin: pin, nonce: Credentials.random()) == nil)
    precondition(verifiedPhone(hello, pin: Credentials.random(), nonce: nonce) == nil)
  }
  precondition(ids.count == 1)
  phones.formUnion(ids)
}
precondition(phones.count == 2)
let fresh = try Credentials()
precondition(keys.token != fresh.token && keys.fingerprint != fresh.fingerprint)
precondition(!keys.consume(fresh.token))
precondition(!keys.consume(keys.token, at: keys.expires))
precondition(keys.consume(keys.token) && !keys.consume(keys.token))
let prior = keys.token
keys.rotate()
precondition(!keys.consume(prior) && keys.fingerprint == restored.fingerprint)
var certificate: SecCertificate?
precondition(SecIdentityCopyCertificate(keys.identity, &certificate) == errSecSuccess)
let output = FileHandle.standardOutput
func send(_ data: Data) { output.write(data.framed) }
func message(_ fields: [String: Any]) throws {
  send(try JSONSerialization.data(withJSONObject: fields))
}
let code = keys.code(host: "192.168.0.12", port: 12345)!
let width = code.width * 6 + 60
var pixels = Data(repeating: 255, count: width * width)
pixels.withUnsafeMutableBytes { dst in
  let context = CGContext(
    data: dst.baseAddress!, width: width, height: width,
    bitsPerComponent: 8, bytesPerRow: width, space: CGColorSpaceCreateDeviceGray(),
    bitmapInfo: CGImageAlphaInfo.none.rawValue)!
  context.interpolationQuality = .none
  context.draw(code, in: CGRect(x: 30, y: 30, width: width - 60, height: width - 60))
}
send(pixels)
send(SecCertificateCopyData(certificate!) as Data)
let bytes = Data((0..<262144).map { UInt8(truncatingIfNeeded: $0) })
for (index, size) in [0, 262149, 17, 25, 4_294_967_301].enumerated() {
  try message(["type": "offer", "name": "旅 ✈.txt", "size": size])
  var digest = SHA256()
  var left = size
  while left > 0 {
    let part = bytes.prefix(min(left, bytes.count))
    send(part)
    digest.update(data: part)
    left -= part.count
  }
  send(Data())
  if index == 2 {
    try message(["type": "cancel", "reason": "Cancelled"])
  } else {
    try message(["type": "end", "sha256": index == 3 ? "invalid" : Data(digest.finalize()).hex])
  }
}
output.write(Data([0, 4, 0, 1]))
