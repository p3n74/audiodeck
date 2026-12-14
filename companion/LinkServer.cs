using System.Net.WebSockets;
using System.Text;
using System.Text.Json;

namespace AudioDeck;

internal sealed class LinkServer
{
    private readonly string _hostId;
    private readonly PairStore _pairs;
    private readonly AudioControl _audio;
    private readonly object _gate = new();
    private readonly SemaphoreSlim _send = new(1, 1);
    private LiveSocket? _live;
    private DateTime _lastInboundUtc = DateTime.UtcNow;

    public LinkServer(string hostId, PairStore pairs, AudioControl audio)
    {
        _hostId = hostId;
        _pairs = pairs;
        _audio = audio;
    }

    public async Task RunAsync(CancellationToken ct)
    {
        var builder = WebApplication.CreateBuilder();
        builder.Logging.ClearProviders();
        builder.WebHost.UseUrls($"http://0.0.0.0:{Protocol.TcpPort}");
        var app = builder.Build();
        app.UseWebSockets();
        app.Map(Protocol.SocketPath, HandleAsync);

        using var ticker = new PeriodicTimer(TimeSpan.FromSeconds(1));
        var ticking = TickAsync(ticker, ct);
        await app.StartAsync(ct);
        Log.Info("listening on tcp " + Protocol.TcpPort);
        try
        {
            await Task.Delay(Timeout.Infinite, ct);
        }
        catch (OperationCanceledException)
        {
            // shutdown
        }
        finally
        {
            await app.StopAsync(CancellationToken.None);
            await ticking;
        }
    }

    private async Task TickAsync(PeriodicTimer ticker, CancellationToken ct)
    {
        var second = 0;
        try
        {
            while (await ticker.WaitForNextTickAsync(ct))
            {
                LiveSocket? live;
                lock (_gate)
                    live = _live;
                if (live == null || !live.Greeted)
                    continue;
                if (DateTime.UtcNow - _lastInboundUtc > TimeSpan.FromSeconds(6))
                {
                    Log.Info("link timed out");
                    live.Close();
                    continue;
                }
                second++;
                if (second % 2 == 0)
                {
                    await SendAsync(live, new { v = Protocol.Version, type = "ping", t = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() });
                }
                await SendStateAsync(live);
            }
        }
        catch (OperationCanceledException)
        {
            // shutdown
        }
    }

    private async Task HandleAsync(HttpContext context)
    {
        if (!context.WebSockets.IsWebSocketRequest)
        {
            context.Response.StatusCode = StatusCodes.Status400BadRequest;
            return;
        }

        var socket = await context.WebSockets.AcceptWebSocketAsync();
        var live = new LiveSocket(socket);
        var buffer = new byte[8192];
        using var message = new MemoryStream();
        try
        {
            while (socket.State == WebSocketState.Open)
            {
                message.SetLength(0);
                WebSocketReceiveResult result;
                do
                {
                    result = await socket.ReceiveAsync(buffer, context.RequestAborted);
                    if (result.MessageType == WebSocketMessageType.Close)
                        return;
                    message.Write(buffer, 0, result.Count);
                    if (message.Length > 1024 * 64)
                        return;
                }
                while (!result.EndOfMessage);

                var text = Encoding.UTF8.GetString(message.GetBuffer(), 0, (int)message.Length);
                await OnMessageAsync(live, text);
            }
        }
        catch (Exception ex) when (ex is WebSocketException or OperationCanceledException or IOException)
        {
            Log.Info("socket closed: " + ex.Message);
        }
        finally
        {
            lock (_gate)
            {
                if (ReferenceEquals(_live, live))
                    _live = null;
            }
            live.Close();
        }
    }

