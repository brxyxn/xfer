import SwiftUI

// Use the property wrapper on toolchains that also provide a State macro.
typealias ViewState<Value> = SwiftUI.State<Value>

// SceneBuilder cannot switch window styles at runtime. Keep the macOS 14 fallback
// separate so newer systems never reserve a title bar above the custom header.
@main enum Xfer {
  @MainActor static func main() {
    if #available(macOS 15, *) {
      XferApp<PlainWindowStyle>.main()
    } else {
      XferApp<HiddenTitleBarWindowStyle>.main()
    }
  }
}

private protocol PanelStyle: WindowStyle { init() }
extension HiddenTitleBarWindowStyle: PanelStyle {}
@available(macOS 15, *)
extension PlainWindowStyle: PanelStyle {}

private struct XferApp<Style: PanelStyle>: App {
  @StateObject var sender = Sender()
  var body: some Scene {
    Window("Xfer", id: "main") {
      Panel(s: sender)
        .fixedSize(horizontal: false, vertical: true)
        .ignoresSafeArea()
    }.windowStyle(Style()).windowResizability(.contentSize)
    Settings {
      Preferences(sender: sender)
    }
    MenuBarExtra("Xfer", image: "XferTemplate") {
      Panel(s: sender, menuBar: true)
    }.menuBarExtraStyle(.window)
  }
}

// Keep dragging confined to the header so file drops and row actions stay independent.
private struct WindowHeader: NSViewRepresentable {
  final class DragArea: NSView {
    override func viewDidMoveToWindow() {
      super.viewDidMoveToWindow()
      guard let window else { return }
      window.hasShadow = true
      if #available(macOS 15, *) {
        window.isOpaque = false
        window.backgroundColor = .clear
      } else {
        window.backgroundColor = NSColor(charcoal)
        window.titlebarSeparatorStyle = .none
        for button in [NSWindow.ButtonType.closeButton, .miniaturizeButton, .zoomButton] {
          window.standardWindowButton(button)?.isHidden = true
        }
      }
    }

    override func mouseDown(with event: NSEvent) {
      window?.performDrag(with: event)
    }
  }

  func makeNSView(context: Context) -> DragArea { DragArea() }
  func updateNSView(_ view: DragArea, context: Context) {}
}

struct Preferences: View {
  @ObservedObject var sender: Sender
  var body: some View {
    Form {
      DeviceNameSettings(sender: sender)
      ReceiveFolderSettings(folder: sender.receiveFolder)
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
      .frame(width: 420, height: 420).background(charcoal).preferredColorScheme(.dark)
  }
}

private struct DeviceNameSettings: View {
  @ObservedObject var sender: Sender
  @ViewState private var draft = ""
  private var changed: Bool {
    draft.trimmingCharacters(in: .whitespacesAndNewlines) != sender.deviceName
  }

  var body: some View {
    Section {
      HStack {
        TextField("Device name", text: $draft, prompt: Text(Sender.defaultName))
          .onSubmit(save)
        Button("Save", action: save).disabled(!changed)
      }
    } footer: {
      Text("Optional. Phones show this name for this Mac. Leave it empty to use the Mac’s own name.")
        .fixedSize(horizontal: false, vertical: true)
    }.onAppear { draft = sender.deviceName }
  }

  private func save() {
    sender.setDeviceName(draft)
    draft = sender.deviceName
  }
}

private let charcoal = Color(white: 0.13)
private let edge = Color.white.opacity(0.14)

struct Panel: View {
  @ObservedObject var s: Sender
  var menuBar = false
  @Environment(\.dismissWindow) private var dismissWindow
  @ViewState private var managing = false

  var body: some View {
    VStack(spacing: 20) {
      ZStack {
        if !menuBar { WindowHeader().frame(maxWidth: .infinity).frame(height: 24) }
        Text(s.qr == nil ? "Send files" : "Pair a device")
          .font(.title2.bold()).allowsHitTesting(false)
        HStack {
          if !menuBar {
            Button {
              dismissWindow(id: "main")
            } label: {
              Label("Close window", systemImage: "xmark").frame(width: 24, height: 24)
            }.help("Close window (⌘W)")
          }
          Spacer()
          if s.qr != nil && !s.devices.isEmpty {
            Button {
              s.hideCode()
            } label: {
              Label("Close code", systemImage: menuBar ? "xmark" : "checkmark")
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
          if !device.received.isEmpty { Text(device.received).font(.caption) }
          if !device.receiveResults.isEmpty {
            DisclosureGroup("Recent uploads") {
              ForEach(device.receiveResults.indices, id: \.self) { index in
                Text(device.receiveResults[index]).font(.caption).lineLimit(2)
              }
            }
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
    }.padding(20).frame(width: menuBar ? 520 : 620)
      .background {
        if #available(macOS 15, *), !menuBar {
          RoundedRectangle(cornerRadius: 18, style: .continuous).fill(charcoal)
        } else {
          charcoal.ignoresSafeArea()
        }
      }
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
        if device.online || device.receiving {
          Button("Disconnect") {
            device.paused = true
            sender.disconnect(device)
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
