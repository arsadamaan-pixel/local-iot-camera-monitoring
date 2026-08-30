# Local IoT Camera Monitoring System

A multi-device, buttonless IoT camera/audio monitoring system - an Android app that turns any
phone into a remote-controlled camera, and a Flask dashboard that watches all of them live, with
secure remote access via Cloudflare Tunnel. Built as the proof-of-concept for an MSc thesis on
local IoT camera monitoring systems.

> **Educational research project.** Built and tested only on the author's own devices, over a
> private home WiFi network. Not intended for production or unauthorized surveillance use. See
> [Security & Scope](#security--scope) below.

<!-- Add a screenshot of the live dashboard here, e.g.: ![Dashboard](docs/screenshot.png) -->

## What it does

- Install the Android app on any phone → it silently starts a foreground service and shows up as
  a live card on a laptop dashboard. No IP address to type, no buttons to press on the phone.
- From the dashboard, start/stop each phone's live video + audio stream independently — control
  is entirely on the laptop side, one click per device.
- Works over the home WiFi network automatically (UDP auto-discovery finds the server), and keeps
  working over mobile data via a Cloudflare Tunnel, with a Cloudflare Access login gate so only
  the researcher can reach it remotely.

## Architecture

```
Android Phone (1..N)                              Laptop
─────────────────────                             ──────────────────────────
CameraX (~5 fps JPEG)   ──POST /frame──────────▶   Flask app.py
AudioRecord (16-bit PCM) ──POST /audio─────────▶     per-device: latest frame,
Foreground service,                                  audio queue, last-seen
"Camera Active" notice   ◀──GET /command──────────   (Start/Stop set from dashboard)
UDP discovery listener   ◀──broadcast:5052────────         │
                                                             ▼
                                                   Browser dashboard
                                                   (MJPEG <img> + Web Audio playback,
                                                    one card per device)
```

Remote access, when enabled: `cloudflared` tunnels the laptop's port outbound to Cloudflare, which
puts an Access login page in front of it — no router port-forwarding, no public IP needed.

Full design writeup, every design decision explained, and the complete source is in
[SYSTEM_DESIGN.md](SYSTEM_DESIGN.md).

## Key engineering decisions

- **MJPEG over HTTP for video, raw PCM + Web Audio API for audio** — both render/play natively
  with no extra player library or codec wiring, keeping the whole stack simple to reason about.
- **Foreground service with a persistent, non-dismissable notification** — Android compliance and
  a hard guarantee of visible consent while the camera/mic are active.
- **Per-device state (own lock, own bounded audio queue) instead of one global state** — lets
  multiple phones stream concurrently without contending with each other.
- **UDP broadcast auto-discovery, no mDNS/zeroconf dependency** — the phone finds the laptop on
  the local network with nothing typed in by hand, using nothing beyond the standard library.
- **Buttonless phone UI, all control from the dashboard** — the phone side is reduced to
  permissions + an always-on service; every decision (start, stop, which device) is made once, on
  the laptop, instead of being duplicated across N phones.
- **Cloudflare Tunnel instead of router port-forwarding** — outbound-only connection, no exposed
  port, and a Cloudflare Access login gate in front of it for remote access.

See [SYSTEM_DESIGN.md §3](SYSTEM_DESIGN.md) for the full table with rationale for each decision.

## Tech stack

**Android:** Kotlin, CameraX, `AudioRecord`, OkHttp, Kotlin Coroutines, `LifecycleService`
**Server:** Python, Flask, vanilla JS (Web Audio API) on the dashboard
**Remote access:** Cloudflare Tunnel + Cloudflare Access (Zero Trust)

## Quick start

```bash
# Server
cd server
python3 -m venv .venv && source .venv/bin/activate
pip install -r requirements.txt
./start.command          # or: python3 app.py

# Android app
cd android-app
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Full setup instructions, including the optional Cloudflare Tunnel + Access remote-access setup,
are in [SYSTEM_DESIGN.md §9](SYSTEM_DESIGN.md) and [§10](SYSTEM_DESIGN.md).

## Security & Scope

This is a lab proof-of-concept, not a hardened product:

- **No authentication on the local server itself** — acceptable on an isolated home WiFi, which
  is the default and primary use case.
- **Remote access is opt-in and off by default.** When enabled, it is gated by Cloudflare Access
  (email-restricted login) rather than left open — see [SYSTEM_DESIGN.md §9](SYSTEM_DESIGN.md).
- **No recording or storage** — this is a live-view-only system; nothing is written to disk.
- Every device in this project is owned by the author, and the Android app shows a persistent,
  non-dismissable notification any time the camera/microphone are active, by design.

### How remote access is secured

Nothing is ever port-forwarded on the home router, and the laptop never has an open port facing
the public internet. `cloudflared` on the laptop makes an **outbound-only** connection to
Cloudflare — the same direction a normal browser tab uses — so there is no inbound port for
anything to scan or attack. Cloudflare Access then sits in front of that tunnel as a login gate.

```mermaid
flowchart LR
    subgraph internet["Public internet"]
        visitor["Browser<br/>(anyone with the link)"]
    end

    subgraph cloudflare["Cloudflare edge"]
        access["Access login gate<br/>email allow-list"]
        tunnel["Tunnel endpoint"]
    end

    subgraph laptop["Researcher's laptop (local only, never exposed)"]
        flask["Flask server<br/>localhost:5051<br/>no auth of its own"]
    end

    visitor -->|"HTTPS request to<br/>iot-camera.yourdomain.example"| access
    access -->|"blocked — wrong email"| deny(["🚫 Cloudflare login page<br/>never reaches the laptop"])
    access -->|"allowed — matches researcher's email"| tunnel
    tunnel -->|"outbound-only connection<br/>opened by cloudflared, no inbound port"| flask

    phone["Android app<br/>(mobile data)"] -->|"Service Token headers<br/>(machine credential, no browser login)"| tunnel

    lan["Same-WiFi browser / phone"] -.->|"direct LAN request<br/>bypasses Cloudflare entirely"| flask
```

- A random visitor hitting the link gets stopped **at Cloudflare's edge** — the request never
  reaches the laptop at all, so there's nothing to probe or fingerprint even if someone finds the
  URL.
- The Android app can't complete an interactive browser login, so it authenticates with a
  Cloudflare **Service Token** instead (a machine credential, scoped to just this app) — see
  [SYSTEM_DESIGN.md §9](SYSTEM_DESIGN.md).
- On the same home WiFi, none of this is even in the path — the phone talks straight to the
  laptop over the LAN, which is why the system still works with the tunnel stopped.
- The real hostname isn't published here on purpose — `iot-camera.yourdomain.example` above is a
  placeholder; see [SYSTEM_DESIGN.md §9](SYSTEM_DESIGN.md) for how to set up the equivalent on
  your own domain.

## License

MIT — see [LICENSE](LICENSE).

## Author

Built by Arsad as the technical proof-of-concept for an MSc thesis on local IoT camera monitoring
systems. Full write-up: [SYSTEM_DESIGN.md](SYSTEM_DESIGN.md) · Demo walkthrough:
[DEMO_SCRIPT.md](DEMO_SCRIPT.md)
