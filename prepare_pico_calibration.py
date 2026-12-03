#!/usr/bin/env python3
"""Read PICO 4 Ultra stereo factory calibration and prepare the XR Gate files."""

import argparse
import base64
import binascii
import json
import math
from pathlib import Path
import shlex
import shutil
import subprocess
from zipfile import BadZipFile, ZipFile

import numpy as np
from scipy.spatial.transform import Rotation
import yaml

from make_rectification import CX, CY, FOCAL, HEIGHT, HERE, WIDTH, rectification, write_maps
from fit_kb4 import fit_camera


TAGS = (2, 3)
FACTORY_PATH = "/mnt/vendor/factory/pvr/mav0"
VECTOR_FIELDS = {"intrinsics": 4, "distortion_coefficients": 8, "fitting_center": 2}


def root_shell(adb, command):
    response = subprocess.run(
        [*adb, "shell", "-T", "/system/bin/su -c " + shlex.quote(command)],
        check=False, capture_output=True, timeout=30,
    )
    if response.returncode:
        reason = (response.stderr or response.stdout).decode("utf-8", errors="replace").strip()
        raise RuntimeError(f"{command}: {reason or 'ADB exited with code ' + str(response.returncode)}")
    return response.stdout


def yaml_name(tag):
    return f"cam{tag}-sensor.yaml"


def read_factory(args):
    if args.factory_zip:
        with ZipFile(args.factory_zip) as backup:
            return {tag: backup.read(yaml_name(tag)) for tag in TAGS}

    adb = [args.adb]
    if args.serial:
        adb.extend(("-s", args.serial))
    if root_shell(adb, "id -u").strip() != b"0":
        raise RuntimeError("ADB shell did not get root from /system/bin/su")
    calibration = {}
    for tag in TAGS:
        path = f"{FACTORY_PATH}/cam{tag}/sensor.yaml"
        data = root_shell(adb, f"base64 {path}")
        try:
            calibration[tag] = base64.b64decode(b"".join(data.split()), validate=True)
        except binascii.Error as error:
            raise ValueError(f"{path}: invalid Base64 from headset") from error
    return calibration


def numeric_vector(value, length):
    vector = np.asarray(value, dtype=float)
    if vector.shape != (length,) or not np.isfinite(vector).all():
        raise ValueError(f"expected {length} finite numbers")
    return vector.tolist()


def parse_camera(raw, tag):
    try:
        text = raw.decode("utf-8-sig")
        if text.startswith("%YAML:1.0"):
            text = text.partition("\n")[2]
        camera = yaml.safe_load(text)
        if not isinstance(camera, dict) or (
            camera.get("sensor_type") != "camera"
            or camera.get("camera_model") != "pinhole"
            or camera.get("distortion_model") != "equiDis62"
            or camera.get("resolution") != [WIDTH, HEIGHT]
        ):
            raise ValueError("expected the PICO pinhole/equiDis62 calibration at 640x480")
        result = {field: numeric_vector(camera[field], length) for field, length in VECTOR_FIELDS.items()}
        radius = float(camera["fitting_radius"])
        if not math.isfinite(radius) or radius <= 0 or min(result["intrinsics"][:2]) <= 0:
            raise ValueError("invalid fitting radius or focal length")
        matrix = camera["T_BS"]
        if matrix["rows"] != 4 or matrix["cols"] != 4:
            raise ValueError("expected a 4x4 T_BS")
        transform = numeric_vector(matrix["data"], 16)
        rotation = np.array(transform).reshape(4, 4)[:3, :3]
        if (not np.allclose(transform[-4:], [0, 0, 0, 1], atol=1e-6)
            or not np.allclose(rotation.T @ rotation, np.eye(3), atol=1e-5)
            or not math.isclose(np.linalg.det(rotation), 1.0, abs_tol=1e-5)):
            raise ValueError("T_BS is not a rigid transform")
        result.update(
            resolution=[WIDTH, HEIGHT], fitting_radius=radius,
            T_BS={"cols": 4, "rows": 4, "data": transform},
        )
        return result
    except (ValueError, KeyError, TypeError, yaml.YAMLError) as error:
        raise ValueError(f"{yaml_name(tag)}: {error}") from error


