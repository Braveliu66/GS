[CmdletBinding()]
param()
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = New-Object System.Text.UTF8Encoding($false)
$root = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..'))
foreach ($tool in 'curl.exe','tar.exe','node.exe','npm.cmd') {
    if (!(Get-Command $tool -ErrorAction SilentlyContinue)) {
        throw "未找到 $tool ，请参考 docs\WINDOWS.md 准备源码构建环境。"
    }
}
Push-Location -LiteralPath $root
try {
    Write-Host '[1/4] 准备项目内的 Rust 工具链'
    & "$PSScriptRoot\setup-rust.ps1" -Direct
    if ($LASTEXITCODE -ne 0) { throw 'Rust 工具链安装失败。' }
    . "$PSScriptRoot\rust-env.ps1"
    $env:CARGO_TARGET_DIR = Join-Path $root 'desktop\target'
    $env:SHIJING_REVISION = 'source'
    if ((Test-Path -LiteralPath '.git') -and (Get-Command git.exe -ErrorAction SilentlyContinue)) {
        $revision = & git.exe rev-parse --short HEAD
        if ($LASTEXITCODE -ne 0 -or $revision -notmatch '^[0-9a-f]+$') { throw '无法读取当前提交号。' }
        $env:SHIJING_REVISION = $revision
    }

    Write-Host "[2/4] 构建桌面服务  $env:SHIJING_REVISION"
    & cargo.exe build --release --locked --manifest-path desktop/Cargo.toml
    if ($LASTEXITCODE -ne 0) { throw '桌面服务构建失败。' }

    Write-Host '[3/4] 安装并校验固定版本的 Spirula Studio'
    & "$root\engines\spirula\setup.ps1"

    Write-Host '[4/4] 从锁文件构建本地查看器'
    $env:npm_config_cache = Join-Path $root '.local\npm-cache'
    $env:npm_config_audit = 'false'
    $env:npm_config_fund = 'false'
    Push-Location -LiteralPath (Join-Path $root 'viewer')
    try {
        & npm.cmd ci
        if ($LASTEXITCODE -ne 0) { throw '查看器依赖安装失败。' }
        & npm.cmd run build
        if ($LASTEXITCODE -ne 0) { throw '查看器构建失败。' }
    } finally { Pop-Location }
    Write-Host '安装完成。请双击根目录的 Start.cmd 启动拾景。'
} finally { Pop-Location }
