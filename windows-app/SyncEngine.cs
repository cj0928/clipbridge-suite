using System;
using System.Collections.Generic;
using System.Linq;
using System.Text.Json.Nodes;
using System.Threading.Tasks;

namespace ClipBridgeWin;

public sealed class SyncEngine : IDisposable
{
    private readonly AppConfig _cfg;
    private readonly Action<string> _writeLocalClipboard;
    private readonly Action<string> _onLog;
    private readonly Action _onPeersChanged;

    private readonly WifiTransport _wifi;
    private readonly BluetoothTransport _bluetooth;
    private readonly object _hashLock = new();
    private string _lastHash = string.Empty;

    public bool IsPaused { get; set; }

    public SyncEngine(
        AppConfig cfg,
        Action<string> writeLocalClipboard,
        Action<string> onLog,
        Action onPeersChanged)
    {
        _cfg = cfg;
        _writeLocalClipboard = writeLocalClipboard;
        _onLog = onLog;
        _onPeersChanged = onPeersChanged;

        _wifi = new WifiTransport(cfg, HandleIncomingPayload, onLog, onPeersChanged);
        _bluetooth = new BluetoothTransport(cfg, HandleIncomingPayload, onLog, onPeersChanged);
    }

    public void Start()
    {
        _wifi.Start();
        _bluetooth.Start();
    }

    public void Stop()
    {
        _wifi.Stop();
        _bluetooth.Stop();
    }

    public IReadOnlyList<PeerInfo> GetAllPeers()
    {
        return _wifi.GetActivePeers()
            .Concat(_bluetooth.GetConnectedPeers())
            .ToList();
    }

    public void SeedInitialHash(string? text)
    {
        if (string.IsNullOrEmpty(text)) return;
        lock (_hashLock)
        {
            _lastHash = SyncProtocol.Sha256(text);
        }
    }

    public void OnLocalClipboardChanged(string text, bool force = false)
    {
        if (IsPaused || string.IsNullOrEmpty(text)) return;

        var hash = SyncProtocol.Sha256(text);
        lock (_hashLock)
        {
            if (!force && hash == _lastHash) return;
            _lastHash = hash;
        }

        _ = Task.Run(async () =>
        {
            var body = SyncProtocol.BuildClipBody(_cfg, text);
            var frame = SyncProtocol.EncodeFrame(body);

            // 1. 优先通过 Wi-Fi 广播给所有局域网在线设备
            var reachedViaWifi = await _wifi.BroadcastClipAsync(frame);
            // 2. 对未通过 Wi-Fi 触达的蓝牙已连设备，自动走蓝牙 SPP 发送
            await _bluetooth.BroadcastClipAsync(body, reachedViaWifi);
        });
    }

    private void HandleIncomingPayload(JsonNode payload, string source)
    {
        if (IsPaused) return;

        var type = payload["type"]?.GetValue<string>() ?? "clip";
        if (type == "hello")
        {
            var name = payload["name"]?.GetValue<string>() ?? "未知设备";
            _onLog($"[{source}] 握手成功: {name}");
            return;
        }
        if (type != "clip") return;

        var originId = payload["device_id"]?.GetValue<string>();
        if (!string.IsNullOrEmpty(originId) && originId == _cfg.DeviceId) return;

        var text = payload["text"]?.GetValue<string>() ?? "";
        var sig = payload["sig"]?.GetValue<string>() ?? "";
        if (string.IsNullOrEmpty(text)) return;

        if (!SyncProtocol.ConstantTimeEquals(sig, SyncProtocol.Sign(_cfg.SecretKey, text)))
        {
            _onLog($"[{source}] 签名校验失败，请检查两端同步密钥是否一致");
            return;
        }

        var hash = SyncProtocol.Sha256(text);
        lock (_hashLock)
        {
            if (hash == _lastHash) return;
            _lastHash = hash;
        }

        _writeLocalClipboard(text);
        var preview = text.Replace("\r", " ").Replace("\n", " ");
        if (preview.Length > 40) preview = preview[..40] + "...";
        _onLog($"[收到<-{source}] ({text.Length} 字) {preview}");
    }

    public void Dispose() => Stop();
}
