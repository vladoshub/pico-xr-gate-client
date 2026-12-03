"""Minimal XR Gate XRCI receiver and preview (Python standard library only)."""

import argparse
from collections import deque
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import math
from pathlib import Path
import socket
import socketserver
import struct
from threading import Lock, Thread
import time
import uuid

HEADER = struct.Struct("<4sHHI")
STAMP = struct.Struct("<QQ")
IMU = struct.Struct("<QQ6f")
U64 = struct.Struct("<Q")
PONG_BODY = struct.Struct("<QQQ")
HELLO, FRAMES, IMU_SAMPLE, PING, PONG, READY = range(1, 7)
WIDTH, HEIGHT = 640, 480
STEREO_BYTES = 2 * WIDTH * HEIGHT
FRAME_MODES = {(WIDTH, HEIGHT): "rectified", (HEIGHT, WIDTH): "kb4"}


def stereo_resolution(views):
    for width, height in FRAME_MODES:
        expected = [{"id": side, "width": width, "height": height, "format": "gray8"}
                    for side in ("left", "right")]
        if views == expected:
            return width, height
    raise ValueError("Expected 640x480 or 480x640 GRAY8 stereo")


def exact(peer, size):
    data = bytearray(size)
    view = memoryview(data)
    while view:
        count = peer.recv_into(view)
        if count == 0:
            raise EOFError
        view = view[count:]
    return data


def receive(peer, allowed):
    magic, version, kind, size = HEADER.unpack(exact(peer, HEADER.size))
    if magic != b"XRCI" or version != 1 or kind not in allowed:
        raise ValueError(f"Unexpected XRCI header: {magic!r}, {version}, {kind}")
    if not allowed[kind][0] <= size <= allowed[kind][1]:
        raise ValueError(f"Unexpected XRCI body size {size} for kind {kind}")
    return kind, exact(peer, size)


def send(peer, kind, data=b""):
    peer.sendall(HEADER.pack(b"XRCI", 1, kind, len(data)) + data)


def read_pong(body, expected):
    cookie, t1, t2 = PONG_BODY.unpack(body)
    t3 = time.monotonic_ns()
    if cookie != expected or not 0 < t1 <= t2 or t2 - t1 > t3 - expected:
        raise ValueError("Invalid clock response")
    return (t3 - expected - (t2 - t1)) / 1e6


class ReviewState:
    def __init__(self):
        self.lock = Lock()
        self.session = None
        self.primary = False
        self.imu = False
        self.frame = None
        self.sample = None
        self.frames_count = 0
        self.imu_count = 0
        self.frame_times = deque(maxlen=32)
        self.imu_times = deque(maxlen=1025)
        self.rtt_ms = None
        self.resolution = None

    @staticmethod
    def rate(times):
        span = times[-1] - times[0] if len(times) > 1 else 0
        return round((len(times) - 1) * 1e9 / span, 1) if span else None

    def snapshot(self):
        with self.lock:
            sample = self.sample
            return dict(
                session=self.session, stereo_connected=self.primary, imu_connected=self.imu,
                resolution=self.resolution, mode=FRAME_MODES.get(self.resolution),
                frames=self.frames_count, imu_samples=self.imu_count,
                stereo_hz=self.rate(self.frame_times), imu_hz=self.rate(self.imu_times),
                frame_sequence=self.frame[0] if self.frame else None,
                frame_qtimer_ns=str(self.frame[1]) if self.frame else None,
                imu_qtimer_ns=str(sample[1]) if sample else None,
                gyro=sample[2:5] if sample else None, accel=sample[5:8] if sample else None,
                imu_gap_ms=round(max((b - a for a, b in zip(self.imu_times, list(self.imu_times)[1:])),
                                     default=0) / 1e6, 2),
                rtt_ms=round(self.rtt_ms, 2) if self.rtt_ms is not None else None,
            )


