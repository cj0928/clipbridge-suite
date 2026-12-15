using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Linq;
using System.Text;
using System.Text.Json.Nodes;
using System.Threading;
using System.Threading.Tasks;
using Windows.Devices.Bluetooth;
using Windows.Devices.Bluetooth.Rfcomm;
using Windows.Devices.Enumeration;
using Windows.Networking.Sockets;
using Windows.Storage.Streams;

namespace ClipBridgeWin;

/// <summary>
/// 原生 Windows 10/11 WinRT 蓝牙 SPP (RFCOMM) 传输层：
/// 1. 内置 SPP 服务端广告，安卓手机无需配置虚拟 COM 口即可直接蓝牙连接本机；
/// 2. 自动扫描已配对蓝牙设备并尝试连接运行 ClipBridge 的设备（支持多设备同时在线）。
/// </summary>
public sealed class BluetoothTransport : IDisposable
{
    private sealed class BtSession : IDisposable
    {
        public string MacKey { get; }
        public string DeviceId { get; set; }
        public string DeviceName { get; set; }
        public StreamSocket Socket { get; }
        public SemaphoreSlim WriteLock { get; } = new(1, 1);

        public BtSession(string macKey, string deviceName, StreamSocket socket)
        {
            MacKey = macKey;
            DeviceId = $"bt_{macKey}";
            DeviceName = deviceName;
            Socket = socket;
        }

        public async Task<bool> SendBodyAsync(byte[] body)
        {
            await WriteLock.WaitAsync();
            try
            {
                using var writer = new DataWriter(Socket.OutputStream)
                {
                    ByteOrder = Windows.Storage.Streams.ByteOrder.BigEndian
                };
                writer.WriteUInt32((uint)body.Length);
                writer.WriteBytes(body);
                await writer.StoreAsync();
                await writer.FlushAsync();
                writer.DetachStream();
                return true;
            }
            catch
            {
                return false;
            }
            finally
            {
                WriteLock.Release();
            }
        }

        public void Dispose()
        {
            try { Socket.Dispose(); } catch { }
            try { WriteLock.Dispose(); } catch { }
        }
    }

    private readonly AppConfig _cfg;
    private readonly Action<JsonNode, string> _onPayload;
    private readonly Action<string> _onLog;
    private readonly Action _onPeersChanged;

    private readonly ConcurrentDictionary<string, BtSession> _sessions = new();
    private CancellationTokenSource? _cts;
    private RfcommServiceProvider? _provider;
    private StreamSocketListener? _listener;

    public bool IsAdvertising { get; private set; }

    public BluetoothTransport(
        AppConfig cfg,
        Action<JsonNode, string> onPayload,
        Action<string> onLog,
        Action onPeersChanged)
    {
        _cfg = cfg;
        _onPayload = onPayload;
        _onLog = onLog;
        _onPeersChanged = onPeersChanged;
    }

    public IReadOnlyList<PeerInfo> GetConnectedPeers()
    {
        return _sessions.Values
            .Select(s => new PeerInfo($"bt:{s.MacKey}", s.DeviceId, s.DeviceName, "蓝牙 SPP", s.MacKey, 0, DateTime.UtcNow))
            .OrderBy(p => p.Name)
            .ToList();
    }

    public void Start()
    {
        if (!_cfg.EnableBluetooth || _cts != null) return;
        _cts = new CancellationTokenSource();
        var ct = _cts.Token;

        _ = Task.Run(() => StartServerAsync(ct), ct);
        _ = Task.Run(() => OutgoingScanLoopAsync(ct), ct);
    }

    public void Stop()
    {
        if (_cts == null) return;
        try { _cts.Cancel(); } catch { }
        try { _provider?.StopAdvertising(); } catch { }
        try { _listener?.Dispose(); } catch { }
        IsAdvertising = false;
        _provider = null;
        _listener = null;

        foreach (var kv in _sessions)
        {
            if (_sessions.TryRemove(kv.Key, out var session))
            {
                session.Dispose();
            }
        }

        _cts.Dispose();
        _cts = null;
        _onPeersChanged();
    }

    public async Task BroadcastClipAsync(byte[] body, HashSet<string> skipDeviceIds)
    {
        if (!_cfg.EnableBluetooth || _sessions.IsEmpty) return;

        foreach (var kv in _sessions)
        {
            var session = kv.Value;
            if (skipDeviceIds.Contains(session.DeviceId))
                continue;

            bool ok = await session.SendBodyAsync(body);
            if (ok)
            {
                _onLog($"[推送->蓝牙] -> {session.DeviceName} ({session.MacKey})");
            }
            else
            {
                if (_sessions.TryRemove(kv.Key, out var dead))
                {
                    dead.Dispose();
                    _onPeersChanged();
                }
            }
        }
    }

    private async Task StartServerAsync(CancellationToken ct)
    {
        try
        {
            var provider = await RfcommServiceProvider.CreateAsync(RfcommServiceId.SerialPort);
            if (provider == null)
            {
                _onLog("[蓝牙] 未检测到可用蓝牙适配器或蓝牙未开启。");
                return;
            }

            var listener = new StreamSocketListener();
            listener.ConnectionReceived += OnConnectionReceived;
            await listener.BindServiceNameAsync(
                provider.ServiceId.AsString(),
                SocketProtectionLevel.BluetoothEncryptionAllowNullAuthentication);

            provider.StartAdvertising(listener);
            _provider = provider;
            _listener = listener;
            IsAdvertising = true;
            _onLog("[蓝牙] 原生 SPP 服务端已开启（手机可直接蓝牙直连，无需建 COM 端口）");
        }
        catch (Exception ex)
        {
            IsAdvertising = false;
            _onLog($"[蓝牙] 启动服务端跳过（蓝牙可能未开启）: {ex.Message}");
        }
    }

