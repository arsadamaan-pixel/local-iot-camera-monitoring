"""
This is for educational research in a controlled lab environment on self-owned devices only.
All devices are owned by the author. By default this runs on a private home WiFi network;
if remote access is configured (see SYSTEM_DESIGN.md), the researcher has deliberately chosen
to expose this server beyond the local network and accepts that trade-off.
The persistent "Camera Active" notification on the Android app ensures full user
consent and visibility while it runs.
"""
import json
import os
import queue
import socket
import threading
import time
from pathlib import Path

from flask import Flask, Response, jsonify, render_template, request

HTTP_PORT = 5051
DISCOVERY_PORT = 5052
DISCOVERY_INTERVAL_SECONDS = 2

app = Flask(__name__)

# Nothing is currently saved to disk (video/audio are memory-only, see below), but the
# folder is created up front so it's ready if a future feature needs to write files here.
os.makedirs(Path(__file__).resolve().parent / "static", exist_ok=True)

# A device is considered offline once this many seconds pass with no upload from it.
DEVICE_ONLINE_TIMEOUT_SECONDS = 10
AUDIO_QUEUE_MAXSIZE = 50

# Multi-device state: device_id -> { latest_frame, frame_lock, audio_queue, last_seen }.
# Never written to disk — same in-memory-only design as the single-device version, just keyed
# per device now.
_devices_lock = threading.Lock()
_devices = {}


def _get_or_create_device(device_id):
    with _devices_lock:
        device = _devices.get(device_id)
        if device is None:
            device = {
                "latest_frame": None,
                "frame_lock": threading.Lock(),
                "audio_queue": queue.Queue(maxsize=AUDIO_QUEUE_MAXSIZE),
                "last_seen": time.time(),
                # Phone-side streaming is controlled entirely from the dashboard now (see
                # /command below) — a phone connects, sits idle, and only turns its camera/mic
                # on once the researcher clicks Start for that device card.
                "streaming_enabled": False,
                "connection_type": "unknown",
            }
            _devices[device_id] = device
        return device


def _get_device(device_id):
    with _devices_lock:
        return _devices.get(device_id)


def _device_summaries():
    now = time.time()
    with _devices_lock:
        items = list(_devices.items())

    summaries = []
    for device_id, device in items:
        age = now - device["last_seen"]
        summaries.append({
            "device_id": device_id,
            "last_seen_seconds_ago": round(age, 1),
            "online": age <= DEVICE_ONLINE_TIMEOUT_SECONDS,
            "streaming_enabled": device["streaming_enabled"],
            "connection_type": device["connection_type"],
        })
    summaries.sort(key=lambda d: d["device_id"])
    return summaries


def _local_ip():
    # A UDP "connect" never actually sends a packet — it just asks the OS which local network
    # interface it would use to reach that address, which is exactly the IP the phone needs.
    # Works even with no real internet access, since nothing is transmitted.
    probe = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        probe.connect(("8.8.8.8", 80))
        return probe.getsockname()[0]
    except OSError:
        return "127.0.0.1"
    finally:
        probe.close()


def _client_ip():
    # Behind a reverse proxy (Cloudflare Tunnel, ngrok) request.remote_addr would just be
    # localhost — the real client address arrives in a forwarded header instead.
    forwarded = request.headers.get("X-Forwarded-For")
    if forwarded:
        return forwarded.split(",")[0].strip()
    return request.remote_addr or ""


def _connection_type(client_ip):
    # Same /24 as this laptop's own local IP = same home WiFi. Anything else (a different
    # subnet, a carrier's mobile-data IP, a tunnel) is "Remote". A home-network heuristic, not
    # a precise one — good enough to label a device card, not a security boundary.
    if not client_ip:
        return "unknown"
    server_octets = _local_ip().split(".")[:3]
    client_octets = client_ip.split(".")[:3]
    return "lan" if client_octets == server_octets else "remote"


@app.route("/")
def dashboard():
    return render_template("dashboard.html")


@app.route("/devices")
def devices():
    summaries = _device_summaries()
    return jsonify({"devices": summaries, "count": len(summaries)})


@app.route("/frame", methods=["POST"])
def receive_frame():
    device_id = request.headers.get("X-Device-Id")
    if not device_id:
        return jsonify({"error": "missing X-Device-Id header"}), 400

    data = request.get_data()
    if not data:
        return jsonify({"error": "empty frame"}), 400

    device = _get_or_create_device(device_id)
    with device["frame_lock"]:
        device["latest_frame"] = data
    device["last_seen"] = time.time()
    device["connection_type"] = _connection_type(_client_ip())

    return jsonify({"status": "ok"}), 200


