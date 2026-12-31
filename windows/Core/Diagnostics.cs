using System.ComponentModel;
using System.IO;
using System.Net.Sockets;
using System.Security.Authentication;

namespace Xfer;

/// <summary>A small in-memory history. Never include QR payloads, filenames or peer messages.</summary>
public sealed class Diagnostics(Settings settings) : Observable
{
    private readonly List<string> events = [];
    public bool Enabled => settings.Diagnostics;
    public string Newest => string.Join('\n', Enumerable.Reverse(events));
    public string Report => string.Join('\n', events);

    public void SetEnabled(bool value)
    {
        settings.Diagnostics = value;
        settings.Save();
        if (!value) events.Clear();
        Changed(nameof(Enabled));
        Changed(nameof(Newest));
    }

    public void Add(string text)
    {
        if (!Enabled) return;
        events.Add($"{DateTime.Now:HH:mm:ss}  {text}");
        if (events.Count > 40) events.RemoveAt(0);
        Changed(nameof(Newest));
    }

    public static string Describe(Exception error) => error switch
    {
        XferException { Kind: Failure.Identity } => "Identity creation failed",
        XferException { Kind: Failure.File } => "Source unavailable",
        XferException or EndOfStreamException => "Incomplete or invalid frame",
        AuthenticationException { InnerException: Win32Exception inner } => $"TLS error 0x{inner.NativeErrorCode:x8}",
        AuthenticationException => "TLS error",
        OperationCanceledException => "Timed out",
        ObjectDisposedException => "Connection closed",
        { InnerException: SocketException inner } => $"Socket {inner.SocketErrorCode}",
        SocketException socket => $"Socket {socket.SocketErrorCode}",
        _ => $"Error 0x{error.HResult:x8}",
    };
}