    private async Task OnMessageAsync(LiveSocket live, string text)
    {
        JsonDocument doc;
        try
        {
            doc = JsonDocument.Parse(text);
        }
        catch
        {
            return;
        }
        using (doc)
        {
            lock (_gate)
            {
                if (ReferenceEquals(_live, live))
                    _lastInboundUtc = DateTime.UtcNow;
            }

            var type = Protocol.TypeOf(doc.RootElement);
            if (!live.Greeted)
            {
                if (type == "hello")
                    await GreetAsync(live, doc.RootElement);
                return;
            }

            switch (type)
            {
                case "ping":
                    await SendAsync(live, new
                    {
                        v = Protocol.Version,
                        type = "pong",
                        t = doc.RootElement.TryGetProperty("t", out var stamp) && stamp.TryGetInt64(out var t) ? t : 0
                    });
                    break;
                case "pong":
                    break;
                case "forget":
                    _pairs.Forget();
                    live.Close();
                    break;
                case "set_volume":
                    _audio.SetVolume(
                        Protocol.StringOf(doc.RootElement, "sessionId"),
                        doc.RootElement.TryGetProperty("volume", out var volume) && volume.TryGetInt32(out var level) ? level : 0);
                    break;
                case "set_mute":
                    _audio.SetMute(
                        Protocol.StringOf(doc.RootElement, "sessionId"),
                        doc.RootElement.TryGetProperty("muted", out var muted) && muted.ValueKind == JsonValueKind.True);
                    break;
                case "set_device":
                    _audio.SetDevice(Protocol.StringOf(doc.RootElement, "deviceId"));
                    break;
            }
        }
    }

    private async Task GreetAsync(LiveSocket live, JsonElement hello)
    {
        var deviceId = Protocol.StringOf(hello, "deviceId");
        var token = Protocol.StringOf(hello, "token");
        if (string.IsNullOrWhiteSpace(deviceId))
        {
            await DenyAsync(live, "device");
            return;
        }

        var (accepted, pair) = _pairs.Accept(deviceId, token);
        if (!accepted || pair == null)
        {
            await DenyAsync(live, "paired");
            return;
        }

        LiveSocket? previous;
        lock (_gate)
        {
            previous = _live;
            _live = live;
            _lastInboundUtc = DateTime.UtcNow;
            live.Greeted = true;
        }
        if (previous != null && !ReferenceEquals(previous, live))
            previous.Close();

        await SendAsync(live, new
        {
            v = Protocol.Version,
            type = "hello_ok",
            token = pair.Token,
            hostId = _hostId,
            name = Environment.MachineName
        });
        await SendStateAsync(live);
        Log.Info("link up for " + deviceId);
    }

    private async Task DenyAsync(LiveSocket live, string reason)
    {
        await SendAsync(live, new { v = Protocol.Version, type = "hello_denied", reason });
        live.Close();
        Log.Info("hello denied: " + reason);
    }

    private async Task SendStateAsync(LiveSocket live)
    {
        AudioSnapshot snapshot;
        try
        {
            snapshot = _audio.Snapshot();
        }
        catch (Exception ex)
        {
            Log.Error("snapshot", ex);
            return;
        }
        await SendAsync(live, new
        {
            v = Protocol.Version,
            type = "state",
            devices = snapshot.Devices,
            sessions = snapshot.Sessions
        });
    }

    private async Task SendAsync(LiveSocket live, object body)
    {
        var bytes = JsonSerializer.SerializeToUtf8Bytes(body, Protocol.Json);
        await _send.WaitAsync();
        try
        {
            if (live.Socket.State != WebSocketState.Open)
                return;
            await live.Socket.SendAsync(bytes, WebSocketMessageType.Text, true, CancellationToken.None);
        }
        catch (Exception ex) when (ex is WebSocketException or ObjectDisposedException or IOException)
        {
            Log.Info("send failed: " + ex.Message);
        }
        finally
        {
            _send.Release();
        }
    }

    private sealed class LiveSocket(WebSocket socket)
    {
        public WebSocket Socket { get; } = socket;
        public bool Greeted { get; set; }

        public void Close()
        {
            try
            {
                Socket.Abort();
            }
            catch
            {
                // already closed
            }
        }
    }
}
