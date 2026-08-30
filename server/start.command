#!/bin/bash
# This is for educational research in a controlled lab environment on self-owned devices only.
# One-click launcher: starts the Flask server, optionally starts the Cloudflare Tunnel (if
# configured below), and opens the dashboard in the default browser. Double-click this file in
# Finder to run it — or `./start.command` from a terminal.

# Fill this in only after completing the one-time Cloudflare Tunnel setup
# (SYSTEM_DESIGN.md §9). Leave blank to skip the tunnel and run local-network-only.
CLOUDFLARE_TUNNEL_NAME=""

cd "$(dirname "$0")"
source .venv/bin/activate

echo "Starting Flask server..."
python3 app.py &
FLASK_PID=$!

TUNNEL_PID=""
if [ -n "$CLOUDFLARE_TUNNEL_NAME" ]; then
    if command -v cloudflared >/dev/null 2>&1; then
        echo "Starting Cloudflare Tunnel ($CLOUDFLARE_TUNNEL_NAME)..."
        cloudflared tunnel run "$CLOUDFLARE_TUNNEL_NAME" &
        TUNNEL_PID=$!
    else
        echo "cloudflared not installed — skipping the remote tunnel, running local-network-only."
        echo "Install it with: brew install cloudflared"
    fi
fi

cleanup() {
    echo ""
    echo "Stopping..."
    kill "$FLASK_PID" 2>/dev/null
    if [ -n "$TUNNEL_PID" ]; then
        kill "$TUNNEL_PID" 2>/dev/null
    fi
    exit 0
}
trap cleanup INT TERM

sleep 2
open "http://localhost:5051"

echo ""
echo "Dashboard: http://localhost:5051"
echo "Press Ctrl+C in this window (or close it) to stop everything."
wait