    private void OnConnectionReceived(StreamSocketListener sender, StreamSocketListenerConnectionReceivedEventArgs args)
    {
        var socket = args.Socket;
        _ = Task.Run(async () =>
        {
            string macKey = socket.Information.RemoteHostName?.CanonicalName ?? Guid.NewGuid().ToString("N")[..8];
            string devName = macKey;
            try
            {
                using var btDev = await BluetoothDevice.FromHostNameAsync(socket.Information.RemoteHostName);
                if (btDev != null)
                {
                    macKey = FormatBluetoothAddress(btDev.BluetoothAddress);
                    devName = string.IsNullOrWhiteSpace(btDev.Name) ? macKey : btDev.Name;
                }
            }
            catch
            {
            }

            await RunSessionAsync(macKey, devName, socket, _cts?.Token ?? CancellationToken.None);
        });
    }

    private async Task OutgoingScanLoopAsync(CancellationToken ct)
    {
        await Task.Delay(2500, ct);
        while (!ct.IsCancellationRequested)
        {
            try
            {
                var selector = BluetoothDevice.GetDeviceSelectorFromPairingState(true);
                var devices = await DeviceInformation.FindAllAsync(selector);
                foreach (var info in devices)
                {
                    if (ct.IsCancellationRequested) break;
                    try
                    {
                        using var btDev = await BluetoothDevice.FromIdAsync(info.Id);
                        if (btDev == null) continue;

                        string macKey = FormatBluetoothAddress(btDev.BluetoothAddress);
                        if (_sessions.ContainsKey(macKey)) continue;

                        var svcResult = await btDev.GetRfcommServicesForIdAsync(
                            RfcommServiceId.SerialPort,
                            BluetoothCacheMode.Uncached);

                        if (svcResult.Error != BluetoothError.Success || svcResult.Services.Count == 0)
                            continue;

                        var service = svcResult.Services[0];
                        var socket = new StreamSocket();
                        try
                        {
                            await socket.ConnectAsync(
                                service.ConnectionHostName,
                                service.ConnectionServiceName,
                                SocketProtectionLevel.BluetoothEncryptionAllowNullAuthentication);

                            string devName = string.IsNullOrWhiteSpace(btDev.Name) ? macKey : btDev.Name;
                            _ = Task.Run(() => RunSessionAsync(macKey, devName, socket, ct), ct);
                        }
                        catch
                        {
                            socket.Dispose();
                        }
                        finally
                        {
                            foreach (var s in svcResult.Services) s.Dispose();
                        }
                    }
                    catch
                    {
                    }
                }
            }
            catch
            {
            }

            try
            {
                await Task.Delay(12000, ct);
            }
            catch (OperationCanceledException)
            {
                break;
            }
        }
    }

    private async Task RunSessionAsync(string macKey, string devName, StreamSocket socket, CancellationToken ct)
    {
        var session = new BtSession(macKey, devName, socket);
        if (_sessions.TryGetValue(macKey, out var old))
        {
            old.Dispose();
        }
        _sessions[macKey] = session;
        _onLog($"[蓝牙已连接] {devName} ({macKey})");
        _onPeersChanged();

        // 发送握手帧告知本机 DeviceId 与名称
        await session.SendBodyAsync(SyncProtocol.BuildHelloBody(_cfg));

        try
        {
            using var reader = new DataReader(socket.InputStream)
            {
                ByteOrder = Windows.Storage.Streams.ByteOrder.BigEndian
            };

            while (!ct.IsCancellationRequested)
            {
                uint hdrCount = await reader.LoadAsync(4);
                if (hdrCount < 4) break;

                uint length = reader.ReadUInt32();
                if (length == 0 || length > SyncProtocol.MaxFrameSize) break;

                uint bodyCount = await reader.LoadAsync(length);
                if (bodyCount < length) break;

                var body = new byte[length];
                reader.ReadBytes(body);

                var payload = JsonNode.Parse(body);
                if (payload == null) continue;

                var remoteId = payload["device_id"]?.GetValue<string>();
                var remoteName = payload["name"]?.GetValue<string>();
                bool metaChanged = false;
                if (!string.IsNullOrEmpty(remoteId) && session.DeviceId != remoteId)
                {
                    session.DeviceId = remoteId;
                    metaChanged = true;
                }
                if (!string.IsNullOrEmpty(remoteName) && session.DeviceName != remoteName)
                {
                    session.DeviceName = remoteName;
                    metaChanged = true;
                }
                if (metaChanged) _onPeersChanged();

                _onPayload(payload, $"蓝牙 ({session.DeviceName})");
            }
        }
        catch
        {
        }
        finally
        {
            if (_sessions.TryRemove(macKey, out var removed))
            {
                removed.Dispose();
                _onLog($"[蓝牙已断开] {session.DeviceName} ({macKey})");
                _onPeersChanged();
            }
        }
    }

    private static string FormatBluetoothAddress(ulong address)
    {
        var bytes = BitConverter.GetBytes(address);
        return string.Format("{0:X2}:{1:X2}:{2:X2}:{3:X2}:{4:X2}:{5:X2}",
            bytes[5], bytes[4], bytes[3], bytes[2], bytes[1], bytes[0]);
    }

    public void Dispose() => Stop();
}
