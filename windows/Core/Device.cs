using System.Collections.ObjectModel;
using System.Diagnostics;
using System.Globalization;
using System.IO;
using System.Security.Cryptography;
using System.Text.Json.Nodes;

namespace Xfer;

public enum TransferState { Queued, Sending, Cancelling, Verifying, Sent, Failed, Cancelled }

public sealed class Transfer(string path) : Observable
{
    private volatile TransferState state;
    private string reason = "", rate = "";
    private string? recipient;
    private double progress;

    public string Path { get; } = path;
    public string Name { get; } = System.IO.Path.GetFileName(path);
    public string Reason { get => reason; private set => Set(ref reason, value); }
    public string? Recipient { get => recipient; internal set => Set(ref recipient, value); }
    public double Progress { get => progress; internal set => Set(ref progress, value); }
    public string Rate { get => rate; internal set { Set(ref rate, value); Changed(nameof(HasRate)); } }
    public bool HasRate => rate != "";
    public TransferState State => state;

    public string Label => state switch
    {
        TransferState.Queued => "Queued",
        TransferState.Sending => "Offering…",
        TransferState.Cancelling => "Cancelling…",
        TransferState.Verifying => "Verifying…",
        TransferState.Sent => "Sent",
        TransferState.Cancelled => "Cancelled",
        _ => reason,
    };
    public bool CanCancel => state is TransferState.Queued or TransferState.Sending;
    public bool CanRetry => state is TransferState.Failed or TransferState.Cancelled;
    public bool Finished => CanRetry || state == TransferState.Sent;

    internal void Move(TransferState next, string why = "")
    {
        Reason = why;
        state = next;
        foreach (var name in new[] { nameof(State), nameof(Label), nameof(CanCancel), nameof(CanRetry), nameof(Finished) })
            Changed(name);
    }
}

/// <summary>
/// One paired phone with its queue. All members run on the context that created it.
/// Only file streaming moves to the thread pool.
/// </summary>
public sealed class Device(string id, string name) : Observable
{
    private string peer = name, note = "", received = "";
    private bool online, receiving, paused;
    private IConnection? current;
    private Transfer? active;
    private FileStream? source;

    public string Id { get; } = id;
    public string ShortId => Id[..Math.Min(6, Id.Length)];
    public string Peer { get => peer; set => Set(ref peer, value); }
    public string Note { get => note; private set => Set(ref note, value); }
    public string Received { get => received; internal set => Set(ref received, value); }
    public bool Receiving { get => receiving; internal set => Set(ref receiving, value); }
    public bool Paused { get => paused; set => Set(ref paused, value); }
    public bool Online { get => online; private set => Set(ref online, value); }
    internal bool Idle => Online && active == null;
    public ObservableCollection<Transfer> Transfers { get; } = [];
    public ObservableCollection<string> ReceiveResults { get; } = [];

    internal void FinishReceive(string message)
    {
        Received = "";
        ReceiveResults.Insert(0, message);
        while (ReceiveResults.Count > 10) ReceiveResults.RemoveAt(10);
    }

    public void Reset(string message = "")
    {
        Online = false;
        current?.Close();
        current = null;
        if (active is { } item)
        {
            if (item.State == TransferState.Cancelling) item.Move(TransferState.Cancelled);
            else item.Move(TransferState.Failed, "Interrupted");
        }
        active = null;
        CloseSource();
        Note = message;
    }

    // An interrupted pump may still be reading. Closing the stream makes that read fail.
    private void CloseSource()
    {
        source?.Dispose();
        source = null;
    }

    public async Task Connect(IConnection wire, string computer)
    {
        Reset();
        Paused = false;
        current = wire;
        try
        {
            // The field is named "mac" for compatibility with existing phones.
            await wire.Send(new() { ["type"] = "paired", ["mac"] = computer });
            if (current != wire) return;
            Online = true;
            Advance();
            while (current == wire)
            {
                var answer = await wire.Message();
                if (current != wire) return;
                if (active is not { } item) throw new XferException(Failure.Framing);
                if (answer.Text("type") == "reject")
                {
                    Finish(TransferState.Failed, answer.Text("reason") ?? "Phone declined file");
                    continue;
                }
                if (answer.Text("type") != "accept" || source is not { } input) throw new XferException(Failure.Framing);
                await Stream(input, wire, item);
                if (current != wire) return;
                CloseSource();
                var result = await wire.Message();
                if (current != wire) return;
                if (result.Text("type") != "result") throw new XferException(Failure.Framing);
                if (result.Flag("ok"))
                {
                    item.Recipient = Peer;
                    Finish(TransferState.Sent);
                }
                else Finish(TransferState.Failed, result.Text("reason") ?? "Transfer failed");
            }
        }
        catch
        {
            if (current != wire) return; // A reconnection or explicit disconnect replaced this session.
            Reset("Connection lost.");
            throw;
        }
    }

