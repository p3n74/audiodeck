using System.Runtime.InteropServices;
using NAudio.CoreAudioApi;
using NAudio.CoreAudioApi.Interfaces;

namespace AudioDeck;

internal sealed class AudioControl : IDisposable
{
    private static readonly TimeSpan NameWait = TimeSpan.FromMilliseconds(200);

    private readonly object _gate = new();
    private readonly object _nameGate = new();
    private int _epoch;
    private readonly Dictionary<int, string> _nameCache = new();
    private readonly Dictionary<int, Task<ProcName>> _nameLookups = new();
    private readonly HashSet<int> _nameProblems = new();
    private readonly MMDeviceEnumerator _devices = new();

    public AudioSnapshot Snapshot()
    {
        List<DeviceDto> playback;
        List<InputDto> inputs;
        List<RawSession> render;
        List<RawSession> capture;
        int epoch;
        lock (_gate)
        {
            epoch = _epoch;
            playback = ReadPlaybackDevices();
            inputs = ReadInputs();
            render = ReadRawSessions(DataFlow.Render);
            capture = ReadRawSessions(DataFlow.Capture);
        }

        return new AudioSnapshot(playback, FinishSessions(render), inputs, FinishSessions(capture), epoch);
    }

    public int Epoch
    {
        get
        {
            lock (_gate)
                return _epoch;
        }
    }

    public void SetVolume(string sessionId, int volume, string? deviceId = null)
    {
        var level = Math.Clamp(volume, 0, 100) / 100f;
        Mutate(() => WithSessions(DataFlow.Render, sessionId, session => session.SimpleAudioVolume.Volume = level, deviceId));
    }

    public void SetMute(string sessionId, bool muted, string? deviceId = null) =>
        Mutate(() => WithSessions(DataFlow.Render, sessionId, session => session.SimpleAudioVolume.Mute = muted, deviceId));

    public void SetDevice(string deviceId) => Mutate(() => SetDefault(deviceId, DataFlow.Render));

    public void SetInputDevice(string deviceId) => Mutate(() => SetDefault(deviceId, DataFlow.Capture));

    public void SetInputVolume(string deviceId, int volume)
    {
        var level = Math.Clamp(volume, 0, 100) / 100f;
        Mutate(() => WithInput(deviceId, endpoint => endpoint.MasterVolumeLevelScalar = level));
    }

    public void SetInputMute(string deviceId, bool muted) =>
        Mutate(() => WithInput(deviceId, endpoint => endpoint.Mute = muted));

    public void SetCaptureVolume(string sessionId, int volume)
    {
        var level = Math.Clamp(volume, 0, 100) / 100f;
        Mutate(() => WithSessions(DataFlow.Capture, sessionId, session => session.SimpleAudioVolume.Volume = level));
    }

    public void SetCaptureMute(string sessionId, bool muted) =>
        Mutate(() => WithSessions(DataFlow.Capture, sessionId, session => session.SimpleAudioVolume.Mute = muted));

    private void Mutate(Action apply)
    {
        Bump();
        try
        {
            apply();
        }
        finally
        {
            Bump();
        }
    }

    private void Bump()
    {
        lock (_gate)
            _epoch++;
    }

    public void Dispose() => _devices.Dispose();

    private List<DeviceDto> ReadPlaybackDevices()
    {
        var playback = new List<DeviceDto>();
        string? defaultId = null;
        try
        {
            using var current = _devices.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia);
            defaultId = current.ID;
        }
        catch (Exception ex)
        {
            Log.Error("default playback device", ex);
        }

        try
        {
            foreach (var device in _devices.EnumerateAudioEndPoints(DataFlow.Render, DeviceState.Active))
            {
                try
                {
                    playback.Add(new DeviceDto(device.ID, device.FriendlyName, device.ID == defaultId));
                }
                catch (Exception ex)
                {
                    Log.Error("playback device", ex);
                }
                finally
                {
                    DisposeDevice(device);
                }
            }
        }
        catch (Exception ex)
        {
            Log.Error("enumerate playback devices", ex);
        }

