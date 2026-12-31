# Private Windows GNU toolchain. No changes to system PATH or existing Rust installations.
[CmdletBinding()]
param([switch]$Direct)
$ErrorActionPreference = 'Stop'
$dir = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\.local\rust'))
$null = New-Item -ItemType Directory -Path $dir -Force
$env:CARGO_HOME = "$dir\cargo"
$env:RUSTUP_HOME = "$dir\rustup"
function Get-CheckedDownload([string]$Url, [string]$File, [string]$Checksum) {
    if (!(Test-Path -LiteralPath $File -PathType Leaf)) {
        & curl.exe --proto '=https' --proto-redir '=https' --retry 3 -fsSL $Url -o "$File.partial"
        if ($LASTEXITCODE -ne 0) { throw "Failed to download $Url" }
        [IO.File]::Move("$File.partial",$File)
    }
    if ((Get-FileHash -LiteralPath $File).Hash -ne $Checksum) { throw "Verify the checksum of $File before continuing" }
}
$init = "$dir\rustup-init.exe"
if (!(Test-Path "$dir\cargo\bin\rustup.exe")) {
    $source = 'https://static.rust-lang.org/rustup/dist/x86_64-pc-windows-gnu/rustup-init.exe'
    $hash = (& curl.exe -fsSL --retry 3 "$source.sha256").Split(' ')[0]
    if ($hash -notmatch '^[a-f0-9]{64}$') { throw 'Could not verify rustup-init' }
    Get-CheckedDownload $source $init $hash
    & $init -y --no-modify-path --profile minimal --default-host x86_64-pc-windows-gnu --default-toolchain stable
    if ($LASTEXITCODE -ne 0) { throw 'Rustup failed' }
}
if ($Direct -and !(Test-Path "$env:CARGO_HOME\config.toml")) {
    @('[http]','proxy = ""','timeout = 90','multiplexing = false') | Set-Content -Encoding ascii "$env:CARGO_HOME\config.toml"
}
# ring requires a C compiler and archiver. Use the Windows Zig package locally, without Python.
if (!(Test-Path "$dir\ziglang\zig.exe")) {
    $zigUrl='https://files.pythonhosted.org/packages/9d/53/b15661c6f4442c0e1ec1223c17f7a47e5cc108cb171bbdadbc675479582d/ziglang-0.14.1-py3-none-win_amd64.whl'
    $zigHash='e4f7e089a44d5ce34181853a90cdb8456e63c6640f5d44b844a117055326c375'
    Get-CheckedDownload $zigUrl "$dir\zig.whl" $zigHash
    & tar.exe -xf "$dir\zig.whl" -C $dir 'ziglang/zig.exe' 'ziglang/lib/*' 'ziglang/LICENSE'
    if ($LASTEXITCODE -ne 0) { throw 'Cannot extract Zig' }
}
. "$PSScriptRoot\rust-env.ps1"
if (!(Test-Path "$selfContained\dlltool.exe")) { throw 'Expected Windows x64 GNU toolchain' }
# The bundled dlltool calls as.exe by absolute path. Some Rust packages omit it.
$packages = @(
    @('binutils-2.47-6','56D60DBAAFBC1C28CCE79D5525C0B9A3C7BF4F2844F1B0CE4749391F1CEB1B2E','ucrt64/bin/as.exe'),
    @('gettext-runtime-1.0-2','9D52EC4E0105073E8926D23A4343A049749C7A266981CA103194951D2C49040B','ucrt64/bin/*.dll'),
    @('zstd-1.6.0-1','D3595D9EA9F2F8DC40C497C7386A4A666479833D9B46CC3A4EA8B70CF524E0E5','ucrt64/bin/*.dll'),
    @('zlib-1.4-4','4C26806EACAE4EE27E93030F928BB941A98028A7D3C39D8CB7C898C654DDB4A5','ucrt64/bin/*.dll'),
    @('libiconv-1.19.1-1','8A45DC317A285A036BDDD79E01505D67B79E44FF49FC3F6E7177A5EA98D098CF','ucrt64/bin/*.dll')
)
if (!(Test-Path "$selfContained\as.exe")) {
    foreach ($entry in $packages) {
        $file = "mingw-w64-ucrt-x86_64-$($entry[0])-any.pkg.tar.zst"
        Get-CheckedDownload "https://repo.msys2.org/mingw/ucrt64/$file" "$dir\$file" $entry[1]
        & tar.exe -xf "$dir\$file" -C $dir $entry[2]
        if ($LASTEXITCODE -ne 0) { throw "Cannot extract $file. Use tar.exe with zstd support." }
    }
    Copy-Item -LiteralPath "$dir\ucrt64\bin\as.exe" -Destination "$selfContained\as.exe"
}
& "$selfContained\as.exe" --version
if ($LASTEXITCODE -ne 0) { throw 'GNU assembler failed' }
& rustup component add rustfmt clippy
if ($LASTEXITCODE -ne 0) { throw 'Failed to install Rust components' }
& cargo --version
