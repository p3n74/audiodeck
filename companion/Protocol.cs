using System.Net;
using System.Net.Sockets;
using System.Text.Json;

namespace AudioDeck;

internal static class Protocol
{
    public const int Version = 1;
    public const int UdpPort = 47610;
    public const int TcpPort = 47611;
    public const string SocketPath = "/link";

    public static readonly JsonSerializerOptions Json = new(JsonSerializerDefaults.Web);

    public static string TypeOf(JsonElement element) =>
        element.TryGetProperty("type", out var type) && type.ValueKind == JsonValueKind.String
            ? type.GetString() ?? ""
            : "";

    public static string StringOf(JsonElement element, string name)
    {
        if (!element.TryGetProperty(name, out var value) || value.ValueKind != JsonValueKind.String)
            return "";
        return value.GetString() ?? "";
    }

    public static IPAddress Broadcast(IPAddress address, IPAddress mask)
    {
        var ip = address.GetAddressBytes();
        var bits = mask.GetAddressBytes();
        var result = new byte[4];
        for (var i = 0; i < 4; i++)
            result[i] = (byte)(ip[i] | (bits[i] ^ 0xFF));
        return new IPAddress(result);
    }

    public static bool SameSubnet(IPAddress address, IPAddress other, IPAddress mask)
    {
        var a = address.GetAddressBytes();
        var b = other.GetAddressBytes();
        var m = mask.GetAddressBytes();
        if (a.Length != 4 || b.Length != 4 || m.Length != 4)
            return false;
        for (var i = 0; i < 4; i++)
        {
            if ((a[i] & m[i]) != (b[i] & m[i]))
                return false;
        }
        return true;
    }
}

internal readonly record struct LocalNic(IPAddress Address, IPAddress Mask);

internal static class Lan
{
    public static IReadOnlyList<LocalNic> Interfaces()
    {
        var list = new List<LocalNic>();
        foreach (var nic in System.Net.NetworkInformation.NetworkInterface.GetAllNetworkInterfaces())
        {
            if (nic.OperationalStatus != System.Net.NetworkInformation.OperationalStatus.Up)
                continue;
            if (nic.NetworkInterfaceType == System.Net.NetworkInformation.NetworkInterfaceType.Loopback)
                continue;
            foreach (var unicast in nic.GetIPProperties().UnicastAddresses)
            {
                if (unicast.Address.AddressFamily != AddressFamily.InterNetwork)
                    continue;
                if (IPAddress.IsLoopback(unicast.Address))
                    continue;
                var mask = unicast.IPv4Mask;
                if (mask == null)
                    continue;
                list.Add(new LocalNic(unicast.Address, mask));
            }
        }
        return list;
    }

    public static IPAddress ChooseSource(IPAddress remote)
    {
        foreach (var nic in Interfaces())
        {
            if (Protocol.SameSubnet(nic.Address, remote, nic.Mask))
                return nic.Address;
        }
        return Interfaces().FirstOrDefault().Address ?? IPAddress.Loopback;
    }
}
