# Converts a CC BY 4.0 subset of the AliceVision Buddha Dataset for smoke tests.
# Source, attribution and changes are documented in tests/fixtures/README.md.
[CmdletBinding()]
param()
$ErrorActionPreference = 'Stop'
$dir = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\..\.local\spirula\sample'))
$cache = Join-Path $dir 'png'
$images = Join-Path $dir 'images'
$null = [IO.Directory]::CreateDirectory($cache)
$null = [IO.Directory]::CreateDirectory($images)
$source = 'https://raw.githubusercontent.com/alicevision/dataset_buddha/9067f679eb5a772c3e818b7a12dc35882c071858/buddha'
$paths = for ($i = 1; $i -le 67; $i += 2) {
    $name = '{0:D5}' -f $i
    $path = Join-Path $cache "$name.png"
    if (!(Test-Path -LiteralPath $path -PathType Leaf)) {
        & curl.exe --proto '=https' --proto-redir '=https' --fail --silent --show-error --location --retry 2 -o "$path.partial" "$source/$name._c.png"
        if ($LASTEXITCODE -ne 0) { throw "Could not download $name.png" }
        [IO.File]::Move("$path.partial", $path)
    }
    $path
}
# SHA-256 of the concatenated uppercase SHA-256 values, in ascending frame order.
$hashes = $paths | ForEach-Object { (Get-FileHash -LiteralPath $_ -Algorithm SHA256).Hash }
$sha = [Security.Cryptography.SHA256]::Create()
try { $digest = $sha.ComputeHash([Text.Encoding]::ASCII.GetBytes(($hashes -join ''))) }
finally { $sha.Dispose() }
if (([BitConverter]::ToString($digest) -replace '-','') -ne '5005DC17E06B14FB3702CB26C393946FB63F28643BE6C83AE0E51EDF07AC8498') {
    throw "Buddha dataset checksum mismatch. Inspect the PNG cache in $cache"
}
Add-Type -AssemblyName System.Drawing
$jpeg = [Drawing.Imaging.ImageCodecInfo]::GetImageEncoders() | Where-Object MimeType -eq 'image/jpeg'
$settings = New-Object Drawing.Imaging.EncoderParameters 1
$settings.Param[0] = New-Object Drawing.Imaging.EncoderParameter ([Drawing.Imaging.Encoder]::Quality, [long]92)
try {
    foreach ($png in $paths) {
        $name = [IO.Path]::GetFileNameWithoutExtension($png)
        $src = [Drawing.Image]::FromFile($png)
        try {
            $dst = New-Object Drawing.Bitmap 1280, 720
            $g = [Drawing.Graphics]::FromImage($dst)
            try {
                $g.InterpolationMode = [Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
                $g.DrawImage($src, 0, 0, 1280, 720)
                $dst.Save((Join-Path $images "$name.jpg"), $jpeg, $settings)
            } finally { $g.Dispose(); $dst.Dispose() }
        } finally { $src.Dispose() }
    }
} finally { $settings.Dispose() }
Write-Output "34 JPEGs in $images"
