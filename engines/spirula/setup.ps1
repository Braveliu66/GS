# Requires Windows PowerShell 5.1+ and the Windows curl.exe utility.
[CmdletBinding()]
param()
$ErrorActionPreference = 'Stop'
$root = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\..\.local\spirula'))
$file = 'spirula-2026.12.30-windows-vulkan-x86_64.zip'
$url = "https://github.com/harry7557558/spirula-studio/releases/download/v2026.12.30/$file"
$zip = Join-Path $root $file
$exe = Join-Path $root 'v2026.12.30\spirula.exe'
$zipHash = 'a30e5b9acdc11027516f3041799c8f7107d5db044ba037a3910d90bfe770c7d9'
$exeHash = '20710653b224fb12997217b23f835af5e655b41eb8cc36d6683402798e5e5063'

function Assert-Digest ($Path, $Expected) {
    if ((Get-FileHash -LiteralPath $Path -Algorithm SHA256).Hash -ne $Expected) {
        throw "SHA-256 mismatch. Inspect or remove the local copy and retry: $Path"
    }
}

if (!(Test-Path -LiteralPath $exe -PathType Leaf)) {
    $null = [IO.Directory]::CreateDirectory($root)
    if (!(Test-Path -LiteralPath $zip -PathType Leaf)) {
        $part = "$zip.partial"
        & curl.exe --proto '=https' --proto-redir '=https' --fail --silent --show-error --location --retry 2 -o $part $url
        if ($LASTEXITCODE -ne 0) { throw "Download failed: $url" }
        Assert-Digest $part $zipHash
        [IO.File]::Move($part, $zip)
    }
    Assert-Digest $zip $zipHash
    Expand-Archive -LiteralPath $zip -DestinationPath (Split-Path $exe -Parent)
}
Assert-Digest $exe $exeHash
Write-Output "Verified Spirula Studio v2026.12.30 ($exeHash): $exe"
