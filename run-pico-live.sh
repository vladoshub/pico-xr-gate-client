#!/usr/bin/env bash
set -euo pipefail

usage() {
    cat <<'HELP'
Usage: bash run-pico-live.sh (--usb | --target-host HOST) [options]
       bash run-pico-live.sh --stop [--usb | --serial SERIAL]

  --usb                Use ADB reverse over USB
  --target-host HOST   Connect directly to the receiver address
  --mode MODE          kb4 (default) or rectified
  --camera-port PORT   Stereo receiver port (default 45700)
  --imu-port PORT      IMU receiver port (default 45702)
  --serial SERIAL      Select the ADB device
  --stop               Stop the running headset client
  -h, --help           Show this help
HELP
}

die() {
    printf '%s\n' "$*" >&2
    exit 1
}

usb=0
stop=0
target_host=
camera_port=45700
imu_port=45702
serial=
mode=kb4
while (( $# )); do
    case "$1" in
        --usb) usb=1 ;;
        --stop) stop=1 ;;
        --target-host|--camera-port|--imu-port|--serial|--mode)
            (( $# >= 2 )) && [[ -n "$2" && "$2" != --* ]] || die "Missing value for $1."
            case "$1" in
                --target-host) target_host=$2 ;;
                --camera-port) camera_port=$2 ;;
                --imu-port) imu_port=$2 ;;
                --serial) serial=$2 ;;
                --mode) mode=$2 ;;
            esac
            shift
            ;;
        -h|--help) usage; exit 0 ;;
        *) die "Unknown option: $1. See --help." ;;
    esac
    shift
done
[[ "$mode" == rectified || "$mode" == kb4 ]] || die 'Camera mode must be rectified or kb4.'

if (( usb )) && [[ -n "$target_host" ]]; then
    die 'Use --usb or --target-host.'
fi
if (( ! usb && ! stop )) && [[ -z "$target_host" ]]; then
    die 'Specify --usb or --target-host with the receiver address.'
fi
if [[ -n "$target_host" && ! "$target_host" =~ ^[A-Za-z0-9:.][A-Za-z0-9_.:-]*$ ]]; then
    die 'Invalid target host. Use a DNS name or an IP address.'
fi
for port in "$camera_port" "$imu_port"; do
    [[ "$port" =~ ^[0-9]{1,5}$ ]] && (( 10#$port >= 1 && 10#$port <= 65535 )) ||
        die "Invalid TCP port: $port."
done
camera_port=$((10#$camera_port))
imu_port=$((10#$imu_port))
(( camera_port != imu_port )) || die 'Camera and IMU ports must differ.'

command -v adb >/dev/null || die 'adb is required. Install Android SDK Platform-Tools.'
adb_args=()
if [[ -n "$serial" ]]; then
    adb_args+=(-s "$serial")
elif (( usb )); then
    adb_args+=(-d)
fi

adb_device() {
    adb "${adb_args[@]}" "$@"
}

stop_device() {
    local launcher=$1
    local stop_command='p=$(cat /data/local/tmp/xrgate-pico-live.lock/pid 2>/dev/null) || exit 0; case $p in *[!0-9]*) exit 1;; esac; if test x$p != x && test $p -gt 1'
    stop_command+=" && grep -aFq $launcher"
    stop_command+=' /proc/$p/cmdline; then kill -TERM $p; else echo No matching PICO launcher; exit 1; fi'
    adb_device shell "/system/bin/su -c '$stop_command'"
}

if (( stop )); then
    stop_device stream-on-pico.sh
    exit 0
fi
if (( usb )); then
    target_host=127.0.0.1
fi

script_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
bundle=(pico-live.jar stream-on-pico.sh)
if [[ "$mode" == rectified ]]; then
    bundle+=(rectification.bin)
fi
for name in "${bundle[@]}"; do
    [[ -f "$script_dir/$name" ]] || die "Missing $name. Extract the release ZIP or follow the README build instructions."
done
root_uid=$(adb_device shell "/system/bin/su -c 'id -u'")
[[ "${root_uid%$'\r'}" == 0 ]] || die 'ADB shell did not get root. Approve access in the root manager.'

created_ports=()
remote=
launch_started=0
cleanup() {
    local port
    if [[ -n "$remote" ]]; then
        adb_device shell "rm -f $remote/pico-live.jar $remote/stream-on-pico.sh $remote/rectification.bin; rmdir $remote" || true
    fi
    for port in "${created_ports[@]}"; do
        adb_device reverse --remove "tcp:$port" || true
    done
}

interrupt() {
    trap '' HUP INT TERM
    if (( launch_started )); then
        stop_device "$remote/stream-on-pico.sh" || true
    fi
    exit "$1"
}

trap cleanup EXIT
trap 'interrupt 129' HUP
trap 'interrupt 130' INT
trap 'interrupt 143' TERM
if (( usb )); then
    mappings=$(adb_device reverse --list)
    for port in "$camera_port" "$imu_port"; do
        endpoint=tcp:$port
        existing=0
        while read -r _ source destination; do
            [[ "$source" == "$endpoint" ]] || continue
            [[ "${destination%$'\r'}" == "$endpoint" ]] ||
                die "ADB reverse already uses $endpoint with a different destination."
            existing=1
        done <<< "$mappings"
        if (( ! existing )); then
            adb_device reverse --no-rebind "$endpoint" "$endpoint"
            created_ports+=("$port")
        fi
    done
fi

read -r deployment_id </proc/sys/kernel/random/uuid
deployment=/data/local/tmp/xrgate-pico-$deployment_id
adb_device shell "mkdir -m 755 $deployment"
remote=$deployment
for name in "${bundle[@]}"; do
    adb_device push "$script_dir/$name" "$remote/$name"
    adb_device shell "chmod 444 $remote/$name"
done
printf 'Starting PICO client for %s:%s (stereo %s), port %s (IMU).\n' "$target_host" "$camera_port" "$mode" "$imu_port"
terminal=-T
if [[ -t 0 ]]; then
    terminal=-t
fi
launch_started=1
adb_device shell "$terminal" "/system/bin/su -c '/system/bin/sh $remote/stream-on-pico.sh $remote $target_host $camera_port $imu_port $mode'"
