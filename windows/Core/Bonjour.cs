using System.Net;
using System.Runtime.InteropServices;

namespace Xfer;

/// <summary>Advertises the listener with the mDNS responder built into Windows.</summary>
public sealed unsafe partial class Bonjour : IDisposable
{
    private const uint Pending = 9506;

    [StructLayout(LayoutKind.Sequential)]
    private struct Request
    {
        public uint Version, InterfaceIndex;
        public nint Instance;
        public delegate* unmanaged[Stdcall]<uint, nint, nint, void> Completed;
        public nint Context, Credentials;
        public int Unicast;
    }

    // Windows reads the request until deregistration completes, so it lives in unmanaged memory.
    private Request* request;

    public Bonjour(string instance, Lan lan, int port)
    {
        // Windows only answers address queries for its own host name, and only with this interface's address.
        var host = Dns.GetHostName();
        var address = BitConverter.ToUInt32(lan.Host.GetAddressBytes());
        var service = DnsServiceConstructInstance($"{instance}._xfer._tcp.local", $"{host}.local",
            &address, 0, (ushort)port, 0, 0, 0, 0, 0);
        if (service == 0) throw new System.ComponentModel.Win32Exception();
        request = (Request*)NativeMemory.AllocZeroed((nuint)sizeof(Request));
        request->Version = 1;
        request->InterfaceIndex = lan.Index;
        request->Instance = service;
        request->Completed = &Registered;
        var status = DnsServiceRegister(request, 0);
        if (status == Pending) return;
        Free(request);
        request = null;
        throw new System.ComponentModel.Win32Exception((int)status);
    }

    public void Dispose()
    {
        if (request == null) return;
        var ending = request;
        request = null;
        ending->Completed = &Deregistered;
        ending->Context = (nint)ending;
        if (DnsServiceDeRegister(ending, 0) != Pending) Free(ending);
    }

    [UnmanagedCallersOnly(CallConvs = [typeof(System.Runtime.CompilerServices.CallConvStdcall)])]
    private static void Registered(uint status, nint context, nint instance)
    {
        if (instance != 0) DnsServiceFreeInstance(instance);
    }

    [UnmanagedCallersOnly(CallConvs = [typeof(System.Runtime.CompilerServices.CallConvStdcall)])]
    private static void Deregistered(uint status, nint context, nint instance)
    {
        if (instance != 0) DnsServiceFreeInstance(instance);
        Free((Request*)context);
    }

    private static void Free(Request* finished)
    {
        DnsServiceFreeInstance(finished->Instance);
        NativeMemory.Free(finished);
    }

    [LibraryImport("dnsapi.dll", StringMarshalling = StringMarshalling.Utf16, SetLastError = true)]
    private static partial nint DnsServiceConstructInstance(string service, string host, uint* ip4, nint ip6,
        ushort port, ushort priority, ushort weight, uint properties, nint keys, nint values);
    [LibraryImport("dnsapi.dll")]
    private static partial void DnsServiceFreeInstance(nint instance);
    [LibraryImport("dnsapi.dll")]
    private static partial uint DnsServiceRegister(Request* request, nint cancel);
    [LibraryImport("dnsapi.dll")]
    private static partial uint DnsServiceDeRegister(Request* request, nint cancel);
}
