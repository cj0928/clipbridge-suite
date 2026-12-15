using System;
using System.IO;
using System.Text.Json;

namespace ClipBridgeWin;

public sealed class AppConfig
{
    public string DeviceId { get; set; } = Guid.NewGuid().ToString("N");
    public string DeviceName { get; set; } = Environment.MachineName;
    public string SecretKey { get; set; } = "MyClipBridgeSecret2026";
    public int UdpPort { get; set; } = 52888;
    public int TcpPort { get; set; } = 52889;
    public bool EnableWifi { get; set; } = true;
    public bool EnableBluetooth { get; set; } = true;
    public bool StartMinimized { get; set; } = false;

    public static string ConfigFilePath
    {
        get
        {
            var dir = Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData),
                "ClipBridge");
            Directory.CreateDirectory(dir);
            return Path.Combine(dir, "config.json");
        }
    }

    public static AppConfig Load()
    {
        try
        {
            if (File.Exists(ConfigFilePath))
            {
                var json = File.ReadAllText(ConfigFilePath);
                var loaded = JsonSerializer.Deserialize<AppConfig>(json);
                if (loaded != null)
                {
                    if (string.IsNullOrWhiteSpace(loaded.DeviceId))
                        loaded.DeviceId = Guid.NewGuid().ToString("N");
                    if (string.IsNullOrWhiteSpace(loaded.DeviceName))
                        loaded.DeviceName = Environment.MachineName;
                    if (string.IsNullOrWhiteSpace(loaded.SecretKey))
                        loaded.SecretKey = "MyClipBridgeSecret2026";
                    return loaded;
                }
            }
        }
        catch
        {
        }

        var cfg = new AppConfig();
        cfg.Save();
        return cfg;
    }

    public void Save()
    {
        try
        {
            var json = JsonSerializer.Serialize(this, new JsonSerializerOptions { WriteIndented = true });
            File.WriteAllText(ConfigFilePath, json);
        }
        catch
        {
        }
    }
}
