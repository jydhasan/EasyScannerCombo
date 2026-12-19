$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Drawing
New-Item -ItemType Directory -Force -Path 'D:\Devloper\EasyScanner\EasyScanner\Assets' | Out-Null

$sizes = 16, 24, 32, 48, 64, 128, 256
$pngs = @()

function S([double]$value, [double]$factor) { [single]($value * $factor) }

foreach ($s in $sizes) {
    $f = $s / 256.0
    $bmp = New-Object System.Drawing.Bitmap $s, $s
    $g = [System.Drawing.Graphics]::FromImage($bmp)
    $g.SmoothingMode = [System.Drawing.Drawing2D.SmoothingMode]::AntiAlias
    $g.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
    $g.PixelOffsetMode = [System.Drawing.Drawing2D.PixelOffsetMode]::HighQuality
    $g.Clear([System.Drawing.Color]::Transparent)

    $pad = S 8 $f
    $rad = S 52 $f
    $w = S 240 $f
    $gp = New-Object System.Drawing.Drawing2D.GraphicsPath
    $gp.AddArc($pad, $pad, $rad, $rad, 180, 90)
    $gp.AddArc($pad + $w - $rad, $pad, $rad, $rad, 270, 90)
    $gp.AddArc($pad + $w - $rad, $pad + $w - $rad, $rad, $rad, 0, 90)
    $gp.AddArc($pad, $pad + $w - $rad, $rad, $rad, 90, 90)
    $gp.CloseFigure()
    $rect = New-Object System.Drawing.RectangleF 0, 0, $s, $s
    $grad = New-Object System.Drawing.Drawing2D.LinearGradientBrush $rect, ([System.Drawing.Color]::FromArgb(255, 59, 130, 246)), ([System.Drawing.Color]::FromArgb(255, 30, 64, 175)), 55.0
    $g.FillPath($grad, $gp)

    # White document page
    $white = New-Object System.Drawing.SolidBrush ([System.Drawing.Color]::White)
    $p1 = S 74 $f
    $p2 = S 56 $f
    $pw = S 108 $f
    $ph = S 136 $f
    $pr = S 12 $f
    $page = New-Object System.Drawing.Drawing2D.GraphicsPath
    $page.AddArc($p1, $p2, $pr, $pr, 180, 90)
    $page.AddArc($p1 + $pw - $pr, $p2, $pr, $pr, 270, 90)
    $page.AddArc($p1 + $pw - $pr, $p2 + $ph - $pr, $pr, $pr, 0, 90)
    $page.AddArc($p1, $p2 + $ph - $pr, $pr, $pr, 90, 90)
    $page.CloseFigure()
    $g.FillPath($white, $page)

    # Text lines on the page
    $blue = New-Object System.Drawing.SolidBrush ([System.Drawing.Color]::FromArgb(255, 47, 111, 237))
    $lineR = S 5 $f
    $lx = S 94 $f
    $lw = S 68 $f
    foreach ($baseY in 86, 108, 130) {
        $y = S $baseY $f
        $lp = New-Object System.Drawing.Drawing2D.GraphicsPath
        $lp.AddArc($lx, $y, $lineR * 2, $lineR * 2, 180, 180)
        $lp.AddArc($lx + $lw - $lineR * 2, $y, $lineR * 2, $lineR * 2, 0, 180)
        $lp.CloseFigure()
        $g.FillPath($blue, $lp)
        $g.FillRectangle($blue, $lx + $lineR, $y, $lw - $lineR * 2, $lineR * 2)
    }

    # Glowing scan beam
    $beamBrush = New-Object System.Drawing.SolidBrush ([System.Drawing.Color]::FromArgb(255, 125, 227, 255))
    $g.FillRectangle($beamBrush, (S 46 $f), (S 156 $f), (S 164 $f), (S 14 $f))
    $core = New-Object System.Drawing.SolidBrush ([System.Drawing.Color]::White)
    $g.FillRectangle($core, (S 60 $f), (S 160 $f), (S 136 $f), (S 6 $f))

    $ms = New-Object System.IO.MemoryStream
    $bmp.Save($ms, [System.Drawing.Imaging.ImageFormat]::Png)
    $pngs += , ($ms.ToArray())
    $bmp.Dispose()
    $ms.Dispose()
}

$out = 'D:\Devloper\EasyScanner\EasyScanner\Assets\app.ico'
$fs = [System.IO.File]::Create($out)
$bw = New-Object System.IO.BinaryWriter $fs
$bw.Write([uint16]0)
$bw.Write([uint16]1)
$bw.Write([uint16]$sizes.Count)
$offset = 6 + 16 * $sizes.Count
for ($i = 0; $i -lt $sizes.Count; $i++) {
    $s = $sizes[$i]
    $b = if ($s -ge 256) { 0 } else { $s }
    $bw.Write([byte]$b)
    $bw.Write([byte]$b)
    $bw.Write([byte]0)
    $bw.Write([byte]0)
    $bw.Write([uint16]1)
    $bw.Write([uint16]32)
    $bw.Write([uint32]$pngs[$i].Length)
    $bw.Write([uint32]$offset)
    $offset += $pngs[$i].Length
}
foreach ($p in $pngs) { $bw.Write($p) }
$bw.Close()
Write-Output ('ICO created: ' + (Get-Item $out).Length + ' bytes')