class SensorHandler(socketserver.BaseRequestHandler):
    def handle(self):
        self.request.settimeout(5)
        self.request.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        role, state = self.server.role, self.server.state
        session = None
        connected = False
        try:
            _, body = receive(self.request, {HELLO: (1, 65536)})
            hello = json.loads(body)
            if not isinstance(hello, dict) or hello.get("role") != role:
                raise ValueError(f"Expected {role} HELLO")
            session = hello.get("session_id")
            if not isinstance(session, str) or str(uuid.UUID(session)) != session.lower():
                raise ValueError("Invalid session UUID")
            if role == "primary":
                resolution = stereo_resolution(hello.get("views"))
                if hello.get("has_imu") is not True:
                    raise ValueError("Expected has_imu=true")
                rtts = []
                for _ in range(3):
                    t0 = time.monotonic_ns()
                    send(self.request, PING, U64.pack(t0))
                    _, body = receive(self.request, {PONG: (24, 24)})
                    rtts.append(read_pong(body, t0))
                with state.lock:
                    state.session = session
                    state.primary = True
                    state.resolution = resolution
                    state.imu = False
                    state.frames_count = state.imu_count = 0
                    state.frame = state.sample = None
                    state.frame_times.clear()
                    state.imu_times.clear()
                    state.rtt_ms = min(rtts)
            else:
                with state.lock:
                    if not state.primary or session != state.session:
                        raise ValueError("IMU does not match the ready stereo session")
                    state.imu = True
            connected = True
            send(self.request, READY)
            print(f"{role} ready from {self.client_address[0]} (session {session})", flush=True)
            self.stream(role, state, session)
        except EOFError:
            pass
        except (ValueError, OSError, TypeError) as error:
            print(f"{role}: {error}", flush=True)
        finally:
            if connected:
                with state.lock:
                    if state.session == session:
                        if role == "primary":
                            state.primary = state.imu = False
                        else:
                            state.imu = False
                print(f"{role} disconnected", flush=True)

    def stream(self, role, state, session):
        last_seq, last_time = -1, 0
        ping, next_ping = None, time.monotonic_ns() + 1_000_000_000
        frame_size = STAMP.size + STEREO_BYTES
        allowed = {FRAMES: (frame_size, frame_size), PONG: (24, 24)} if role == "primary" else {
            IMU_SAMPLE: (IMU.size, IMU.size)
        }
        while True:
            if role == "primary" and ping is None and time.monotonic_ns() >= next_ping:
                ping = time.monotonic_ns()
                send(self.request, PING, U64.pack(ping))
            kind, body = receive(self.request, allowed)
            if kind == PONG:
                if ping is None:
                    raise ValueError("Unexpected clock response")
                rtt = read_pong(body, ping)
                with state.lock:
                    state.rtt_ms = rtt
                next_ping, ping = ping + 1_000_000_000, None
                continue
            sequence, stamp = STAMP.unpack_from(body)
            if sequence <= last_seq or stamp <= last_time:
                raise ValueError("Samples are out of order")
            last_seq, last_time = sequence, stamp
            if kind == FRAMES:
                with state.lock:
                    state.frame = (sequence, stamp, body)
                    state.frames_count += 1
                    state.frame_times.append(stamp)
            else:
                sample = IMU.unpack(body)
                if not all(map(math.isfinite, sample[2:])):
                    raise ValueError("Invalid IMU sample")
                with state.lock:
                    if session != state.session or not state.primary:
                        raise ValueError("Stereo session ended")
                    state.sample = sample
                    state.imu_count += 1
                    state.imu_times.append(stamp)


class SensorServer(socketserver.TCPServer):
    allow_reuse_address = True

    def __init__(self, address, role, state):
        self.role, self.state = role, state
        super().__init__(address, SensorHandler)


class PreviewHandler(BaseHTTPRequestHandler):
    def do_GET(self):
        state = self.server.state
        if self.path == "/":
            self.reply(200, "text/html; charset=utf-8", self.server.page)
        elif self.path == "/stats":
            self.reply(200, "application/json", json.dumps(state.snapshot()).encode("utf-8"))
        elif self.path == "/stereo":
            with state.lock:
                frame = state.frame
                resolution = state.resolution
            if frame is None:
                self.reply(204, "application/octet-stream", b"")
            else:
                self.reply(200, "application/octet-stream", memoryview(frame[2])[STAMP.size:],
                           sequence=frame[0], resolution=resolution)
        else:
            self.reply(404, "text/plain", b"")

    def reply(self, status, content_type, payload, sequence=None, resolution=None):
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(payload)))
        self.send_header("Cache-Control", "no-store")
        if sequence is not None:
            self.send_header("X-Sequence", str(sequence))
        if resolution is not None:
            self.send_header("X-Frame-Width", str(resolution[0]))
            self.send_header("X-Frame-Height", str(resolution[1]))
        self.end_headers()
        if payload:
            try:
                self.wfile.write(payload)
            except (BrokenPipeError, ConnectionResetError):
                pass

    def log_message(self, _format, *_args):
        pass


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--bind", default="127.0.0.1", help="Interface for the PICO TCP sender")
    parser.add_argument("--camera-port", type=int, default=45700)
    parser.add_argument("--imu-port", type=int, default=45702)
    parser.add_argument("--http-port", type=int, default=8080)
    args = parser.parse_args()
    state = ReviewState()
    try:
        with ExitStack() as stack:
            primary = stack.enter_context(SensorServer((args.bind, args.camera_port), "primary", state))
            imu = stack.enter_context(SensorServer((args.bind, args.imu_port), "imu", state))
            http = stack.enter_context(ThreadingHTTPServer(("127.0.0.1", args.http_port), PreviewHandler))
            http.state = state
            http.page = Path(__file__).with_name("preview.html").read_bytes()
            print(f"PICO stereo and IMU listening on {args.bind}:{args.camera_port}/{args.imu_port}")
            print(f"Preview: http://127.0.0.1:{args.http_port}/", flush=True)
            for server in (primary, imu):
                Thread(target=server.serve_forever, daemon=True).start()
            http.serve_forever()
    except KeyboardInterrupt:
        pass
    except OSError as error:
        parser.exit(1, f"Could not start preview: {error}\n")


if __name__ == "__main__":
    main()
