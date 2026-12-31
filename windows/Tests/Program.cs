using System.Diagnostics;
using System.IO;
using System.Net;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json.Nodes;
using System.Windows.Threading;

namespace Xfer;

static class Program
{
    private static readonly string root = Path.Combine(Path.GetTempPath(), "xfer-tests-" + Guid.NewGuid());

    public static void Check(bool condition, string what)
    {
        if (!condition) throw new Exception("Failed: " + what);
    }

    private static async Task Until(Func<bool> condition, string what)
    {
        var clock = Stopwatch.StartNew();
        while (!condition())
        {
            Check(clock.Elapsed.TotalSeconds < 15, what);
            await Task.Delay(10);
        }
    }

    [STAThread]
    static int Main(string[] args)
    {
        Directory.CreateDirectory(root);
        var dispatcher = Dispatcher.CurrentDispatcher;
        SynchronizationContext.SetSynchronizationContext(new DispatcherSynchronizationContext(dispatcher));
        var failed = false;
        async void Run()
        {
            try
            {
                Identity();
                Names();
                await Sending();
                await Receiving();
                if (args.Contains("--large")) await Large();
            }
            catch (Exception e)
            {
                Console.Error.WriteLine(e);
                failed = true;
            }
            finally { dispatcher.InvokeShutdown(); }
        }
        dispatcher.BeginInvoke(Run);
        Dispatcher.Run();
        try { Directory.Delete(root, true); } catch (IOException) { }
        return failed ? 1 : 0;
    }

    private static void Identity()
    {
        var path = Path.Combine(root, "identity", "identity.bin");
        using var keys = new Credentials(path);
        using var restored = new Credentials(path);
        using var other = new Credentials();
        Check(keys.Fingerprint == restored.Fingerprint && keys.Token != restored.Token, "identity persists");
        Check(keys.Fingerprint != other.Fingerprint, "identities differ");
        Check(!keys.Consume(other.Token) && !keys.Consume(null), "foreign token");
        Check(!keys.Consume(keys.Token, keys.Expires), "expired token");
        Check(keys.Consume(keys.Token) && !keys.Consume(keys.Token), "single use");
        var prior = keys.Token;
        keys.Rotate();
        Check(!keys.Consume(prior), "rotated token");
        File.WriteAllBytes(path, [1, 2, 3]);
        using var replaced = new Credentials(path);
        Check(replaced.Fingerprint != keys.Fingerprint, "unreadable identity is replaced");

        using var phone = ECDsa.Create(ECCurve.NamedCurves.nistP256);
        using var wrongCurve = ECDsa.Create(ECCurve.NamedCurves.nistP384);
        string pin = new('a', 64), nonce = new('0', 64);
        // Parse the message as the listener would, so numbers have their wire representation.
        JsonObject Hello(ECDsa key) => JsonNode.Parse(new JsonObject
        {
            ["v"] = 2, ["key"] = Convert.ToBase64String(key.ExportSubjectPublicKeyInfo()),
            ["proof"] = Convert.ToBase64String(key.SignData(Encoding.UTF8.GetBytes($"xfer2|{pin}|{nonce}"),
                HashAlgorithmName.SHA256, DSASignatureFormat.Rfc3279DerSequence)),
        }.ToJsonString())!.AsObject();
        // The identifier must not depend on how the platform encodes the public key.
        var point = phone.ExportSubjectPublicKeyInfo()[^65..];
        Check(Credentials.VerifiedPhone(Hello(phone), pin, nonce) == Convert.ToHexStringLower(SHA256.HashData(point)), "proof");
        Check(Credentials.VerifiedPhone(Hello(phone), pin, Credentials.RandomHex()) == null, "replayed proof");
        Check(Credentials.VerifiedPhone(Hello(phone), Credentials.RandomHex(), nonce) == null, "other pin");
        Check(Credentials.VerifiedPhone(Hello(wrongCurve), pin, nonce) == null, "other curve");
        Check(Credentials.VerifiedPhone(new() { ["v"] = "2", ["key"] = 1, ["proof"] = "!" }, pin, nonce) == null, "malformed hello");
        Console.WriteLine("Identity, tokens and phone proofs verified");
    }

