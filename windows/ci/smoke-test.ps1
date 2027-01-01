# Starts a built Ferry.exe, mirrors a test video to it, and checks that the video is on the screen.
#   smoke-test.ps1 -Exe path\to\Ferry.exe -Screenshot name.png [-Android]
# With -Android, Ferry is set to Android and already knows the fake phone, and is told to mirror it by
# pressing Enter, which is its "Mirror Test phone" button.
param([Parameter(Mandatory)][string]$Exe, [Parameter(Mandatory)][string]$Screenshot, [switch]$Android)
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Drawing, System.Windows.Forms

$env:FERRY_HOME = Join-Path $env:RUNNER_TEMP ("ferry-" + [guid]::NewGuid())
$log = Join-Path $env:FERRY_HOME 'ferry.log'
$ready = 'mDNS registered: _raop'
$fake = 'fakeIPhone'
if ($Android) {
    New-Item -ItemType Directory $env:FERRY_HOME | Out-Null
    Set-Content (Join-Path $env:FERRY_HOME 'settings.properties') "source=ANDROID`nphones=adb-FAKE-phone|Test phone"
    $ready = 'Android: adb ready'
    $fake = 'fakeAndroid'
}
$app = Start-Process $Exe -PassThru
$phone = $null
try {
    $deadline = (Get-Date).AddSeconds(60)
    # Ready means announced on the network, not merely running.
    while (-not ((Test-Path $log) -and (Select-String -Path $log -Pattern $ready -Quiet))) {
        if ($app.HasExited) { throw "Ferry exited with code $($app.ExitCode)" }
        if ((Get-Date) -gt $deadline) { throw 'Ferry did not become ready within 60 seconds' }
        Start-Sleep -Milliseconds 300
    }
    $phone = Start-Process cmd -ArgumentList '/c', "gradlew.bat -p windows $fake -Pseconds=16 --console=plain" -PassThru -NoNewWindow
    $null = $phone.Handle   # without this, PowerShell forgets the exit code

    if ($Android) {
        $deadline = (Get-Date).AddSeconds(60)
        while (-not (Select-String -Path $log -Pattern 'found READY adb-FAKE-phone' -Quiet)) {
            if ((Get-Date) -gt $deadline) { throw 'Ferry did not find the fake phone on the network' }
            Start-Sleep -Milliseconds 300
        }
        Start-Sleep -Seconds 1
        if (-not (New-Object -ComObject WScript.Shell).AppActivate('Ferry')) { throw 'no window named Ferry' }
        Start-Sleep -Milliseconds 500
        [System.Windows.Forms.SendKeys]::SendWait('{ENTER}')
    }

    # Poll for the picture: red, green, blue and white quarters, each a good part of the screen.
    $bounds = [System.Windows.Forms.Screen]::PrimaryScreen.Bounds
    $seen = $false
    while (-not $seen -and -not $phone.HasExited) {
        Start-Sleep -Seconds 1
        $bitmap = New-Object System.Drawing.Bitmap $bounds.Width, $bounds.Height
        $graphics = [System.Drawing.Graphics]::FromImage($bitmap)
        $graphics.CopyFromScreen($bounds.Location, [System.Drawing.Point]::Empty, $bounds.Size)
        $red = 0; $green = 0; $blue = 0; $total = 0
        for ($x = 0; $x -lt $bounds.Width; $x += 16) {
            for ($y = 0; $y -lt $bounds.Height; $y += 16) {
                $p = $bitmap.GetPixel($x, $y); $total++
                if ($p.R -gt 240 -and $p.G -lt 15 -and $p.B -lt 15) { $red++ }
                if ($p.G -gt 240 -and $p.R -lt 15 -and $p.B -lt 15) { $green++ }
                if ($p.B -gt 240 -and $p.R -lt 15 -and $p.G -lt 15) { $blue++ }
            }
        }
        $seen = (@($red, $green, $blue) | Measure-Object -Minimum).Minimum -gt ($total * 0.03)
        $bitmap.Save($Screenshot); $graphics.Dispose(); $bitmap.Dispose()
    }
    $phone.WaitForExit()
    if ($phone.ExitCode -ne 0) { throw 'the fake phone failed' }
    if (-not $seen) { throw 'the mirrored picture never appeared on the screen' }
    if ($app.HasExited) { throw 'Ferry closed by itself' }
    $errors = Select-String -Path $log -Pattern '^\S+ E '
    if ($errors) { throw "Ferry logged errors: $($errors -join "`n")" }
    Write-Host "OK: the test video was mirrored to $Exe"
} finally {
    if (Test-Path $log) { Get-Content $log | Select-Object -Last 60 }
    # Ferry.exe starts a second Ferry.exe to run in, so end both.
    taskkill /PID $app.Id /T /F 2>$null | Out-Null
    $global:LASTEXITCODE = 0
}
