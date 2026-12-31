using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text.RegularExpressions;

namespace Xfer;

public sealed partial record Lan(uint Index, string Name, IPAddress Host)
{
    // Hyper-V, WSL and VM host adapters report themselves as Ethernet, but phones cannot reach them.
    [GeneratedRegex("Virtual|Hyper-V|VMware|VirtualBox|TAP-|Wintun|WireGuard|Tailscale|ZeroTier", RegexOptions.IgnoreCase)]
    private static partial Regex VirtualAdapter();

    /// <summary>
    /// Picks the Wi-Fi or Ethernet address phones are most likely to reach. A default gateway wins
    /// because a bridged Hyper-V switch is virtual yet carries the real LAN. Networks without
    /// a router still work through the physical adapter.
    /// </summary>
    public static Lan? Current() => (
        from adapter in NetworkInterface.GetAllNetworkInterfaces()
        where adapter.OperationalStatus == OperationalStatus.Up
            && adapter.NetworkInterfaceType is NetworkInterfaceType.Wireless80211 or NetworkInterfaceType.Ethernet
                or NetworkInterfaceType.GigabitEthernet
        let properties = adapter.GetIPProperties()
        where adapter.Supports(NetworkInterfaceComponent.IPv4)
        let host = properties.UnicastAddresses.Select(a => a.Address)
            .FirstOrDefault(a => a.AddressFamily == AddressFamily.InterNetwork && !a.ToString().StartsWith("169.254."))
        where host != null
        let routed = properties.GatewayAddresses.Any(g =>
            g.Address.AddressFamily == AddressFamily.InterNetwork && !g.Address.Equals(IPAddress.Any))
        let physical = !VirtualAdapter().IsMatch(adapter.Description)
        where routed || physical
        orderby routed && physical descending, routed descending, adapter.Speed descending
        select new Lan((uint)properties.GetIPv4Properties().Index, adapter.Name, host)).FirstOrDefault();
}
