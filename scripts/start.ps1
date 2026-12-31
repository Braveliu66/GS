[CmdletBinding()]
param(
    [switch]$NoBrowser,
    [switch]$CheckOnly
)
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = New-Object System.Text.UTF8Encoding($false)

function Get-ShijingAbsolutePath([string]$Path, [string]$Base) {
    if (![IO.Path]::IsPathRooted($Path)) { $Path = Join-Path $Base $Path }
    return [IO.Path]::GetFullPath($Path)
}

function Test-ShijingReady([string]$Url) {
    $response = $null
    try {
        $req = [Net.HttpWebRequest]::Create($Url + 'api/state')
        $req.Timeout = 1000
        $req.AllowAutoRedirect = $false
        $req.Proxy = $null
        $response = $req.GetResponse()
        return ([int]$response.StatusCode -eq 200 -and $response.ContentType -like 'application/json*')
    } catch {
        return $false
    } finally {
        if ($response) { $response.Dispose() }
    }
}

function Open-ShijingWindow([string]$Url) {
    if ($NoBrowser) { return }
    # User-facing browser. All service output stays in the visible launcher.
    try { Start-Process -FilePath $Url }
    catch { Write-Warning "请手动打开 $Url" }
}

$root = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..'))
if ($env:SHIJING_ROOT) { $root = Get-ShijingAbsolutePath $env:SHIJING_ROOT (Get-Location).Path }
$env:SHIJING_ROOT = $root
if (!$env:SHIJING_HOME) { $env:SHIJING_HOME = '.local\library' }
$env:SHIJING_HOME = Get-ShijingAbsolutePath $env:SHIJING_HOME $root
if (!$env:SHIJING_PORT) { $env:SHIJING_PORT = '38380' }
if ($env:SHIJING_PORT -notmatch '^[0-9]{1,5}$' -or
    [int]$env:SHIJING_PORT -lt 1 -or [int]$env:SHIJING_PORT -gt 65535) {
    throw 'SHIJING_PORT 应为 1 至 65535 之间的整数。'
}
$port = [int]$env:SHIJING_PORT
$url = "http://127.0.0.1:$port/"
$exe = Join-Path $root 'bin\shijing.exe'
if (!(Test-Path -LiteralPath $exe -PathType Leaf)) {
    $exe = Join-Path $root 'desktop\target\release\shijing.exe'
}
if (!(Test-Path -LiteralPath $exe -PathType Leaf)) {
    throw '未找到拾景主程序。源码版请先运行 scripts\setup.ps1，便携版请完整解压。'
}
foreach ($asset in 'web\index.html','web\workbench.js','web\pairing.js','viewer\dist\index.html','viewer\dist\viewer.js') {
    if (!(Test-Path -LiteralPath (Join-Path $root $asset) -PathType Leaf)) {
        throw "缺少 $asset ，请完整解压便携包或重新执行源码安装。"
    }
}
$engine = Join-Path $root '.local\spirula\v2026.12.30\spirula.exe'
if ($env:SHIJING_SPIRULA) {
    $env:SHIJING_SPIRULA = Get-ShijingAbsolutePath $env:SHIJING_SPIRULA $root
    $engine = $env:SHIJING_SPIRULA
}
if (!(Test-Path -LiteralPath $engine -PathType Leaf)) {
    Write-Warning '没有找到重建引擎，仍可查看并导入作品。'
}
Write-Host "拾景工作台  $url"
Write-Host "作品库  $env:SHIJING_HOME"
if ($CheckOnly) {
    Write-Host "主程序  $exe"
    Write-Host "引擎位置  $engine"
    return
}

Push-Location -LiteralPath $root
try {
    # Avoid opening an unrelated local site if another process owns the port.
    $listeners = [Net.NetworkInformation.IPGlobalProperties]::GetIPGlobalProperties().GetActiveTcpListeners()
    if ($listeners | Where-Object { $_.Port -eq $port -and $_.Address.ToString() -in '127.0.0.1','0.0.0.0' }) {
        $owner = Get-NetTCPConnection -LocalAddress 127.0.0.1 -LocalPort $port -State Listen -ErrorAction SilentlyContinue |
            Select-Object -First 1 -ExpandProperty OwningProcess
        if ($owner -and (Get-Process -Id $owner -ErrorAction SilentlyContinue).Path -eq $exe -and (Test-ShijingReady $url)) {
            Write-Host '此工作台已经运行，正在使用已有服务。'
            Open-ShijingWindow $url
            return
        }
        throw "本机端口 $port 正被占用，请关闭冲突的服务或设置其他 SHIJING_PORT。"
    }
    Write-Host '请保留此终端。结束使用时，先确认处理任务已完成，再按 Ctrl+C 关闭服务。'
    $service = New-Object Diagnostics.Process
    $service.StartInfo.FileName = $exe
    $service.StartInfo.WorkingDirectory = $root
    $service.StartInfo.UseShellExecute = $false
    try {
        $null = $service.Start()
        if (!$NoBrowser) {
            $deadline = [DateTime]::UtcNow.AddSeconds(45)
            while (!$service.HasExited -and [DateTime]::UtcNow -lt $deadline) {
                if (Test-ShijingReady $url) { break }
                Start-Sleep -Milliseconds 250
            }
            if (!$service.HasExited) {
                if ([DateTime]::UtcNow -lt $deadline) { Open-ShijingWindow $url }
                else { Write-Warning "服务仍在启动。请稍后在浏览器打开 $url" }
            }
        }
        $service.WaitForExit()
        if ($service.ExitCode -ne 0) { throw "主程序退出，错误码 $($service.ExitCode)。请查看上方提示。" }
    } finally { $service.Dispose() }
} finally { Pop-Location }
