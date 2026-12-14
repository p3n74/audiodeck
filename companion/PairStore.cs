using System.Security.Cryptography;
using System.Text;
using System.Text.Json;

namespace AudioDeck;

internal sealed class PairStore
{
    private readonly string _pairPath;
    private readonly string _hostPath;
    private readonly object _gate = new();

    public PairStore()
    {
        _pairPath = Path.Combine(Log.DirectoryPath, "pair.json");
        _hostPath = Path.Combine(Log.DirectoryPath, "host.json");
    }

    public string HostId
    {
        get
        {
            lock (_gate)
            {
                if (File.Exists(_hostPath))
                {
                    try
                    {
                        var existing = JsonSerializer.Deserialize<HostFile>(File.ReadAllText(_hostPath), Protocol.Json);
                        if (!string.IsNullOrWhiteSpace(existing?.Id))
                            return existing.Id;
                    }
                    catch (Exception ex)
                    {
                        Log.Error("host id unreadable", ex);
                    }
                }
                var created = Guid.NewGuid().ToString("D");
                File.WriteAllText(_hostPath, JsonSerializer.Serialize(new HostFile(created), Protocol.Json));
                return created;
            }
        }
    }

    public PairRecord? Load()
    {
        lock (_gate)
            return Read();
    }

    private PairRecord? Read()
    {
        if (!File.Exists(_pairPath))
            return null;
        try
        {
            var wrapper = JsonSerializer.Deserialize<ProtectedFile>(File.ReadAllText(_pairPath), Protocol.Json);
            if (wrapper == null || string.IsNullOrWhiteSpace(wrapper.Protected))
                return null;
            var plain = ProtectedData.Unprotect(
                Convert.FromBase64String(wrapper.Protected),
                null,
                DataProtectionScope.CurrentUser);
            return JsonSerializer.Deserialize<PairRecord>(plain, Protocol.Json);
        }
        catch (Exception ex)
        {
            Log.Error("pair file unreadable", ex);
            return null;
        }
    }

    public (bool Accepted, PairRecord? Record) Accept(string deviceId, string token)
    {
        lock (_gate)
        {
            var existing = Read();
            if (existing == null)
            {
                var created = new PairRecord(
                    deviceId,
                    Convert.ToHexString(RandomNumberGenerator.GetBytes(32)).ToLowerInvariant());
                Write(created);
                Log.Info("paired pad " + deviceId);
                return (true, created);
            }
            var sameDevice = string.Equals(existing.DeviceId, deviceId, StringComparison.Ordinal);
            if (sameDevice && string.IsNullOrEmpty(token))
            {
                Log.Info("hello reaccepted " + deviceId);
                return (true, existing);
            }
            var matches = sameDevice && string.Equals(existing.Token, token, StringComparison.Ordinal);
            return matches ? (true, existing) : (false, null);
        }
    }

    public void Forget()
    {
        lock (_gate)
        {
            if (File.Exists(_pairPath))
                File.Delete(_pairPath);
        }
        Log.Info("pair cleared");
    }

    private void Write(PairRecord record)
    {
        var plain = JsonSerializer.SerializeToUtf8Bytes(record, Protocol.Json);
        var protectedBytes = ProtectedData.Protect(plain, null, DataProtectionScope.CurrentUser);
        var wrapper = JsonSerializer.Serialize(new ProtectedFile(Convert.ToBase64String(protectedBytes)), Protocol.Json);
        File.WriteAllText(_pairPath, wrapper);
    }

    private sealed record HostFile(string Id);
    private sealed record ProtectedFile(string Protected);
}

internal sealed record PairRecord(string DeviceId, string Token);
