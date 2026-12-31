using System.Buffers.Binary;
using System.IO;
using System.Net.Security;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;

namespace Xfer;

public interface IConnection
{
    Task<JsonObject> Message();
    Task Send(JsonObject message);
    /// <summary>Sends a frame whose payload starts at <see cref="Wire.Header"/> in the buffer.</summary>
    Task WriteFrame(byte[] buffer, int count);
    Task Read(Memory<byte> buffer);
    void Close();
}

public static class Messages
{
    public static string? Text(this JsonObject m, string key) =>
        m[key] is JsonValue v && v.TryGetValue(out string? s) ? s : null;
    public static long? Integer(this JsonObject m, string key) =>
        m[key] is JsonValue v && v.TryGetValue(out long n) ? n : null;
    public static bool Flag(this JsonObject m, string key) =>
        m[key] is JsonValue v && v.TryGetValue(out bool b) && b;
}

/// <summary>Length-prefixed frames over TLS. See protocol/README.md.</summary>
public sealed class Wire(Socket socket) : IConnection
{
    public const int Header = 4;
    public const int MaxChunk = 262144;
    private const int MaxMessage = 8192;

    private readonly SslStream stream = new(new NetworkStream(socket, true));
    public string Label { get; } = socket.RemoteEndPoint?.ToString() ?? "Unknown";

    public Task Secure(SslServerAuthenticationOptions options, CancellationToken cancel) =>
        stream.AuthenticateAsServerAsync(options, cancel);

    public Task Read(Memory<byte> buffer) => stream.ReadExactlyAsync(buffer).AsTask();

    public async Task<JsonObject> Message()
    {
        var length = await this.FrameLength().ConfigureAwait(false);
        if (length is < 1 or > MaxMessage) throw new XferException(Failure.Framing);
        var bytes = new byte[length];
        await Read(bytes).ConfigureAwait(false);
        try
        {
            var message = JsonNode.Parse(bytes) as JsonObject ?? throw new XferException(Failure.Framing);
            _ = message.Count; // Materialize now so duplicate keys fail here.
            return message;
        }
        catch (Exception e) when (e is JsonException or ArgumentException) { throw new XferException(Failure.Framing); }
    }

    public async Task Send(JsonObject message)
    {
        var body = Encoding.UTF8.GetBytes(message.ToJsonString());
        if (body.Length > MaxMessage) throw new XferException(Failure.Framing);
        await WriteFrame([0, 0, 0, 0, .. body], body.Length).ConfigureAwait(false);
    }

    public async Task WriteFrame(byte[] buffer, int count)
    {
        BinaryPrimitives.WriteInt32BigEndian(buffer, count);
        await stream.WriteAsync(buffer.AsMemory(0, Header + count)).ConfigureAwait(false);
    }

    // Closing the socket unblocks pending reads and writes without waiting for the peer.
    public void Close() => socket.Dispose();
}

public static class Frames
{
    public static async Task<int> FrameLength(this IConnection wire)
    {
        var header = new byte[Wire.Header];
        await wire.Read(header).ConfigureAwait(false);
        return BinaryPrimitives.ReadInt32BigEndian(header);
    }
}
