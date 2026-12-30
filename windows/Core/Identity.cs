using System.IO;
using System.Net;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Text.Json.Nodes;

namespace Xfer;

public enum Failure { Identity, Framing, File }

public sealed class XferException(Failure kind) : Exception(kind.ToString())
{
    public Failure Kind { get; } = kind;
}

/// <summary>The PC's persistent TLS identity and its current one-use pairing token.</summary>
public sealed class Credentials : IDisposable
{
    public static readonly TimeSpan Lifetime = TimeSpan.FromSeconds(300);

    public X509Certificate2 Certificate { get; }
    public string Fingerprint { get; }
    public string Token { get; private set; } = "";
    /// <summary>Deadline on the system uptime clock, which keeps counting during sleep.</summary>
    public long Expires { get; private set; }
    private bool used;

    public Credentials(string? storage = null)
    {
        var pfx = storage != null && File.Exists(storage) ? Load(storage) : null;
        if (pfx == null)
        {
            pfx = Create();
            if (storage != null)
            {
                Directory.CreateDirectory(Path.GetDirectoryName(storage)!);
                // Only this Windows account can decrypt the private key.
                var sealedKey = ProtectedData.Protect(pfx, null, DataProtectionScope.CurrentUser);
                File.WriteAllBytes(storage + ".new", sealedKey);
                File.Move(storage + ".new", storage, true);
            }
        }
        // Schannel cannot use ephemeral keys. Dispose removes the temporary key container.
        Certificate = X509CertificateLoader.LoadPkcs12(pfx, null, X509KeyStorageFlags.UserKeySet);
        CryptographicOperations.ZeroMemory(pfx);
        Fingerprint = Hex(SHA256.HashData(Certificate.RawData));
        Rotate();
    }

    private static byte[]? Load(string storage)
    {
        try { return ProtectedData.Unprotect(File.ReadAllBytes(storage), null, DataProtectionScope.CurrentUser); }
        // An identity copied from another account or machine is unusable, so phones must pair again.
        catch (CryptographicException) { return null; }
    }

    private static byte[] Create()
    {
        using var key = ECDsa.Create(ECCurve.NamedCurves.nistP256);
        var request = new CertificateRequest("CN=Xfer", key, HashAlgorithmName.SHA256);
        using var certificate = request.CreateSelfSigned(
            DateTimeOffset.UtcNow.AddMinutes(-5), DateTimeOffset.UtcNow.AddYears(20));
        return certificate.Export(X509ContentType.Pkcs12);
    }

    public void Rotate()
    {
        used = false;
        Expires = Environment.TickCount64 + (long)Lifetime.TotalMilliseconds;
        Token = RandomHex();
    }

    // The sender serializes all attempts on its own context.
    public bool Consume(string? value, long? now = null)
    {
        if (used || (now ?? Environment.TickCount64) >= Expires || value == null
            || !CryptographicOperations.FixedTimeEquals(Encoding.UTF8.GetBytes(value), Encoding.UTF8.GetBytes(Token)))
            return false;
        used = true;
        return true;
    }

    public string Payload(IPAddress host, int port) => $"xfer2|{host}|{port}|{Fingerprint}|{Token}";

    public static string RandomHex() => Hex(RandomNumberGenerator.GetBytes(32));
    public static string Hex(byte[] bytes) => Convert.ToHexStringLower(bytes);

    /// <summary>
    /// Signatures bind the phone key to this PC and this one TLS connection's challenge.
    /// Returns the phone's identifier, or null when the proof is invalid.
    /// </summary>
    public static string? VerifiedPhone(JsonObject hello, string pin, string nonce)
    {
        if (hello.Integer("v") != 2 || hello.Text("key") is not { } key || hello.Text("proof") is not { } proof)
            return null;
        try
        {
            using var phone = ECDsa.Create();
            phone.ImportSubjectPublicKeyInfo(Convert.FromBase64String(key), out _);
            var point = phone.ExportParameters(false);
            if (point.Curve.Oid.Value != ECCurve.NamedCurves.nistP256.Oid.Value
                && point.Curve.Oid.FriendlyName != ECCurve.NamedCurves.nistP256.Oid.FriendlyName) return null;
            if (!phone.VerifyData(Encoding.UTF8.GetBytes($"xfer2|{pin}|{nonce}"), Convert.FromBase64String(proof),
                    HashAlgorithmName.SHA256, DSASignatureFormat.Rfc3279DerSequence)) return null;
            return Hex(SHA256.HashData([4, .. point.Q.X!, .. point.Q.Y!]));
        }
        catch (Exception e) when (e is CryptographicException or FormatException) { return null; }
    }

    public void Dispose() => Certificate.Dispose();
}
