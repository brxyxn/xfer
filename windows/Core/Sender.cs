using System.Collections.ObjectModel;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Security;
using System.Net.Sockets;
using System.Security.Authentication;

namespace Xfer;

/// <summary>
/// Listens for paired phones. Construct and use it on a UI thread: every await resumes there,
/// so state needs no locks.
/// </summary>
public sealed class Sender : Observable, IDisposable
{
    private const int MaxCandidates = 4;

    private readonly SynchronizationContext context = SynchronizationContext.Current
        ?? throw new InvalidOperationException("Create Sender on a UI thread.");
    private readonly Func<Lan?> network;
    private readonly HashSet<Wire> candidates = [];
    private readonly Dictionary<string, Wire> uploads = [];
    private Credentials? keys;
    private Socket? listener;
    private Bonjour? service;
    private Lan? lan;
    private CancellationTokenSource? refresh;
    private bool wantsCode;
    // Identifies the current listener. Work started for an older one must stop.
    private object generation = new();
    private string? code;
    private string note = "";
    private Device? selected;

    public Settings Settings { get; }
    public Diagnostics Diagnostics { get; }
    public ObservableCollection<Device> Devices { get; } = [];
    /// <summary>The QR payload. It holds a secret token, so never log it.</summary>
    public string? Code { get => code; private set => Set(ref code, value); }
    public string Note { get => note; private set => Set(ref note, value); }
    public Device? Selected
    {
        get => selected ?? Devices.FirstOrDefault();
        set { if (value != null || Devices.Count == 0) Set(ref selected, value); }
    }
    public int Port => (listener?.LocalEndPoint as IPEndPoint)?.Port ?? 0;

    public Sender(Settings settings, Func<Lan?>? network = null)
    {
        Settings = settings;
        Diagnostics = new(settings);
        this.network = network ?? Lan.Current;
        foreach (var (id, name) in settings.Phones.OrderBy(p => p.Value, StringComparer.CurrentCulture))
            Devices.Add(new(id, name));
        wantsCode = Devices.Count == 0;
        NetworkChange.NetworkAddressChanged += AddressChanged;
        Reset();
    }

    private void AddressChanged(object? sender, EventArgs e) => context.Post(_ =>
    {
        if (disposed) return;
        if (listener == null || lan != network()) Reset();
    }, null);

    public void Save()
    {
        Settings.Phones = Devices.ToDictionary(d => d.Id, d => d.Peer);
        Settings.Save();
    }

    public void Rename(Device device, string name)
    {
        name = Clean(name);
        if (name == "") return;
        device.Peer = name;
        Save();
    }

    /// <summary>Changes the name phones show for this PC. An empty name restores the Windows name.</summary>
    public void SetDeviceName(string name)
    {
        name = Clean(name);
        var next = name == "" ? null : name;
        if (next == Settings.DeviceName) return;
        Settings.DeviceName = next;
        Settings.Save();
        // Phones learn the name when they connect and reconnect by themselves after a drop.
        // One with a transfer in progress gets it on its next connection instead.
        foreach (var device in Devices)
            if (device.Idle) device.Reset();
    }

    private static string Clean(string name) => (name.Length > 60 ? name[..60] : name).Trim();

    public void Forget(Device device)
    {
        Disconnect(device);
        var next = Selected == device ? Devices.FirstOrDefault(d => d != device && d.Online)
            ?? Devices.FirstOrDefault(d => d != device) : Selected;
        Devices.Remove(device);
        selected = next;
        Changed(nameof(Selected));
        Save();
        if (Devices.Count == 0) ShowCode();
    }

    /// <summary>Drops the phone until its user reconnects manually.</summary>
    public void Pause(Device device)
    {
        device.Paused = true;
        Disconnect(device);
    }

    private void Disconnect(Device device)
    {
        if (uploads.TryGetValue(device.Id, out var upload)) upload.Close();
        device.Reset();
    }

    public void HideCode()
    {
        wantsCode = false;
        refresh?.Cancel();
        Code = null;
    }

    public void ShowCode()
    {
        wantsCode = true;
        if (keys == null || lan == null || listener == null) return;
        refresh?.Cancel();
        keys.Rotate();
        Code = keys.Payload(lan.Host, Port);
        refresh = new();
        _ = Refresh(refresh.Token);
    }

    private async Task Refresh(CancellationToken cancel)
    {
        try { await Task.Delay(Credentials.Lifetime, cancel); }
        catch (OperationCanceledException) { return; }
        if (!cancel.IsCancellationRequested) ShowCode();
    }

    private void Stop()
    {
        generation = new();
        refresh?.Cancel();
        Code = null;
        foreach (var device in Devices) Disconnect(device);
        foreach (var wire in candidates.ToArray()) wire.Close();
        candidates.Clear();
        service?.Dispose();
        service = null;
        listener?.Dispose();
        listener = null;
        keys?.Dispose();
        keys = null;
    }

