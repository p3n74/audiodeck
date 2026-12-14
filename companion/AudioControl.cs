using System.Runtime.InteropServices;
using NAudio.CoreAudioApi;
using NAudio.CoreAudioApi.Interfaces;

namespace AudioDeck;

internal sealed class AudioControl : IDisposable
{
    private readonly object _gate = new();
    private readonly MMDeviceEnumerator _devices = new();

    public AudioSnapshot Snapshot()
    {
        lock (_gate)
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
                    using (device)
                        playback.Add(new DeviceDto(device.ID, device.FriendlyName, device.ID == defaultId));
                }
            }
            catch (Exception ex)
            {
                Log.Error("enumerate playback devices", ex);
            }

            playback.Sort((a, b) =>
            {
                var rank = b.IsDefault.CompareTo(a.IsDefault);
                return rank != 0 ? rank : string.Compare(a.Name, b.Name, StringComparison.OrdinalIgnoreCase);
            });

            var grouped = new Dictionary<int, SessionGroup>();
            foreach (var device in playback)
            {
                try
                {
                    using var endpoint = _devices.GetDevice(device.Id);
                    var sessions = endpoint.AudioSessionManager.Sessions;
                    for (var i = 0; i < sessions.Count; i++)
                    {
                        AudioSessionControl session;
                        try
                        {
                            session = sessions[i];
                            if (session.State == AudioSessionState.AudioSessionStateExpired)
                                continue;
                        }
                        catch (Exception ex)
                        {
                            Log.Error("read session", ex);
                            continue;
                        }

                        int pid;
                        float level;
                        bool muted;
                        try
                        {
                            pid = unchecked((int)session.GetProcessID);
                            if (pid < 0)
                                pid = 0;
                            level = session.SimpleAudioVolume.Volume;
                            muted = session.SimpleAudioVolume.Mute;
                        }
                        catch (Exception ex)
                        {
                            Log.Error("session volume", ex);
                            continue;
                        }

                        if (!grouped.TryGetValue(pid, out var group))
                        {
                            group = new SessionGroup(pid, NameFor(pid));
                            grouped[pid] = group;
                        }
                        group.Levels.Add(level);
                        group.Mutes.Add(muted);
                    }
                }
                catch (Exception ex)
                {
                    Log.Error("sessions on " + device.Name, ex);
                }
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

            return new AudioSnapshot(playback, rows);
        }
    }

    public void SetVolume(string sessionId, int volume)
    {
        var level = Math.Clamp(volume, 0, 100) / 100f;
        WithSessions(sessionId, session => session.SimpleAudioVolume.Volume = level);
    }

    public void SetMute(string sessionId, bool muted) =>
        WithSessions(sessionId, session => session.SimpleAudioVolume.Mute = muted);

    public void SetDevice(string deviceId)
    {
        lock (_gate)
        {
            try
            {
                using var known = _devices.GetDevice(deviceId);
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
                Log.Info("default device " + deviceId);
            }
            catch (Exception ex)
            {
                Log.Error("set default device", ex);
            }
        }
    }

    public void Dispose() => _devices.Dispose();

    private void WithSessions(string sessionId, Action<AudioSessionControl> apply)
    {
        lock (_gate)
        {
            if (!int.TryParse(sessionId, out var pid))
                return;
            try
            {
                foreach (var device in _devices.EnumerateAudioEndPoints(DataFlow.Render, DeviceState.Active))
                {
                    using (device)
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
                            if (sessionPid != pid)
                                continue;
                            apply(session);
                        }
                        catch (Exception ex)
                        {
                            Log.Error("apply session", ex);
                        }
                    }
                    }
                }
            }
            catch (Exception ex)
            {
                Log.Error("apply " + sessionId, ex);
            }
        }
    }

    private static string NameFor(int pid)
    {
        if (pid <= 0)
            return "System";
        try
        {
            using var process = System.Diagnostics.Process.GetProcessById(pid);
            var name = process.ProcessName;
            return string.IsNullOrWhiteSpace(name) ? "App" : name;
        }
        catch
        {
            return "App";
        }
    }

    private sealed class SessionGroup(int pid, string name)
    {
        public List<float> Levels { get; } = [];
        public List<bool> Mutes { get; } = [];

        public SessionDto ToDto()
        {
            var average = Levels.Count == 0 ? 0 : (int)Math.Round(Levels.Average() * 100);
            var muted = Mutes.Count > 0 && Mutes.All(value => value);
            return new SessionDto(pid.ToString(), name, Math.Clamp(average, 0, 100), muted);
        }
    }
}

internal sealed record DeviceDto(string Id, string Name, bool IsDefault);
internal sealed record SessionDto(string Id, string Name, int Volume, bool Muted);
internal sealed record AudioSnapshot(IReadOnlyList<DeviceDto> Devices, IReadOnlyList<SessionDto> Sessions);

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
