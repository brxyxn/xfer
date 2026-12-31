# Xfer v2

“Mac” below means the computer. The Windows app implements the same role, with the same messages and
service names. The `mac` field of `paired` carries the PC’s name.

Each QR contains ASCII `xfer2|IPv4|port|pin|token`. The decimal port belongs to one interface-bound listener. The pin is the SHA-256 digest of the Mac’s DER certificate. The token is 32 random bytes. Both are lowercase hexadecimal. One phone can consume each code within 300 seconds. Closing, refreshing or consuming the QR invalidates it without interrupting other sessions.

The Mac stores its P-256 private key and certificate in an owner-only file under the app container’s Application Support directory. On Windows they are encrypted for the current account with DPAPI in `%LOCALAPPDATA%\Xfer`. It advertises `_xfer._tcp` with instance name `Xfer-` plus the first 24 characters of the pin. Android tries the last address, then resolves the service on Wi-Fi. Every endpoint must be directly routed. The full saved pin is checked during TLS 1.3 setup before anything is signed or sent.

Android generates one P-256 signing key per Mac in Android Keystore. The phone signs the UTF-8 bytes of `xfer2|pin|nonce` using SHA256withECDSA. The Mac generates a new random 32-byte lowercase hex nonce for each connection. The key is Base64 DER SubjectPublicKeyInfo and proof is a Base64 DER signature. The Mac identifies each phone by SHA-256 of the uncompressed X9.63 public key and remembers its display name. A valid QR token is required to add a key. A verified resume replaces only that key’s previous connection.

Every frame starts with a four-byte unsigned big-endian payload length. A control payload is a UTF-8 JSON object of 1 to 8192 bytes. Each row below lists the required value of the JSON `type` field, followed by additional fields. Binary frames have no JSON wrapper.

| Direction | Frame | Meaning |
|---|---|---|
| Mac → phone | challenge | nonce |
| Phone → Mac | pair or resume | Integer v = 2, key, proof, device, manual flag, token for pair only |
| Mac → phone | paired | mac display name, chosen in the computer’s settings or its system name. expired, forgotten or paused ends the attempt instead |
| Mac → phone | offer | Basename name and nonnegative signed 64-bit byte count size |
| Phone → Mac | accept or reject | Rejection includes reason and returns to idle |
| Mac → phone | Binary | Zero or more chunks of 1 through 262144 bytes |
| Mac → phone | Empty frame | End of chunks, including for empty files |
| Mac → phone | end or cancel | end carries lowercase hexadecimal sha256 over file bytes. cancel carries reason |
| Phone → Mac | result | Boolean ok and a reason string. Success follows verification, close and publication |

Only one offer may be outstanding per phone. Wait for result or rejection before the next offer. A receiver-side write failure drains the remaining frames before returning failure. A broken connection, oversized length, unexpected message or excess file data aborts the session. The receiver deletes unpublished MediaStore entries on failure. If the OS kills the process outright, MediaStore may retain hidden pending rows until expiry.

## Android uploads

A Mac that supports uploads includes the boolean `upload: true` in its challenge. Android opens a
separate connection to the same listener and sends a v2 `upload` hello with the existing key and
nonce proof. Uploads require a known, unpaused phone. The Mac responds with `uploadReady`, or ends
the attempt with `forgotten`, `paused`, `busy`, or `unavailable`. An unavailable destination includes
a reason. Older peers continue using the original pairing and download flow.

After `uploadReady` the existing offer, accept/reject, chunks, empty frame, end/cancel, and result
sequence runs with the sender and receiver reversed. Send one file at a time and wait for its result
or rejection before offering another. Android sends `done` to close a finished batch. Success means
the Mac published the verified file. If the acknowledgment is lost, check the Mac before resending.

## Android phone sessions

While **Receive from phone** is open, the receiver advertises its model over Wi-Fi DNS-SD
(`_xfer-phone._tcp`) with a `pin` TXT field containing the lowercase SHA-256 hex digest of its
DER certificate. The sender connects over directly routed IPv4 and checks the advertised pin
during TLS 1.3 setup. Discovery is unauthenticated. The users must also compare the code.

Both endpoints send a framed `phone` control with integer `v = 1` and a `device` display name.
Each derives four bytes from the TLS exporter with label `EXPORTER-Xfer-phone-v1` and no context.
Interpret as unsigned big-endian, take modulo 1,000,000 and display six decimal digits including
leading zeros. Never send the digits over the connection or log them.

Each side sends `confirm` on local approval, or `decline` on rejection or a 60-second prompt timeout.
Both approvals are required before the sender starts the existing upload offer sequence. Any other
frame during confirmation ends the connection. The receiver stops advertising on connection and
serves only that batch, ending on `done` or disconnect. No Mac pairing messages or saved phone
authorizations are involved.
