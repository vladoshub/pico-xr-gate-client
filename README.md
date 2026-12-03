# PICO 4 Ultra → XR Gate

This client streams the front grayscale stereo pair and head IMU from
PICO 4 Ultra.

- **Tested firmware** — PICO OS **5.15.7U**, build **5.15.7-b9111**, device
  codename `sparrow`.
- **Root is required** — ADB shell must be allowed to use `/system/bin/su` on
  the headset. Grant access if your root manager prompts you.
- **Default camera mode** — **KB4**, with upright **480×640** fisheye frames
  in physical left/right order.

Download and extract `pico-xrgate-live.zip` from **Releases**. It contains the
launchers, the ready-to-run `pico-live.jar`, `rectification.bin` for the
optional rectified mode, and the matching Basalt calibrations. From a source
checkout, follow the build instructions below to generate the binaries.

## Test over USB

Connect the headset with a data-capable USB cable, authorize USB debugging, and
keep the headset awake. Run `adb devices` and check for the `device` status.
The host needs ADB and Python 3.

### Windows

In PowerShell, from the extracted archive directory, start the preview server:

```powershell
py -3 .\test_server.py
```

Open [http://127.0.0.1:8080/](http://127.0.0.1:8080/). Start the sender from a
second PowerShell window:

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\run-pico-live.ps1 -Usb
```

To stop the sender, run this in another window:

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\run-pico-live.ps1 -Usb -Stop
```

Use `-DeviceSerial` to select a headset when ADB lists multiple devices.

### Linux

On Ubuntu or Debian, install the host tools if needed:

```bash
sudo apt install adb python3
```

From the extracted archive directory, start the preview server and open
[http://127.0.0.1:8080/](http://127.0.0.1:8080/):

```bash
python3 test_server.py
```

Start the sender from a second terminal:

```bash
bash run-pico-live.sh --usb
```

To stop the sender, run this in another terminal:

```bash
bash run-pico-live.sh --usb --stop
```

Use `--serial SERIAL` to select a headset and `--help` to list the options.
If Windows ADB owns the USB connection, run the PowerShell launcher on Windows
and run the preview server or Capture Service inside WSL. For the Bash
launcher, use the environment where the ADB server can see the headset.

### Camera modes

The USB and direct TCP commands use KB4 by default. In this mode, the sender
rotates tag2 clockwise and tag3 counterclockwise by 90° and sends
upright 480×640 fisheye views. These rotations preserve every pixel.
The sender transmits the physical left view (tag3) first. Capture Service
publishes tag3 as `camera0` and tag2 as `camera1`.
Use `pico-basalt-kb4-left-first-calib.json` for the published stereo pair.
The launcher uploads the JAR and shell script in KB4 mode.

Select the 640×480 rectified mode explicitly when using its matching
capture profile and calibration.

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\run-pico-live.ps1 -Usb -Mode rectified
```

```bash
bash run-pico-live.sh --usb --mode rectified
```

### What to check

The USB launcher sets up ADB reverse forwarding for ports **45700** (stereo)
and **45702** (IMU). The headset connects to its loopback address, and ADB
forwards the TCP connections to the host. You can leave USB tethering off.

The preview shows **tag3 on the left** and **tag2 on the right**. It applies
a 180° display rotation in rectified mode and displays KB4 upright as received.
Expect around **30 stereo pairs/s** and
**1024 IMU samples/s**. The browser shows the gyro and accelerometer, recent
receive rates, and the maximum recent IMU gap. The sender reports
`dropped_unsent_stereo` when its TCP connection falls behind.

The headset must already have `persist.trackinservice.write_to_sm=1`. The
sender checks that setting and the tracking library hash. For IMU capture it
temporarily enables an IMU log bit and restores the log mask from
`persist.pxr.log.trackingservice` when stopped (zero if the property is empty).
Restart the sender to begin a new session after a disconnect or headset sleep.

## Wi-Fi or USB networking

If the host IP reachable from the headset is `192.168.1.20`, run the preview
server so it listens on that IP and point the sender at the same address.
Run the two commands in separate terminals.

Windows:

```powershell
py -3 .\test_server.py --bind 192.168.1.20
powershell -NoProfile -ExecutionPolicy Bypass -File .\run-pico-live.ps1 -TargetHost 192.168.1.20
```

Linux:

```bash
python3 test_server.py --bind 192.168.1.20
bash run-pico-live.sh --target-host 192.168.1.20
```

The preview stays at [http://127.0.0.1:8080/](http://127.0.0.1:8080/) on the
host. If the headset and host have a working USB network interface, use the
host's IP on that interface. The direct TCP modes use ADB to start the
headset process. At 30 pairs/s the two GRAY8 planes use about 147 Mbit/s of
payload.

## Connect to XR Gate

Stop the preview server to free ports 45700 and 45702. Start Capture Service
from the XR Gate Linux release in Linux or WSL:

```bash
./bin/capture_service_cpp/capture_service_cpp \
    --config /path/to/pico-xrgate-live/pico_tcp_input_kb4.yaml \
    --registry /tmp/pico-capture.json
```

For USB, the Capture Service listeners must be reachable on the ADB server's
host loopback. For direct TCP, set `camera.tcp.bind_host` and
`imu.tcp.bind_host` in the YAML to the host IP reachable from the headset.
Then start the same headset client. Capture Service publishes `camera0`,
`camera1`, and `imu0` in SHM. Once both source streams receive data,
`stereo_ready` and `imu_ready` in the registry become `true`.

With the patched XR Gate package, start the KB4 receiver with
`./run_xr_client.sh --config pico4_ultra_kb4`. For a standalone Capture
Service test, use `pico_tcp_input_kb4.yaml` and the matching
`pico-basalt-kb4-left-first-calib.json` in Basalt. With the optional rectified
mode, pair `pico_tcp_input.yaml` with `pico-basalt-calib.json` in tag2/tag3 order.
The stereo timestamp averages the two exposure midpoints.
Camera and paired gyro/accel timestamps use the headset QTimer clock.
The sender takes a QTimer-to-BOOTTIME offset from `dumpsys pvrtracking`
at startup and completes the XRCI clock handshake with the receiver.

## Build with GitHub Actions

Put the extracted archive contents, including the hidden `.github` directory,
at the root of a GitHub repository. The **Build Pico XR Gate client** workflow
runs on pushes and pull requests. After the workflow is on the default branch,
you can also run it from **Actions → Build Pico XR Gate client → Run workflow**.

The workflow builds `pico-live.jar` with `classes.dex`, generates
`rectification.bin` from the repository's `pico-camera-factory.json`, and
packages both with the launchers and calibration files in `pico-xrgate-live.zip`.
For a branch build, download that ZIP from the `pico-xrgate-live` artifact.

To publish a release, push a version tag from a commit containing the workflow.

```bash
git tag v1.0.0
git push origin v1.0.0
```

The successful tag build publishes `pico-xrgate-live.zip` as a single asset
under **Releases**.

## Build `pico-live.jar`

Install **JDK 17**, **Android SDK Platform 35**, and **Android SDK Build-Tools
34.0.0**. In Android Studio, find the platform under SDK Platforms and the
specific Build-Tools version under SDK Tools → Show Package Details.
The build compiles the Java sources with `javac`, then packages
`classes.dex` in a JAR with `d8`.

### Linux build commands

On Ubuntu install JDK 17. If you have the Android SDK Command-line Tools,
use their `sdkmanager` to install the Android components.
[Android SDK Command-line Tools setup](https://developer.android.com/tools/sdkmanager)

```bash
sudo apt install openjdk-17-jdk
export ANDROID_HOME="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-"$HOME/Android/Sdk"}}"
"$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" --sdk_root="$ANDROID_HOME" \
    "platforms;android-35" "build-tools;34.0.0" "platform-tools"
```

Use your actual Android SDK directory if it differs. Select JDK 17 in your
`PATH` or export `JAVA_HOME` to its installation directory.
Run the following from the source checkout:

```bash
bash ./build-pico-live.sh
```

### Windows build commands

Run the following from the source checkout. If you installed JDK 17
outside Eclipse Temurin's usual directory, set `JAVA_HOME` first.

```powershell
$jdk17 = Get-ChildItem "$env:ProgramFiles\Eclipse Adoptium" -Directory -Filter 'jdk-17*' -ErrorAction SilentlyContinue |
    Sort-Object Name -Descending | Select-Object -First 1
if ($jdk17) { $env:JAVA_HOME = $jdk17.FullName }
if (-not $env:JAVA_HOME) { throw 'Set JAVA_HOME to your JDK 17 directory.' }

$sdk = $env:ANDROID_HOME
if (-not $sdk) { $sdk = $env:ANDROID_SDK_ROOT }
if (-not $sdk) { $sdk = Join-Path $env:LOCALAPPDATA 'Android\Sdk' }
$androidJar = Join-Path $sdk 'platforms\android-35\android.jar'
$d8 = Join-Path $sdk 'build-tools\34.0.0\d8.bat'
$javac = Join-Path $env:JAVA_HOME 'bin\javac.exe'

foreach ($file in $javac, $androidJar, $d8) {
    if (-not (Test-Path -LiteralPath $file -PathType Leaf)) { throw "Missing: $file" }
}

$work = Join-Path $env:TEMP ('pico-live-build-' + [guid]::NewGuid().ToString('N'))
$classes = Join-Path $work 'classes'
$newJar = Join-Path $work 'pico-live.jar'
New-Item -ItemType Directory -Path $classes -Force | Out-Null
try {
    $sources = @(Get-ChildItem .\src -Filter '*.java' -File | Select-Object -ExpandProperty FullName)
    & $javac --release 8 -cp $androidJar -d $classes @sources
    if ($LASTEXITCODE -ne 0) { throw 'javac failed.' }

    $classFiles = @(Get-ChildItem $classes -Recurse -Filter '*.class' -File | Select-Object -ExpandProperty FullName)
    & $d8 --min-api 33 --lib $androidJar --output $newJar @classFiles
    if ($LASTEXITCODE -ne 0) { throw 'd8 failed.' }

    $entries = & "$env:JAVA_HOME\bin\jar.exe" tf $newJar
    if ($LASTEXITCODE -ne 0 -or $entries -notcontains 'classes.dex') { throw 'Missing classes.dex in JAR.' }
    Copy-Item -LiteralPath $newJar -Destination .\pico-live.jar -Force -ErrorAction Stop
    $entries
} finally {
    Remove-Item -LiteralPath $work -Recurse -Force
}
```

A successful build prints `classes.dex`. The launcher uploads the rebuilt
JAR on the next run.

## Extract calibration and build the maps

`prepare_pico_calibration.py` reads `mav0/cam2/sensor.yaml` and
`mav0/cam3/sensor.yaml` through rooted ADB. It validates the 640×480
`equiDis62` calibration, calculates the rectified camera geometry, and writes
the two original YAML files, `pico-camera-factory.json`, `rectification.bin`,
and `pico-basalt-calib.json` into a new output directory.

Windows:

```powershell
py -3 -m venv .venv
& .\.venv\Scripts\python.exe -m pip install numpy scipy pyyaml
& .\.venv\Scripts\python.exe .\prepare_pico_calibration.py --output .\pico-calibration
```

Linux (install `python3-venv` on Ubuntu or Debian if needed):

```bash
python3 -m venv .venv
.venv/bin/python -m pip install numpy scipy pyyaml
.venv/bin/python prepare_pico_calibration.py --output ./pico-calibration
```

Use `--serial SERIAL` to select an ADB device. You can also regenerate the
outputs offline by adding `--factory-zip /path/to/pico-calibration.zip`.
The backup must contain `cam2-sensor.yaml` and `cam3-sensor.yaml` at its root.
Use the generated `rectification.bin` next to the headset launcher and the
generated `pico-basalt-calib.json` for Basalt as a matching pair.

For KB4, add `--mode kb4` to either calibration command. The script fits the
factory model to KB4 and writes `pico-basalt-kb4-left-first-calib.json` with
camera geometry in the sender's upright tag3/tag2 order.

The automatic step uses the factory camera extrinsics and the existing VIO
preset's IMU noise, bias, and camera time offset settings. It assumes the
factory body frame matches the axes of the logged IMU. The preset's sample
rate comes from the test recording. Use `--imu-rate HZ` to supply a measured
rate for your capture.

### Recreate only `rectification.bin`

With NumPy installed, run `python3 make_rectification.py` in Linux or
`py -3 .\make_rectification.py` in Windows. If you installed NumPy in the
virtual environment above, use that environment's Python. The script reads
`pico-camera-factory.json` next to itself and writes the maps for both cameras
to `rectification.bin` in the same directory. The expected size is
**4,915,204 bytes**. The launcher uploads the maps when you select rectified mode.
