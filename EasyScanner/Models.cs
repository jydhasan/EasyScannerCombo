using System.ComponentModel;
using System.Text.Json.Serialization;

namespace EasyScanner;

public sealed class ServerInfo
{
    [JsonPropertyName("app")] public string App { get; set; } = "";
    [JsonPropertyName("device")] public string Device { get; set; } = "";
    [JsonPropertyName("port")] public int Port { get; set; }
    [JsonPropertyName("version")] public int Version { get; set; }
}

public sealed class RemoteItem
{
    [JsonPropertyName("name")] public string Name { get; set; } = "";
    [JsonPropertyName("path")] public string Path { get; set; } = "";
    [JsonPropertyName("isDir")] public bool IsDir { get; set; }
    [JsonPropertyName("size")] public long Size { get; set; }
    [JsonPropertyName("modified")] public long Modified { get; set; }
}

public sealed class RemoteListing
{
    [JsonPropertyName("path")] public string Path { get; set; } = "";
    [JsonPropertyName("parent")] public string? Parent { get; set; }
    [JsonPropertyName("items")] public List<RemoteItem> Items { get; set; } = new();
}

public sealed class RemoteRow : INotifyPropertyChanged
{
    private bool _isSelected;

    public RemoteRow(RemoteItem item)
    {
        Item = item;
    }

    public RemoteItem Item { get; }

    public bool IsSelected
    {
        get => _isSelected;
        set
        {
            if (_isSelected == value) return;
            _isSelected = value;
            PropertyChanged?.Invoke(this, new PropertyChangedEventArgs(nameof(IsSelected)));
        }
    }

    public string Name => Item.Name;
    public bool IsDir => Item.IsDir;
    public string TypeLabel => Item.IsDir ? "Folder" : "File";
    public string SizeLabel => Item.IsDir ? "—" : FormatSize(Item.Size);
    public string ModifiedLabel => Item.Modified <= 0
        ? "—"
        : DateTimeOffset.FromUnixTimeMilliseconds(Item.Modified).LocalDateTime.ToString("yyyy-MM-dd HH:mm");

    public static string FormatSize(long bytes)
    {
        if (bytes < 1024) return $"{bytes} B";
        double value = bytes;
        string[] units = ["KB", "MB", "GB", "TB"];
        var unitIndex = -1;
        do
        {
            value /= 1024;
            unitIndex++;
        } while (value >= 1024 && unitIndex < units.Length - 1);
        return $"{value:0.#} {units[unitIndex]}";
    }

    public event PropertyChangedEventHandler? PropertyChanged;
}
