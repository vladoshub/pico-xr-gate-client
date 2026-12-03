"""Fit the Basalt KB4 projection for a quarter-turned PICO camera view."""

import numpy as np
from scipy.optimize import least_squares
from scipy.spatial.transform import Rotation

from make_rectification import HEIGHT, WIDTH


def radial_scale(theta, coefficients):
    return np.polynomial.polynomial.polyval(theta ** 2, [1, *coefficients])


def radial_slope(theta, coefficients):
    return radial_scale(theta, [(2 * i + 1) * k for i, k in enumerate(coefficients, 1)])


def factory_rays(camera, coordinates):
    fx, fy, cx, cy = camera["intrinsics"]
    *k, p1, p2 = camera["distortion_coefficients"]
    xd, yd = ((coordinates - [cx, cy]) / [fx, fy]).T
    x, y = xd.copy(), yd.copy()
    for _ in range(8):
        u = x + 2 * p1 * x * y + p2 * (3 * x * x + y * y) - xd
        v = y + 2 * p2 * x * y + p1 * (x * x + 3 * y * y) - yd
        j00 = 1 + 2 * p1 * y + 6 * p2 * x
        j11 = 1 + 2 * p2 * x + 6 * p1 * y
        j01 = 2 * p1 * x + 2 * p2 * y
        det = j00 * j11 - j01 * j01
        x -= (j11 * u - j01 * v) / det
        y -= (j00 * v - j01 * u) / det
    x_check = x + 2 * p1 * x * y + p2 * (3 * x * x + y * y)
    y_check = y + 2 * p2 * x * y + p1 * (x * x + 3 * y * y)
    radius = np.hypot(x, y)
    theta = radius.copy()
    for _ in range(12):
        theta -= (theta * radial_scale(theta, k) - radius) / radial_slope(theta, k)
    if not (np.allclose(x_check, xd, atol=1e-10)
            and np.allclose(y_check, yd, atol=1e-10)
            and np.allclose(theta * radial_scale(theta, k), radius, atol=1e-10)
            and np.all((theta >= 0) & (theta < np.pi / 2))):
        raise ValueError("Could not invert the factory equiDis62 projection")
    return theta, np.column_stack((x, y)) / np.maximum(radius[:, None], 1e-15)


def fit_camera(camera, ccw):
    yy, xx = np.mgrid[0:HEIGHT:4, 0:WIDTH:4]
    points = np.column_stack((xx.ravel(), yy.ravel())).astype(float)
    distance = np.linalg.norm(points - camera["fitting_center"], axis=1)
    points = points[distance <= camera["fitting_radius"]]
    theta, direction = factory_rays(camera, points)

    def residual(parameters):
        radius = theta * radial_scale(theta, parameters[4:])
        return (direction * radius[:, None] * parameters[:2] + parameters[2:4] - points).ravel()

    initial = [*camera["intrinsics"], *camera["distortion_coefficients"][:4]]
    fit = least_squares(residual, initial, x_scale="jac", ftol=1e-11)
    fx, fy, cx, cy, *distortion = fit.x.tolist()
    if (not fit.success or min(fx, fy) <= 0
            or not np.all(radial_slope(np.linspace(0, theta.max(), 1000), distortion) > 0)):
        raise ValueError("Could not fit a monotonic KB4 projection")
    rotated_center = (cy, WIDTH - 1 - cx) if ccw else (HEIGHT - 1 - cy, cx)
    intrinsics = dict(zip(("fx", "fy", "cx", "cy", "k1", "k2", "k3", "k4"),
                          (fy, fx, *rotated_center, *distortion)))
    pose = np.asarray(camera["T_BS"]["data"]).reshape(4, 4)
    rotation = Rotation.from_matrix(pose[:3, :3]) * Rotation.from_euler("z", 90 if ccw else -90, degrees=True)
    extrinsics = dict(zip(("px", "py", "pz", "qx", "qy", "qz", "qw"),
                          (*pose[:3, 3].tolist(), *rotation.as_quat().tolist())))
    rms = np.sqrt(np.mean(np.sum(residual(fit.x).reshape(-1, 2)**2, axis=1)))
    return extrinsics, {"camera_type": "kb4", "intrinsics": intrinsics}, rms
