#!/system/bin/sh
set -u

directory=$1
host=$2
camera_port=$3
imu_port=$4
mode=${5:-kb4}
case "$mode" in
    rectified|kb4) ;;
    *) printf 'Unknown camera mode: %s\n' "$mode" >&2; exit 1 ;;
esac
expected_hash=a861e8c28b89fb49f19c65037bea1719a2c7335ddb2da21518a1849303172e63
lock=/data/local/tmp/xrgate-pico-live.lock
child=
restore=0

set_log_mask() {
    reply=$(service call pvrtracking 3 i32 0 s16 log_level s16 "$1") || return 1
    printf '%s\n' "$reply" | grep -Eq '00000000[[:space:]]+00000000([[:space:]]|$)'
}

cleanup() {
    result=$?
    trap - EXIT
    trap '' HUP INT TERM
    if [ -n "$child" ]; then
        kill -TERM "$child" 2>/dev/null || true
        wait "$child" 2>/dev/null || true
    fi
    if [ "$restore" -eq 1 ] && ! set_log_mask "$saved_mask"; then
        printf 'Could not restore pvrtracking log mask %s\n' "$saved_mask" >&2
        result=1
    fi
    rm -f "$lock/pid"
    rmdir "$lock"
    exit "$result"
}

if [ "$(id -u)" != 0 ]; then
    printf 'Root is required for the tracking service. Allow the su request for ADB shell.\n' >&2
    exit 1
fi
if ! mkdir -m 755 "$lock"; then
    printf 'A PICO stream may already be running. Use the launcher with -Stop.\n' >&2
    exit 1
fi
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
trap 'exit 129' HUP
printf '%s\n' "$$" > "$lock/pid" || exit 1

actual_hash=$(sha256sum /system_ext/lib64/libpvrtrackingservice.so) || exit 1
if [ "${actual_hash%% *}" != "$expected_hash" ]; then
    printf 'Unsupported libpvrtrackingservice.so: %s\n' "$actual_hash" >&2
    exit 1
fi
tracking_pid=$(pidof pvrtrackingservice)
case "$tracking_pid" in
    ''|*[!0-9]*) printf 'Could not determine pvrtrackingservice PID.\n' >&2; exit 1 ;;
esac
if [ "$(getprop persist.trackinservice.write_to_sm)" != 1 ]; then
    printf 'Shared-memory output is disabled (persist.trackinservice.write_to_sm).\n' >&2
    exit 1
fi
offset=$(dumpsys -t 3 pvrtracking | awk '
    $1 == "time" && $2 == "boottime" && $4 == "monotime" && $6 == "qtimer" && !found {
        boot = $3
        qtimer = $7
        sub(/,$/, "", boot)
        sub(/,$/, "", qtimer)
        if (boot ~ /^[0-9]+$/ && qtimer ~ /^[0-9]+$/) {
            printf "%.0f\n", qtimer - boot
            found = 1
        }
    }')
if ! printf '%s\n' "$offset" | grep -Eq '^-?[0-9]+$'; then
    printf 'Could not read BOOTTIME and QTimer from dumpsys pvrtracking.\n' >&2
    exit 1
fi

saved_mask=$(getprop persist.pxr.log.trackingservice)
saved_mask=${saved_mask:-0}
if ! printf '%s\n' "$saved_mask" | grep -Eq '^-?[0-9]+$'; then
    printf 'Unexpected configured log mask: %s\n' "$saved_mask" >&2
    exit 1
fi
restore=1
if ! set_log_mask "$((saved_mask | 4))"; then
    printf 'Could not enable IMU logging.\n' >&2
    exit 1
fi

CLASSPATH="$directory/pico-live.jar" /system/bin/app_process /system/bin PicoLive \
    "$host" "$camera_port" "$imu_port" "$directory/rectification.bin" "$tracking_pid" "$offset" "$mode" &
child=$!
wait "$child"
result=$?
child=
exit "$result"
