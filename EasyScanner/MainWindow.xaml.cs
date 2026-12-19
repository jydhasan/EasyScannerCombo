using System.Collections.ObjectModel;
using System.Diagnostics;
using System.IO;
using System.Net.Http;
using System.Text.Json;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Threading;

namespace EasyScanner;

public partial class MainWindow : Window
{
    private readonly ObservableCollection<DiscoveredDevice> _devices = new();
    private readonly Dictionary<string, DiscoveredDevice> _deviceMap = new(StringComparer.OrdinalIgnoreCase);
    private readonly ObservableCollection<RemoteRow> _rows = new();
    private readonly ObservableCollection<string> _log = new();

    private DiscoveryService? _discovery;
    private TransferClient? _client;
    private DispatcherTimer? _pruneTimer;
    private CancellationTokenSource? _transferCts;
    private string _currentPath = "";
    private bool _autoConnectAttempted;
    private bool _suppressDeviceSelection;
    private bool _syncingSelectAll;

    private static readonly Brush DotGreen = Freeze(new SolidColorBrush(Color.FromRgb(0x22, 0xC5, 0x5E)));
    private static readonly Brush DotRed = Freeze(new SolidColorBrush(Color.FromRgb(0xEF, 0x44, 0x44)));
    private static readonly Brush DotAmber = Freeze(new SolidColorBrush(Color.FromRgb(0xF5, 0x9E, 0x0B)));
    private static readonly Brush DotGray = Freeze(new SolidColorBrush(Color.FromRgb(0x94, 0xA3, 0xB8)));

    private static Brush Freeze(SolidColorBrush brush)
    {
        brush.Freeze();
        return brush;
    }

    public MainWindow()
    {
        InitializeComponent();
        FilesGrid.ItemsSource = _rows;
        DeviceBox.ItemsSource = _devices;
        LogList.ItemsSource = _log;

        LoadSettings();

        Loaded += MainWindow_Loaded;
        Closing += MainWindow_Closing;
    }

    // ---------------------------------------------------------------- Startup / shutdown

    private void MainWindow_Loaded(object sender, RoutedEventArgs e)
    {
        try
        {
            _discovery = new DiscoveryService();
            _discovery.DeviceFound += device => Dispatcher.BeginInvoke(new Action(() => HandleDiscovered(device)));
            _discovery.Start();
            AddLog($"Listening for EasyScanner devices on UDP {DiscoveryService.DiscoveryPort}…");
        }
        catch (Exception ex)
        {
            AddLog("Discovery unavailable: " + ex.Message + " — enter the phone's IP manually.");
        }

        _pruneTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(3) };
        _pruneTimer.Tick += (_, _) => PruneDevices();
        _pruneTimer.Start();

