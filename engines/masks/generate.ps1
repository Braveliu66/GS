# Dot-sourced by run.ps1. Never downloads models or writes in the input directories.
function New-ObjectMasks {
    param(
        [string]$ImageFolder, [string]$JobFolder, [string[]]$Names, [string]$Overrides
    )
    $maskDir = Join-Path $JobFolder 'masks'
    $workDir = Join-Path $JobFolder 'mask-images'
    $log = Join-Path $JobFolder 'masks.log'
    $utf8 = New-Object Text.UTF8Encoding $false
    $weights = $env:SHIJING_U2NETP
    if (!$weights) {
        $weights = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\..\.local\spirula\masks\u2netp.onnx'))
    }
    if ($Overrides -and ![IO.Directory]::Exists($Overrides)) { throw 'Mask override folder does not exist.' }
    $corrected = 0
    $items = foreach ($name in $Names) {
        if ([IO.Path]::GetFileName($name) -ne $name -or $name -notmatch '\.jpe?g$') { throw 'Invalid image name' }
        $custom = if ($Overrides) { Join-Path $Overrides "$name.png" } else { $null }
        if ($custom -and [IO.File]::Exists($custom)) { $corrected++ } else { $custom = $null }
        @{ name=$name; custom=$custom }
    }
    $useModel = $corrected -lt $Names.Count
    if ($useModel -and ![IO.File]::Exists($weights)) {
        throw [IO.FileNotFoundException]::new('U2-Netp not found. Run engines/masks/setup.ps1 to enable automatic masks.')
    }
    $null = [IO.Directory]::CreateDirectory($maskDir)
    $null = [IO.Directory]::CreateDirectory($workDir)
    if (!('Shijing.MaskPixels' -as [type])) {
        Add-Type -Path (Join-Path $PSScriptRoot 'MaskPixels.cs') -ReferencedAssemblies System.Drawing
    }
    $model = $session = $null
    try {
        if ($useModel) {
            $expected = '309c8469258dda742793dce0ebea8e6dd393174f89934733ecc8b14c76f4ddd8'
            if ((Get-FileHash -LiteralPath $weights -Algorithm SHA256).Hash -ne $expected) {
                throw 'U2-Netp checksum mismatch'
            }
            # Windows ML ships with Windows 10/11. These projected WinRT types require Windows PowerShell 5.1.
            $model = [Windows.AI.MachineLearning.LearningModel, Windows.AI.MachineLearning, ContentType=WindowsRuntime]::LoadFromFilePath($weights)
            $cpu = [Windows.AI.MachineLearning.LearningModelDeviceKind, Windows.AI.MachineLearning, ContentType=WindowsRuntime]::Cpu
            $device = [Windows.AI.MachineLearning.LearningModelDevice, Windows.AI.MachineLearning, ContentType=WindowsRuntime]::new($cpu)
            $session = [Windows.AI.MachineLearning.LearningModelSession, Windows.AI.MachineLearning, ContentType=WindowsRuntime]::new($model, $device)
            $binding = [Windows.AI.MachineLearning.LearningModelBinding, Windows.AI.MachineLearning, ContentType=WindowsRuntime]::new($session)
            $tensor = [Windows.AI.MachineLearning.TensorFloat, Windows.AI.MachineLearning, ContentType=WindowsRuntime]
        }
        foreach ($item in $items) {
            $image = Join-Path $workDir $item.name
            [IO.File]::Copy((Join-Path $ImageFolder $item.name), $image)
            $dest = Join-Path $maskDir ($item.name + '.png')
            if ($item.custom) {
                $method = 'override'
                $area = [Shijing.MaskPixels]::Corrected($image, $dest, $item.custom)
            } else {
                $method = 'u2netp'
                $inputData = $tensor::CreateFromArray([long[]](1,3,320,320), [Shijing.MaskPixels]::Input($image))
                $prediction = $tensor::Create([long[]](1,1,320,320))
                try {
                    $binding.Bind('input.1', $inputData)
                    $binding.Bind('1959', $prediction)
                    $result = $session.Evaluate($binding, 'shijing')
                    if (!$result.Succeeded) { throw "Inference failed for $($item.name)" }
                    $area = [Shijing.MaskPixels]::Predicted($image, $dest, $prediction.GetAsVectorView())
                } finally {
                    $binding.Clear()
                    $inputData.Dispose()
                    $prediction.Dispose()
                }
            }
            $line = '{0} {1} foreground={2:P2}' -f $item.name,$method,$area
            [IO.File]::AppendAllText($log, $line + [Environment]::NewLine, $utf8)
        }
        return @{ images=$workDir; masks=$maskDir; count=$Names.Count; overrides=$corrected }
    } finally {
        if ($null -ne $session) { $session.Dispose() }
        if ($null -ne $model) { $model.Dispose() }
    }
}
