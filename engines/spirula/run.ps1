[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Images,
    [Parameter(Mandatory)][string]$Output,
    [ValidateSet('quick','standard','quality')][string]$Preset = 'standard',
    [ValidateSet('object','space')][string]$Mode = 'object',
    [ValidateSet('auto','off')][string]$MaskMode = 'auto',
    [string]$MaskOverrides
)
$ErrorActionPreference = 'Stop'
$utf8 = New-Object Text.UTF8Encoding $false
$clock = [Diagnostics.Stopwatch]::StartNew()
$settings = @{
    quick    = @{ quality='medium'; edge=1280; resolution=960;  steps=3000;  cap=150000 }
    standard = @{ quality='high';   edge=2048; resolution=1600; steps=8000;  cap=350000 }
    quality  = @{ quality='high';   edge=3200; resolution=2048; steps=15000; cap=600000 }
}[$Preset]
$report = [ordered]@{
    status='running'; stage='prepare'; preset=$Preset; mode=$Mode; error=$null
    registered=0; total=0; components=0; points=0; splats=0; warnings=@(); unregistered=@()
    attempts=@(); timings=[ordered]@{}; elapsed_seconds=0
    mask_mode=$MaskMode; mask_status='off'; mask_count=0; mask_override_count=0; mask_pruned=0
    training_dir='training'
}

function Save-Report {
    $report.elapsed_seconds = [Math]::Round($clock.Elapsed.TotalSeconds, 3)
    $target = Join-Path $Output 'report.json'
    [IO.File]::WriteAllText("$target.tmp", ($report | ConvertTo-Json -Depth 6), $utf8)
    if ([IO.File]::Exists($target)) {
        [IO.File]::Replace("$target.tmp", $target, "$target.bak")
        [IO.File]::Delete("$target.bak")
    } else { [IO.File]::Move("$target.tmp", $target) }
}

function Set-Stage ($Stage) {
    $report.stage = $Stage
    Save-Report
    [Console]::WriteLine("SHIJING_STAGE $Stage")
}

function Invoke-Spirula ([string]$Stage, [string[]]$Arguments, [string]$LogName = $Stage) {
    Set-Stage $Stage
    $timer = [Diagnostics.Stopwatch]::StartNew()
    $log = Join-Path $Output "$LogName.log"
    # Paths are normalized, with no embedded quotes or trailing slash. No shell.
    $p = New-Object Diagnostics.Process
    $p.StartInfo.FileName = $exe
    $p.StartInfo.WorkingDirectory = $Output
    $p.StartInfo.UseShellExecute = $false
    $p.StartInfo.CreateNoWindow = $true
    $p.StartInfo.EnvironmentVariables['SS_LANG'] = 'en'
    $p.StartInfo.Arguments = '"' + (($Arguments + @('--cpu-threads','6')) -join '" "') + '"'
    $p.StartInfo.RedirectStandardOutput = $true
    $p.StartInfo.RedirectStandardError = $true
    $p.StartInfo.StandardErrorEncoding = $utf8
    $file = [IO.File]::Open($log, 'CreateNew', 'Write', 'Read')
    try {
        $null = $p.Start()
        $copy = $p.StandardOutput.BaseStream.CopyToAsync($file)
        $errors = $p.StandardError.ReadToEndAsync()
        $p.WaitForExit()
        $null = $copy.GetAwaiter().GetResult()
        $stderr = $errors.GetAwaiter().GetResult()
        $code = $p.ExitCode
    } finally {
        $file.Dispose()
        $p.Dispose()
        $report.timings[$LogName] = [Math]::Round($timer.Elapsed.TotalSeconds, 3)
    }
    if ($stderr) { [IO.File]::AppendAllText($log, $stderr, $utf8) }
    return $code
}