def write_json(path, document):
    path.write_text(json.dumps(document, indent=2, allow_nan=False) + "\n", encoding="utf-8")


def prepare(args):
    if args.output.exists():
        raise FileExistsError(f"Choose a new output directory: {args.output}")
    raw = read_factory(args)
    factory = {str(tag): parse_camera(raw[tag], tag) for tag in TAGS}
    cameras = [factory[str(tag)] for tag in TAGS]

    # Start with the tested noise, bias, IMU rate and time offset.
    basalt = json.loads((HERE / "pico-basalt-calib.json").read_text(encoding="utf-8"))
    calib = basalt["value0"]
    maps = None
    stream_tags = TAGS
    if args.mode == "kb4":
        # Match the upright sender: tag2 CW90, tag3 CCW90.
        stream_tags = (3, 2)
        extrinsics, intrinsics, errors = zip(*(fit_camera(factory[str(tag)], ccw=(tag == 3))
                                              for tag in stream_tags))
        calib.update(T_imu_cam=extrinsics, intrinsics=intrinsics,
                     resolution=[[HEIGHT, WIDTH] for _ in TAGS])
        filename = "pico-basalt-kb4-left-first-calib.json"
        for tag, error in zip(stream_tags, errors):
            print(f"tag{tag} KB4 fit RMS: {error:.3f} px")
    else:
        centers, orientation, maps = rectification(cameras)
        quaternion = Rotation.from_matrix(orientation).as_quat().tolist()
        calib["T_imu_cam"] = [
            dict(zip(("px", "py", "pz", "qx", "qy", "qz", "qw"), [*center.tolist(), *quaternion]))
            for center in centers
        ]
        calib["intrinsics"] = [
            {"camera_type": "pinhole", "intrinsics": {"fx": FOCAL, "fy": FOCAL, "cx": CX, "cy": CY}}
            for _ in TAGS
        ]
        calib["resolution"] = [[WIDTH, HEIGHT] for _ in TAGS]
        filename = "pico-basalt-calib.json"
    centers = np.array([[pose[k] for k in ("px", "py", "pz")] for pose in calib["T_imu_cam"]])
    baseline = float(np.linalg.norm(centers[1] - centers[0]))
    if args.imu_rate is not None:
        calib["imu_update_rate"] = args.imu_rate

    args.output.mkdir()
    try:
        for tag in TAGS:
            (args.output / yaml_name(tag)).write_bytes(raw[tag])
        write_json(args.output / "pico-camera-factory.json", factory)
        if maps is not None:
            write_maps(args.output / "rectification.bin", maps)
        write_json(args.output / filename, basalt)
    except OSError:
        shutil.rmtree(args.output)
        raise
    print(f"Calibration: {args.output}")
    print(f"Stereo baseline: {baseline * 1000:.3f} mm (tag{stream_tags[0]}, tag{stream_tags[1]})")
    print(f"IMU rate: {calib['imu_update_rate']:.3f} Hz, camera time offset: {calib['cam_time_offset_ns']} ns")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, default=Path("pico-calibration"),
                        help="new directory for the raw and generated calibration files")
    parser.add_argument("--factory-zip", type=Path, help="read a factory backup ZIP instead of ADB")
    parser.add_argument("--mode", choices=("rectified", "kb4"), default="rectified",
                        help="generate rectified pinhole maps or KB4 calibration for upright Capture Service output")
    parser.add_argument("--adb", default="adb", help="path to ADB executable")
    parser.add_argument("--serial", help="ADB device serial")
    parser.add_argument("--imu-rate", type=float, help="override the tested IMU rate, in Hz")
    args = parser.parse_args()
    if args.imu_rate is not None and (not math.isfinite(args.imu_rate) or args.imu_rate <= 0):
        parser.error("--imu-rate must be positive and finite")
    try:
        prepare(args)
    except (OSError, RuntimeError, ValueError, KeyError, BadZipFile, subprocess.SubprocessError) as error:
        parser.exit(1, f"Calibration failed: {error}\n")


if __name__ == "__main__":
    main()
