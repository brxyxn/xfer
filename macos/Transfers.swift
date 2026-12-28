import SwiftUI

struct TransferList: View {
  @ObservedObject var device: Device
  @ViewState private var hovering = false
  @ViewState private var targeted = false

  private func chooseFiles() {
    let panel = NSOpenPanel()
    panel.allowsMultipleSelection = true
    panel.canChooseDirectories = false
    if panel.runModal() == .OK { device.enqueue(panel.urls) }
  }

  var body: some View {
    VStack(spacing: 18) {
      Button(action: chooseFiles) {
        VStack(spacing: 8) {
          Image(systemName: device.online ? "folder.fill" : "wifi.slash")
            .font(.system(size: 34)).foregroundStyle(.white.opacity(targeted ? 0.7 : 0.28))
            .padding(.bottom, 6)
          Text(
            device.online
              ? (targeted ? "Release to send" : "Drag and drop files to send")
              : (device.note.isEmpty ? "Device offline" : device.note)
          )
          .font(.headline)
          if device.online {
            Text("Files send automatically").foregroundStyle(.secondary)
            Text("Select files").fontWeight(.medium).padding(.horizontal, 12).padding(.vertical, 8)
              .background(
                .white.opacity(hovering ? 0.11 : 0.05), in: RoundedRectangle(cornerRadius: 7)
              )
              .overlay(RoundedRectangle(cornerRadius: 7).stroke(.white.opacity(0.15)))
              .padding(.top, 6)
          } else {
            Text(
              device.paused
                ? "Tap Connect in Xfer on your phone." : "Open Xfer on your phone to reconnect."
            )
            .foregroundStyle(.secondary)
          }
        }.frame(maxWidth: .infinity).frame(height: 210)
          .background {
            Canvas { context, size in
              var lines = Path()
              for x in stride(from: CGFloat.zero, through: size.width + size.height, by: 14) {
                lines.move(to: CGPoint(x: x, y: 0))
                lines.addLine(to: CGPoint(x: x - size.height, y: size.height))
              }
              context.stroke(lines, with: .color(.white.opacity(0.036)), lineWidth: 1)
            }
            .background(.white.opacity(targeted ? 0.08 : hovering ? 0.025 : 0))
            .clipShape(RoundedRectangle(cornerRadius: 13))
          }
          .overlay(
            RoundedRectangle(cornerRadius: 13).strokeBorder(
              .white.opacity(targeted ? 0.65 : hovering ? 0.32 : 0.18),
              style: StrokeStyle(lineWidth: 1, dash: [6, 5]))
          )
          .contentShape(Rectangle())
      }.buttonStyle(.plain).disabled(!device.online)
        .onHover { hovering = device.online && $0 }
        .dropDestination(for: URL.self) { urls, _ in
          guard device.online, !urls.isEmpty, urls.allSatisfy({ $0.isFileURL }) else {
            return false
          }
          device.enqueue(urls)
          return true
        } isTargeted: {
          targeted = device.online && $0
        }
        .animation(.easeOut(duration: 0.15), value: targeted)
        .animation(.easeOut(duration: 0.15), value: hovering)

      if !device.transfers.isEmpty {
        ScrollViewReader { reader in
          ScrollView {
            LazyVStack(spacing: 8) {
              ForEach(device.transfers) { item in
                TransferRow(device: device, item: item)
              }
            }
          }.frame(height: CGFloat(min(4, device.transfers.count)) * 60 - 8)
            .onChange(of: device.active?.id, initial: true) { _, id in
              if let id { reader.scrollTo(id, anchor: .top) }
            }
        }
      }
    }
  }
}

struct TransferRow: View {
  @ObservedObject var device: Device
  @ObservedObject var item: Transfer

  var body: some View {
    HStack(spacing: 10) {
      Image(systemName: "paperclip").foregroundStyle(.secondary)
      VStack(alignment: .leading, spacing: 2) {
        Text(item.url.lastPathComponent).lineLimit(1).truncationMode(.middle)
          .help(item.url.lastPathComponent)
        if let recipient = item.recipient {
          Text("To \(recipient)").font(.caption).foregroundStyle(.secondary)
            .lineLimit(1).truncationMode(.middle)
            .help("\(recipient) · \(device.id.prefix(6))")
        }
      }
      Spacer(minLength: 0)
      switch item.state {
      case .queued, .sending:
        if item.state == .sending {
          VStack(alignment: .trailing, spacing: 4) {
            Text(item.rate.isEmpty ? "Offering…" : item.rate).font(.caption.monospacedDigit())
            ProgressView(value: item.progress).tint(.white)
          }.frame(width: 144)
        } else {
          Text("Queued").foregroundStyle(.secondary)
        }
        Button("Cancel") { device.cancel(item) }
      case .verifying:
        Text("Verifying…").foregroundStyle(.secondary)
      case .cancelling:
        Text("Cancelling…").foregroundStyle(.secondary)
      case .sent:
        Label("Sent", systemImage: "checkmark").foregroundStyle(.green)
        dismiss
      case .failed(let reason):
        Text(reason).lineLimit(1).frame(maxWidth: 122, alignment: .trailing)
          .foregroundStyle(.red).help(reason)
        retry
        dismiss
      case .cancelled:
        Text("Cancelled").foregroundStyle(.secondary)
        retry
        dismiss
      }
    }.buttonStyle(.borderless).padding(.horizontal, 12).frame(height: 52)
      .overlay(
        RoundedRectangle(cornerRadius: 10).strokeBorder(.white.opacity(0.14)).allowsHitTesting(
          false))
  }

  private var retry: some View {
    Button {
      device.retry(item)
    } label: {
      Label("Retry", systemImage: "arrow.clockwise")
    }
    .disabled(!device.online)
  }

  private var dismiss: some View {
    Button {
      device.dismiss(item)
    } label: {
      Label("Dismiss", systemImage: "xmark").labelStyle(.iconOnly)
    }
    .help("Dismiss")
  }
}
