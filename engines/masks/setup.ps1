# U2-Netp ONNX conversion used by rembg. See docs/SPIRULA.md for weight provenance.
[CmdletBinding()]
param()
$ErrorActionPreference = 'Stop'
$dir = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\..\.local\spirula\masks'))
$null = [IO.Directory]::CreateDirectory($dir)
$url = 'https://github.com/danielgatis/rembg/releases/download/v0.0.0/u2netp.onnx'
$file = Join-Path $dir 'u2netp.onnx'
$expected = '309c8469258dda742793dce0ebea8e6dd393174f89934733ecc8b14c76f4ddd8'
$cached = [IO.File]::Exists($file)
$path = if ($cached) { $file } else { "$file.partial" }
if (!$cached) {
    & curl.exe --proto '=https' --proto-redir '=https' --fail --silent --show-error --location --retry 2 -o $path $url
    if ($LASTEXITCODE -ne 0) { throw "Download failed: $url" }
}
if ((Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash -ne $expected) {
    throw "U2-Netp SHA-256 mismatch. Inspect or remove the local copy and retry: $path"
}
if (!$cached) { [IO.File]::Move($path, $file) }
Write-Output "Verified U2-Netp ONNX ($expected): $file"
