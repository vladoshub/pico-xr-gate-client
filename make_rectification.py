"""Generate the PICO rectification planes from the factory calibration."""

import json
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent
WIDTH, HEIGHT = 640, 480
FOCAL = 285.0
CX, CY = (WIDTH - 1) / 2, (HEIGHT - 1) / 2


def normalize(vector):
    return vector / np.linalg.norm(vector)


def project_vendor(cam, rays):
    # libSlam's equiDis62 first projects radially in theta, then adds decentering.
    fx, fy, cx, cy = cam["intrinsics"]
    k1, k2, k3, k4, k5, k6, p1, p2 = cam["distortion_coefficients"]
    radial_xy = np.linalg.norm(rays[..., :2], axis=-1)
    theta = np.arctan2(radial_xy, rays[..., 2])
    t2 = theta * theta
    radial = theta * (1 + t2 * (k1 + t2 * (k2 + t2 * (k3 + t2 * (k4 + t2 * (k5 + t2 * k6))))))
    x, y = np.moveaxis(rays[..., :2] * (radial / np.maximum(radial_xy, 1e-14))[..., None], -1, 0)
    xd = x + 2 * p1 * x * y + p2 * (3 * x * x + y * y)
    yd = y + 2 * p2 * x * y + p1 * (x * x + 3 * y * y)
    return xd * fx + cx, yd * fy + cy


def rectification(cameras):
    pose = [np.array(cam["T_BS"]["data"]).reshape(4, 4) for cam in cameras]
    centers = [p[:3, 3] for p in pose]
    x = normalize(centers[1] - centers[0])
    z_hint = pose[0][:3, 2] + pose[1][:3, 2]
    y = normalize(np.cross(z_hint, x))
    z = np.cross(x, y)
    body_from_virtual = np.column_stack((x, y, z))
    yy, xx = np.mgrid[:HEIGHT, :WIDTH]
    rays = np.stack(((xx - CX) / FOCAL, (yy - CY) / FOCAL, np.ones_like(xx)), axis=-1)
    maps = []
    for cam, p in zip(cameras, pose):
        source_rays = rays @ (p[:3, :3].T @ body_from_virtual).T
        u, v = project_vendor(cam, source_rays)
        xc, yc = cam["fitting_center"]
        valid = (source_rays[..., 2] > 0) & ((u - xc) ** 2 + (v - yc) ** 2 <= cam["fitting_radius"] ** 2)
        valid &= (u >= 0) & (v >= 0) & (u < WIDTH - 1) & (v < HEIGHT - 1)
        if not valid.all():
            raise ValueError(f"Virtual camera contains {valid.size - valid.sum()} invalid pixels")
        maps.append(np.stack((v, u)).astype(np.float32))
    return centers, body_from_virtual, maps



def write_maps(destination, maps):
    with destination.open("wb") as file:
        file.write(b"XRM1")
        for coordinates in maps:
            file.write(np.moveaxis(coordinates, 0, -1).astype("<f4").tobytes())


if __name__ == "__main__":
    factory = json.loads((HERE / "pico-camera-factory.json").read_text(encoding="utf-8"))
    _, _, maps = rectification([factory["2"], factory["3"]])
    write_maps(HERE / "rectification.bin", maps)