function Invoke-Mapping ([bool]$Repair) {
    $stage = if ($Repair) { 'repair' } else { 'sfm' }
    $dir = Join-Path $Output $stage
    $quality = if ($Repair) { 'high' } else { $settings.quality }
    $edge = if ($Repair) { [Math]::Max(2048, $settings.edge) } else { $settings.edge }
    $minSize = if ($Repair) { 4 } else { [Math]::Min(10, $report.total) }
    $argsList = @('sfm','auto',$Images,'-o',$dir,'--device','NVIDIA','--features','sift',
        '--matcher','bruteforce','--camera-model','opencv','--no-masks','--quality',$quality,
        '--max-image-size',$edge,'--min-model-size',$minSize)
    if ($Repair) {
        $argsList += @('--ratio','0.88','--min-inliers','12','--min-pnp-inliers','12','--min-pnp-ratio','0.20')
        if ($report.total -le 80) { $argsList += @('--pairs','exhaustive') }
        else { $argsList += @('--pairs','prefilter','--prefilter-neighbors','48') }
    } elseif ($Mode -eq 'object' -and $report.total -le 24) {
        $argsList += @('--pairs','exhaustive')
    }
    $code = Invoke-Spirula $stage $argsList
    $attempt = [ordered]@{ stage=$stage; exit_code=$code; registered=0; components=0; points=0; mean_error_px=$null }
    $report.attempts += $attempt
    # Exit 2 means no reconstruction. Exit 3 may still provide a usable component.
    if ($code -eq 2) { return $null }
    if ($code -notin 0,3) { throw "Spirula $stage failed ($code). See $stage.log" }
    $sparse = Join-Path $dir 'sparse'
    $attempt.components = @(Get-ChildItem -LiteralPath $sparse -Directory | Where-Object Name -Match '^\d+$').Count
    $model = [Shijing.Colmap]::Read((Join-Path $sparse '0'))
    $attempt.registered = $model.cameras.Count
    $attempt.points = $model.points
    $attempt.mean_error_px = [Math]::Round($model.meanError, 4)
    if ($model.cameras.Count -lt 4 -or $model.points -lt 10 -or !($model.meanError -ge 0 -and $model.meanError -le 2)) {
        return $null
    }
    return @{ data=$dir; model=$model; stats=$attempt }
}

function Get-VerifiedSplatCount ($Path) {
    $file = [IO.File]::OpenRead($Path)
    try {
        $bytes = New-Object byte[] 16384
        $n = $file.Read($bytes,0,$bytes.Length)
        $header = [Text.Encoding]::ASCII.GetString($bytes,0,$n)
        $end = [regex]::Match($header, '(?m)^end_header\r?\n')
        if (!$end.Success) { throw 'Missing PLY header' }
        $header = $header.Substring(0,$end.Index+$end.Length)
        if ($header -notmatch '^ply\r?\nformat binary_little_endian 1\.0' -or
            $header -notmatch '(?m)^element vertex (\d+)\r?$') { throw 'Unexpected PLY format' }
        $count = [long]$Matches[1]
        if ($count -lt 1) { throw 'Empty PLY' }
        $floats = [regex]::Matches($header, '(?m)^property float (\w+)\r?$')
        foreach ($field in 'x','y','z','f_dc_0','f_dc_1','f_dc_2','opacity','scale_0','scale_1','scale_2','rot_0','rot_1','rot_2','rot_3') {
            if ($header -notmatch "(?m)^property float $field\r?$") { throw "Missing PLY property $field" }
        }
        if ($file.Length -ne $header.Length + ([long]$Count * 4 * $floats.Count)) { throw 'Incorrect PLY payload size' }
        return $count
    } finally { $file.Dispose() }
}

function Export-Compressed {
    $path = Join-Path $Output 'pending.sog'
    $source = if ($report.mask_pruned) { 'model.ply' } else { $report.training_dir }
    $code = Invoke-Spirula 'sog' @('export',$source,$path,'--y-up','1','--sog-version','2')
    if ($code -ne 0) { throw "SOG export failed ($code)" }
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $zip = [IO.Compression.ZipFile]::OpenRead($path)
    try {
        $reader = New-Object IO.StreamReader ($zip.GetEntry('meta.json').Open())
        try { $meta = $reader.ReadToEnd() | ConvertFrom-Json } finally { $reader.Dispose() }
        if ($meta.version -ne 2 -or $meta.count -ne $report.splats) { throw 'SOG metadata mismatch' }
        foreach ($key in 'means','quats','scales','sh0','shN') {
            foreach ($name in $meta.$key.files) {
                if (!$zip.GetEntry($name).Length) { throw "Missing SOG entry $name" }
            }
        }
    } finally { $zip.Dispose() }
    [IO.File]::Move($path, (Join-Path $Output 'model.sog'))
}

function Remove-UnsupportedSplats ($Source) {
    $filtered = Join-Path $Output 'foreground.ply'
    $timer = [Diagnostics.Stopwatch]::StartNew()
    try {
        foreach ($view in $best.model.cameras) {
            $mask = Join-Path $maskSet.masks ($view.name + '.png')
            $view.SetForeground([Shijing.MaskPixels]::SupportMap($mask))
        }
        $kept = $best.model.Trim($Source, $filtered, $report.splats)
        if ((Get-VerifiedSplatCount $filtered) -ne $kept) { throw 'Invalid trimmed PLY' }
        $report.mask_pruned = $report.splats - $kept
        $report.splats = $kept
        return $filtered
    } catch {
        [IO.File]::AppendAllText((Join-Path $Output 'masks.log'), $_.Exception.Message, $utf8)
        $report.warnings += '多视角蒙版检查未通过，已保留蒙版训练模型。'
        return $Source
    } finally {
        $report.timings.trim = [Math]::Round($timer.Elapsed.TotalSeconds, 3)
    }
}

