using System.IO;
using System.Net.Security;
using System.Net.Sockets;
using System.Security.Authentication;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json.Nodes;

namespace Xfer;

/// <summary>Speaks the phone's half of the protocol, written independently of Wire.</summary>
sealed class Phone(ECDsa key) : IDisposable
{
    private SslStream stream = null!;

    public static async Task<(Phone, JsonObject)> Open(string code, ECDsa key, string type, bool manual = false,
        string? token = null, string? nonce = null)
    {
        var parts = code.Split('|');
        var phone = new Phone(key);
        var client = new TcpClient();
        await client.ConnectAsync(parts[1], int.Parse(parts[2]));
        phone.stream = new SslStream(client.GetStream(), false, (_, certificate, _, _) =>
            Convert.ToHexStringLower(SHA256.HashData(certificate!.GetRawCertData())) == parts[3]);
        await phone.stream.AuthenticateAsClientAsync(new SslClientAuthenticationOptions { TargetHost = parts[1] });
        Program.Check(phone.stream.SslProtocol == SslProtocols.Tls13, "TLS 1.3");
        var challenge = await phone.Message();
        Program.Check(challenge.Text("type") == "challenge" && challenge.Flag("upload"), "challenge");
        var proof = key.SignData(Encoding.UTF8.GetBytes($"xfer2|{parts[3]}|{nonce ?? challenge.Text("nonce")}"),
            HashAlgorithmName.SHA256, DSASignatureFormat.Rfc3279DerSequence);
        await phone.Send(new()
        {
            ["type"] = type, ["v"] = 2, ["key"] = Convert.ToBase64String(key.ExportSubjectPublicKeyInfo()),
            ["proof"] = Convert.ToBase64String(proof), ["manual"] = manual, ["token"] = token ?? "", ["device"] = "Pixel",
        });
        return (phone, await phone.Message());
    }

    public async Task<byte[]> Frame()
    {
        var header = new byte[4];
        await stream.ReadExactlyAsync(header);
        var body = new byte[header[0] << 24 | header[1] << 16 | header[2] << 8 | header[3]];
        await stream.ReadExactlyAsync(body);
        return body;
    }

    public async Task<JsonObject> Message() => JsonNode.Parse(await Frame())!.AsObject();

    public async Task Write(ReadOnlyMemory<byte> body)
    {
        var n = body.Length;
        await stream.WriteAsync(new byte[] { (byte)(n >> 24), (byte)(n >> 16), (byte)(n >> 8), (byte)n });
        await stream.WriteAsync(body);
    }

    public Task Send(JsonObject message) => Write(Encoding.UTF8.GetBytes(message.ToJsonString()));

    /// <summary>Accepts the next offer and returns its name, size and verified content hash.</summary>
    public async Task<(string Name, long Size, string? Hash)> Accept(Action<long>? progress = null)
    {
        var offer = await Message();
        Program.Check(offer.Text("type") == "offer", "offer");
        await Send(new() { ["type"] = "accept" });
        using var hash = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
        long count = 0;
        while (await Frame() is { Length: > 0 } chunk)
        {
            Program.Check(chunk.Length <= 262144, "chunk limit");
            hash.AppendData(chunk);
            count += chunk.Length;
            progress?.Invoke(count);
        }
        var end = await Message();
        var actual = Convert.ToHexStringLower(hash.GetHashAndReset());
        if (end.Text("type") == "cancel") return (offer.Text("name")!, count, null);
        Program.Check(count == offer.Integer("size") && end.Text("sha256") == actual, "content");
        return (offer.Text("name")!, count, actual);
    }

    public Task Result(bool ok, string reason = "") =>
        Send(new() { ["type"] = "result", ["ok"] = ok, ["reason"] = reason });

    public async Task<JsonObject> Upload(string name, byte[] body, string? hash = null)
    {
        await Send(new() { ["type"] = "offer", ["name"] = name, ["size"] = body.Length });
        var reply = await Message();
        if (reply.Text("type") != "accept") return reply;
        foreach (var chunk in body.Chunk(262144)) await Write(chunk);
        await Write(default);
        await Send(new() { ["type"] = "end", ["sha256"] = hash ?? Convert.ToHexStringLower(SHA256.HashData(body)) });
        return await Message();
    }

    public async Task<bool> Closed()
    {
        try { await Frame(); return false; }
        catch (Exception e) when (e is IOException or ObjectDisposedException) { return true; }
    }

    public void Dispose() => stream.Dispose();
    public ECDsa Key => key;
}