    public void Reset()
    {
        Stop();
        Note = "";
        lan = network();
        if (lan == null)
        {
            Diagnostics.Add("No local IPv4 address");
            Note = "Connect to Wi-Fi or Ethernet, then retry.";
            return;
        }
        try
        {
            keys = new Credentials(Settings.IdentityPath);
            listener = new Socket(AddressFamily.InterNetwork, SocketType.Stream, ProtocolType.Tcp);
            listener.ExclusiveAddressUse = true;
            listener.Bind(new IPEndPoint(lan.Host, 0));
            listener.Listen(8);
            Diagnostics.Add($"Listening on {lan.Host}:{Port} via {lan.Name} · pin {keys.Fingerprint[..12]}");
            _ = Accept(listener, keys, generation);
            if (wantsCode) ShowCode();
        }
        catch (Exception e)
        {
            Stop();
            Diagnostics.Add($"Startup · {Diagnostics.Describe(e)}");
            Note = "Couldn’t start secure sharing. Retry.";
            return;
        }
        // Discovery is a convenience. Pairing and the last saved address still work without it.
        try { service = new Bonjour("Xfer-" + keys.Fingerprint[..24], lan, Port); }
        catch (Exception e) { Diagnostics.Add($"Discovery · {Diagnostics.Describe(e)}"); }
    }

    private async Task Accept(Socket server, Credentials credentials, object epoch)
    {
        while (epoch == generation)
        {
            Socket socket;
            try { socket = await server.AcceptAsync(); }
            catch (Exception e) when (e is SocketException or ObjectDisposedException)
            {
                if (epoch != generation) return;
                Diagnostics.Add($"Listener · {Diagnostics.Describe(e)}");
                // A client that resets before accept only fails its own attempt.
                if (e is SocketException { SocketErrorCode: SocketError.ConnectionReset }) continue;
                Stop();
                Note = "Allow incoming connections, then retry.";
                return;
            }
            if (epoch != generation || candidates.Count >= MaxCandidates)
            {
                Diagnostics.Add("Incoming connection declined · listener busy or replaced");
                socket.Dispose();
                continue;
            }
            _ = Authorize(socket, credentials, epoch);
        }
    }

    private async Task Authorize(Socket socket, Credentials credentials, object epoch)
    {
        Wire? wire = null;
        try
        {
            socket.NoDelay = true;
            socket.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.KeepAlive, true);
            socket.SetSocketOption(SocketOptionLevel.Tcp, SocketOptionName.TcpKeepAliveTime, 20);
            socket.SetSocketOption(SocketOptionLevel.Tcp, SocketOptionName.TcpKeepAliveInterval, 5);
            socket.SetSocketOption(SocketOptionLevel.Tcp, SocketOptionName.TcpKeepAliveRetryCount, 3);
            wire = new Wire(socket);
            candidates.Add(wire);
            Diagnostics.Add($"{wire.Label} · incoming TCP connection");
            var (type, id, manual, token, name) = await Hello(wire, credentials);
            if (epoch != generation || !candidates.Remove(wire) || id == null) return;

            var known = Devices.FirstOrDefault(d => d.Id == id);
            Device device;
            switch (type)
            {
                case "pair":
                    if (Code == null || !credentials.Consume(token))
                    {
                        await wire.Send(new() { ["type"] = "expired" });
                        return;
                    }
                    HideCode();
                    device = known ?? new(id, name == "" ? "Android" : name);
                    if (known == null)
                    {
                        Devices.Add(device);
                        Save();
                    }
                    break;
                case "upload":
                    if (await Refused(wire, known == null ? "forgotten" : known.Paused ? "paused"
                        : uploads.ContainsKey(id) ? "busy" : null)) return;
                    uploads[id] = wire;
                    Diagnostics.Add($"{wire.Label} · upload authorized");
                    try { await Upload.Receive(wire, known!, Settings.OpenReceiveFolder); }
                    finally { uploads.Remove(id); }
                    return;
                case "resume":
                    if (await Refused(wire, known == null ? "forgotten" : known.Paused && !manual ? "paused" : null)) return;
                    device = known!;
                    break;
                default: return;
            }
            Diagnostics.Add($"{wire.Label} · authorized");
            if (selected == null || type == "pair") Selected = device;
            await device.Connect(wire, Settings.DeviceName ?? Environment.MachineName);
        }
        catch (Exception e)
        {
            if (epoch == generation) Diagnostics.Add($"{wire?.Label} · {Diagnostics.Describe(e)}");
        }
        finally
        {
            if (wire != null) candidates.Remove(wire);
            wire?.Close();
            socket.Dispose();
        }
    }

    private static async Task<bool> Refused(Wire wire, string? type)
    {
        if (type != null) await wire.Send(new() { ["type"] = type });
        return type != null;
    }

    /// <summary>Unauthenticated peers get ten seconds to finish TLS and prove their key.</summary>
    private async Task<(string? Type, string? Id, bool Manual, string? Token, string Name)> Hello(
        Wire wire, Credentials credentials)
    {
        using var deadline = new CancellationTokenSource(TimeSpan.FromSeconds(10));
        using var close = deadline.Token.Register(wire.Close);
        try
        {
            await wire.Secure(new SslServerAuthenticationOptions
            {
                ServerCertificate = credentials.Certificate,
                EnabledSslProtocols = SslProtocols.Tls13,
                ClientCertificateRequired = false,
            }, deadline.Token);
            Diagnostics.Add($"{wire.Label} · TLS ready");
            var nonce = Credentials.RandomHex();
            await wire.Send(new() { ["type"] = "challenge", ["nonce"] = nonce, ["upload"] = true });
            var hello = await wire.Message();
            return (hello.Text("type"), Credentials.VerifiedPhone(hello, credentials.Fingerprint, nonce),
                hello.Flag("manual"), hello.Text("token"), Clean(hello.Text("device") ?? ""));
        }
        catch (Exception) when (deadline.IsCancellationRequested) { throw new OperationCanceledException(); }
    }

    private bool disposed;
    public void Dispose()
    {
        if (disposed) return;
        disposed = true;
        NetworkChange.NetworkAddressChanged -= AddressChanged;
        Stop();
    }
}
