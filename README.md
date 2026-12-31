# Herdr Mobile

Native Android client and lightweight Go bridge for [Herdr](https://herdr.dev) coding-agent workspaces.

## Features

- **Multi-machine native:** Link as many Macs or Linux boxes as you want and swap between them in one tap. Optionally assign a fallback machine (e.g. a devbox caching your laptop when it sleeps).
- **Zero-config QR pairing:** Run `herdr-bridge pair` on any machine, scan the terminal QR code on Android, done.
- **Zero-Tailscale P2P QUIC (`iroh`) + LAN + Tailscale:** `herdr-bridge` embeds a pure-Go Iroh P2P QUIC endpoint (`iroh://<endpoint-id>`) with automatic NAT hole-punching and E2E-encrypted relay fallback for 5G cellular CGNAT, plus direct LAN HTTP/3 + pinned ECDSA P-256 TLS, optional Tailscale Serve, and optional `--tunnel`. No VPN, no accounts, and no servers to host.
- **Full Herdr controls on mobile:** Spaces layouts (`Bottom`, `Left`, `Progressive`), create/rename/close spaces (local or remote `hc` machines), live transcripts with GFM tables and flow diagrams, `+ New peer` (`Neon` / `Astra` / `Claude`), `/goal` badges, subagent & headless worker live tail peek, image/file uploads (`hc put`), and in-app signed updates from GitHub Releases.

## Quick Start

### 1. Start the bridge on your Mac or Linux box

Download `herdr-bridge` from [GitHub Releases](https://github.com/lansmurf/herdr-mobile/releases/latest) (or build from `bridge/` with `go build`), then run:

```sh
# Install as a background service (macOS LaunchAgent or Linux systemd user unit) and print QR code:
herdr-bridge install

# Or run in the foreground:
herdr-bridge serve

# Need remote access without Tailscale? Add --tunnel (uses cloudflared QUIC quick tunnel):
herdr-bridge serve --tunnel

# Print the pairing QR code & link any time:
herdr-bridge pair
```

### 2. Install the Android app and link your machine

1. Download `herdr-android.apk` from [GitHub Releases](https://github.com/lansmurf/herdr-mobile/releases/latest) (Android 14+).
2. Open **Herdr** and tap **Scan QR code** (or paste the `herdr://pair?...` link printed by `herdr-bridge pair`).
3. To add a second machine (e.g. a remote Linux devbox), tap the machine pill in the top bar -> **Link another machine**.

## Security Model

- On first run, `herdr-bridge` generates a 256-bit Bearer token (`~/.config/herdr-mobile/token`, mode `0600`) and a 5-year self-signed Ed25519 certificate (`cert.pem` / `key.pem`).
- Every `/api/*` endpoint (including SSE `/api/events`) requires `Authorization: Bearer <token>`.
- Direct LAN/IP connections pin the server certificate's SHA-256 fingerprint carried in the QR code; CA-signed URLs (`*.ts.net`, `*.trycloudflare.com`, custom HTTPS domains) use Android's standard system trust store.
- In-app updates verify SHA-256, version code, package ID, and APK signing certificate before handing off to Android's installer.
