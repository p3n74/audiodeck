using Microsoft.Win32;

namespace AudioDeck;

internal static class Program
{
    private const string MutexName = "Local\\AudioDeck.Companion";

    public static async Task Main()
    {
        using var mutex = new Mutex(true, MutexName, out var created);
        if (!created)
            return;

        Log.Init();
        RegisterStartup();
        var pairs = new PairStore();
        using var audio = new AudioControl();
        using var discovery = new DiscoveryService(pairs.HostId);
        var link = new LinkServer(pairs.HostId, pairs, audio);
        using var cts = new CancellationTokenSource();
        Console.CancelKeyPress += (_, eventArgs) =>
        {
            eventArgs.Cancel = true;
            cts.Cancel();
        };
        AppDomain.CurrentDomain.ProcessExit += (_, _) => cts.Cancel();

        try
        {
            discovery.Start();
            Log.Info("host " + pairs.HostId + " as " + Environment.MachineName);
            await link.RunAsync(cts.Token);
        }
        catch (Exception ex)
        {
            Log.Error("companion stopped", ex);
        }
    }

    private static void RegisterStartup()
    {
        try
        {
            var path = Environment.ProcessPath;
            if (string.IsNullOrWhiteSpace(path))
                return;
            using var key = Registry.CurrentUser.OpenSubKey(@"Software\Microsoft\Windows\CurrentVersion\Run", writable: true);
            key?.SetValue("AudioDeck", "\"" + path + "\"");
        }
        catch (Exception ex)
        {
            Log.Error("startup registration", ex);
        }
    }
}
