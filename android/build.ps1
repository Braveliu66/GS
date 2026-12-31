[CmdletBinding()]
param(
    [string]$ToolRoot = (Join-Path $HOME '.cache\shijing-android'),
    [switch]$Offline,
    [switch]$Lint,
    [switch]$Clean
)
$ErrorActionPreference = 'Stop'
$keys = @('JAVA_HOME','ANDROID_HOME','ANDROID_USER_HOME','GRADLE_USER_HOME','JAVA_TOOL_OPTIONS')
$saved = @{}
foreach ($key in $keys) { $saved[$key] = [Environment]::GetEnvironmentVariable($key, 'Process') }
Push-Location -LiteralPath $PSScriptRoot
try {
    if (Test-Path -LiteralPath "$ToolRoot\gradle-8.11.1\bin\gradle.bat") {
        $gradle = "$ToolRoot\gradle-8.11.1\bin\gradle.bat"
        $env:ANDROID_HOME = "$ToolRoot\sdk"
        $env:ANDROID_USER_HOME = "$ToolRoot\android-user"
        $env:GRADLE_USER_HOME = "$ToolRoot\gradle-user"
        $env:JAVA_HOME = (Get-ChildItem -LiteralPath $ToolRoot -Directory -Filter 'jdk17*' |
            Sort-Object Name -Descending | Select-Object -First 1).FullName
        $env:JAVA_TOOL_OPTIONS = "-Duser.home=$([char]34)$ToolRoot$([char]34) -Dfile.encoding=UTF-8"
    } else {
        $gradle = (Get-Command gradle.bat -ErrorAction Stop).Source
    }
    if (-not (Test-Path -LiteralPath "$env:JAVA_HOME\bin\java.exe")) { throw 'Set JAVA_HOME to a JDK 17 installation.' }
    if (-not (Test-Path -LiteralPath "$env:ANDROID_HOME\platforms\android-35\android.jar")) { throw 'Install Android SDK Platform 35 first.' }
    Push-Location -LiteralPath (Join-Path $PSScriptRoot '..\viewer')
    try {
        $page = Get-Item -LiteralPath 'dist\mobile.html' -ErrorAction SilentlyContinue
        $inputs = @(Get-ChildItem -LiteralPath 'src' -File -Recurse)
        $inputs += Get-Item -LiteralPath 'build.mjs','package.json','package-lock.json'
        $latest = $inputs | Sort-Object LastWriteTimeUtc -Descending | Select-Object -First 1
        if (-not $page -or -not (Test-Path -LiteralPath 'dist\PLAYCANVAS-LICENSE.txt') -or
            $latest.LastWriteTimeUtc -gt $page.LastWriteTimeUtc) {
            $npm = (Get-Command npm.cmd -ErrorAction Stop).Source
            $flags = @('--no-audit','--no-fund')
            if ($Offline) { $flags += '--offline' }
            if (-not (Test-Path 'node_modules\playcanvas\LICENSE') -or
                -not (Test-Path 'node_modules\esbuild\package.json')) {
                & $npm ci @flags
                if ($LASTEXITCODE -ne 0) { throw 'Failed to install viewer dependencies. Offline builds need a warm npm cache.' }
            }
            & $npm run build @flags
            if ($LASTEXITCODE -ne 0) { throw 'Failed to build the offline mobile viewer.' }
        }
    } finally { Pop-Location }
    $tools = "$env:ANDROID_HOME\build-tools\35.0.0"
    $tasks = @('--no-daemon')
    if ($Offline) { $tasks += '--offline' }
    if ($Clean) { $tasks += @(':app:clean', ':geometry-test:clean') }
    $tasks += @(':app:testDebugUnitTest', ':geometry-test:test', ':app:assembleDebug')
    if ($Lint) { $tasks += ':app:lintDebug' }
    & $gradle @tasks
    if ($LASTEXITCODE -ne 0) { throw "Gradle failed ($LASTEXITCODE)" }
    $apk = Join-Path $PSScriptRoot 'app\build\outputs\apk\debug\app-debug.apk'
    & "$tools\apksigner.bat" verify --verbose $apk
    if ($LASTEXITCODE -ne 0) { throw 'APK signature verification failed.' }
    & "$tools\zipalign.exe" -c -P 16 4 $apk
    if ($LASTEXITCODE -ne 0) { throw 'APK alignment check failed.' }
    Get-FileHash -Algorithm SHA256 -LiteralPath $apk
}
finally {
    Pop-Location
    foreach ($key in $keys) { [Environment]::SetEnvironmentVariable($key, $saved[$key], 'Process') }
}
