# Draws the TV tiles (640x360 PNG = 320x180 dp at xhdpi) with the app name written on them, because FLauncher
# shows only the picture for apps that have a banner. Run: powershell -File tools\make-banners.ps1
Add-Type -AssemblyName System.Drawing
$root = Split-Path $PSScriptRoot -Parent

function New-Banner($path, $bg, $name, [scriptblock]$symbol) {
    $w = 640; $h = 360
    $bmp = New-Object Drawing.Bitmap $w, $h
    $g = [Drawing.Graphics]::FromImage($bmp)
    $g.SmoothingMode = 'AntiAlias'; $g.TextRenderingHint = 'AntiAliasGridFit'
    $g.Clear([Drawing.ColorTranslator]::FromHtml($bg))
    $white = [Drawing.Color]::White
    & $symbol $g $white
    # name, centred in the lower part
    $font = New-Object Drawing.Font 'Segoe UI Semibold', 50, ([Drawing.FontStyle]::Regular), ([Drawing.GraphicsUnit]::Pixel)
    $fmt = New-Object Drawing.StringFormat; $fmt.Alignment = 'Center'; $fmt.LineAlignment = 'Center'
    $g.DrawString($name, $font, (New-Object Drawing.SolidBrush $white), (New-Object Drawing.RectangleF 0, 240, $w, 100), $fmt)
    $g.Dispose()
    New-Item -ItemType Directory -Force (Split-Path $path) | Out-Null
    $bmp.Save($path, [Drawing.Imaging.ImageFormat]::Png); $bmp.Dispose()
    Write-Host "made $path"
}
function Pen($c, $wd) { $p = New-Object Drawing.Pen $c, $wd; $p.StartCap = 'Round'; $p.EndCap = 'Round'; $p.LineJoin = 'Round'; $p }

# Clear Apps: red, white X
New-Banner "$root\res\drawable-xhdpi\clear_banner.png" '#C62828' 'Clear Apps' {
    param($g, $c); $p = Pen $c 22
    $g.DrawLine($p, 270, 60, 370, 190); $g.DrawLine($p, 370, 60, 270, 190) }

# Refresh Launcher: blue, circular arrow
New-Banner "$root\refresh-tile\res\drawable-xhdpi\refresh_banner.png" '#1565C0' 'Refresh' {
    param($g, $c); $p = Pen $c 20
    $g.DrawArc($p, 255, 60, 130, 130, -50, 290)
    $b = New-Object Drawing.SolidBrush $c
    $g.FillPolygon($b, [Drawing.PointF[]]@((New-Object Drawing.PointF 340, 42), (New-Object Drawing.PointF 400, 62), (New-Object Drawing.PointF 352, 106))) }

# Photo Frame: teal, picture with mountain + sun
New-Banner "$root\saver-watch\res\drawable-xhdpi\frame_banner.png" '#00796B' 'Photo Frame' {
    param($g, $c); $p = Pen $c 14
    $g.DrawRectangle($p, 240, 55, 160, 140)
    $b = New-Object Drawing.SolidBrush $c
    $g.FillPolygon($b, [Drawing.PointF[]]@((New-Object Drawing.PointF 255, 182), (New-Object Drawing.PointF 305, 115), (New-Object Drawing.PointF 340, 160), (New-Object Drawing.PointF 360, 138), (New-Object Drawing.PointF 386, 182)))
    $g.FillEllipse((New-Object Drawing.SolidBrush ([Drawing.ColorTranslator]::FromHtml('#FFC107'))), 352, 78, 26, 26) }

# Cast to TV: purple, cast symbol
New-Banner "$root\cast-tile\res\drawable-xhdpi\cast_banner.png" '#5E35B1' 'Cast to TV' {
    param($g, $c); $p = Pen $c 16
    $g.DrawLines($p, [Drawing.PointF[]]@((New-Object Drawing.PointF 245, 85), (New-Object Drawing.PointF 245, 60), (New-Object Drawing.PointF 400, 60), (New-Object Drawing.PointF 400, 190), (New-Object Drawing.PointF 330, 190)))
    $b = New-Object Drawing.SolidBrush $c
    $g.FillPie($b, 225, 170, 40, 40, 270, 90)
    $g.DrawArc($p, 185, 130, 120, 120, 270, 90)
    $g.DrawArc($p, 155, 100, 180, 180, 270, 90) }