        SortDevices(playback);
        return playback;
    }

    private List<InputDto> ReadInputs()
    {
        string? defaultId = null;
        try
        {
            using var current = _devices.GetDefaultAudioEndpoint(DataFlow.Capture, Role.Multimedia);
            defaultId = current.ID;
        }
        catch (Exception)
        {
            // A machine with capture disabled has no default. The snapshot still lists whatever is active.
        }

        var inputs = new List<InputDto>();
        try
        {
            foreach (var device in _devices.EnumerateAudioEndPoints(DataFlow.Capture, DeviceState.Active))
            {
                try
                {
                    var volume = 0;
                    var muted = false;
                    try
                    {
                        var endpoint = device.AudioEndpointVolume;
                        volume = (int)Math.Round(endpoint.MasterVolumeLevelScalar * 100);
                        muted = endpoint.Mute;
                    }
                    catch (Exception ex)
                    {
                        Log.Error("capture level " + device.FriendlyName, ex);
                    }
                    inputs.Add(new InputDto(
                        device.ID,
                        device.FriendlyName,
                        device.ID == defaultId,
                        Math.Clamp(volume, 0, 100),
                        muted));
                }
                catch (Exception ex)
                {
                    Log.Error("capture device", ex);
                }
                finally
                {
                    DisposeDevice(device);
                }
            }
        }
        catch (Exception ex)
        {
            Log.Error("enumerate capture devices", ex);
        }

        SortDevices(inputs);
        return inputs;
    }

    private List<RawSession> ReadRawSessions(DataFlow flow)
    {
        var raw = new List<RawSession>();
        try
        {
            foreach (var device in _devices.EnumerateAudioEndPoints(flow, DeviceState.Active))
            {
                try
                {
                    CollectRawSessions(device, raw);
                }
                catch (Exception ex)
                {
                    Log.Error("sessions on device", ex);
                }
                finally
                {
                    DisposeDevice(device);
                }
            }
        }
        catch (Exception ex)
        {
            Log.Error("enumerate sessions", ex);
        }
        return raw;
    }

    private static void CollectRawSessions(MMDevice device, List<RawSession> raw)
    {
        var sessions = device.AudioSessionManager.Sessions;
        for (var i = 0; i < sessions.Count; i++)
        {
            try
            {
                var session = sessions[i];
                if (session.State == AudioSessionState.AudioSessionStateExpired)
                    continue;
                var pid = unchecked((int)session.GetProcessID);
                if (pid < 0)
                    pid = 0;
                raw.Add(new RawSession(pid, session.SimpleAudioVolume.Volume, session.SimpleAudioVolume.Mute));
            }
            catch (Exception ex)
            {
                Log.Error("read session", ex);
            }
        }
    }

    private List<SessionDto> FinishSessions(List<RawSession> raw)
    {
        var grouped = new Dictionary<string, SessionGroup>(StringComparer.OrdinalIgnoreCase);
        foreach (var session in raw)
        {
            var resolved = ResolveName(session.Pid);
            if (resolved.Exited)
                continue;
            var discord = IsDiscord(resolved.Name);
            var key = discord ? "discord" : session.Pid.ToString();
            if (!grouped.TryGetValue(key, out var group))
            {
                group = new SessionGroup(key, discord ? "Discord" : resolved.Name);
                grouped[key] = group;
            }
            group.Levels.Add(session.Level);
            group.Mutes.Add(session.Muted);
        }

        var rows = grouped.Values
            .Select(group => group.ToDto())
            .OrderBy(row => row.Name, StringComparer.OrdinalIgnoreCase)
            .ToList();
        var dupes = rows.GroupBy(row => row.Name).Where(g => g.Count() > 1).Select(g => g.Key).ToHashSet(StringComparer.OrdinalIgnoreCase);
        for (var i = 0; i < rows.Count; i++)
        {
            if (rows[i].Id != "0" && dupes.Contains(rows[i].Name))
                rows[i] = rows[i] with { Name = rows[i].Name + " (" + rows[i].Id + ")" };
        }
        return rows;
    }

    private static void SortDevices<T>(List<T> devices) where T : INamedDevice
    {
        devices.Sort((a, b) =>
        {
            var rank = b.IsDefault.CompareTo(a.IsDefault);
            return rank != 0 ? rank : string.Compare(a.Name, b.Name, StringComparison.OrdinalIgnoreCase);
        });
    }

    private void SetDefault(string deviceId, DataFlow flow)
    {
        lock (_gate)
        {
            try
            {
                using var known = _devices.GetDevice(deviceId);
                if (known.DataFlow != flow)
                    return;
            }
            catch (Exception ex)
            {
                Log.Error("unknown device " + deviceId, ex);
                return;
            }

            try
            {
                var policy = (IPolicyConfig)new PolicyConfigClient();
                for (uint role = 0; role <= 2; role++)
                {
                    var hr = policy.SetDefaultEndpoint(deviceId, role);
                    if (hr != 0)
                        Log.Error($"SetDefaultEndpoint role {role} hr 0x{hr:X8}");
                }
                Log.Info("default " + flow + " " + deviceId);
            }
            catch (Exception ex)
            {
                Log.Error("set default device", ex);
            }
        }
    }

    private void WithInput(string deviceId, Action<AudioEndpointVolume> apply)
    {
        lock (_gate)
        {
            try
            {
                using var device = _devices.GetDevice(deviceId);
                if (device.DataFlow != DataFlow.Capture)
                    return;
                apply(device.AudioEndpointVolume);
            }
            catch (Exception ex)
            {
                Log.Error("input " + deviceId, ex);
            }
        }
    }

    private void ApplyPids(MMDevice device, HashSet<int> pids, Action<AudioSessionControl> apply)
    {
        var sessions = device.AudioSessionManager.Sessions;
        for (var i = 0; i < sessions.Count; i++)
        {
            try
            {
                var session = sessions[i];
                var sessionPid = unchecked((int)session.GetProcessID);
                if (sessionPid < 0)
                    sessionPid = 0;
                if (!pids.Contains(sessionPid))
                    continue;
                apply(session);
            }
            catch (Exception ex)
            {
                Log.Error("apply session", ex);
            }
        }
    }

    private void WithSessions(DataFlow flow, string sessionId, Action<AudioSessionControl> apply, string? deviceId = null)
    {
        var discord = string.Equals(sessionId, "discord", StringComparison.OrdinalIgnoreCase);
        var processId = 0;
        if (!discord && !int.TryParse(sessionId, out processId))
            return;

        if (!discord)
        {
            lock (_gate)
                ApplyToDevices(flow, deviceId, new HashSet<int> { processId }, apply, sessionId);
            return;
        }

        List<int> pids;
        lock (_gate)
            pids = CollectPids(flow, deviceId);

        var targets = new HashSet<int>();
        foreach (var pid in pids.Distinct())
        {
            var resolved = ResolveName(pid);
            if (!resolved.Exited && IsDiscord(resolved.Name))
                targets.Add(pid);
        }
        if (targets.Count == 0)
            return;
        lock (_gate)
            ApplyToDevices(flow, deviceId, targets, apply, sessionId);
    }

    private void ApplyToDevices(DataFlow flow, string? deviceId, HashSet<int> pids, Action<AudioSessionControl> apply, string sessionId)
    {
        try
        {
            if (!string.IsNullOrEmpty(deviceId))
            {
                using var device = _devices.GetDevice(deviceId);
                ApplyPids(device, pids, apply);
                return;
            }

            foreach (var device in _devices.EnumerateAudioEndPoints(flow, DeviceState.Active))
            {
                try
                {
                    ApplyPids(device, pids, apply);
                }
                catch (Exception ex)
                {
                    Log.Error("apply " + sessionId, ex);
                }
                finally
                {
                    DisposeDevice(device);
                }
            }
        }
        catch (Exception ex)
        {
            Log.Error("apply " + sessionId, ex);
        }
    }

    private List<int> CollectPids(DataFlow flow, string? deviceId)
    {
        var pids = new List<int>();
        try
        {
            if (!string.IsNullOrEmpty(deviceId))
            {
                using var device = _devices.GetDevice(deviceId);
                CollectDevicePids(device, pids);
                return pids;
            }

            foreach (var device in _devices.EnumerateAudioEndPoints(flow, DeviceState.Active))
            {
                try
                {
                    CollectDevicePids(device, pids);
                }
                catch (Exception ex)
                {
                    Log.Error("collect sessions", ex);
                }
                finally
                {
                    DisposeDevice(device);
                }
            }
        }
        catch (Exception ex)
        {
            Log.Error("collect sessions", ex);
        }
        return pids;
    }

    private static void CollectDevicePids(MMDevice device, List<int> pids)
    {
        var sessions = device.AudioSessionManager.Sessions;
        for (var i = 0; i < sessions.Count; i++)
        {
            try
            {
                var session = sessions[i];
                if (session.State == AudioSessionState.AudioSessionStateExpired)
                    continue;
                var pid = unchecked((int)session.GetProcessID);
                if (pid < 0)
                    pid = 0;
                pids.Add(pid);
            }
            catch (Exception ex)
            {
                Log.Error("read session", ex);
            }
        }
    }

    private static bool IsDiscord(string name) =>
        name.StartsWith("Discord", StringComparison.OrdinalIgnoreCase);

    private ProcName ResolveName(int pid)
    {
        if (pid <= 0)
            return new ProcName(false, false, "System");

        Task<ProcName> task;
        lock (_nameGate)
        {
            if (!_nameLookups.TryGetValue(pid, out task!))
            {
                var captured = pid;
                task = Task.Run(() => QueryProcess(captured));
                _nameLookups[pid] = task;
            }
        }

        ProcName result;
        try
        {
            if (!task.Wait(NameWait))
            {
                NoteProblem(pid, "process name timed out " + pid);
                return new ProcName(false, false, CachedOrApp(pid));
            }
            result = task.GetAwaiter().GetResult();
        }
        catch (Exception ex)
        {
            NoteProblem(pid, "process name failed " + pid + " " + ex.Message);
            ForgetLookup(pid, task);
            return new ProcName(false, false, CachedOrApp(pid));
        }

        ForgetLookup(pid, task);
        if (result.Exited)
        {
            lock (_nameGate)
            {
                _nameCache.Remove(pid);
                _nameProblems.Remove(pid);
            }
            return result;
        }
        if (result.Failed || string.IsNullOrWhiteSpace(result.Name))
        {
            NoteProblem(pid, "process name failed " + pid);
            return new ProcName(false, false, CachedOrApp(pid));
        }

        lock (_nameGate)
        {
            _nameCache[pid] = result.Name;
            _nameProblems.Remove(pid);
        }
        return result;
    }

    private void ForgetLookup(int pid, Task<ProcName> task)
    {
        lock (_nameGate)
        {
            if (_nameLookups.TryGetValue(pid, out var current) && ReferenceEquals(current, task))
                _nameLookups.Remove(pid);
        }
    }

    private string CachedOrApp(int pid)
    {
        lock (_nameGate)
            return _nameCache.TryGetValue(pid, out var name) && !string.IsNullOrWhiteSpace(name) ? name : "App";
    }

    private void NoteProblem(int pid, string message)
    {
        lock (_nameGate)
        {
            if (!_nameProblems.Add(pid))
                return;
        }
        Log.Info(message);
    }

    private static ProcName QueryProcess(int pid)
    {
        try
        {
            using var process = System.Diagnostics.Process.GetProcessById(pid);
            if (process.HasExited)
                return new ProcName(true, false, "");
            var name = process.ProcessName;
            return new ProcName(false, false, string.IsNullOrWhiteSpace(name) ? "App" : name);
        }
        catch (ArgumentException)
        {
            return new ProcName(true, false, "");
        }
        catch (Exception)
        {
            return new ProcName(false, true, "");
        }
    }

    private static void DisposeDevice(MMDevice device)
    {
        try
        {
            device.Dispose();
        }
        catch
        {
            // A dead endpoint can throw while releasing its COM pointer.
        }
    }

    private readonly record struct RawSession(int Pid, float Level, bool Muted);

    private readonly record struct ProcName(bool Exited, bool Failed, string Name);

    private sealed class SessionGroup(string id, string name)
    {
        public List<float> Levels { get; } = [];
        public List<bool> Mutes { get; } = [];

        public SessionDto ToDto()
        {
            var average = Levels.Count == 0 ? 0 : (int)Math.Round(Levels.Average() * 100);
            var muted = Mutes.Count > 0 && Mutes.All(value => value);
            return new SessionDto(id, name, Math.Clamp(average, 0, 100), muted);
        }
    }
}

