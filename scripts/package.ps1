[CmdletBinding()]
param(
    [switch]$CheckOnly,
    [switch]$Offline,
    [switch]$WithLocalMask
)
# Build a *local* Windows preview. Never package a working library or a full
# checkout, and never refresh a directory which may contain somebody's work.
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = New-Object System.Text.UTF8Encoding($false)
$root = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..'))
$dist = Join-Path $root 'dist'
$version = 'v2026.12.30'
$engine = ".local\spirula\$version\spirula.exe"
$engineDigest = '20710653b224fb12997217b23f835af5e655b41eb8cc36d6683402798e5e5063'
$licenseDigest = '3972dc9744f6499f0f9b2dbf76696f2ae7ad8af9b23dde66d6af86c9dfb36986'
$licenseUrl = "https://raw.githubusercontent.com/harry7557558/spirula-studio/$version/LICENSE"
$licenseCache = Join-Path $dist ".cache\spirula-$version-LICENSE.txt"
$utf8 = New-Object System.Text.UTF8Encoding($false)

function Assert-ShijingFile([string]$Path, [string]$Expected = '') {
    if (!(Test-Path -LiteralPath $Path -PathType Leaf) -or (Get-Item -LiteralPath $Path).Length -lt 1) {
        throw "未找到可用的文件 $Path ，请先运行 scripts\setup.ps1。"
    }
    if ($Expected -and (Get-FileHash -LiteralPath $Path -Algorithm SHA256).Hash -ne $Expected) {
        throw "文件校验失败 $Path"
    }
}

function Get-SpirulaLicense {
    if (!(Test-Path -LiteralPath $licenseCache -PathType Leaf)) {
        if ($Offline) { throw "离线打包缺少许可缓存，请先将 $licenseUrl 保存到 $licenseCache" }
        $null = [IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($licenseCache))
        $partial = "$licenseCache.partial"
        & curl.exe --proto '=https' --proto-redir '=https' --retry 2 -fsSL $licenseUrl -o $partial
        if ($LASTEXITCODE -ne 0) { throw '上游许可获取失败。' }
        Assert-ShijingFile $partial $licenseDigest
        [IO.File]::Move($partial, $licenseCache)
    }
    Assert-ShijingFile $licenseCache $licenseDigest
}

function Get-RustNotices {
    # The lockfile includes other target platforms. Ask Cargo for this target,
    # using the local build cache, and copy text notices without local paths.
    $json = & cargo.exe metadata --offline --locked --format-version 1 --filter-platform x86_64-pc-windows-gnu --manifest-path desktop/Cargo.toml
    if ($LASTEXITCODE -ne 0) { throw '读取 Rust 依赖失败，请先完成源码构建。' }
    $metadata = $json | ConvertFrom-Json
    $text = New-Object Text.StringBuilder
    $null = $text.AppendLine('Windows dependency notices from the Cargo registry, including build and test dependencies.')
    foreach ($pkg in ($metadata.packages | Sort-Object name,version)) {
        if (!$pkg.source) { continue }
        $null = $text.AppendLine().AppendLine("===== $($pkg.name) $($pkg.version)   $($pkg.license) =====")
        $null = $text.AppendLine("https://crates.io/crates/$($pkg.name)/$($pkg.version)")
        $notices = Get-ChildItem -LiteralPath ([IO.Path]::GetDirectoryName($pkg.manifest_path)) -File |
            Where-Object Name -Match '^(LICENSE|COPYING|NOTICE|COPYRIGHT)' | Sort-Object Name
        foreach ($notice in $notices) {
            $null = $text.AppendLine().AppendLine($notice.Name).AppendLine([IO.File]::ReadAllText($notice.FullName))
        }
    }
    return $text.ToString()
}