        UpdateUiState();
    }

    private void MainWindow_Closing(object? sender, System.ComponentModel.CancelEventArgs e)
    {
        try { _transferCts?.Cancel(); } catch { }
        try { _pruneTimer?.Stop(); } catch { }
        try { _discovery?.Dispose(); } catch { }
        try { _client?.Dispose(); } catch { }
        SaveSettings();
    }

    // ---------------------------------------------------------------- Discovery

    private void HandleDiscovered(DiscoveredDevice device)
    {
        if (_deviceMap.TryGetValue(device.Address, out var existing))
        {
            existing.LastSeen = DateTime.UtcNow;
            return;
        }

        _deviceMap[device.Address] = device;

        _suppressDeviceSelection = true;
        _devices.Add(device);
        if (DeviceBox.SelectedItem == null)
        {
            DeviceBox.SelectedItem = device;
        }
        _suppressDeviceSelection = false;

        if (HostBox.Text.Trim().Length == 0)
        {
            HostBox.Text = device.Host;
            PortBox.Text = device.Port.ToString();
        }

        AddLog($"Found {device.Name} at {device.Address}");

        if (_client == null && !_autoConnectAttempted)
        {
            _autoConnectAttempted = true;
            _ = ConnectAsync(device.Host, device.Port);
        }
    }

    private void PruneDevices()
    {
        var cutoff = DateTime.UtcNow.AddSeconds(-20);
        var stale = _devices.Where(d => d.LastSeen < cutoff).ToList();
        if (stale.Count == 0) return;

        var selected = DeviceBox.SelectedItem as DiscoveredDevice;
        _suppressDeviceSelection = true;
        foreach (var device in stale)
        {
            _deviceMap.Remove(device.Address);
            _devices.Remove(device);
        }
        if (selected != null && stale.Contains(selected))
        {
            DeviceBox.SelectedItem = null;
        }
        _suppressDeviceSelection = false;
    }

    private void DeviceBox_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_suppressDeviceSelection) return;
        if (DeviceBox.SelectedItem is DiscoveredDevice device)
        {
            HostBox.Text = device.Host;
            PortBox.Text = device.Port.ToString();
        }
    }

    // ---------------------------------------------------------------- Connection

    private async void ConnectButton_Click(object sender, RoutedEventArgs e)
    {
        if (_client != null)
        {
            Disconnect();
            return;
        }

        var host = HostBox.Text.Trim();
        if (host.Length == 0)
        {
            SetConnectionStatus("Enter the phone's IP or pick a device", false);
            return;
        }
        if (!int.TryParse(PortBox.Text.Trim(), out var port) || port <= 0 || port > 65535)
        {
            SetConnectionStatus("Invalid port", false);
            return;
        }
        await ConnectAsync(host, port);
    }

    private void HostBox_KeyDown(object sender, KeyEventArgs e)
    {
        if (e.Key == Key.Enter && _client == null)
        {
            e.Handled = true;
            ConnectButton_Click(sender, e);
        }
    }

    private async Task ConnectAsync(string rawHost, int port)
    {
        if (_client != null) return;

        var host = NormalizeHost(rawHost, ref port);
        if (host.Length == 0)
        {
            SetConnectionStatus("Enter the phone's IP", false);
            return;
        }

        ConnectButton.IsEnabled = false;
        SetConnectionStatus("Connecting…", null);

        try
        {
            var client = new TransferClient(host, port);
            var info = await client.GetInfoAsync();

            _client = client;
            _currentPath = "";
            HostBox.Text = host;
            PortBox.Text = port.ToString();
            SetConnectionStatus($"Connected to {info.Device}", true);
            AddLog($"Connected to {info.Device} at {host}:{port}");
            await RefreshListingAsync("");
        }
        catch (Exception ex)
        {
            SetConnectionStatus("Connection failed", false);
            AddLog($"Connection failed: {ex.Message}");
        }
        finally
        {
            ConnectButton.IsEnabled = true;
            UpdateUiState();
            SaveSettings();
        }
    }

    private static string NormalizeHost(string rawHost, ref int port)
    {
        var host = rawHost.Trim();
        if (host.StartsWith("http://", StringComparison.OrdinalIgnoreCase)) host = host[7..];
        if (host.StartsWith("https://", StringComparison.OrdinalIgnoreCase)) host = host[8..];
        var slash = host.IndexOf('/');
        if (slash >= 0) host = host[..slash];

        var colon = host.LastIndexOf(':');
        if (colon > 0 && host.IndexOf(':') == colon && int.TryParse(host[(colon + 1)..], out var parsedPort))
        {
            if (parsedPort > 0 && parsedPort <= 65535) port = parsedPort;
            host = host[..colon];
        }

        return host.Trim();
    }

    private void Disconnect()
    {
        _client?.Dispose();
        _client = null;
        _rows.Clear();
        _currentPath = "";
        PathText.Text = "/";
        EmptyText.Visibility = Visibility.Visible;
        SelectAllBox.IsChecked = false;
        SetConnectionStatus("Not connected", false);
        UpdateUiState();
    }

    private void SetConnectionStatus(string text, bool? connected)
    {
        ConnectionStatusText.Text = text;
        ConnDot.Fill = connected switch
        {
            true => DotGreen,
            false => DotRed,
            null => DotAmber
        };
    }

    // ---------------------------------------------------------------- Remote browsing

    private async Task RefreshListingAsync(string path)
    {
        if (_client == null) return;

        try
        {
            var listing = await _client.ListAsync(path);
            _currentPath = listing.Path ?? "";
            PathText.Text = "/" + _currentPath;

            _syncingSelectAll = true;
            SelectAllBox.IsChecked = false;
            _syncingSelectAll = false;

            _rows.Clear();
            foreach (var item in listing.Items)
            {
                var row = new RemoteRow(item);
                row.PropertyChanged += (_, _) =>
                {
                    if (!_syncingSelectAll) UpdateSelectionSummary();
                };
                _rows.Add(row);
            }

            EmptyText.Text = "This folder is empty";
            EmptyText.Visibility = _rows.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
            UpdateUiState();
        }
        catch (Exception ex)
        {
            AddLog("Failed to list files: " + ex.Message);
        }
    }

    private async void UpButton_Click(object sender, RoutedEventArgs e)
    {
        if (_client == null || _currentPath.Length == 0) return;
        var index = _currentPath.LastIndexOf('/');
        var parent = index <= 0 ? "" : _currentPath[..index];
        await RefreshListingAsync(parent);
    }

    private async void RefreshButton_Click(object sender, RoutedEventArgs e)
    {
        await RefreshListingAsync(_currentPath);
    }

    private async void FilesGrid_MouseDoubleClick(object sender, MouseButtonEventArgs e)
    {
        if (FilesGrid.SelectedItem is RemoteRow { IsDir: true } row)
        {
            await RefreshListingAsync(row.Item.Path);
        }
    }

    private void SelectAllBox_Changed(object sender, RoutedEventArgs e)
    {
        if (_syncingSelectAll) return;
        var value = SelectAllBox.IsChecked == true;
        _syncingSelectAll = true;
        foreach (var row in _rows)
        {
            row.IsSelected = value;
        }
        _syncingSelectAll = false;
        UpdateUiState();
    }

    private void UpdateSelectionSummary()
    {
        var selectedCount = _rows.Count(r => r.IsSelected);
        _syncingSelectAll = true;
        SelectAllBox.IsChecked = _rows.Count > 0 && selectedCount == _rows.Count;
        _syncingSelectAll = false;
        UpdateUiState();
    }

    // ---------------------------------------------------------------- Destination / UI state

    private void BrowseButton_Click(object sender, RoutedEventArgs e)
    {
        var dialog = new Microsoft.Win32.OpenFolderDialog { Title = "Choose destination folder" };
        if (Directory.Exists(DestBox.Text.Trim()))
        {
            dialog.InitialDirectory = DestBox.Text.Trim();
        }
        if (dialog.ShowDialog(this) == true)
        {
            DestBox.Text = dialog.FolderName;
            SaveSettings();
        }
    }

    private void OpenFolderButton_Click(object sender, RoutedEventArgs e)
    {
        var folder = DestBox.Text.Trim();
        if (folder.Length == 0) return;
        try
        {
            Directory.CreateDirectory(folder);
            Process.Start(new ProcessStartInfo { FileName = folder, UseShellExecute = true });
        }
        catch (Exception ex)
        {
            AddLog("Cannot open folder: " + ex.Message);
        }
    }

    private void CancelButton_Click(object sender, RoutedEventArgs e)
    {
        _transferCts?.Cancel();
    }

    private void UpdateUiState()
    {
        var connected = _client != null;
        var busy = _transferCts != null;
        var selectedCount = _rows.Count(r => r.IsSelected);

        ConnectButton.Content = connected ? "Disconnect" : "Connect";
        ConnectButton.IsEnabled = !busy;
        DeviceBox.IsEnabled = !connected && !busy;
        HostBox.IsEnabled = !connected && !busy;
        PortBox.IsEnabled = !connected && !busy;
        UpButton.IsEnabled = connected && !busy && _currentPath.Length > 0;
        RefreshButton.IsEnabled = connected && !busy;
        DownloadFolderButton.IsEnabled = connected && !busy;
        DownloadSelectedButton.IsEnabled = connected && !busy && selectedCount > 0;
        DownloadSelectedButton.Content = selectedCount > 0
            ? $"Download Selected ({selectedCount})"
            : "Download Selected";
        SelectAllBox.IsEnabled = connected && !busy && _rows.Count > 0;
        BrowseButton.IsEnabled = !busy;
        DestBox.IsEnabled = !busy;
        CancelButton.IsEnabled = busy;
    }

    private void SetTransferStatus(string text)
    {
        TransferStatusText.Text = text;
    }

    private void UpdateProgress(long done, long total, string label)
    {
        var percent = total > 0 ? Math.Min(100.0, done * 100.0 / total) : 100.0;
        TransferProgress.Value = percent;
        ProgressText.Text = $"{percent:0}%";
        if (label.Length > 0)
        {
            TransferStatusText.Text = label;
        }
    }

    // ---------------------------------------------------------------- Downloads

    private async void DownloadSelectedButton_Click(object sender, RoutedEventArgs e)
    {
        var selected = _rows.Where(r => r.IsSelected).ToList();
        if (selected.Count == 0) return;

        var targets = selected
            .Select(row => (row.Item, SanitizeName(row.Item.Name)))
            .ToList();
        await DownloadTargetsAsync(targets);
    }

    private async void DownloadFolderButton_Click(object sender, RoutedEventArgs e)
    {
        if (_client == null) return;

        var targets = new List<(RemoteItem Item, string LocalRoot)>();
        if (_currentPath.Length == 0)
        {
            foreach (var row in _rows)
            {
                targets.Add((row.Item, SanitizeName(row.Item.Name)));
            }
        }
        else
        {
            var folderName = SanitizeName(_currentPath.Split('/').Last());
            foreach (var row in _rows)
            {
                targets.Add((row.Item, Path.Combine(folderName, SanitizeName(row.Item.Name))));
            }
        }

        if (targets.Count == 0)
        {
            SetTransferStatus("This folder is empty");
            return;
        }

        await DownloadTargetsAsync(targets);
    }

    private sealed record DownloadPlanItem(string RemotePath, string LocalPath, long Size, bool IsDir);

    private async Task CollectFolderAsync(TransferClient client, string remoteDirPath, string localDirPath, List<DownloadPlanItem> plan, CancellationToken ct)
    {
        ct.ThrowIfCancellationRequested();
        plan.Add(new DownloadPlanItem(remoteDirPath, localDirPath, 0, true));

        var listing = await client.ListAsync(remoteDirPath, ct);
        foreach (var child in listing.Items)
        {
            ct.ThrowIfCancellationRequested();
            var localChild = Path.Combine(localDirPath, SanitizeName(child.Name));
            if (child.IsDir)
            {
                await CollectFolderAsync(client, child.Path, localChild, plan, ct);
            }
            else
            {
                plan.Add(new DownloadPlanItem(child.Path, localChild, child.Size, false));
            }
        }
    }

    private async Task DownloadTargetsAsync(List<(RemoteItem Item, string LocalRoot)> targets)
    {
        if (_client == null || _transferCts != null) return;

        var destRoot = DestBox.Text.Trim();
        if (destRoot.Length == 0)
        {
            AddLog("Choose a destination folder first.");
            return;
        }
        try
        {
            Directory.CreateDirectory(destRoot);
        }
        catch (Exception ex)
        {
            AddLog("Invalid destination folder: " + ex.Message);
            return;
        }

        var client = _client;
        var cts = new CancellationTokenSource();
        _transferCts = cts;
        var ct = cts.Token;
        UpdateUiState();
        UpdateProgress(0, 0, "Preparing download…");
        TransferProgress.Value = 0;
        ProgressText.Text = "0%";

        string? currentTempPath = null;

        try
        {
            AddLog("Preparing download…");

            var plan = new List<DownloadPlanItem>();
            foreach (var (item, localRoot) in targets)
            {
                ct.ThrowIfCancellationRequested();
                var localPath = Path.Combine(destRoot, localRoot);
                if (item.IsDir)
                {
                    await CollectFolderAsync(client, item.Path, localPath, plan, ct);
                }
                else
                {
                    plan.Add(new DownloadPlanItem(item.Path, localPath, item.Size, false));
                }
            }

            var dirs = plan.Where(p => p.IsDir).ToList();
            var files = plan.Where(p => !p.IsDir).ToList();
            var totalBytes = files.Sum(f => f.Size);
            var totalFiles = files.Count;

            foreach (var dir in dirs)
            {
                ct.ThrowIfCancellationRequested();
                Directory.CreateDirectory(dir.LocalPath);
            }

            if (totalFiles == 0)
            {
                SetTransferStatus(dirs.Count > 0 ? "Created empty folder(s)" : "Nothing to download");
                AddLog(dirs.Count > 0 ? $"Created {dirs.Count} folder(s)" : "Nothing to download");
                return;
            }

            long totalDone = 0;
            long lastTick = 0;
            var filesDone = 0;

            foreach (var entry in files)
            {
                ct.ThrowIfCancellationRequested();

                filesDone++;
                var label = $"Downloading {filesDone}/{totalFiles} · {Path.GetFileName(entry.LocalPath)}";
                SetTransferStatus(label);

                var localDir = Path.GetDirectoryName(entry.LocalPath);
                if (!string.IsNullOrEmpty(localDir))
                {
                    Directory.CreateDirectory(localDir);
                }

                currentTempPath = entry.LocalPath + ".part";

                void OnBytes(int bytes)
                {
                    var done = Interlocked.Add(ref totalDone, bytes);
                    var now = Environment.TickCount64;
                    if (now - Interlocked.Read(ref lastTick) >= 80)
                    {
                        Interlocked.Exchange(ref lastTick, now);
                        Dispatcher.BeginInvoke(new Action(() =>
                        {
                            if (_transferCts != null)
                            {
                                UpdateProgress(done, totalBytes, "");
                            }
                        }));
                    }
                }

                await client.DownloadToFileAsync(entry.RemotePath, currentTempPath, OnBytes, ct);
                ct.ThrowIfCancellationRequested();
                File.Move(currentTempPath, entry.LocalPath, overwrite: true);
                currentTempPath = null;

                UpdateProgress(totalDone, totalBytes, $"Downloaded {filesDone}/{totalFiles} · {Path.GetFileName(entry.LocalPath)}");
            }

            UpdateProgress(totalBytes, totalBytes, "");
            SetTransferStatus($"Downloaded {totalFiles} file(s) to {destRoot}");
            AddLog($"Downloaded {totalFiles} file(s) ({RemoteRow.FormatSize(totalBytes)}) to {destRoot}");
        }
        catch (OperationCanceledException)
        {
            SetTransferStatus("Download cancelled");
            AddLog("Download cancelled");
        }
        catch (Exception ex)
        {
            SetTransferStatus("Download failed");
            AddLog("Download failed: " + ex.Message);
        }
        finally
        {
            if (currentTempPath != null)
            {
                try { File.Delete(currentTempPath); } catch { }
            }
            if (ReferenceEquals(_transferCts, cts))
            {
                _transferCts = null;
            }
            cts.Dispose();
            UpdateUiState();
        }
    }

    // ---------------------------------------------------------------- Helpers

    private static string SanitizeName(string name)
    {
        var cleaned = name.Trim();
        if (cleaned.Length == 0 || cleaned == "." || cleaned == "..") return "_";
        foreach (var invalid in Path.GetInvalidFileNameChars())
        {
            cleaned = cleaned.Replace(invalid, '_');
        }
        return cleaned;
    }

    private void AddLog(string message)
    {
        if (!Dispatcher.CheckAccess())
        {
            Dispatcher.BeginInvoke(new Action(() => AddLog(message)));
            return;
        }
        _log.Insert(0, $"[{DateTime.Now:HH:mm:ss}] {message}");
        while (_log.Count > 200)
        {
            _log.RemoveAt(_log.Count - 1);
        }
    }

    // ---------------------------------------------------------------- Settings

    private sealed class AppSettings
    {
        public string Host { get; set; } = "";
        public int Port { get; set; } = 8756;
        public string Destination { get; set; } = "";
    }

    private static string SettingsPath => Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData),
        "EasyScanner",
        "settings.json");

    private void LoadSettings()
    {
        var settings = new AppSettings();
        try
        {
            if (File.Exists(SettingsPath))
            {
                var json = File.ReadAllText(SettingsPath);
                settings = JsonSerializer.Deserialize<AppSettings>(json) ?? settings;
            }
        }
        catch
        {
            // Ignore broken settings and fall back to defaults.
        }

        HostBox.Text = settings.Host ?? "";
        PortBox.Text = (settings.Port > 0 && settings.Port <= 65535 ? settings.Port : 8756).ToString();
        DestBox.Text = string.IsNullOrWhiteSpace(settings.Destination)
            ? DefaultDestination()
            : settings.Destination;
    }

    private void SaveSettings()
    {
        try
        {
            var folder = Path.GetDirectoryName(SettingsPath);
            if (!string.IsNullOrEmpty(folder))
            {
                Directory.CreateDirectory(folder);
            }
            var settings = new AppSettings
            {
                Host = HostBox.Text.Trim(),
                Port = int.TryParse(PortBox.Text.Trim(), out var port) && port > 0 && port <= 65535 ? port : 8756,
                Destination = DestBox.Text.Trim()
            };
            File.WriteAllText(SettingsPath, JsonSerializer.Serialize(settings, new JsonSerializerOptions { WriteIndented = true }));
        }
        catch
        {
            // Saving settings is best-effort.
        }
    }

    private static string DefaultDestination()
    {
        var profile = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
        var downloads = Path.Combine(profile, "Downloads");
        if (Directory.Exists(downloads))
        {
            return Path.Combine(downloads, "EasyScanner");
        }
        return Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.MyDocuments), "EasyScanner");
    }
}
