param(
    [switch]$Usb,
    [ValidatePattern('^[A-Za-z0-9:.][A-Za-z0-9_.:-]*\z')][string]$TargetHost,
    [ValidateRange(1, 65535)][int]$CameraPort = 45700,
    [ValidateRange(1, 65535)][int]$ImuPort = 45702,
    [string]$DeviceSerial,
    [switch]$Stop,
    [ValidateSet('kb4', 'rectified')][string]$Mode = 'kb4'
)

$ErrorActionPreference = 'Stop'
Get-Command adb -ErrorAction Stop | Out-Null
if ($CameraPort -eq $ImuPort) { throw 'Camera and IMU ports must differ.' }
if ($Usb -and $TargetHost) { throw 'Use -Usb or -TargetHost.' }
if (-not $Stop -and -not $Usb -and -not $TargetHost) {
    throw 'Specify -Usb or -TargetHost with the PC address.'
}

$adbArgs = @()
if ($DeviceSerial) { $adbArgs = @('-s', $DeviceSerial) }
elseif ($Usb) { $adbArgs = @('-d') }

function Invoke-Adb {
    & adb @adbArgs @args
    if ($LASTEXITCODE -ne 0) { throw "ADB command failed (code $LASTEXITCODE): $args" }
}

if ($Stop) {
    $stopCommand = 'p=$(cat /data/local/tmp/xrgate-pico-live.lock/pid 2>/dev/null) || exit 0; case $p in *[!0-9]*) exit 1;; esac; if test x$p != x && test $p -gt 1 && grep -aq stream-on-pico.sh /proc/$p/cmdline; then kill -TERM $p; else echo No matching PICO launcher; exit 1; fi'
    Invoke-Adb shell "/system/bin/su -c '$stopCommand'"
    return
}

if ($Usb) { $TargetHost = '127.0.0.1' }
$Mode = $Mode.ToLowerInvariant()
$bundle = 'pico-live.jar', 'stream-on-pico.sh'
if ($Mode -eq 'rectified') { $bundle += 'rectification.bin' }
foreach ($name in $bundle) {
    if (-not (Test-Path -LiteralPath (Join-Path $PSScriptRoot $name) -PathType Leaf)) {
        throw "Missing $name. Extract the release ZIP or follow the README build instructions."
    }
}
$rootResult = Invoke-Adb shell "/system/bin/su -c 'id -u'"
if (($rootResult -join [Environment]::NewLine).Trim() -ne '0') {
    throw "ADB shell did not get root from /system/bin/su. Approve the request in your root manager."
}

$createdPorts = @()
$remote = '/data/local/tmp/xrgate-pico-' + [Guid]::NewGuid().ToString('N')
$remoteCreated = $false
try {
    if ($Usb) {
        $mappings = Invoke-Adb reverse --list
        foreach ($port in $CameraPort, $ImuPort) {
            $endpoint = "tcp:$port"
            $existing = @($mappings | Where-Object { $_ -match "\s$endpoint\s+\S+\s*$" })
            if ($existing.Count) {
                if ($existing.Count -ne 1 -or $existing[0] -notmatch "\s$endpoint\s+$endpoint\s*$") {
                    throw "ADB reverse already uses $endpoint with a different destination."
                }
                continue
            }
            Invoke-Adb reverse --no-rebind $endpoint $endpoint | Out-Null
            $createdPorts += $port
        }
    }

    Invoke-Adb shell "mkdir -m 755 $remote"
    $remoteCreated = $true
    foreach ($name in $bundle) {
        Invoke-Adb push (Join-Path $PSScriptRoot $name) "$remote/$name"
        Invoke-Adb shell "chmod 444 $remote/$name"
    }
    Write-Host "Starting PICO client for ${TargetHost}:$CameraPort (stereo $Mode), port $ImuPort (IMU)."
    Invoke-Adb shell -t "/system/bin/su -c '/system/bin/sh $remote/stream-on-pico.sh $remote $TargetHost $CameraPort $ImuPort $Mode'"
} finally {
    if ($remoteCreated) {
        & adb @adbArgs shell "rm -f $remote/pico-live.jar $remote/stream-on-pico.sh $remote/rectification.bin; rmdir $remote"
    }
    foreach ($port in $createdPorts) {
        & adb @adbArgs reverse --remove "tcp:$port"
    }
}
