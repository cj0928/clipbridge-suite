using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Linq;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text;
using System.Text.Json.Nodes;
using System.Threading;
using System.Threading.Tasks;

namespace ClipBridgeWin;

public sealed class WifiTransport : IDisposable
{
    private static readonly string[] VirtualKeywords =
    {
        "clash", "flclash", "meta", "mihomo", "wintun", "sing-box", "v2ray",
        "tun", "tap", "wireguard", "tailscale", "zerotier", "vpn",
        "hyper-v", "vethernet", "vmware", "virtualbox", "vbox", "wsl",
        "docker", "radmin", "hamachi", "bluetooth"
    };

    private readonly AppConfig _cfg;
    private readonly Action<JsonNode, string> _onPayload;
    private readonly Action<string> _onLog;
    private readonly Action _onPeersChanged;

    private readonly ConcurrentDictionary<string, PeerInfo> _peers = new();
    private CancellationTokenSource? _cts;
    private TcpListener? _tcpListener;
    private UdpClient? _udpClient;

    public WifiTransport(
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

    public IReadOnlyList<PeerInfo> GetActivePeers()
    {
        var cutoff = DateTime.UtcNow.AddSeconds(-30);
        foreach (var kv in _peers)
        {
            if (kv.Value.LastSeenUtc < cutoff)
            {
                _peers.TryRemove(kv.Key, out _);
            }
        }
        return _peers.Values.OrderBy(p => p.Name).ToList();
    }

    public void Start()
    {
        if (!_cfg.EnableWifi || _cts != null) return;
        _cts = new CancellationTokenSource();
        var ct = _cts.Token;

        var nets = GetLocalNetworks();
        var ipSummary = nets.Count > 0 ? string.Join(", ", nets.Select(n => n.Ip)) : "无可用物理局域网 IP";
        _onLog($"[Wi-Fi] 已启动监听 UDP:{_cfg.UdpPort} / TCP:{_cfg.TcpPort} | 物理局域网: {ipSummary}");

        _ = Task.Run(() => UdpDiscoveryLoopAsync(ct), ct);
        _ = Task.Run(() => TcpServerLoopAsync(ct), ct);
    }

    public void Stop()
    {
        if (_cts == null) return;
        try { _cts.Cancel(); } catch { }
        try { _tcpListener?.Stop(); } catch { }
        try { _udpClient?.Close(); } catch { }
        _cts.Dispose();
        _cts = null;
        _peers.Clear();
        _onPeersChanged();
    }

    public async Task<HashSet<string>> BroadcastClipAsync(byte[] frame)
    {
        var reachedIds = new HashSet<string>();
        if (!_cfg.EnableWifi) return reachedIds;

        var peers = GetActivePeers();
        var tasks = peers.Select(async peer =>
        {
            try
            {
                using var client = new TcpClient();
                using var cts = new CancellationTokenSource(TimeSpan.FromMilliseconds(2000));
                await client.ConnectAsync(peer.Address, peer.TcpPort, cts.Token);
                var stream = client.GetStream();
                await stream.WriteAsync(frame, cts.Token);
                await stream.FlushAsync(cts.Token);
                lock (reachedIds) { reachedIds.Add(peer.DeviceId); }
                _onLog($"[推送->Wi-Fi] -> {peer.Name} ({peer.Address})");
            }
            catch (Exception ex)
            {
                _onLog($"[Wi-Fi 推送失败] {peer.Name} ({peer.Address}:{peer.TcpPort}): {ex.Message}");
            }
        });

        await Task.WhenAll(tasks);
        return reachedIds;
    }

    private byte[] BuildHelloBytes(bool isReply)
    {
        var hello = new JsonObject
        {
            ["magic"] = "CLIPBRIDGE_HELLO",
            ["v"] = 2,
            ["device_id"] = _cfg.DeviceId,
            ["name"] = _cfg.DeviceName,
            ["tcp_port"] = _cfg.TcpPort,
            ["reply"] = isReply,
            ["sig"] = SyncProtocol.Sign(_cfg.SecretKey, $"HELLO|{_cfg.DeviceId}")
        };
        return Encoding.UTF8.GetBytes(hello.ToJsonString());
    }

    private static bool IsVirtualAdapter(NetworkInterface nic)
    {
        if (nic.NetworkInterfaceType == NetworkInterfaceType.Tunnel ||
            nic.NetworkInterfaceType == NetworkInterfaceType.Ppp)
        {
            return true;
        }
        var label = $"{nic.Name} {nic.Description}".ToLowerInvariant();
        return VirtualKeywords.Any(k => label.Contains(k, StringComparison.Ordinal));
    }

    private static bool IsSkippedIpv4(byte[] ipBytes)
    {
        // Loopback 127.0.0.0/8, Link-Local 169.254.0.0/16, Fake-IP 198.18.0.0/15
        if (ipBytes[0] == 127) return true;
        if (ipBytes[0] == 169 && ipBytes[1] == 254) return true;
        if (ipBytes[0] == 198 && (ipBytes[1] == 18 || ipBytes[1] == 19)) return true;
        return false;
    }

    private static List<(string Ip, string Broadcast)> GetLocalNetworks()
    {
        var physical = new List<(string, string)>();
        var fallback = new List<(string, string)>();
        var seen = new HashSet<string>();

        try
        {
            foreach (var nic in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (nic.OperationalStatus != OperationalStatus.Up) continue;
                if (nic.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;

                bool isVirtual = IsVirtualAdapter(nic);
                var props = nic.GetIPProperties();
                foreach (var ua in props.UnicastAddresses)
                {
                    if (ua.Address.AddressFamily != AddressFamily.InterNetwork) continue;
                    var ipBytes = ua.Address.GetAddressBytes();
                    if (IsSkippedIpv4(ipBytes)) continue;

                    var ipStr = ua.Address.ToString();
                    if (!seen.Add(ipStr)) continue;

                    var maskBytes = ua.IPv4Mask?.GetAddressBytes() ?? new byte[] { 255, 255, 255, 0 };
                    var bcastBytes = new byte[4];
                    for (int i = 0; i < 4; i++)
                    {
                        bcastBytes[i] = (byte)(ipBytes[i] | ~maskBytes[i]);
                    }
                    var entry = (ipStr, new IPAddress(bcastBytes).ToString());
                    if (isVirtual)
                        fallback.Add(entry);
                    else
                        physical.Add(entry);
                }
            }
        }
        catch
        {
        }

        return physical.Count > 0 ? physical : fallback;
    }

    private async Task UdpDiscoveryLoopAsync(CancellationToken ct)
    {
        try
        {
            _udpClient = new UdpClient();
            _udpClient.Client.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
            _udpClient.EnableBroadcast = true;
            _udpClient.Client.Bind(new IPEndPoint(IPAddress.Any, _cfg.UdpPort));

            _ = Task.Run(() => UdpReceiveLoopAsync(_udpClient, ct), ct);

            while (!ct.IsCancellationRequested)
            {
                var bytes = BuildHelloBytes(isReply: false);
                var nets = GetLocalNetworks();
                foreach (var (ip, bcast) in nets)
                {
                    try
                    {
                        // 绑定具体物理网卡源 IP 发送，绕过 FlClash 等 TUN 虚拟网卡默认路由
                        using var sender = new UdpClient(new IPEndPoint(IPAddress.Parse(ip), 0))
                        {
                            EnableBroadcast = true
                        };
                        foreach (var target in new HashSet<string> { bcast, "255.255.255.255" })
                        {
                            try
                            {
                                await sender.SendAsync(bytes, bytes.Length, new IPEndPoint(IPAddress.Parse(target), _cfg.UdpPort));
                            }
                            catch
                            {
                            }
                        }
                    }
                    catch
                    {
                    }
                }

                var before = _peers.Count;
                GetActivePeers();
                if (_peers.Count != before) _onPeersChanged();

                await Task.Delay(3000, ct);
            }
        }
        catch (OperationCanceledException)
        {
        }
        catch (Exception ex)
        {
            _onLog($"[Wi-Fi UDP 异常] {ex.Message}");
        }
    }

    private async Task UdpReceiveLoopAsync(UdpClient udp, CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            try
            {
                var result = await udp.ReceiveAsync(ct);
                var remoteIp = result.RemoteEndPoint.Address.ToString();
                var json = JsonNode.Parse(result.Buffer);
                if (json == null) continue;

                if (json["magic"]?.GetValue<string>() != "CLIPBRIDGE_HELLO") continue;

                var deviceId = json["device_id"]?.GetValue<string>() ?? "";
                if (string.IsNullOrEmpty(deviceId) || deviceId == _cfg.DeviceId) continue;

                var sig = json["sig"]?.GetValue<string>() ?? "";
                bool valid =
                    SyncProtocol.ConstantTimeEquals(sig, SyncProtocol.Sign(_cfg.SecretKey, $"HELLO|{deviceId}")) ||
                    SyncProtocol.ConstantTimeEquals(sig, SyncProtocol.Sign(_cfg.SecretKey, $"{deviceId}|{remoteIp}")) ||
                    SyncProtocol.ConstantTimeEquals(sig, SyncProtocol.Sign(_cfg.SecretKey, remoteIp));
                if (!valid) continue;

                var name = json["name"]?.GetValue<string>() ?? remoteIp;
                var tcpPort = json["tcp_port"]?.GetValue<int>() ?? _cfg.TcpPort;
                var peerKey = $"wifi:{deviceId}";
                bool isNew = !_peers.ContainsKey(peerKey);

                _peers[peerKey] = new PeerInfo(peerKey, deviceId, name, "Wi-Fi", remoteIp, tcpPort, DateTime.UtcNow);
                if (isNew)
                {
                    _onLog($"[Wi-Fi 发现] 设备上线: {name} ({remoteIp})");
                    _onPeersChanged();
                }

                // 立即向对端 IP 发送点对点单播回包，穿透手机 Wi-Fi 广播省电过滤
                if (json["reply"]?.GetValue<bool>() != true)
                {
                    try
                    {
                        var replyBytes = BuildHelloBytes(isReply: true);
                        await udp.SendAsync(replyBytes, replyBytes.Length, new IPEndPoint(result.RemoteEndPoint.Address, _cfg.UdpPort));
                    }
                    catch
                    {
                    }
                }
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch
            {
            }
        }
    }

    private async Task TcpServerLoopAsync(CancellationToken ct)
    {
        try
        {
            _tcpListener = new TcpListener(IPAddress.Any, _cfg.TcpPort);
            _tcpListener.Server.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
            _tcpListener.Start();

            while (!ct.IsCancellationRequested)
            {
                var client = await _tcpListener.AcceptTcpClientAsync(ct);
                _ = Task.Run(() => HandleTcpClientAsync(client, ct), ct);
            }
        }
        catch (OperationCanceledException)
        {
        }
        catch (Exception ex)
        {
            _onLog($"[Wi-Fi TCP 异常] {ex.Message}");
        }
    }

    private async Task HandleTcpClientAsync(TcpClient client, CancellationToken ct)
    {
        using (client)
        {
            try
            {
                using var timeoutCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
                timeoutCts.CancelAfter(TimeSpan.FromSeconds(6));

                var remoteIp = (client.Client.RemoteEndPoint as IPEndPoint)?.Address.ToString() ?? "Wi-Fi";
                var payload = await SyncProtocol.ReadFrameAsync(client.GetStream(), timeoutCts.Token);
                if (payload == null) return;

                var devId = payload["device_id"]?.GetValue<string>();
                var name = payload["name"]?.GetValue<string>() ?? remoteIp;
                if (!string.IsNullOrEmpty(devId) && devId != _cfg.DeviceId)
                {
                    var peerKey = $"wifi:{devId}";
                    bool isNew = !_peers.ContainsKey(peerKey);
                    _peers[peerKey] = new PeerInfo(peerKey, devId, name, "Wi-Fi", remoteIp, _cfg.TcpPort, DateTime.UtcNow);
                    if (isNew) _onPeersChanged();
                }

                _onPayload(payload, $"Wi-Fi ({name})");
            }
            catch
            {
            }
        }
    }

    public void Dispose() => Stop();
}
