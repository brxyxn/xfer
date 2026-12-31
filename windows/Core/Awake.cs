using System.Runtime.InteropServices;

namespace Xfer;

/// <summary>Prevents idle sleep while at least one transfer is running. Use from one thread.</summary>
public sealed partial class Awake : IDisposable
{
    private const uint Continuous = 0x80000000, SystemRequired = 1;
    private static int holders;
    private bool released;

    public static Awake Hold()
    {
        if (holders++ == 0) SetThreadExecutionState(Continuous | SystemRequired);
        return new();
    }

    public void Dispose()
    {
        if (released) return;
        released = true;
        if (--holders == 0) SetThreadExecutionState(Continuous);
    }

    [LibraryImport("kernel32.dll")]
    private static partial uint SetThreadExecutionState(uint flags);
}