    private static void Names()
    {
        Check(Upload.SafeName("../a\\b") == "_a_b", "separators");
        Check(Upload.SafeName("..") == "received" && Upload.SafeName(" ") == "received", "empty name");
        Check(Upload.SafeName("a.txt:stream") == "a.txt_stream", "alternate stream");
        Check(Upload.SafeName("a?*<>|\".txt. ") == "a______.txt", "forbidden characters");
        Check(Upload.SafeName("con") == "_con" && Upload.SafeName("NUL.txt") == "_NUL.txt" && Upload.SafeName("COM1.tar.gz") == "_COM1.tar.gz", "reserved names");
        Check(Upload.SafeName("console.txt") == "console.txt" && Upload.SafeName("旅 ✈.txt") == "旅 ✈.txt", "ordinary names");
        Check(Upload.SafeName("photo\u202Egpj.exe") == "photo_gpj.exe", "direction override");
        var trimmed = Upload.SafeName(new string('x', 400) + ".jpeg");
        Check(trimmed.Length == 180 && trimmed.EndsWith(".jpeg"), "long name");
        Console.WriteLine("Received file names verified");
    }

    private static Sender Start(string name, out Settings settings)
    {
        settings = Settings.Load(Path.Combine(root, name));
        settings.ReceiveFolder = Directory.CreateDirectory(Path.Combine(root, name, "received")).FullName;
        // Loopback avoids a firewall prompt and any dependence on the test machine's network.
        return new Sender(settings, () => new Lan(1, "Loopback", IPAddress.Loopback));
    }

    private static async Task<Phone> Pair(Sender sender)
    {
        if (sender.Code == null) sender.ShowCode();
        var code = sender.Code!;
        var (phone, reply) = await Phone.Open(code, ECDsa.Create(ECCurve.NamedCurves.nistP256), "pair", token: code.Split('|')[4]);
        Check(reply.Text("type") == "paired" && reply.Text("mac") == Environment.MachineName, "paired");
        await Until(() => sender.Selected?.Online == true, "online");
        return phone;
    }

