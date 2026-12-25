# Xfer

Send files between a Mac and Android phones on a trusted local network. Scan a QR code once per phone,
then choose a phone and drop files into Xfer. Transfers run directly between devices without an
account, cloud storage or an internet connection.

**macOS 14+ · Android 14+ · IPv4 LAN**

- Send to multiple phones in parallel, one file per phone at a time.
- Reconnect using the last address or discover a changed port over Bonjour.
- Transfer over TLS 1.3 with certificate pinning and verify each file with SHA-256 before it appears
  in **Downloads/Xfer**.

> Connected phones automatically accept files from their paired Mac. Only pair Macs you trust and
> keep pairing codes private.

## Build and install

See [Releasing Xfer](docs/releases.md) for pull request checks, signing setup and tag-driven GitHub
Releases.

This repository contains source code. Build both apps from the same checkout. If upgrading from
version 1, update both apps and pair again. Run the commands below from the repository root.

### Mac app

Install the Xcode Command Line Tools, then run

```sh
./macos/build.sh
open build/Xfer.app
```

The script builds for the current Mac’s architecture and signs the app locally. You can copy it to
Applications. Allow local network access and incoming connections when prompted.

### Android app

Install JDK 17, Android SDK platform 37 and Android SDK Platform-Tools. Set `ANDROID_HOME` to your
SDK directory. The example uses the default Android Studio location on macOS. Gradle needs internet
access for the first build.

```sh
export ANDROID_HOME="$HOME/Library/Android/sdk"
./android/gradlew assembleDebug
"$ANDROID_HOME/platform-tools/adb" install -r android/build/outputs/apk/debug/*.apk
```

Use an authorized USB debugging device for the last command, or copy the debug APK to your phone and
open it with the package installer. If a previous build uses a different signing key, uninstalling
it clears its saved pairings. Allow camera access for QR scanning, notifications for the disconnect
control and local network access when requested.

## Pair and send

1. Join the same LAN. Open Xfer on the Mac and scan its QR from Android. Keep the code private. Each
   code authorizes one phone, expires after five minutes and can be replaced with **Regenerate
   code**.
2. Click **+** for another phone. Existing connections stay active. Open the device selector to
   switch phones or use the row menu to rename similar phones.
3. Check the selected phone, then drop files or click **Select files**. Files send automatically in
   order. Switch phones to start another queue in parallel. The **Files** tab lists up to 50 recent
   files in **Downloads/Xfer**. Tap a file to open it in a compatible app. If no viewer is
   installed, Xfer offers the Android share sheet.
4. On Android, open **Macs → Add Mac** and scan another Mac’s code. Tap **Switch** to change the
   active Mac or **Connect** when offline. Only one Mac can send to this phone at a time. Finish the
   current transfer before switching. On a fresh launch Android tries the last Mac. The foreground
   receiver retries brief outages, waits up to 30 seconds for Wi-Fi and falls back to **Connect** or
   a new scan. Discovery uses Bonjour and Android NSD if the saved address fails. Multicast
   filtering may prevent discovery.

**Disconnect** on the Mac pauses automatic reconnection for that phone until a manual connection or
Mac app restart. **Forget device** on the Mac revokes authorization, including any live connection.
Forgetting a Mac on Android deletes its local pairing key. Remove the old row on the Mac too if you
plan to pair again.

Mac cancellation keeps the connection available. Phone cancellation disconnects. Queued files resume
automatically when that phone reconnects. Use **Retry** to add an interrupted or cancelled file to
the end of the queue and restart it from byte zero. Queues last until you quit Xfer or forget the
phone. If an acknowledgment was lost, check Downloads first to avoid a duplicate. Published files
stay on the phone.

If pairing fails, check the Mac firewall rule for Xfer and both devices’ local network permissions.
Use a shared subnet without guest or client isolation. Xfer uses a directly connected Wi-Fi route on
Android. On Macs with several active connections, check that the selected interface belongs to the
same LAN. Internet access is unnecessary during use.

## Send from Android to Mac

In Photos, Files, or another Android app, select one or more files and choose **Share → Xfer**.
You can also open Xfer and tap **Send files to Mac**. Review the files, choose a paired Mac, and tap
**Send**. Keep Xfer running on the destination Mac and both devices on the same LAN.

The Mac saves verified files to **Downloads/Xfer** by default. Use **Settings → Receive folder**
to choose another folder, open it in Finder, or restore the default. The Mac accepts uploads from
paired Android devices while Xfer is running. Update both apps to send from Android. Existing
pairings still work.

## Development

| Directory                      | Contents                                                        |
|--------------------------------|-----------------------------------------------------------------|
| [macos](macos/)                | SwiftUI sender, device management and network listener          |
| [android](android/)            | Kotlin and Jetpack Compose receiver, discovery and file storage |
| [protocol](protocol/README.md) | Wire format, pairing, test fixtures and diagnostic scripts      |

See [Testing and troubleshooting](docs/testing.md) for the automated suite, two-phone checklist and
connection diagnostics. Redact local addresses and device identifiers before sharing logs. Never
post pairing QR codes.

## License

Xfer is distributed under the [MIT License](LICENSE). The bundled Gradle wrapper includes its own
license in the JAR.