function Get-TrainingMasks {
    if ($Mode -eq 'space') { $report.mask_status = 'space'; return $null }
    if ($MaskMode -eq 'off') { return $null }
    Set-Stage 'masks'
    $timer = [Diagnostics.Stopwatch]::StartNew()
    try {
        . (Join-Path $PSScriptRoot '..\masks\generate.ps1')
        $result = New-ObjectMasks -ImageFolder $Images -JobFolder $Output -Names $names -Overrides $MaskOverrides
        $report.mask_count = $result.count
        $report.mask_override_count = $result.overrides
        $report.mask_status = 'ready'
        return $result
    } catch {
        [IO.File]::AppendAllText((Join-Path $Output 'masks.log'), $_.Exception.Message, $utf8)
        if ($_.Exception -is [IO.FileNotFoundException]) {
            $report.mask_status = 'unavailable'
            $report.warnings += '未安装本地去背景模型，保留原环境。'
        } else {
            $report.mask_status = 'fallback'
            $report.warnings += '未能为全部已定位照片生成有效蒙版，保留原环境。请查看 masks.log。'
        }
        return $null
    } finally {
        $report.timings.masks = [Math]::Round($timer.Elapsed.TotalSeconds, 3)
    }
}

function Invoke-Training ($MaskSet) {
    $name = $report.training_dir
    $logName = if ($name -eq 'training') { 'train' } else { 'train-full' }
    $trainArgs = if ($MaskSet) {
        @('train','centered-object','--image-dir',$MaskSet.images,'--mask-dir',$MaskSet.masks,
            '--mask-mode','segment','--background-mode','black','--preserve-background','0',
            '--alpha-loss-weight','1','--alpha-loss-weight-under','0.1','--alpha-loss-warmup','500')
    } else { @('train','3dgs','--image-dir',$Images,'--mask-mode','off') }
    $trainArgs += @('--data',$best.data,'--data-format','colmap',
        '--output-dir-prefix',$Output,'--output-dir-name',$name,'--device','NVIDIA',
        '--num-iterations',$settings.steps,'--cap-max',$settings.cap,'--max-resolution',$settings.resolution,
        '--steps-per-save','-1','--cache-downscaled-images','0',
        '--eval-lpips','0','--disable-viewer','1','--keep-viewer-alive','0','--sampling-seed','319',
        '--train-batch-size','1','--cache-images','cpu')
    $code = Invoke-Spirula 'train' $trainArgs $logName
    if ($code -ne 0) { throw "Spirula train failed ($code). See $logName.log" }
    $run = [IO.File]::ReadAllText((Join-Path $Output "$name\run.json")) | ConvertFrom-Json
    if ($run.status -ne 'completed' -or $run.final_step -ne $settings.steps -or $run.num_splats -lt 1) {
        throw "Training did not complete. See $name/run.json"
    }
    # The active slot count can exceed the number of splats saved in the checkpoint.
    $report.training_splats = $run.num_splats
    $report.splats = Get-VerifiedSplatCount (Join-Path $Output "$name\$name.ply")
    $report.steps = $run.final_step
    $report.engine = $run.spirula_version
    $report.backend = $run.backend
    $report.device = $run.device
}

