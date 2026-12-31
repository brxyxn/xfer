using System.Diagnostics;
using System.IO;
using System.Security.Cryptography;
using System.Text.RegularExpressions;

namespace Xfer;

/// <summary>Receives one batch from a paired phone. A file appears only after its hash matches.</summary>
public static partial class Upload
{
    public static async Task Receive(IConnection wire, Device device, Func<string> open)
    {
        string directory;
        try { directory = open(); }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException or System.Runtime.InteropServices.COMException)
        {
            await wire.Send(new()
            {
                ["type"] = "unavailable",
                ["reason"] = "Open Xfer settings on the PC and choose the receive folder again or use the default.",
            });
            return;
        }
        device.Receiving = true;
        try
        {
            await wire.Send(new() { ["type"] = "uploadReady" });
            while (true)
            {
                var offer = await wire.Message();
                if (offer.Text("type") == "done") return;
                if (offer.Text("type") != "offer" || offer.Text("name") is not { } raw
                    || offer.Integer("size") is not { } size || size < 0) throw new XferException(Failure.Framing);
                await ReceiveFile(wire, device, directory, SafeName(raw), size);
            }
        }
        finally { device.Receiving = false; }
    }

    private static async Task ReceiveFile(IConnection wire, Device device, string directory, string name, long size)
    {
        var temp = Path.Combine(directory, $".xfer-{Guid.NewGuid()}.partial");
        FileStream file;
        try
        {
            if (FreeSpace(directory) is { } free && size > free)
            {
                await wire.Send(new() { ["type"] = "reject", ["reason"] = "Not enough free space on the PC." });
                return;
            }
            file = new FileStream(temp, FileMode.CreateNew, FileAccess.Write, FileShare.None, 0, FileOptions.Asynchronous);
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException)
        {
            await wire.Send(new() { ["type"] = "reject", ["reason"] = "Cannot write to the receive folder." });
            return;
        }
        using var awake = Awake.Hold();
        var finished = false;
        try
        {
            string reason;
            await using (file)
            {
                device.Received = $"Receiving {name}…";
                await wire.Send(new() { ["type"] = "accept" });
                var report = new Progress<int>(percent =>
                {
                    if (!finished) device.Received = $"Receiving {name} · {percent}%";
                });
                var (count, hash, failed) = await Task.Run(() => Drain(wire, file, size, report));
                var end = await wire.Message();
                reason = end.Text("type") switch
                {
                    "cancel" => "Cancelled or Android could not read the file.",
                    "end" when failed => "Write failed. Check PC storage.",
                    "end" when count != size || hash != end.Text("sha256") => "File verification failed.",
                    "end" => "",
                    _ => throw new XferException(Failure.Framing),
                };
                if (reason == "")
                {
                    try { await Task.Run(() => file.Flush(true)); }
                    catch (IOException) { reason = "Write failed. Check PC storage."; }
                }
            }
            if (reason == "")
            {
                try { name = Publish(temp, name, directory); }
                catch (Exception e) when (e is IOException or UnauthorizedAccessException)
                {
                    reason = "Couldn’t save the file. Check the receive folder and free storage.";
                }
            }
            finished = true;
            device.FinishReceive(reason == "" ? $"Received {name}" : $"{name} · {reason}");
            await wire.Send(new() { ["type"] = "result", ["ok"] = reason == "", ["reason"] = reason });
        }
        finally
        {
            if (!finished)
            {
                finished = true;
                device.FinishReceive($"Interrupted · {name}");
            }
            try { File.Delete(temp); } catch (Exception e) when (e is IOException or UnauthorizedAccessException) { }
        }
    }

    // After a write failure keep consuming frames so the session survives for the next file.
    private static async Task<(long Count, string Hash, bool Failed)> Drain(
        IConnection wire, FileStream file, long size, IProgress<int> report)
    {
        using var hash = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
        var buffer = new byte[Wire.MaxChunk];
        var clock = Stopwatch.StartNew();
        long count = 0;
        var failed = false;
        while (true)
        {
            var length = await wire.FrameLength();
            if (length == 0) return (count, Credentials.Hex(hash.GetHashAndReset()), failed);
            if (length < 0 || length > Wire.MaxChunk || length > size - count) throw new XferException(Failure.Framing);
            var chunk = buffer.AsMemory(0, length);
            await wire.Read(chunk);
            count += length;
            hash.AppendData(chunk.Span);
            if (!failed)
            {
                try { await file.WriteAsync(chunk); }
                catch (Exception e) when (e is IOException or UnauthorizedAccessException) { failed = true; }
            }
            if (clock.ElapsedMilliseconds < 200) continue;
            clock.Restart();
            report.Report((int)(100.0 * count / size));
        }
    }

    private static long? FreeSpace(string directory)
    {
        try { return new DriveInfo(Path.GetPathRoot(directory)!).AvailableFreeSpace; }
        catch (Exception e) when (e is ArgumentException or IOException or UnauthorizedAccessException) { return null; }
    }

    [GeneratedRegex(@"[\p{Cc}\p{Cf}/\\:*?""<>|]")]
    private static partial Regex Forbidden();

    // Windows reserves these names in every folder, with or without an extension.
    [GeneratedRegex(@"^(CON|PRN|AUX|NUL|CONIN\$|CONOUT\$|COM[0-9¹²³]|LPT[0-9¹²³])\s*(\.|$)", RegexOptions.IgnoreCase)]
    private static partial Regex Reserved();

    public static string SafeName(string raw)
    {
        var name = Forbidden().Replace(raw, "_").Trim().Trim('.').Trim();
        if (name.Length > 180)
        {
            var extension = Path.GetExtension(name);
            if (extension.Length > 20) extension = "";
            var stem = name[..(180 - extension.Length)];
            if (char.IsHighSurrogate(stem[^1])) stem = stem[..^1];
            name = stem.TrimEnd(' ', '.') + extension;
        }
        if (name == "") return "received";
        return Reserved().IsMatch(name) ? "_" + name : name;
    }

    /// <summary>Moves the verified file into place without overwriting. Returns the final name.</summary>
    public static string Publish(string temp, string name, string directory)
    {
        var stem = Path.GetFileNameWithoutExtension(name);
        var extension = Path.GetExtension(name);
        for (var index = 0; index < 10000; index++)
        {
            var candidate = index == 0 ? name : $"{stem} ({index}){extension}";
            var target = Path.Combine(directory, candidate);
            try
            {
                File.Move(temp, target, false);
                return candidate;
            }
            catch (IOException) when (Path.Exists(target)) { }
        }
        throw new IOException("No available name");
    }
}
