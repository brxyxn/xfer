import SwiftUI

@main struct Xfer: App {
  @StateObject var sender = Sender()
  var body: some Scene {
    Window("Xfer", id: "main") {
      Panel(s: sender)
    }.windowResizability(.contentSize)
    Settings {
      Preferences(sender: sender)
    }
    MenuBarExtra("Xfer", systemImage: "arrow.up.doc") {
      Panel(s: sender)
      Button("Quit Xfer") { NSApp.terminate(nil) }.padding(.bottom)
    }.menuBarExtraStyle(.window)
  }
}

struct Preferences: View {
  @ObservedObject var sender: Sender
  var body: some View {
    Form {
      Section {
        Toggle(
          "Connection diagnostics",
          isOn: Binding(
            get: { sender.diagnostics.enabled }, set: { sender.setDiagnostics($0) }
          )
        ).toggleStyle(.switch)
      } footer: {
        Text(
          "Show recent connection events in Xfer. Reports may include local IP addresses and ports. Turning this off clears the report on this Mac."
        )
        .fixedSize(horizontal: false, vertical: true)
      }
    }.formStyle(.grouped).frame(width: 400, height: 180)
  }
}

struct Panel: View {
  @ObservedObject var s: Sender
  var body: some View {
    VStack(spacing: 16) {
      HStack {
        Image(systemName: "arrow.up.doc.fill").foregroundStyle(.teal)
        Text("Xfer").bold()
        Spacer()
        if !s.devices.isEmpty {
          Button {
            if s.qr == nil { s.showCode() } else { s.hideCode() }
          } label: {
            Label(
              s.qr == nil ? "Add device" : "Close code",
              systemImage: s.qr == nil ? "plus.circle" : "xmark.circle"
            ).labelStyle(.iconOnly)
          }.buttonStyle(.borderless).help(s.qr == nil ? "Add device" : "Close code")
        }
        SettingsLink {
          Label("Settings", systemImage: "gearshape").labelStyle(.iconOnly)
        }.buttonStyle(.borderless).help("Settings")
      }.font(.title2)
      if !s.note.isEmpty {
        Text(s.note)
        Button("Retry connection") { s.reset() }
      } else if let qr = s.qr {
        Image(nsImage: qr).interpolation(.none).resizable().frame(width: 260, height: 260)
          .padding(20).background(.white, in: RoundedRectangle(cornerRadius: 18))
        Text("Scan in Xfer on the same Wi-Fi").font(.headline)
        Text("One device per code · Refreshes every 5 minutes").font(.caption).foregroundStyle(
          .secondary)
        Button("Regenerate code") { s.showCode() }
      } else if s.devices.isEmpty {
        ProgressView("Starting Xfer…")
      } else {
        HStack {
          Text("My devices").font(.headline)
          Spacer()
          Button("Add device") { s.showCode() }.buttonStyle(.link)
        }
        ScrollView {
          VStack(spacing: 10) {
            ForEach(s.devices) { device in DeviceRow(device: device, sender: s) }
          }
        }.frame(height: min(390, CGFloat(s.devices.count) * 116 + 48))
        Text("Drop a file on a connected device or click to choose.")
          .font(.callout).foregroundStyle(.secondary)
      }
      if s.diagnostics.enabled {
        DisclosureGroup("Connection diagnostics") {
          VStack(alignment: .leading) {
            ScrollView {
              Text(s.diagnostics.events.reversed().joined(separator: "\n"))
                .font(.system(.caption, design: .monospaced))
                .frame(maxWidth: .infinity, alignment: .leading)
                .textSelection(.enabled)
            }.frame(height: 108)
            Button("Copy diagnostics") {
              NSPasteboard.general.clearContents()
              NSPasteboard.general.setString(
                s.diagnostics.events.joined(separator: "\n"), forType: .string)
            }
          }
        }
      }
    }.padding(24).frame(width: 396)
  }
}

struct DeviceRow: View {
  @ObservedObject var device: Device
  let sender: Sender
  private var available: Bool { device.online && device.pending == nil }
  @ViewBuilder var actions: some View {
    Button("Rename…") {
      device.draft = device.peer
      device.renaming = true
    }
    if device.online {
      Button("Disconnect") {
        device.paused = true
        device.reset()
      }
    }
    Divider()
    Button("Forget device", role: .destructive) { sender.forget(device) }
  }
  var body: some View {
    VStack(alignment: .leading, spacing: 8) {
      HStack {
        Button {
          let panel = NSOpenPanel()
          panel.canChooseDirectories = false
          if panel.runModal() == .OK, let url = panel.url { device.select(url) }
        } label: {
          HStack(spacing: 12) {
            Image(systemName: "iphone").font(.title).foregroundStyle(
              device.online ? Color.teal : .secondary)
            VStack(alignment: .leading, spacing: 4) {
              Text(device.peer).font(.headline).lineLimit(1)
              HStack {
                Circle().fill(device.online ? Color.green : Color.secondary).frame(
                  width: 7, height: 7)
                Text(device.online ? "Connected" : "Offline")
                Text(String(device.id.prefix(6))).font(.caption.monospaced())
              }.foregroundStyle(.secondary)
            }
            Spacer()
          }.contentShape(Rectangle())
        }.buttonStyle(.plain).disabled(!available)
        Menu {
          actions
        } label: {
          Image(systemName: "ellipsis.circle")
        }
        .menuStyle(.borderlessButton).menuIndicator(.hidden).fixedSize()
      }
      if let file = device.pending {
        Text(file.lastPathComponent).lineLimit(1).truncationMode(.middle)
        ProgressView(value: device.progress).tint(.teal)
        HStack {
          Text(device.rate).monospacedDigit().font(.caption)
          Spacer()
          Button("Cancel") { device.cancel() }.disabled(device.awaitingResult)
        }
      } else {
        if !device.note.isEmpty { Text(device.note).lineLimit(2).font(.caption) }
        if let retry = device.retry, device.online {
          Button("Retry file") { device.select(retry) }
        }
      }
    }.padding(14)
      .background(
        .teal.opacity(device.targeted ? 0.2 : 0.06), in: RoundedRectangle(cornerRadius: 14)
      )
      .overlay(
        RoundedRectangle(cornerRadius: 14).stroke(
          .teal.opacity(device.targeted ? 1 : 0.16), lineWidth: 2)
      )
      .contentShape(Rectangle())
      .contextMenu { actions }
      .dropDestination(for: URL.self) { urls, _ in
        guard available, urls.count == 1, urls[0].isFileURL else { return false }
        device.select(urls[0])
        return true
      } isTargeted: {
        device.targeted = available && $0
      }
      .alert("Rename device", isPresented: $device.renaming) {
        TextField("Device name", text: $device.draft)
        Button("Cancel", role: .cancel) {}
        Button("Save") {
          let name = device.draft.trimmingCharacters(in: .whitespacesAndNewlines)
          if !name.isEmpty {
            device.peer = String(name.prefix(60))
            sender.save()
          }
        }
      }
  }
}
