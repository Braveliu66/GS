# Dot-source to prefer a local (ignored) Rust installation when present.
$rustRoot = Join-Path $PSScriptRoot '..\.local\rust'
if (Test-Path -LiteralPath "$rustRoot\cargo\bin\cargo.exe") {
    $env:CARGO_HOME = (Resolve-Path "$rustRoot\cargo").Path
    $env:RUSTUP_HOME = (Resolve-Path "$rustRoot\rustup").Path
    $env:PATH = "$env:CARGO_HOME\bin;$env:PATH"
}
if (-not (Get-Command cargo -ErrorAction SilentlyContinue)) {
    throw 'Install a Rust toolchain or run scripts/setup-rust.ps1 first.'
}
$selfContained = Join-Path (& rustc --print sysroot) 'lib\rustlib\x86_64-pc-windows-gnu\bin\self-contained'
if (Test-Path -LiteralPath "$selfContained\dlltool.exe") {
    $env:PATH = "$selfContained;$rustRoot\ucrt64\bin;$env:PATH"
}
