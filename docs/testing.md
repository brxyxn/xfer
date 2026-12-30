# Testing Xfer

## Protocol tests

On macOS, install the Xcode Command Line Tools, JDK 17 and Kotlin 2.4 with `kotlinc` on your PATH. From the repository root, download the two test dependencies from Maven Central once.

```sh
mkdir -p build
curl -fL https://repo.maven.apache.org/maven2/org/json/json/20240303/json-20240303.jar -o build/json.jar
curl -fL https://repo.maven.apache.org/maven2/com/google/zxing/core/3.5.0/core-3.5.0.jar -o build/zxing.jar
```

Then run the suite offline. You can also set the variables to existing JARs.

```sh
JSON_JAR=build/json.jar ZXING_JAR=build/zxing.jar ./protocol/test.sh
```

If you use the embedded Kotlin compiler instead of the CLI, set `KOTLIN_COMPILER_CP` to its full classpath and `KOTLIN_STDLIB_JAR` to the matching standard library JAR.

The test sends generated Swift frames over a pipe into the Kotlin decoder with a 32 MiB heap. It tests independent transfer sessions with simulated phones, reconnection during transfer, persistent identity, signed challenges and replay rejection. It also checks QR decoding, certificate and token handling, empty and Unicode files, sequential frames, cancellation, incorrect hashes, a stream over 4 GiB and a frame exceeding the limit. See [the wire format](../protocol/README.md).

## Windows tests

On Windows 11 with the .NET 11 SDK, run

```powershell
dotnet run --project windows/Tests -c Release -- --large
```

This runs the app's networking code over TLS on loopback against a simulated phone. It covers
identity, pairing, replay rejection, the queue, cancellation, reconnection, uploads and unsafe file
names. `--large` adds a file over 4 GiB and needs that much free space in the temporary folder.

On a real network, repeat the checklists below with a PC in place of the Mac. Also check that the
address in Xfer's diagnostics belongs to your LAN adapter, that a phone reconnects after Xfer
restarts on a new port, and that sharing works with the window closed.

## Device acceptance checklist

These checks still require a Mac and two Android devices. Run with the router's internet uplink disconnected.

1. Pair two phones with separate codes. Confirm old and expired codes fail. Rename one, send different files simultaneously and interrupt one transfer. Verify the other completes. Restart Xfer on the Mac and verify both phones rediscover the changed port. Forget one on the Mac and confirm that only it requires another QR scan.
2. Send an empty file, a Unicode name, two different files with the same name and a file over 4 GiB without re-pairing. Confirm distinct downloads. Compare `shasum -a 256 FILE` with `adb shell sha256sum /sdcard/Download/Xfer/FILE` for simple filenames.
3. Lock the phone during transfer. Check the notification, progress and completion. Cancel from each end, interrupt Wi-Fi and remove a selected source. Confirm no incomplete file is visible, then retry. Test low storage on a test device or constrained emulator.
4. Record file size and elapsed time from acceptance to the verified acknowledgment. Divide bytes by seconds and 1,000,000 for MB/s. Repeat three times and report the median with device models, OS versions and Wi-Fi band. Compare memory use on small and large files using Activity Monitor and `adb shell dumpsys meminfo local.xfer`.

## Android-to-Mac acceptance

1. With an existing pairing, use **Share → Xfer** from Photos with one photo and from Files with
   multiple documents. Verify the selected Mac is shown and files arrive only after tapping **Send**.
   Repeat with **Send files** in Xfer.
2. Compare hashes for empty and large files. Share two files with the same name and check that both
   are preserved. Lock Android during an upload and send a file from the Mac at the same time.
3. Cancel mid-file, turn off Wi-Fi, and try a destination with insufficient space. Check for a clear
   Android result and confirm Finder shows no partial file.
4. Set a custom Mac receive folder, restart Xfer, and send again. Remove access to that folder and
   check the failure. Select **Use Default** and confirm the next batch goes to **Downloads/Xfer**.

## Connection diagnostics

Diagnostics are off by default. On each device open **Settings** and enable **Connection diagnostics**. On Mac use the gear in the window or menu bar panel, or press Command-comma. On Android tap **Settings** in the bottom navigation bar. Each app remembers its own preference. Switching off diagnostics stops collection and clears the in-memory report without disconnecting.

Start with no file queued. Expand **Connection diagnostics**, then scan with Xfer on Android. Tap **Copy diagnostics** in both apps before scanning again. The Mac displays newest events first and copies them in chronological order. Android shows elapsed milliseconds since the start of the scan attempt.

Compare the listener address, port and first 12 hex digits of the certificate fingerprint. The pin should stay the same across restarts. Discovery may update the address and port. If the Mac only shows a listener, check the phone’s permission, Wi-Fi route and TCP events. If TCP connected, look for TLS readiness, a matching certificate pin and the pairing acknowledgment. A browser or TLS probe can produce a pairing read failure because it does not send Xfer’s pairing message.

Each app retains up to 40 events in memory. Reports include local addresses and ports. They exclude tokens, raw QR data, filenames and file contents. Only share the copied text, never a screenshot containing the pairing QR code.

### Mac probes

With Xfer running, use `python3 protocol/check_tls.py` to test the local listener with a TLS 1.3 capable Python runtime. Compare the printed fingerprint with Xfer diagnostics. This probe does not pair or test connectivity from the phone.

Use `./protocol/check_tcp.sh --dry-run` to inspect the interface and filter. Running without the flag invokes `sudo tcpdump` to show connection attempts and resets on the Xfer port. Stop with Ctrl+C. If the Mac has several IPv4 addresses, set `XFER_IP` to the address shown in Xfer before running either probe.

## Android-to-Android acceptance

1. Connect two phones to the same Wi-Fi without internet. With no saved Macs, open **Receive from
   phone** on one. Verify it appears in **Nearby phones** on the other. Leave the receive screen
   and check that the listing disappears. Deny and restore local network access, then retry.
2. Select files from Xfer and from **Share → Xfer**. Compare the six digits. Decline from either
   side, wait out the one-minute prompt, or lock the receiver before both approve. No files should
   appear. Reopen the receiver for each attempt and check that the code changes.
3. Confirm on both sides, lock both screens and send empty, Unicode, duplicate-name and over-4-GiB
   files together. Check progress, per-file results, hashes and **Files** history. Verify a second
   sender cannot join the active batch.
4. Cancel from both ends in separate runs, interrupt Wi-Fi and test low storage. Confirm no partial
   downloads are visible and previous files survive. Reconnect to a saved Mac and test both directions.