    private static async Task Sending()
    {
        using var sender = Start("sending", out var settings);
        var expired = sender.Code!;
        sender.ShowCode();
        using var stranger = ECDsa.Create(ECCurve.NamedCurves.nistP256);
        var (_, reply) = await Phone.Open(expired, stranger, "pair", token: expired.Split('|')[4]);
        Check(reply.Text("type") == "expired", "old code");
        (_, reply) = await Phone.Open(expired, stranger, "resume");
        Check(reply.Text("type") == "forgotten", "unknown phone");
        try
        {
            await Phone.Open(sender.Code!, stranger, "pair", token: sender.Code!.Split('|')[4], nonce: new('0', 64));
            Check(false, "bad proof accepted");
        }
        catch (IOException) { }
        Check(sender.Devices.Count == 0 && sender.Code != null, "rejections leave the code open");

        var code = sender.Code!;
        using var phone = await Pair(sender);
        var device = sender.Devices.Single();
        Check(device.Peer == "Pixel" && sender.Code == null && settings.Phones.ContainsKey(device.Id), "saved phone");
        (_, reply) = await Phone.Open(code, stranger, "pair", token: code.Split('|')[4]);
        Check(reply.Text("type") == "expired", "used code");

        var body = RandomNumberGenerator.GetBytes(262149);
        string File(string name, byte[] bytes)
        {
            var path = Path.Combine(root, "sending", name);
            System.IO.File.WriteAllBytes(path, bytes);
            return path;
        }
        var file = File("旅 ✈.txt", body);
        device.Enqueue([File("empty", []), file, root, file, file]);
        var t = device.Transfers;
        Check((await phone.Accept()).Size == 0, "empty file");
        await phone.Result(true);
        var received = await phone.Accept();
        Check(received.Name == "旅 ✈.txt" && received.Hash == Convert.ToHexStringLower(SHA256.HashData(body)), "unicode file");
        await phone.Result(true);
        Check((await phone.Message()).Text("type") == "offer", "skips the folder");
        Check(t[0].State == TransferState.Sent && t[1].State == TransferState.Sent && t[1].Recipient == "Pixel", "sent");
        Check(t[2].State == TransferState.Failed && t[2].Reason == "Can’t read file", "folder");
        await phone.Send(new() { ["type"] = "reject", ["reason"] = "Full" });
        await phone.Accept();
        await phone.Result(false, "Bad");
        await Until(() => t[4].State == TransferState.Failed, "failed result");
        Check(t[3].Reason == "Full" && t[4].Reason == "Bad" && device.Online, "phone reasons");

        // Cancel while streaming. Backpressure guarantees the file cannot finish first.
        var big = File("big", RandomNumberGenerator.GetBytes(64 << 20));
        device.Enqueue([big, file]);
        var cancelled = t[5];
        var outcome = await phone.Accept(_ => { if (cancelled.CanCancel) device.Cancel(cancelled); });
        Check(outcome.Hash == null && outcome.Size < 64 << 20, "cancelled mid-file");
        await phone.Result(false, "Cancelled");
        Check((await phone.Message()).Text("type") == "offer" && cancelled.State == TransferState.Cancelled, "queue continues");
        var interrupted = t[6];
        await phone.Send(new() { ["type"] = "accept" });

        // A verified resume replaces the connection. The interrupted file fails and can be retried.
        var (resumed, paired) = await Phone.Open(code, phone.Key, "resume");
        Check(paired.Text("type") == "paired", "resume");
        await Until(() => interrupted.State == TransferState.Failed && device.Online, "replaced");
        Check(interrupted.Reason == "Interrupted", "interrupted");
        device.Retry(interrupted);
        Check((await resumed.Accept()).Size == body.Length && !t.Contains(interrupted), "retried");
        await resumed.Result(true);
        await Until(() => t[^1].State == TransferState.Sent, "retry sent");

        sender.Pause(device);
        Check(await resumed.Closed() && !device.Online, "disconnect");
        (_, reply) = await Phone.Open(code, phone.Key, "resume");
        Check(reply.Text("type") == "paused", "paused");
        (_, reply) = await Phone.Open(code, phone.Key, "upload");
        Check(reply.Text("type") == "paused", "paused upload");
        (var manual, reply) = await Phone.Open(code, phone.Key, "resume", manual: true);
        Check(reply.Text("type") == "paired", "manual resume");

        // A new name drops the idle phone, which learns it by reconnecting. Clearing it restores the default.
        sender.SetDeviceName("  Office PC ");
        Check(await manual.Closed() && !device.Online && !device.Paused, "name change reconnects");
        Check(Settings.Load(Path.Combine(root, "sending")).DeviceName == "Office PC", "saved device name");
        (var named, reply) = await Phone.Open(code, phone.Key, "resume");
        Check(reply.Text("type") == "paired" && reply.Text("mac") == "Office PC", "custom device name");
        await Until(() => device.Online, "renamed online");
        device.Enqueue([file]);
        Check((await named.Message()).Text("type") == "offer", "offer before rename");
        sender.SetDeviceName(" ");
        Check(device.Online && settings.DeviceName == null, "a busy phone stays connected");
        (manual, reply) = await Phone.Open(code, phone.Key, "resume");
        Check(reply.Text("mac") == Environment.MachineName, "default device name");
        await Until(() => device.Online, "default online");

        sender.Rename(device, "  Work Pixel ");
        Check(Settings.Load(Path.Combine(root, "sending")).Phones[device.Id] == "Work Pixel", "rename");
        sender.Forget(device);
        Check(await manual.Closed() && sender.Devices.Count == 0 && sender.Code != null, "forget");
        (_, reply) = await Phone.Open(code, phone.Key, "resume");
        Check(reply.Text("type") == "forgotten", "forgotten");
        Console.WriteLine("Pairing, queue, cancellation and reconnection verified");
    }

