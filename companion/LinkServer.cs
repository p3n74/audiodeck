using System.Net.WebSockets;
using System.Text;
using System.Text.Json;
using System.Threading.Channels;

namespace AudioDeck;

internal sealed class LinkServer
{
    private static readonly TimeSpan SendTimeout = TimeSpan.FromSeconds(2);
    private static readonly TimeSpan SilenceLimit = TimeSpan.FromSeconds(6);

    private readonly string _hostId;
    private readonly PairStore _pairs;
    private readonly AudioControl _audio;
    private readonly object _gate = new();
    private readonly Channel<Inbound> _inbox = Channel.CreateUnbounded<Inbound>(new UnboundedChannelOptions { SingleReader = true });
    private readonly Channel<Action> _audioJobs = Channel.CreateUnbounded<Action>(new UnboundedChannelOptions { SingleReader = true });
    private readonly SemaphoreSlim _publish = new(1, 1);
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

        var watchdog = WatchAsync(ct);
        var ping = PingAsync(ct);
        var state = StateLoopAsync(ct);
        var dispatch = DispatchAsync(ct);
        var audio = AudioLoopAsync(ct);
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
            _inbox.Writer.TryComplete();
            _audioJobs.Writer.TryComplete();
            await app.StopAsync(CancellationToken.None);
            await Task.WhenAll(watchdog, ping, state, dispatch, audio);
        }
    }

    private async Task WatchAsync(CancellationToken ct)
    {
        using var timer = new PeriodicTimer(TimeSpan.FromSeconds(1));
        try
        {
            while (await timer.WaitForNextTickAsync(ct))
            {
                LiveSocket? live;
                var timedOut = false;
                lock (_gate)
                {
                    live = _live;
                    timedOut = live != null
                        && live.Greeted
                        && DateTime.UtcNow - _lastInboundUtc > SilenceLimit;
                }
                if (timedOut && live != null && live.Close())
                    Log.Info("link timed out");
            }
        }
        catch (OperationCanceledException)
        {
            // shutdown
        }
    }

    private async Task PingAsync(CancellationToken ct)
    {
        using var timer = new PeriodicTimer(TimeSpan.FromSeconds(2));
        try
        {
            while (await timer.WaitForNextTickAsync(ct))
            {
                var live = Current();
                if (live == null)
                    continue;
                await SendAsync(live, new { v = Protocol.Version, type = "ping", t = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() });
            }
        }
        catch (OperationCanceledException)
        {
            // shutdown
        }
    }

    private async Task StateLoopAsync(CancellationToken ct)
    {
        using var timer = new PeriodicTimer(TimeSpan.FromSeconds(1));
        try
        {
            while (await timer.WaitForNextTickAsync(ct))
                await PublishStateAsync(ct);
        }
        catch (OperationCanceledException)
        {
            // shutdown
        }
    }

    private async Task DispatchAsync(CancellationToken ct)
    {
        try
        {
            await foreach (var message in _inbox.Reader.ReadAllAsync(ct))
            {
                try
                {
                    await DispatchOneAsync(message);
                }
                catch (Exception ex) when (ex is not OperationCanceledException)
                {
                    Log.Error("dispatch", ex);
                }
            }
        }
        catch (OperationCanceledException)
        {
            // shutdown
        }
    }

    private async Task AudioLoopAsync(CancellationToken ct)
    {
        try
        {
            await foreach (var apply in _audioJobs.Reader.ReadAllAsync(ct))
            {
                try
                {
                    apply();
                }
                catch (Exception ex)
                {
                    Log.Error("audio command", ex);
                }
                await PublishStateAsync(ct);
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
            while (socket.State == WebSocketState.Open && !live.IsClosed)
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
                if (!TryParse(text, live, out var inbound))
                    continue;
                lock (_gate)
                {
                    if (ReferenceEquals(_live, live))
                        _lastInboundUtc = DateTime.UtcNow;
                }
                if (!_inbox.Writer.TryWrite(inbound))
                    return;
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

    private async Task DispatchOneAsync(Inbound message)
    {
        var live = message.Live;
        if (!live.Greeted)
        {
            if (message.Type == "hello")
                await GreetAsync(live, message);
            return;
        }
        if (!IsCurrent(live))
            return;

        switch (message.Type)
        {
            case "ping":
                await SendAsync(live, new { v = Protocol.Version, type = "pong", t = message.Stamp });
                break;
            case "pong":
                break;
            case "forget":
                _pairs.Forget();
                await SendAsync(live, new { v = Protocol.Version, type = "forget_ok" });
                live.Close();
                break;
            case "set_volume":
                EnqueueAudio(() => _audio.SetVolume(message.SessionId, message.Volume, message.DeviceId));
                break;
            case "set_mute":
                EnqueueAudio(() => _audio.SetMute(message.SessionId, message.Muted, message.DeviceId));
                break;
            case "set_device":
                EnqueueAudio(() => _audio.SetDevice(message.DeviceId));
                break;
            case "set_input":
                EnqueueAudio(() => _audio.SetInputDevice(message.DeviceId));
                break;
            case "set_input_volume":
                EnqueueAudio(() => _audio.SetInputVolume(message.DeviceId, message.Volume));
                break;
            case "set_input_mute":
                EnqueueAudio(() => _audio.SetInputMute(message.DeviceId, message.Muted));
                break;
            case "set_capture_volume":
                EnqueueAudio(() => _audio.SetCaptureVolume(message.SessionId, message.Volume));
                break;
            case "set_capture_mute":
                EnqueueAudio(() => _audio.SetCaptureMute(message.SessionId, message.Muted));
                break;
        }
    }

    private async Task GreetAsync(LiveSocket live, Inbound hello)
    {
        var deviceId = hello.DeviceId;
        if (string.IsNullOrWhiteSpace(deviceId))
        {
            await DenyAsync(live, "device");
            return;
        }

        var (accepted, pair) = _pairs.Accept(deviceId, hello.Token);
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
        }
        if (previous != null && !ReferenceEquals(previous, live))
            previous.Close();

        var sent = await SendAsync(live, new
        {
            v = Protocol.Version,
            type = "hello_ok",
            token = pair.Token,
            hostId = _hostId,
            name = Environment.MachineName
        });
        if (!sent)
        {
            live.Close();
            return;
        }

        lock (_gate)
        {
            if (!ReferenceEquals(_live, live))
                return;
            live.Greeted = true;
            _lastInboundUtc = DateTime.UtcNow;
        }
        EnqueueAudio(() => { });
        Log.Info("link up for " + deviceId);
    }

    private async Task DenyAsync(LiveSocket live, string reason)
    {
        await SendAsync(live, new { v = Protocol.Version, type = "hello_denied", reason });
        live.Close();
        Log.Info("hello denied: " + reason);
    }

    private void EnqueueAudio(Action apply)
    {
        if (!_audioJobs.Writer.TryWrite(apply))
            Log.Info("audio queue closed");
    }

    private async Task PublishStateAsync(CancellationToken ct)
    {
        await _publish.WaitAsync(ct);
        try
        {
            var live = Current();
            if (live == null)
                return;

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

            if (snapshot.Epoch != _audio.Epoch)
                return;
            if (!ReferenceEquals(Current(), live))
                return;

            var bytes = JsonSerializer.SerializeToUtf8Bytes(new
            {
                v = Protocol.Version,
                type = "state",
                devices = snapshot.Devices,
                sessions = snapshot.Sessions,
                inputs = snapshot.Inputs,
                captures = snapshot.Captures
            }, Protocol.Json);
            lock (live.StateGate)
            {
                if (SameBytes(live.LastState, bytes))
                    return;
            }
            if (snapshot.Epoch != _audio.Epoch || !ReferenceEquals(Current(), live))
                return;
            if (!await SendBytesAsync(live, bytes))
                return;
            lock (live.StateGate)
                live.LastState = bytes;
        }
        finally
        {
            _publish.Release();
        }
    }

    private async Task<bool> SendAsync(LiveSocket live, object body)
    {
        byte[] bytes;
        try
        {
            bytes = JsonSerializer.SerializeToUtf8Bytes(body, Protocol.Json);
        }
        catch (Exception ex)
        {
            Log.Error("encode", ex);
            return false;
        }
        return await SendBytesAsync(live, bytes);
    }

    private async Task<bool> SendBytesAsync(LiveSocket live, byte[] bytes)
    {
        if (live.IsClosed)
            return false;

        var acquired = false;
        try
        {
            acquired = await live.SendLock.WaitAsync(SendTimeout);
            if (!acquired)
            {
                Log.Info("send lock timed out");
                live.Close();
                return false;
            }
            if (live.IsClosed || live.Socket.State != WebSocketState.Open)
                return false;

            var send = live.Socket.SendAsync(bytes, WebSocketMessageType.Text, true, CancellationToken.None);
            ObserveEventually(send);
            using var budget = new CancellationTokenSource();
            var delay = Task.Delay(SendTimeout, budget.Token);
            ObserveEventually(delay);
            var finished = await Task.WhenAny(send, delay);
            budget.Cancel();
            if (finished != send)
            {
                Log.Info("send timed out");
                live.Close();
                return false;
            }
            await send;
            return true;
        }
        catch (Exception ex)
        {
            if (!live.IsClosed)
                Log.Info("send failed: " + ex.Message);
            live.Close();
            return false;
        }
        finally
        {
            if (acquired)
                live.SendLock.Release();
        }
    }

    private static void ObserveEventually(Task send)
    {
        _ = send.ContinueWith(
            static task => { _ = task.Exception; },
            CancellationToken.None,
            TaskContinuationOptions.OnlyOnFaulted | TaskContinuationOptions.ExecuteSynchronously,
            TaskScheduler.Default);
    }

    private LiveSocket? Current()
    {
        lock (_gate)
        {
            var live = _live;
            return live != null && live.Greeted && !live.IsClosed ? live : null;
        }
    }

    private bool IsCurrent(LiveSocket live)
    {
        lock (_gate)
            return ReferenceEquals(_live, live) && live.Greeted && !live.IsClosed;
    }

    private static bool SameBytes(byte[]? previous, byte[] next) =>
        previous != null && previous.AsSpan().SequenceEqual(next);

    private static bool TryParse(string text, LiveSocket live, out Inbound inbound)
    {
        inbound = null!;
        try
        {
            using var doc = JsonDocument.Parse(text);
            var root = doc.RootElement;
            var volume = 0;
            if (root.TryGetProperty("volume", out var volumeValue) && volumeValue.TryGetInt32(out var level))
                volume = level;
            var muted = root.TryGetProperty("muted", out var mutedValue) && mutedValue.ValueKind == JsonValueKind.True;
            var stamp = root.TryGetProperty("t", out var stampValue) && stampValue.TryGetInt64(out var t) ? t : 0L;
            inbound = new Inbound(
                live,
                Protocol.TypeOf(root),
                Protocol.StringOf(root, "sessionId"),
                Protocol.StringOf(root, "deviceId"),
                Protocol.StringOf(root, "token"),
                volume,
                muted,
                stamp);
            return true;
        }
        catch
        {
            return false;
        }
    }

    private sealed record Inbound(
        LiveSocket Live,
        string Type,
        string SessionId,
        string DeviceId,
        string Token,
        int Volume,
        bool Muted,
        long Stamp);

    private sealed class LiveSocket(WebSocket socket)
    {
        private int _closed;

        public WebSocket Socket { get; } = socket;
        public bool Greeted { get; set; }
        public byte[]? LastState { get; set; }
        public object StateGate { get; } = new();
        public SemaphoreSlim SendLock { get; } = new(1, 1);
        public bool IsClosed => Volatile.Read(ref _closed) != 0;

        public bool Close()
        {
            if (Interlocked.Exchange(ref _closed, 1) != 0)
                return false;
            try
            {
                Socket.Abort();
            }
            catch
            {
                // already closed
            }
            return true;
        }
    }
}
