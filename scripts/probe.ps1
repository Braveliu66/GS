# Run from Windows PowerShell 5.1 or newer. Probe only, no downloads or driver changes.
[CmdletBinding()]
param([string]$Python='python.exe',[switch]$Save)
$ErrorActionPreference = 'Stop'
$root=[IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..'))
function Find-LocalTool([string]$Name) {
    $cmd=Get-Command $Name -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($cmd) { return $cmd.Source }
    return $null
}
$gpuTool=Find-LocalTool 'nvidia-smi.exe'
$gpus=@()
if ($gpuTool) {
    $gpus=@(& $gpuTool --query-gpu=name,driver_version,compute_cap,memory.total --format=csv,noheader)
}
$compiler=Find-LocalTool 'cl.exe'
$vswhere="${env:ProgramFiles(x86)}\Microsoft Visual Studio\Installer\vswhere.exe"
if (!$compiler -and (Test-Path -LiteralPath $vswhere)) {
    $compiler=& $vswhere -latest -products '*' -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -find 'VC\Tools\MSVC\**\bin\Hostx64\x64\cl.exe' | Select-Object -First 1
}
$kits=Get-ItemProperty 'HKLM:\SOFTWARE\Microsoft\Windows Kits\Installed Roots' -ErrorAction SilentlyContinue
$windowsSdk=@()
if ($kits -and $kits.KitsRoot10) {
    $windowsSdk=@(Get-ChildItem -Path "$($kits.KitsRoot10)Include\*\um\Windows.h" -ErrorAction SilentlyContinue|ForEach-Object {$_.Directory.Parent.Name})
}
$nvcc=Find-LocalTool 'nvcc.exe'
if (!$nvcc) {
    $nvcc=Get-ChildItem -Path "$env:ProgramFiles\NVIDIA GPU Computing Toolkit\CUDA\v*\bin\nvcc.exe" -ErrorAction SilentlyContinue|Sort-Object FullName -Descending|Select-Object -ExpandProperty FullName -First 1
}
$cuda=$null
if ($nvcc) { $cuda=(& $nvcc --version | Select-String release | Select-Object -Last 1).Line }
$pythonPath=Find-LocalTool $Python
$pyInfo=$null
if ($pythonPath -and $pythonPath -notlike '*\WindowsApps\*') {
    $info=@'
import json, sys, importlib.metadata as m
result={'python':sys.version.split()[0]}
for name in ['torch','torchvision','pycolmap','ninja','numpy','opencv-python']:
    try:
        result[name]=m.version(name)
    except m.PackageNotFoundError:
        result[name]=None
if result['torch']:
    try:
        import torch
        result['torch_cuda']=torch.version.cuda
        result['cuda_available']=torch.cuda.is_available()
        result['torch_arches']=torch.cuda.get_arch_list()
    except Exception as ex:
        result['torch_error']=str(ex)
print(json.dumps(result))
'@
    $output=$info | & $pythonPath -
    if ($LASTEXITCODE -eq 0) { $pyInfo=$output | ConvertFrom-Json }
}
$missing=@()
if (!$compiler) { $missing+='MSVC x64 C++' }
if (!$windowsSdk) { $missing+='Windows SDK headers' }
if (!$cuda) { $missing+='CUDA toolkit / nvcc' }
if (!$pyInfo.torch) { $missing+='PyTorch' }
elseif (!$pyInfo.cuda_available) { $missing+='PyTorch CUDA runtime' }
if (!$gpus) { $missing+='NVIDIA device or nvidia-smi' }
$drive=Get-PSDrive -Name ([IO.Path]::GetPathRoot($root).Substring(0,1)) -ErrorAction SilentlyContinue
$pc=Get-CimInstance Win32_ComputerSystem -ErrorAction SilentlyContinue
$cpu=Get-CimInstance Win32_Processor -ErrorAction SilentlyContinue | Select-Object -First 1
$tools=Join-Path $HOME '.cache\shijing-android'
$sdk=if ($env:ANDROID_HOME){$env:ANDROID_HOME}else{Join-Path $tools 'sdk'}
$jdk=if ($env:JAVA_HOME){$env:JAVA_HOME}elseif(Test-Path -LiteralPath $tools){
    (Get-ChildItem -LiteralPath $tools -Directory -Filter 'jdk17*'|Select-Object -First 1).FullName
}
$platforms=@()
if (Test-Path "$sdk\platforms") {$platforms=@(Get-ChildItem "$sdk\platforms\*\android.jar"|ForEach-Object {$_.Directory.Name})}
$java=$null
if ($jdk -and (Test-Path "$jdk\release")) {$java=(Select-String -Path "$jdk\release" -Pattern '^JAVA_VERSION=').Line}
$report=[ordered]@{
    recorded=(Get-Date -Format o)
    gpu=$gpus
    cpu=$cpu.Name
    memory_gib=[math]::Round($pc.TotalPhysicalMemory/1GB,1)
    git=$(if (Find-LocalTool 'git.exe') {& git.exe --version})
    node=$(if (Find-LocalTool 'node.exe') {& node.exe --version})
    android_sdk=$platforms
    jdk=$java
    workspace_free_gib=[math]::Round(($drive.Free/1GB),2)
    msvc=$compiler
    windows_sdk=$windowsSdk
    nvcc=$cuda
    cmake=(Find-LocalTool 'cmake.exe')
    ninja=(Find-LocalTool 'ninja.exe')
    python=$pyInfo
    spirula_installed=(Test-Path -LiteralPath "$root\.local\spirula\v2026.12.30\spirula.exe")
    flashsfm_missing=$missing
    flashsfm_reference='harryzhangzhx/FlashSfM@cba6ac9016b56f273c51f4eaab8b4b1fc24d1599'
    flashsfm_status=$(if($missing.Count){'blocked'}else{'dependencies found; compilation and inference not verified'})
}
$json=$report | ConvertTo-Json -Depth 6
if ($Save) {
    $null=[IO.Directory]::CreateDirectory("$root\.local")
    [IO.File]::WriteAllText("$root\.local\probe.json",$json,(New-Object Text.UTF8Encoding($false)))
}
$json
