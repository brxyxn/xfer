import SwiftUI

// Use the property wrapper on toolchains that also provide a State macro.
typealias ViewState<Value> = SwiftUI.State<Value>

@main struct Xfer: App {
  @StateObject var sender = Sender()
  var body: some Scene {
    Window("Xfer", id: "main") {
      Panel(s: sender)
    }.windowStyle(.hiddenTitleBar).windowResizability(.contentSize)
    Settings {
      Preferences(sender: sender)
    }
    MenuBarExtra("Xfer", systemImage: "arrow.up.doc") {
      Panel(s: sender, menuBar: true)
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
    }.formStyle(.grouped).scrollContentBackground(.hidden)
      .frame(width: 420, height: 180).background(charcoal).preferredColorScheme(.dark)
  }
}

private let charcoal = Color(white: 0.13)
private let edge = Color.white.opacity(0.14)

struct Panel: View {
  @ObservedObject var s: Sender
  var menuBar = false
  @ViewState private var managing = false

  var body: some View {
    VStack(spacing: 20) {
      ZStack {
        Text(s.qr == nil ? "Send files" : "Pair a device").font(.title2.bold())
        HStack {
          Spacer()
          if s.qr != nil && !s.devices.isEmpty {
            Button {
              s.hideCode()
            } label: {
              Label("Close code", systemImage: "xmark")
            }
          } else {
            SettingsLink { Label("Settings", systemImage: "gearshape") }.help("Settings")
          }
        }.labelStyle(.iconOnly).buttonStyle(.borderless).font(.title3)
      }
      if let qr = s.qr, s.note.isEmpty {
        Text("Scan in Xfer on the same Wi-Fi").foregroundStyle(.secondary)
        Image(nsImage: qr).interpolation(.none).resizable().frame(width: 224, height: 224)
          .padding(16).background(.white, in: RoundedRectangle(cornerRadius: 14))
        Text("One device per code · Refreshes every 5 minutes").foregroundStyle(.secondary)
        Button("Regenerate code") { s.showCode() }.buttonStyle(QuietButton())
      } else {
        if let device = s.selected {
          HStack(spacing: 8) {
            Button {
              managing.toggle()
            } label: {
              DeviceLabel(device: device, devices: s.devices)
            }
            .buttonStyle(QuietButton()).help("Choose or manage devices")
            .popover(isPresented: $managing) {
              VStack(alignment: .leading, spacing: 10) {
                Text("My devices").font(.headline)
                ScrollView {
                  VStack(spacing: 4) {
                    ForEach(s.devices) { phone in
                      DeviceRow(device: phone, sender: s) {
                        s.selectedID = phone.id
                        managing = false
                      }
                    }
                  }
                }.frame(height: min(280, CGFloat(s.devices.count) * 56))
              }.padding(14).frame(width: 324).background(charcoal)
            }
            Button {
              s.showCode()
            } label: {
              Label("Add device", systemImage: "plus").labelStyle(.iconOnly).frame(height: 16)
            }.buttonStyle(QuietButton()).help("Add device").disabled(!s.note.isEmpty)
          }
          TransferList(device: device).id(device.id)
        } else if s.note.isEmpty {
          ProgressView("Starting Xfer…").frame(height: 220)
        }
        if !s.note.isEmpty {
          Text(s.note)
          Button("Retry connection") { s.reset() }
        }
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
      if menuBar {
        Divider()
        Button("Quit Xfer") { NSApp.terminate(nil) }.buttonStyle(.borderless)
      }
    }.padding(20).frame(width: 520).background(charcoal.ignoresSafeArea())
      .preferredColorScheme(.dark)
  }
}

struct QuietButton: ButtonStyle {
  func makeBody(configuration: Configuration) -> some View {
    configuration.label.fontWeight(.medium)
      .padding(.horizontal, 12).padding(.vertical, 8)
      .background(
        .white.opacity(configuration.isPressed ? 0.14 : 0.055),
        in: RoundedRectangle(cornerRadius: 7)
      )
      .overlay(RoundedRectangle(cornerRadius: 7).stroke(edge))
      .contentShape(Rectangle())
  }
}

struct DeviceLabel: View {
  @ObservedObject var device: Device
  let devices: [Device]
  var body: some View {
    HStack(spacing: 8) {
      Image(systemName: "iphone")
      Text(device.peer).lineLimit(1).truncationMode(.middle)
      if devices.contains(where: { $0 !== device && $0.peer == device.peer }) {
        Text(device.id.prefix(6)).font(.caption.monospaced())
      }
      Circle().fill(device.online ? Color.green : .secondary).frame(width: 7, height: 7)
        .accessibilityLabel(device.online ? "Connected" : "Offline")
      Image(systemName: "chevron.down").font(.caption).foregroundStyle(.secondary)
    }.frame(height: 16)
  }
}

struct DeviceRow: View {
  @ObservedObject var device: Device
  let sender: Sender
  let choose: () -> Void
  @ViewState private var draft = ""
  @ViewState private var renaming = false

  var body: some View {
    HStack {
      Button(action: choose) {
        HStack {
          Image(systemName: "checkmark").opacity(sender.selected === device ? 1 : 0)
          VStack(alignment: .leading, spacing: 3) {
            Text(device.peer).lineLimit(1)
            Text("\(device.online ? "Connected" : "Offline") · \(device.id.prefix(6))")
              .foregroundStyle(.secondary).font(.caption)
          }
          Spacer()
        }.contentShape(Rectangle())
      }.buttonStyle(.plain)
      Menu {
        Button("Rename…") {
          draft = device.peer
          renaming = true
        }
        if device.online {
          Button("Disconnect") {
            device.paused = true
            device.reset()
          }
        }
        Divider()
        Button("Forget device", role: .destructive) { sender.forget(device) }
      } label: {
        Image(systemName: "ellipsis.circle")
      }
      .menuStyle(.borderlessButton).menuIndicator(.hidden).fixedSize()
    }.padding(.horizontal, 8).frame(height: 52)
      .background(
        .white.opacity(sender.selected === device ? 0.06 : 0), in: RoundedRectangle(cornerRadius: 8)
      )
      .alert("Rename device", isPresented: $renaming) {
        TextField("Device name", text: $draft)
        Button("Cancel", role: .cancel) {}
        Button("Save") {
          let name = draft.trimmingCharacters(in: .whitespacesAndNewlines)
          if !name.isEmpty {
            device.peer = String(name.prefix(60))
            sender.save()
          }
        }
      }
  }
}