function New-ShijingArchive([string]$Directory, [string[]]$Files) {
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $file = "$Directory.zip"
    $partial = "$file.partial"
    $zip = [IO.Compression.ZipFile]::Open($partial, 'Create')
    try {
        foreach ($relative in $Files) {
            $null = [IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
                $zip, (Join-Path $Directory $relative), $relative.Replace('\','/'), 'Optimal')
        }
    } finally { $zip.Dispose() }
    $zip = [IO.Compression.ZipFile]::OpenRead($partial)
    try {
        if ($zip.Entries.Count -ne $Files.Count) { throw '压缩包文件数校验失败。' }
        foreach ($relative in $Files) {
            $entry = $zip.GetEntry($relative.Replace('\','/'))
            if (!$entry) { throw "压缩包缺少文件 $relative" }
            $stream = $entry.Open()
            try { $actual = (Get-FileHash -InputStream $stream -Algorithm SHA256).Hash }
            finally { $stream.Dispose() }
            if ($actual -ne (Get-FileHash -LiteralPath (Join-Path $Directory $relative)).Hash) {
                throw "压缩包内容校验失败 $relative"
            }
        }
    } finally { $zip.Dispose() }
    [IO.File]::Move($partial, $file)
    $digest = (Get-FileHash -LiteralPath $file).Hash.ToLowerInvariant()
    [IO.File]::WriteAllText("$file.sha256", "$digest  $([IO.Path]::GetFileName($file))`n", $utf8)
    Write-Host "便携压缩包  $file"
    Write-Host "SHA-256  $digest"
}

Push-Location -LiteralPath $root
try {
    . "$PSScriptRoot\rust-env.ps1"
    $binary = 'desktop\target\release\shijing.exe'
    $sources = [ordered]@{ 'bin\shijing.exe' = (Join-Path $root $binary) }
    foreach ($item in @(
        'Start.cmd', 'scripts\start.ps1', $engine, 'engines\spirula\run.ps1', 'engines\spirula\Colmap.cs',
        'web\index.html', 'web\workbench.css', 'web\workbench.js', 'web\project.js', 'web\icons.js',
        'web\import.js', 'web\lightbox.js', 'web\landscape.js', 'web\pairing.js', 'web\mark.svg',
        'web\mask-editor.js', 'viewer\dist\mobile.html',
        'viewer\dist\index.html', 'viewer\dist\viewer.css', 'viewer\dist\viewer.js', 'viewer\dist\PLAYCANVAS-LICENSE.txt',
        'docs\WINDOWS.md', 'docs\WEB.md', 'docs\VIEWER.md', 'docs\SPIRULA.md'
    )) { $sources[$item] = Join-Path $root $item }
    if (Test-Path -LiteralPath 'engines\masks' -PathType Container) {
        foreach ($script in (Get-ChildItem -LiteralPath 'engines\masks' -File)) {
            if ($script.Extension -in '.ps1','.psm1','.cs','.md' -or $script.Name -match '^LICENSE') {
                $sources["engines\masks\$($script.Name)"] = $script.FullName
            }
        }
    }
    if ($WithLocalMask) {
        $mask = '.local\spirula\masks\u2netp.onnx'
        $sources[$mask] = Join-Path $root $mask
        Assert-ShijingFile $sources[$mask] '309c8469258dda742793dce0ebea8e6dd393174f89934733ecc8b14c76f4ddd8'
        Write-Warning '本次包将包含本机掩码权重，仅供本机预览。'
    }

    foreach ($src in $sources.Values) { Assert-ShijingFile $src }
    Assert-ShijingFile $sources[$engine] $engineDigest
    $stamp = (Get-Item -LiteralPath $binary).LastWriteTimeUtc
    if (Get-ChildItem -Path 'desktop\src\*.rs','desktop\Cargo.*' -File | Where-Object LastWriteTimeUtc -GT $stamp) {
        Write-Warning '桌面源码比 release 程序新，请确认已重建要打包的版本。'
    }
    $rustNotices = Get-RustNotices
    $libraryNotice = Join-Path (& rustc.exe --print sysroot) 'share\doc\rust\COPYRIGHT-library.html'
    if (Test-Path -LiteralPath $libraryNotice -PathType Leaf) {
        $sources['licenses\RUST-LIBRARY.html'] = $libraryNotice
    }
    $env:SS_LANG = 'en'
    $spirulaNotices = & $sources[$engine] --licenses
    if ($LASTEXITCODE -ne 0 -or !$spirulaNotices) { throw '无法读取引擎第三方许可。' }

    if ($CheckOnly) {
        if (Test-Path -LiteralPath $licenseCache) { Assert-ShijingFile $licenseCache $licenseDigest }
        elseif ($Offline) { throw "离线打包缺少许可缓存 $licenseCache" }
        else { Write-Host "首次打包将获取并校验许可  $licenseUrl" }
        Write-Host '打包输入检查通过，未创建压缩包。'
        return
    }
    Get-SpirulaLicense
    $sources['licenses\SPIRULA-LICENSE.txt'] = $licenseCache
    $folder = Join-Path $dist ('Shijing-Windows-x64-' + (Get-Date -Format 'yyyyMMdd-HHmmss'))
    $null = New-Item -ItemType Directory -Path $folder
    foreach ($destination in $sources.Keys) {
        $output = Join-Path $folder $destination
        $null = [IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($output))
        [IO.File]::Copy($sources[$destination], $output, $false)
    }
    Assert-ShijingFile (Join-Path $folder $engine) $engineDigest
    [IO.File]::WriteAllText("$folder\licenses\RUST-DEPENDENCIES.txt", $rustNotices, $utf8)
    [IO.File]::WriteAllLines("$folder\licenses\SPIRULA-THIRD-PARTY.txt", [string[]]$spirulaNotices, $utf8)
    $files = @($sources.Keys) + @('licenses\RUST-DEPENDENCIES.txt', 'licenses\SPIRULA-THIRD-PARTY.txt')
    $manifest = foreach ($f in $files) {
        $hash = (Get-FileHash -LiteralPath (Join-Path $folder $f)).Hash.ToLowerInvariant()
        "$hash  $($f.Replace('\','/'))"
    }
    [IO.File]::WriteAllLines("$folder\SHA256SUMS.txt", [string[]]$manifest, $utf8)
    Write-Host "本机预览目录  $folder"
    New-ShijingArchive $folder ($files + 'SHA256SUMS.txt')
} finally { Pop-Location }
