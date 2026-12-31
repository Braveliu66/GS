# Source preflight only. Does not install Visual Studio, CUDA, Python packages or drivers.
[CmdletBinding()]
param([switch]$Direct)
$ErrorActionPreference='Stop'
$pin='cba6ac9016b56f273c51f4eaab8b4b1fc24d1599'
$reference='30b62898613370aecd7c4b8b0bbd1c6281d9ccde'
$cache=[IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\..\.local\flashsfm'))
$source=Join-Path $cache 'source'
$patch=Join-Path $cache 'msvc.patch'
$null=[IO.Directory]::CreateDirectory($cache)
function Invoke-FlashGit {
    $flags=@('-C',$source,'-c','credential.interactive=false')
    if ($Direct) { $flags+=@('-c','http.proxy=') }
    & git.exe @flags @args
    if ($LASTEXITCODE -ne 0) { throw "Git operation failed: $args" }
}
if (!(Test-Path -LiteralPath $source)) {
    & git.exe init -q $source
    if ($LASTEXITCODE -ne 0) { throw 'git init failed' }
}
if (!(Test-Path -LiteralPath "$source\.git")) { throw 'The destination is not a dedicated checkout.' }
$head=& git.exe -C $source rev-parse --verify --quiet HEAD
if (!$head) {
    if (@(Get-ChildItem -LiteralPath $source -Force | Where-Object Name -ne '.git').Count) {
        throw 'Refusing to check out over existing files'
    }
    Invoke-FlashGit config --local core.autocrlf false
    Invoke-FlashGit fetch --depth 1 --no-tags https://github.com/harryzhangzhx/FlashSfM.git $pin
    Invoke-FlashGit checkout --detach FETCH_HEAD
}
if ((Invoke-FlashGit rev-parse HEAD) -ne $pin) {throw 'Different FlashSfM revision, existing files left in place.'}
if (!(Test-Path -LiteralPath $patch)) {
    $url="https://raw.githubusercontent.com/ooolabdev/ooosplat/$reference/tests/engine-validation/flashsfm-msvc.patch"
    & curl.exe --proto '=https' --proto-redir '=https' --retry 3 -fsSL $url -o "$patch.partial"
    if ($LASTEXITCODE -ne 0) { throw 'Cannot download MSVC patch' }
    [IO.File]::Move("$patch.partial",$patch)
}
if ((Get-FileHash -LiteralPath $patch).Hash -ne '43D1666487031C846CCF6820C5653353921C557417A481CECCC5A69872BF08C1') {
    throw 'Unexpected patch digest'
}
$expected=@{'csrc/common.h'='677d722'; 'csrc/ra.cpp'='a15e979'; 'flashsfm/lib.py'='ccaed8f'}
function Test-PatchedSources {
    foreach ($relative in $expected.Keys) {
        $digest=Invoke-FlashGit hash-object -- $relative
        if (!$digest.StartsWith($expected[$relative])) {return $false}
    }
    return $true
}
if (!(Test-PatchedSources)) {
    if (Invoke-FlashGit status --porcelain) {throw 'Existing edits found. No changes made.'}
    Invoke-FlashGit apply --check --unidiff-zero $patch
    Invoke-FlashGit apply --unidiff-zero $patch
    if (!(Test-PatchedSources)) {throw 'Patched output does not match OOOSplat'}
}
Write-Output "FlashSfM $pin with verified Windows loader and export edits"
Invoke-FlashGit ls-tree HEAD third_party/InstantGS
Write-Output 'Sources only. No DLL built, no inference run.'
& "$PSScriptRoot\..\..\scripts\probe.ps1" -Save