# Never mix a new job with previous results or write inside the source directory.
$Output = [IO.Path]::GetFullPath($Output)
$Images = [IO.Path]::GetFullPath($Images)
if ($Images -eq [IO.Path]::GetPathRoot($Images) -or $Output -eq [IO.Path]::GetPathRoot($Output)) {
    throw 'Specify dedicated directories, not drive roots.'
}
$Output = $Output.TrimEnd('\')
$Images = $Images.TrimEnd('\')
if (("$Output\").StartsWith("$Images\",[StringComparison]::OrdinalIgnoreCase)) {
    throw 'Output must be outside the input folder.'
}
$null = [IO.Directory]::CreateDirectory($Output)
if ([IO.Directory]::GetFileSystemEntries($Output).Length) { throw 'Use a new or empty output folder.' }

try {
    Set-Stage 'prepare'
    $files = @(Get-ChildItem -LiteralPath $Images -File -Force)
    $photos = @($files | Where-Object Extension -Match '^\.jpe?g$')
    $report.total = $photos.Count
    if ($report.total -lt 4) { throw '至少需要 4 张有重叠、不同视角的 JPEG 照片。' }
    if (@($files | Where-Object Extension -Match '^\.(png|tiff?|webp|heic|avif|bmp|exr|dng)$').Count) {
        throw '请使用仅含 JPEG 的照片目录，其他格式需先转换。'
    }
    if (@(Get-ChildItem -LiteralPath $Images -Directory).Count) { throw '请将 JPEG 照片放在同一层目录。' }
    $exe = $env:SHIJING_SPIRULA
    if (!$exe) {
        $exe = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\..\.local\spirula\v2026.12.30\spirula.exe'))
        if (!(Test-Path -LiteralPath $exe -PathType Leaf)) { throw '请先运行 engines/spirula/setup.ps1 安装引擎。' }
        if ((Get-FileHash -LiteralPath $exe -Algorithm SHA256).Hash -ne '20710653b224fb12997217b23f835af5e655b41eb8cc36d6683402798e5e5063') {
            throw 'Spirula executable SHA-256 mismatch. Check setup.ps1.'
        }
    } elseif (!(Test-Path -LiteralPath $exe -PathType Leaf)) { throw 'Invalid SHIJING_SPIRULA executable path' }
    if (!('Shijing.Colmap' -as [type])) { Add-Type -Path (Join-Path $PSScriptRoot 'Colmap.cs') }
    $best = Invoke-Mapping $false
    if (!$best -or $best.stats.registered -lt $report.total -or $best.stats.components -gt 1) {
        try {
            $retry = Invoke-Mapping $true
            if ($retry -and (!$best -or ($retry.stats.registered -gt $best.stats.registered -and
                    $retry.model.meanError -le [Math]::Max(1.0, 1.5*$best.model.meanError)))) {
                $best = $retry
            }
        } catch {
            if (!$best) { throw }
            $report.warnings += '重试失败，已保留首次重建。请查看 repair.log。'
        }
    }
    if (!$best) { throw '未能建立可靠的相机位置。请沿相邻视角补拍清晰照片，保留可辨识的背景。' }
    $report.selected = $best.stats.stage
    foreach ($key in 'registered','components','points','mean_error_px') { $report[$key] = $best.stats[$key] }
    $names = @($best.model.cameras | ForEach-Object name)
    $report.unregistered = @($photos | Where-Object { $_.Name -notin $names } | ForEach-Object Name)
    if ($report.registered -lt $report.total -or $report.components -gt 1) {
        $report.warnings += "主模型定位了 $($report.registered)/$($report.total) 张照片。请在未对齐照片与相邻视角之间补拍。"
    }
    $maskSet = Get-TrainingMasks
    try {
        Invoke-Training $maskSet
        if ($maskSet) { $report.mask_status = 'applied' }
    } catch {
        if (!$maskSet) { throw }
        [IO.File]::AppendAllText((Join-Path $Output 'masks.log'), $_.Exception.Message, $utf8)
        $report.mask_status = 'fallback'
        $report.warnings += '蒙版训练失败，已重新训练完整场景。请查看 train.log。'
        $report.training_dir = 'training-full'
        Invoke-Training $null
    }
    $ply = Join-Path $Output 'pending.ply'
    $code = Invoke-Spirula 'ply' @('export',$report.training_dir,$ply,'--y-up','1')
    if ($code -ne 0) { throw "PLY export failed ($code). See ply.log" }
    if ((Get-VerifiedSplatCount $ply) -ne $report.splats) { throw 'Export changed the splat count' }
    $publish = $ply
    try {
        $transform = [IO.File]::ReadAllText((Join-Path $Output "$($report.training_dir)\scene_transform.json")) | ConvertFrom-Json
        $best.model.ToFileFrame($transform.train_from_world.matrix_4x4_flat_row_major)
        if ($report.mask_status -eq 'applied') { $publish = Remove-UnsupportedSplats $ply }
        $views = @{ coordinate_system='supersplat_y_up'; cameras=$best.model.cameras }
        [IO.File]::WriteAllText((Join-Path $Output 'cameras.json'), ($views | ConvertTo-Json -Depth 6), $utf8)
    } catch { $report.warnings += "相机坐标导出失败。$($_.Exception.Message)" }
    [IO.File]::Move($publish, (Join-Path $Output 'model.ply'))
    if ($publish -ne $ply) { [IO.File]::Delete($ply) }
    try { Export-Compressed } catch { $report.warnings += "压缩模型导出失败，已保留 PLY。$($_.Exception.Message)" }
    $report.status = 'completed'
    Set-Stage 'done'
} catch {
    $report.status = 'failed'
    $report.error = $_.Exception.Message
    Save-Report
    [Console]::Error.WriteLine($report.error)
    exit 1
}
