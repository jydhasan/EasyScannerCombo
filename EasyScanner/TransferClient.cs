using System.IO;
using System.Net.Http;
using System.Text.Json;

namespace EasyScanner;

/// <summary>
/// HTTP client for the EasyScanner Android transfer server.
/// </summary>
public sealed class TransferClient : IDisposable
{
    private static readonly JsonSerializerOptions JsonOptions = new() { PropertyNameCaseInsensitive = true };
    private readonly HttpClient _http;

    public string BaseUrl { get; }

    public TransferClient(string host, int port)
    {
        BaseUrl = $"http://{host}:{port}";
        _http = new HttpClient { Timeout = Timeout.InfiniteTimeSpan };
    }

    public async Task<ServerInfo> GetInfoAsync(CancellationToken ct = default)
    {
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        cts.CancelAfter(TimeSpan.FromSeconds(4));
        var json = await _http.GetStringAsync($"{BaseUrl}/api/info", cts.Token).ConfigureAwait(false);
        return JsonSerializer.Deserialize<ServerInfo>(json, JsonOptions)
               ?? throw new InvalidOperationException("Empty response from device");
    }

    public async Task<RemoteListing> ListAsync(string path, CancellationToken ct = default)
    {
        var url = $"{BaseUrl}/api/list?path={Uri.EscapeDataString(path ?? "")}";
        var json = await _http.GetStringAsync(url, ct).ConfigureAwait(false);
        return JsonSerializer.Deserialize<RemoteListing>(json, JsonOptions) ?? new RemoteListing();
    }

    /// <summary>
    /// Streams a remote file to a local path. <paramref name="onBytes"/> is invoked from a
    /// background thread with the number of bytes read in each chunk.
    /// </summary>
    public async Task DownloadToFileAsync(string remotePath, string localPath, Action<int>? onBytes, CancellationToken ct = default)
    {
        var url = $"{BaseUrl}/api/download?path={Uri.EscapeDataString(remotePath ?? "")}";
        using var response = await _http.GetAsync(url, HttpCompletionOption.ResponseHeadersRead, ct).ConfigureAwait(false);
        if (!response.IsSuccessStatusCode)
        {
            throw new InvalidOperationException($"Server returned {(int)response.StatusCode} for {remotePath}");
        }

        await using var stream = await response.Content.ReadAsStreamAsync(ct).ConfigureAwait(false);
        await using var file = new FileStream(localPath, FileMode.Create, FileAccess.Write, FileShare.None, 64 * 1024, useAsync: true);
        var buffer = new byte[64 * 1024];
        int read;
        while ((read = await stream.ReadAsync(buffer.AsMemory(0, buffer.Length), ct).ConfigureAwait(false)) > 0)
        {
            await file.WriteAsync(buffer.AsMemory(0, read), ct).ConfigureAwait(false);
            onBytes?.Invoke(read);
        }
    }

    public void Dispose() => _http.Dispose();
}
