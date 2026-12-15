using System;
using System.Buffers.Binary;
using System.IO;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Threading;
using System.Threading.Tasks;

namespace ClipBridgeWin;

public sealed record PeerInfo(
    string PeerKey,
    string DeviceId,
    string Name,
    string Channel,
    string Address,
    int TcpPort,
    DateTime LastSeenUtc);

public static class SyncProtocol
{
    public const int MaxFrameSize = 10 * 1024 * 1024; // 10 MB

    public static string Sign(string secretKey, string data)
    {
        using var hmac = new HMACSHA256(Encoding.UTF8.GetBytes(secretKey));
        var hash = hmac.ComputeHash(Encoding.UTF8.GetBytes(data));
        return Convert.ToHexString(hash).ToLowerInvariant();
    }

    public static string Sha256(string text)
    {
        var hash = SHA256.HashData(Encoding.UTF8.GetBytes(text));
        return Convert.ToHexString(hash).ToLowerInvariant();
    }

    public static bool ConstantTimeEquals(string? a, string? b)
    {
        if (string.IsNullOrEmpty(a) || string.IsNullOrEmpty(b))
            return false;
        var ba = Encoding.UTF8.GetBytes(a);
        var bb = Encoding.UTF8.GetBytes(b);
        return ba.Length == bb.Length && CryptographicOperations.FixedTimeEquals(ba, bb);
    }

    public static byte[] BuildClipBody(AppConfig cfg, string text)
    {
        var obj = new JsonObject
        {
            ["v"] = 2,
            ["type"] = "clip",
            ["device_id"] = cfg.DeviceId,
            ["name"] = cfg.DeviceName,
            ["text"] = text,
            ["ts"] = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(),
            ["sig"] = Sign(cfg.SecretKey, text)
        };
        return Encoding.UTF8.GetBytes(obj.ToJsonString());
    }

    public static byte[] BuildHelloBody(AppConfig cfg)
    {
        var obj = new JsonObject
        {
            ["v"] = 2,
            ["type"] = "hello",
            ["device_id"] = cfg.DeviceId,
            ["name"] = cfg.DeviceName,
            ["sig"] = Sign(cfg.SecretKey, $"CLIPBRIDGE_HELLO|{cfg.DeviceId}")
        };
        return Encoding.UTF8.GetBytes(obj.ToJsonString());
    }

    public static byte[] EncodeFrame(byte[] body)
    {
        var frame = new byte[4 + body.Length];
        BinaryPrimitives.WriteUInt32BigEndian(frame.AsSpan(0, 4), (uint)body.Length);
        Buffer.BlockCopy(body, 0, frame, 4, body.Length);
        return frame;
    }

    public static async Task<JsonNode?> ReadFrameAsync(Stream stream, CancellationToken ct)
    {
        var header = await ReadExactAsync(stream, 4, ct);
        if (header == null) return null;

        uint length = BinaryPrimitives.ReadUInt32BigEndian(header);
        if (length == 0 || length > MaxFrameSize) return null;

        var body = await ReadExactAsync(stream, (int)length, ct);
        if (body == null) return null;

        return JsonNode.Parse(body);
    }

    private static async Task<byte[]?> ReadExactAsync(Stream stream, int count, CancellationToken ct)
    {
        var buffer = new byte[count];
        int offset = 0;
        while (offset < count)
        {
            int read = await stream.ReadAsync(buffer.AsMemory(offset, count - offset), ct);
            if (read <= 0) return null;
            offset += read;
        }
        return buffer;
    }
}
