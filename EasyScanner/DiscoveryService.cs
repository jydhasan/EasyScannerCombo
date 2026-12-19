using System.Net;
using System.Net.Sockets;
using System.Text;

namespace EasyScanner;

public sealed class DiscoveredDevice
{
    public string Host { get; init; } = "";
    public int Port { get; init; } = 8756;
    public string Name { get; set; } = "";
    public string Address => $"{Host}:{Port}";
    public DateTime LastSeen { get; set; } = DateTime.UtcNow;

    public override string ToString() => string.IsNullOrWhiteSpace(Name) ? Address : $"{Name}  —  {Address}";
}

/// <summary>
/// Listens for UDP discovery broadcasts sent by EasyScanner on Android.
/// </summary>
public sealed class DiscoveryService : IDisposable
{
    public const int DiscoveryPort = 8755;
    private const string Tag = "EASYSCANNER";

    private readonly UdpClient _udp;
    private CancellationTokenSource? _cts;

    public event Action<DiscoveredDevice>? DeviceFound;

    public DiscoveryService()
    {
        _udp = new UdpClient();
        _udp.Client.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
        _udp.Client.Bind(new IPEndPoint(IPAddress.Any, DiscoveryPort));
    }

    public void Start()
    {
        _cts = new CancellationTokenSource();
        _ = Task.Run(() => ListenAsync(_cts.Token));
    }

    private async Task ListenAsync(CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            try
            {
                var result = await _udp.ReceiveAsync(ct).ConfigureAwait(false);
                var text = Encoding.UTF8.GetString(result.Buffer).Trim();
                // Format: EASYSCANNER|port|deviceName
                var parts = text.Split('|', 3);
                if (parts.Length < 2 || parts[0] != Tag) continue;
                if (!int.TryParse(parts[1], out var port) || port <= 0 || port > 65535) continue;

                var device = new DiscoveredDevice
                {
                    Host = result.RemoteEndPoint.Address.MapToIPv4().ToString(),
                    Port = port,
                    Name = parts.Length > 2 && parts[2].Length > 0 ? parts[2] : "Android device"
                };
                DeviceFound?.Invoke(device);
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch (ObjectDisposedException)
            {
                break;
            }
            catch (SocketException)
            {
                // Ignore transient socket errors and keep listening.
            }
            catch
            {
                // Ignore malformed packets.
            }
        }
    }

    public void Dispose()
    {
        try { _cts?.Cancel(); } catch { }
        try { _udp.Dispose(); } catch { }
    }
}