    private static async Task Receiving()
    {
        using var sender = Start("receiving", out var settings);
        var code = sender.Code!;
        using var session = await Pair(sender);
        var device = sender.Devices.Single();
        var folder = settings.ReceiveFolder!;
        string[] Files() => [.. Directory.GetFiles(folder).Select(f => Path.GetFileName(f)!).Order(StringComparer.Ordinal)];

        var (phone, reply) = await Phone.Open(code, session.Key, "upload");
        Check(reply.Text("type") == "uploadReady" && device.Online, "upload beside a session");
        (_, reply) = await Phone.Open(code, session.Key, "upload");
        Check(reply.Text("type") == "busy", "second upload");
        var body = RandomNumberGenerator.GetBytes(600_000);
        Check((await phone.Upload("../file.txt", body)).Flag("ok"), "first");
        Check((await phone.Upload("../file.txt", body)).Flag("ok"), "duplicate");
        Check((await phone.Upload("empty", [])).Flag("ok"), "empty");
        var corrupt = await phone.Upload("corrupt", body, "bad");
        Check(!corrupt.Flag("ok") && corrupt.Text("reason") == "File verification failed.", "corrupt");
        await phone.Send(new() { ["type"] = "offer", ["name"] = "huge", ["size"] = long.MaxValue });
        Check((await phone.Message()).Text("type") == "reject", "no space");
        string[] expected = ["_file (1).txt", "_file.txt", "empty"];
        Check(Files().SequenceEqual(expected) && File.ReadAllBytes(Path.Combine(folder, "_file.txt")).SequenceEqual(body), "published");

        // Bytes beyond the offered size end the session and leave nothing behind.
        await phone.Send(new() { ["type"] = "offer", ["name"] = "excess", ["size"] = 3 });
        Check((await phone.Message()).Text("type") == "accept", "accept");
        await phone.Write(new byte[4]);
        Check(await phone.Closed(), "excess bytes");
        await Until(() => !device.Receiving && Files().SequenceEqual(expected), "cleanup");

        (phone, _) = await Phone.Open(code, session.Key, "upload");
        await phone.Send(new() { ["type"] = "offer", ["name"] = "cut", ["size"] = 10 });
        await phone.Message();
        phone.Dispose();
        await Until(() => device.ReceiveResults[0] == "Interrupted · cut" && Files().SequenceEqual(expected), "interrupted");

        settings.ReceiveFolder = Path.Combine(root, "missing");
        (_, reply) = await Phone.Open(code, session.Key, "upload");
        Check(reply.Text("type") == "unavailable" && reply.Text("reason") != "", "missing folder");
        Check(device.Online, "session survives upload failures");
        Console.WriteLine("Upload verification, publication and cleanup verified");
    }

    private static async Task Large()
    {
        using var sender = Start("large", out _);
        using var phone = await Pair(sender);
        var path = Path.Combine(root, "large", "large.bin");
        const long size = (1L << 32) + 5;
        using (var file = File.Create(path)) file.SetLength(size);
        var clock = Stopwatch.StartNew();
        sender.Selected!.Enqueue([path]);
        Check((await phone.Accept()).Size == size, "over 4 GiB");
        await phone.Result(true);
        await Until(() => sender.Selected.Transfers[0].State == TransferState.Sent, "large sent");
        Console.WriteLine($"{size} bytes verified at {size / clock.Elapsed.TotalSeconds / 1e6:F0} MB/s over loopback");
    }
}
