namespace AudioDeck;

internal static class Log
{
    private static readonly object Gate = new();
    private static string _path = "";

    public static string DirectoryPath { get; private set; } = "";

    public static void Init()
    {
        DirectoryPath = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData),
            "AudioDeck");
        System.IO.Directory.CreateDirectory(DirectoryPath);
        _path = Path.Combine(DirectoryPath, "companion.log");
        Info("AudioDeck companion starting");
    }

    public static void Info(string message) => Write("info", message);

    public static void Error(string message, Exception? exception = null)
    {
        var text = exception == null ? message : message + " " + exception;
        Write("error", text);
    }

    private static void Write(string level, string message)
    {
        var line = $"{DateTimeOffset.Now:yyyy-MM-dd HH:mm:ss} {level} {message}{Environment.NewLine}";
        lock (Gate)
        {
            try
            {
                File.AppendAllText(_path, line);
            }
            catch
            {
                // The process has no window. A failed log line must not take it down.
            }
        }
    }
}
