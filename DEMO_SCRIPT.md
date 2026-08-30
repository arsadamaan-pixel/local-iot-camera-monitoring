# Viva / Demo Script — Local IoT Camera Monitoring

*MSc Thesis Proof-of-Concept — educational research in a controlled lab environment, on
self-owned devices only.*

This is a practical run-sheet for presenting the system live. Each step lists what to do, what
to say, and what the audience should see. Total time: ~10-15 minutes for all four demos.

**Before the viva:** if you plan to run the Remote Demo (§4), the Cloudflare Tunnel + Access
setup in `SYSTEM_DESIGN.md` §9 must already be done in advance — do not attempt that setup live.

---

## 1. Setup

**Laptop:**
```bash
cd "server"
source .venv/bin/activate
python3 app.py
```
Expected output:
```
* Running on http://0.0.0.0:5051
```
Leave this terminal open and visible — the request log scrolling by is good evidence the system
is live, not a recording.

**Phone(s):**
- APK already installed (`adb install -r app/build/outputs/apk/debug/app-debug.apk`), or install
  it live if that's part of the demo:
  ```bash
  adb install -r android-app/app/build/outputs/apk/debug/app-debug.apk
  ```
- Open the app. Grant Camera, Microphone, and Notification permissions if asked (first launch
  only).
- **Say:** "The app has no Start/Stop button, no settings, no server IP to type in. Installing
  and opening it is the entire setup on the phone."
- Point out the persistent **"Camera Active"** notification — full user-consent visibility while
  the app runs, whether it's idle or actively streaming.

**Laptop browser:**
- Open `http://localhost:5051`.
- **Say:** "This dashboard is the only place anything gets controlled from."

---

## 2. Local Demo (same WiFi)

1. On the dashboard, within ~15 seconds the phone's device card should appear automatically
   (auto-discovery — see `SYSTEM_DESIGN.md` §8) showing **"○ Idle"** and **Online**.
2. **Say:** "The phone found this laptop on the network by itself — no IP was typed anywhere."
3. Click **▶ Start** on the device card.
4. Within ~3 seconds the notification on the phone changes to "Live video and audio monitoring
   is running", and the card's status flips to **"● Streaming"**.
5. Live video should appear in the card within a couple of seconds.
6. Click **🔊 Start Audio** on the same card — live microphone audio should be audible within a
   second or two.
7. **Say:** "Video is MJPEG over HTTP, audio is raw PCM decoded and scheduled in the browser via
   the Web Audio API — no plugins, no native player."
8. Click **⏹ Stop** — video/audio should stop shortly after (next command-poll cycle, ≤3s), and
   the phone's notification reverts to "Waiting for a Start command."

---

## 3. Multi-Device Demo

Requires 2-3 physical phones with the app installed, on the same WiFi.

1. Open the app on each additional phone (same install-and-open process as §1).
2. Watch the dashboard: **"Connected Devices: N"** increases as each phone registers itself,
   and a new card appears for each — no manual pairing step.
3. **Say:** "Every phone gets a stable ID generated once and stored locally, so it always shows
   up as the same card, not a new one each time it reconnects."
4. Click **▶ Start** on two or three cards independently.
5. **Say:** "Each device streams to its own card — starting one doesn't affect the others."
   Show that stopping one device's stream (⏹ Stop) leaves the others running.
6. Optionally: turn a phone's screen off or put it in a bag — its card should grey out
   ("offline") within ~10 seconds of its last check-in, without anyone touching the dashboard.

---

## 4. Remote Demo (mobile data)

Prerequisite: `NetworkClient.REMOTE_SERVER_URL` was already set to the Cloudflare Tunnel hostname
and the APK on this phone was rebuilt with it (`SYSTEM_DESIGN.md` §9). `cloudflared tunnel run`
is already active (either standalone, or via `server/start.command`'s `CLOUDFLARE_TUNNEL_NAME`).

1. On the laptop browser, open the tunnel's public HTTPS URL (not `localhost`) and log in through
   the Cloudflare Access page when prompted.
2. **Say:** "This login page is Cloudflare Access, sitting in front of the tunnel — only my own
   email can get past it. That's what makes it safe to expose this outside the home WiFi."
3. On the phone, turn **WiFi off** and **Mobile Data on**.
4. Wait roughly 15-30 seconds — no interaction on the phone.
5. **Say:** "The phone has no UI to enter a new address. It tries the home WiFi URL first, that
   fails now, and it automatically falls back to the Cloudflare Tunnel URL baked into the build
   at compile time."
6. On the dashboard, the phone's card should still be present and eventually show **Online**
   again (once a `/command` poll over mobile data succeeds).
7. Click **▶ Start** — live video/audio should appear exactly as in the Local Demo, now traveling
   over the public internet through the tunnel, with no port forwarded on the router at all.
8. **Say:** "There's no open port on my router for this — `cloudflared` makes an outbound-only
   connection to Cloudflare, and Access is what gates who can reach it."

---

## 5. Teardown

1. On the dashboard, click **⏹ Stop** on every device card still streaming.
2. On the laptop, stop the server and tunnel: `Ctrl+C` in the `start.command` window (stops both).
3. **If the Remote Demo (§4) was run:** the Cloudflare Tunnel goes down with it, and Access's
   login gate goes with it too — nothing is left exposed once the process stops. Unlike router
   port-forwarding, there is no separate rule to remember to remove afterward.
4. Phones can stay installed; the app is idle and harmless with the server stopped (it just
   keeps polling and getting no response).