    public void Enqueue(IEnumerable<string> paths)
    {
        if (!Online) return;
        foreach (var path in paths) Transfers.Add(new(path));
        Advance();
    }

    public void Cancel(Transfer item)
    {
        if (item.State == TransferState.Queued) item.Move(TransferState.Cancelled);
        else if (item.State == TransferState.Sending) item.Move(TransferState.Cancelling);
    }

    public void Dismiss(Transfer item)
    {
        if (item.Finished) Transfers.Remove(item);
    }

    public void Retry(Transfer item)
    {
        if (!Online || !item.CanRetry || !Transfers.Remove(item)) return;
        Enqueue([item.Path]);
    }

    private void Finish(TransferState outcome, string reason = "")
    {
        if (active is not { } item) return;
        if (item.State == TransferState.Cancelling && outcome != TransferState.Sent) item.Move(TransferState.Cancelled);
        else item.Move(outcome, reason);
        active = null;
        CloseSource();
        Advance();
    }

    // Only the head owns a file handle. Wait for its rejection or final receipt
    // before offering the next file on this connection.
    private void Advance()
    {
        if (!Online || current is not { } wire || active != null) return;
        while (Transfers.FirstOrDefault(t => t.State == TransferState.Queued) is { } item)
        {
            try
            {
                // Denying writers keeps the size and hash stable for the whole transfer.
                source = new FileStream(item.Path, FileMode.Open, FileAccess.Read, FileShare.Read, 0,
                    FileOptions.Asynchronous | FileOptions.SequentialScan);
                var size = source.Length;
                active = item;
                item.Move(TransferState.Sending);
                _ = Offer(wire, item.Name, size);
                return;
            }
            catch (Exception e) when (e is IOException or UnauthorizedAccessException or ArgumentException or NotSupportedException)
            {
                CloseSource();
                item.Move(TransferState.Failed, "Can’t read file");
            }
        }
    }

    private async Task Offer(IConnection wire, string file, long size)
    {
        try { await wire.Send(new() { ["type"] = "offer", ["name"] = file, ["size"] = size }); }
        catch { if (current == wire) Reset("Disconnected."); }
    }

    private async Task Stream(FileStream input, IConnection wire, Transfer item)
    {
        using var awake = Awake.Hold();
        var size = input.Length;
        var report = new Progress<(double Fraction, string Rate)>(p =>
        {
            if (item.State != TransferState.Sending) return;
            item.Progress = p.Fraction;
            item.Rate = p.Rate;
        });
        var hash = await Task.Run(() => Pump(input, size, wire, item, report));
        if (current != wire) return;
        await wire.WriteFrame(new byte[Wire.Header], 0);
        if (current != wire) return;
        if (hash == null || item.State == TransferState.Cancelling)
        {
            var reason = item.State == TransferState.Cancelling ? "Cancelled" : "File unavailable";
            await wire.Send(new() { ["type"] = "cancel", ["reason"] = reason });
        }
        else
        {
            item.Progress = 1;
            item.Move(TransferState.Verifying);
            await wire.Send(new() { ["type"] = "end", ["sha256"] = hash });
        }
    }

    /// <summary>Returns the hash, or null when the file fails or the user cancels.</summary>
    private static async Task<string?> Pump(FileStream input, long size, IConnection wire, Transfer item,
        IProgress<(double, string)> report)
    {
        using var hash = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
        var buffer = new byte[Wire.Header + Wire.MaxChunk];
        var clock = Stopwatch.StartNew();
        var updated = TimeSpan.Zero;
        long count = 0;
        while (count < size)
        {
            if (item.State != TransferState.Sending) return null;
            int n;
            try { n = await input.ReadAsync(buffer.AsMemory(Wire.Header, (int)Math.Min(Wire.MaxChunk, size - count))); }
            catch (Exception e) when (e is IOException or ObjectDisposedException or UnauthorizedAccessException) { return null; }
            if (n == 0) return null;
            hash.AppendData(buffer, Wire.Header, n);
            await wire.WriteFrame(buffer, n);
            count += n;
            var now = clock.Elapsed;
            if ((now - updated).TotalMilliseconds < 150 && count != size) continue;
            updated = now;
            var speed = count / Math.Max(0.001, now.TotalSeconds);
            report.Report(((double)count / size, string.Create(CultureInfo.CurrentCulture,
                $"{speed / 1e6:F1} MB/s · {(size - count) / speed:F0} s left")));
        }
        return Credentials.Hex(hash.GetHashAndReset());
    }
}