internal interface INamedDevice
{
    string Name { get; }
    bool IsDefault { get; }
}

internal sealed record DeviceDto(string Id, string Name, bool IsDefault) : INamedDevice;
internal sealed record InputDto(string Id, string Name, bool IsDefault, int Volume, bool Muted) : INamedDevice;
internal sealed record SessionDto(string Id, string Name, int Volume, bool Muted);
internal sealed record AudioSnapshot(
    IReadOnlyList<DeviceDto> Devices,
    IReadOnlyList<SessionDto> Sessions,
    IReadOnlyList<InputDto> Inputs,
    IReadOnlyList<SessionDto> Captures,
    int Epoch);

[ComImport]
[Guid("870af99c-171d-4f9e-af0d-e63df40c2bc9")]
internal class PolicyConfigClient
{
}

// Vtable order matches undocumented IPolicyConfig. Only SetDefaultEndpoint is called.
[ComImport]
[Guid("f8679f50-850a-41cf-9c72-430f290290c8")]
[InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
internal interface IPolicyConfig
{
    [PreserveSig] int GetMixFormat([MarshalAs(UnmanagedType.LPWStr)] string device, out IntPtr format);
    [PreserveSig] int GetDeviceFormat([MarshalAs(UnmanagedType.LPWStr)] string device, [MarshalAs(UnmanagedType.Bool)] bool isDefault, out IntPtr format);
    [PreserveSig] int ResetDeviceFormat([MarshalAs(UnmanagedType.LPWStr)] string device);
    [PreserveSig] int SetDeviceFormat([MarshalAs(UnmanagedType.LPWStr)] string device, IntPtr endpointFormat, IntPtr mixFormat);
    [PreserveSig] int GetProcessingPeriod([MarshalAs(UnmanagedType.LPWStr)] string device, [MarshalAs(UnmanagedType.Bool)] bool isDefault, out long defaultPeriod, out long minimumPeriod);
    [PreserveSig] int SetProcessingPeriod([MarshalAs(UnmanagedType.LPWStr)] string device, long period);
    [PreserveSig] int GetShareMode([MarshalAs(UnmanagedType.LPWStr)] string device, out IntPtr mode);
    [PreserveSig] int SetShareMode([MarshalAs(UnmanagedType.LPWStr)] string device, IntPtr mode);
    [PreserveSig] int GetPropertyValue([MarshalAs(UnmanagedType.LPWStr)] string device, [MarshalAs(UnmanagedType.Bool)] bool fxStore, IntPtr key, out IntPtr value);
    [PreserveSig] int SetPropertyValue([MarshalAs(UnmanagedType.LPWStr)] string device, [MarshalAs(UnmanagedType.Bool)] bool fxStore, IntPtr key, IntPtr value);
    [PreserveSig] int SetDefaultEndpoint([MarshalAs(UnmanagedType.LPWStr)] string device, uint role);
    [PreserveSig] int SetEndpointVisibility([MarshalAs(UnmanagedType.LPWStr)] string device, [MarshalAs(UnmanagedType.Bool)] bool visible);
}
