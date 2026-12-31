using System.IO;
using System.Runtime.InteropServices;
using System.Text.Json;

namespace Xfer;

public sealed partial class Settings
{
    public Dictionary<string, string> Phones { get; set; } = [];
    public string? ReceiveFolder { get; set; }
    /// <summary>The name phones show for this PC, or null for the Windows name.</summary>
    public string? DeviceName { get; set; }
    public bool Diagnostics { get; set; }
    public bool TrayHintShown { get; set; }

    private string directory = "";
    public string IdentityPath => Path.Combine(directory, "identity.bin");
    private string File => Path.Combine(directory, "settings.json");

    public static string DefaultDirectory =>
        Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Xfer");

    public static Settings Load(string directory)
    {
        Settings? saved = null;
        try { saved = JsonSerializer.Deserialize<Settings>(System.IO.File.ReadAllBytes(Path.Combine(directory, "settings.json"))); }
        catch (Exception e) when (e is FileNotFoundException or DirectoryNotFoundException or JsonException) { }
        saved ??= new();
        saved.Phones ??= [];
        saved.directory = directory;
        return saved;
    }

    public void Save()
    {
        Directory.CreateDirectory(directory);
        var temp = File + ".new";
        System.IO.File.WriteAllBytes(temp, JsonSerializer.SerializeToUtf8Bytes(this));
        System.IO.File.Move(temp, File, true);
    }

    /// <summary>The chosen folder, or Downloads/Xfer. Only the default is created on demand.</summary>
    public string OpenReceiveFolder()
    {
        if (ReceiveFolder != null)
            return Directory.Exists(ReceiveFolder) ? ReceiveFolder : throw new DirectoryNotFoundException();
        return Directory.CreateDirectory(Path.Combine(Downloads(), "Xfer")).FullName;
    }

    // Downloads can be moved, so ask Windows instead of assuming a path in the profile.
    private static string Downloads()
    {
        var id = new Guid("374DE290-123F-4565-9164-39C4925E467B");
        Marshal.ThrowExceptionForHR(SHGetKnownFolderPath(id, 0, 0, out var pointer));
        try { return Marshal.PtrToStringUni(pointer)!; }
        finally { Marshal.FreeCoTaskMem(pointer); }
    }

    [LibraryImport("shell32.dll")]
    private static partial int SHGetKnownFolderPath(in Guid id, uint flags, nint token, out nint path);
}