def _generate_mjpeg(device):
    boundary = b"frame"
    while True:
        with device["frame_lock"]:
            frame = device["latest_frame"]
        if frame is not None:
            yield (
                b"--" + boundary + b"\r\n"
                b"Content-Type: image/jpeg\r\n"
                b"Content-Length: " + str(len(frame)).encode() + b"\r\n\r\n" +
                frame + b"\r\n"
            )
        time.sleep(0.15)


@app.route("/stream")
def stream():
    device_id = request.args.get("device_id")
    if not device_id:
        return jsonify({"error": "device_id query parameter is required"}), 400

    device = _get_device(device_id)
    if device is None:
        return jsonify({"error": "unknown device_id"}), 404

    return Response(
        _generate_mjpeg(device),
        mimetype="multipart/x-mixed-replace; boundary=frame",
    )


@app.route("/audio", methods=["POST"])
def receive_audio():
    device_id = request.headers.get("X-Device-Id")
    if not device_id:
        return jsonify({"error": "missing X-Device-Id header"}), 400

    data = request.get_data()
    if not data:
        return jsonify({"error": "empty audio chunk"}), 400

    device = _get_or_create_device(device_id)
    try:
        device["audio_queue"].put_nowait(data)
    except queue.Full:
        pass  # No one is listening yet; drop the chunk instead of blocking the phone.
    device["last_seen"] = time.time()
    device["connection_type"] = _connection_type(_client_ip())

    return jsonify({"status": "ok"}), 200


def _generate_audio(device):
    while True:
        yield device["audio_queue"].get()


@app.route("/audio-stream")
def audio_stream():
    device_id = request.args.get("device_id")
    if not device_id:
        return jsonify({"error": "device_id query parameter is required"}), 400

    device = _get_device(device_id)
    if device is None:
        return jsonify({"error": "unknown device_id"}), 404

    # Raw 16-bit PCM, mono, 16kHz. The dashboard decodes and schedules playback itself
    # via the Web Audio API, so this is not a browser-native audio MIME type.
    return Response(
        _generate_audio(device),
        mimetype="application/octet-stream",
    )


@app.route("/command", methods=["GET", "POST"])
def command():
    if request.method == "GET":
        # The phone polls this every few seconds. Registers the device (idle, not streaming)
        # even before the researcher clicks Start — that's how a freshly-installed phone shows
        # up on the dashboard with nothing manually configured on it.
        device_id = request.headers.get("X-Device-Id")
        if not device_id:
            return jsonify({"error": "missing X-Device-Id header"}), 400

        device = _get_or_create_device(device_id)
        device["last_seen"] = time.time()
        device["connection_type"] = _connection_type(_client_ip())
        return jsonify({"should_stream": device["streaming_enabled"]})

    # POST: the dashboard's Start/Stop button for one device card.
    payload = request.get_json(silent=True) or {}
    device_id = payload.get("device_id")
    action = payload.get("action")
    if not device_id or action not in ("start", "stop"):
        return jsonify({"error": "device_id and action ('start' or 'stop') are required"}), 400

    device = _get_or_create_device(device_id)
    device["streaming_enabled"] = (action == "start")
    return jsonify({"status": "ok", "streaming_enabled": device["streaming_enabled"]})


def _broadcast_presence():
    # Lets the Android app auto-detect this server's IP on the local WiFi network, instead of
    # the user having to type it in by hand. This is LAN broadcast only — it does not, and
    # cannot, help a phone connect over a remote-access tunnel (Tailscale/ngrok); that still
    # needs the URL entered manually (see SYSTEM_DESIGN.md).
    payload = json.dumps({"service": "iot-camera-monitor", "http_port": HTTP_PORT}).encode()
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
    try:
        while True:
            try:
                sock.sendto(payload, ("255.255.255.255", DISCOVERY_PORT))
            except OSError:
                pass  # No network interface available right now; just retry next interval.
            time.sleep(DISCOVERY_INTERVAL_SECONDS)
    finally:
        sock.close()


if __name__ == "__main__":
    threading.Thread(target=_broadcast_presence, daemon=True).start()

    # By default this binds on the local home WiFi network only. See SYSTEM_DESIGN.md for how
    # to add remote access (Tailscale/ngrok) if the researcher deliberately wants that.
    # Port 5051 avoids the macOS AirPlay Receiver, which often holds port 5000.
    # threaded=True is required: /stream and /audio-stream each hold a connection open
    # indefinitely, and would otherwise block every other request (including the phones'
    # /frame and /audio uploads) on a single-threaded dev server.
    app.run(host="0.0.0.0", port=HTTP_PORT, debug=False, threaded=True)
