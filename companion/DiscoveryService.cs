using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;

namespace AudioDeck;

internal sealed class DiscoveryService : IDisposable
{
    private readonly string _hostId;
    private readonly object _gate = new();
    private CancellationTokenSource? _cts;
    private UdpClient? _udp;

    public DiscoveryService(string hostId) => _hostId = hostId;

    public void Start()
    {
        _cts = new CancellationTokenSource();
        System.Net.NetworkInformation.NetworkChange.NetworkAddressChanged += OnNetworkChanged;
        OpenSocket();
        _ = RunAsync(_cts.Token);
    }

    public void Dispose()
    {
        System.Net.NetworkInformation.NetworkChange.NetworkAddressChanged -= OnNetworkChanged;
        _cts?.Cancel();
        lock (_gate)
        {
            _udp?.Dispose();
            _udp = null;
        }
    }

    private void OnNetworkChanged(object? sender, EventArgs e)
    {
        Log.Info("network changed, rebinding discovery");
        OpenSocket();
    }

    private void OpenSocket()
    {
        lock (_gate)
        {
            try
            {
                _udp?.Dispose();
            }
            catch (Exception ex)
            {
                Log.Error("closing discovery socket", ex);
            }
            var udp = new UdpClient();
            udp.Client.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
            udp.Client.Bind(new IPEndPoint(IPAddress.Any, Protocol.UdpPort));
            udp.EnableBroadcast = true;
            _udp = udp;
        }
    }

    private async Task RunAsync(CancellationToken ct)
    {
        var nextBeacon = DateTime.UtcNow;
        UdpClient? pendingSocket = null;
        Task<UdpReceiveResult>? pending = null;
        while (!ct.IsCancellationRequested)
        {
            UdpClient? udp;
            lock (_gate)
                udp = _udp;
            if (udp == null)
            {
                await Task.Delay(500, ct);
                continue;
            }
            if (!ReferenceEquals(pendingSocket, udp))
            {
                Forget(pending);
                pending = null;
                pendingSocket = udp;
            }

            try
            {
                pending ??= udp.ReceiveAsync(ct).AsTask();
                var wait = Task.Delay(250, ct);
                var done = await Task.WhenAny(pending, wait);
                if (done == pending)
                {
                    var packet = await pending;
                    pending = null;
                    Handle(udp, packet);
                }
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch (ObjectDisposedException)
            {
                await Task.Delay(200, ct);
            }
            catch (Exception ex)
            {
                Log.Error("discovery receive", ex);
                await Task.Delay(500, ct);
            }

            if (DateTime.UtcNow >= nextBeacon)
            {
                Beacon();
                nextBeacon = DateTime.UtcNow.AddSeconds(2);
            }
        }
    }

    private static void Forget(Task<UdpReceiveResult>? pending)
    {
        if (pending == null)
            return;
        _ = pending.ContinueWith(
            task => _ = task.Exception,
            CancellationToken.None,
            TaskContinuationOptions.OnlyOnFaulted,
            TaskScheduler.Default);
    }

    private void Handle(UdpClient udp, UdpReceiveResult packet)
    {
        try
        {
            var text = Encoding.UTF8.GetString(packet.Buffer);
            using var doc = JsonDocument.Parse(text);
            if (Protocol.TypeOf(doc.RootElement) != "probe")
                return;
            if (packet.RemoteEndPoint.Address.AddressFamily != AddressFamily.InterNetwork)
                return;
            var source = Lan.ChooseSource(packet.RemoteEndPoint.Address);
            var payload = BeaconBytes(source);
            udp.Send(payload, payload.Length, packet.RemoteEndPoint);
        }
        catch (Exception ex)
        {
            Log.Error("discovery probe", ex);
        }
    }

    private void Beacon()
    {
        UdpClient? udp;
        lock (_gate)
            udp = _udp;
        if (udp == null)
            return;
        foreach (var nic in Lan.Interfaces())
        {
            try
            {
                var payload = BeaconBytes(nic.Address);
                var broadcast = Protocol.Broadcast(nic.Address, nic.Mask);
                udp.Send(payload, payload.Length, new IPEndPoint(broadcast, Protocol.UdpPort));
            }
            catch (Exception ex)
            {
                Log.Error("beacon " + nic.Address, ex);
            }
        }
    }

    private byte[] BeaconBytes(IPAddress address)
    {
        var body = new
        {
            v = Protocol.Version,
            type = "beacon",
            id = _hostId,
            name = Environment.MachineName,
            ip = address.ToString(),
            port = Protocol.TcpPort
        };
        return JsonSerializer.SerializeToUtf8Bytes(body, Protocol.Json);
    }
}
