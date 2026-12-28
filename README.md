# TvSentinel (Android TV Only — Built-In Tailscale)

Pure Android TV / Google TV companion APK with **built-in userspace Tailscale (`tsnet`)** — compiles **only a single CPU ABI** matching your TV so the APK stays lean and fast.

The companion phone app lives separately in `TvSentinelPhone` (zero `tsnet` bloat on the phone; uses the normal Tailscale app).

## Check Your TV's Exact CPU ABI
Once your TV is powered on and ADB is enabled:
```powershell
adb connect 10.106.54.23:5555
adb shell getprop ro.product.cpu.abi
```
- Most budget/mid-range Android TVs (Mi/Redmi/OnePlus/TCL/Vu): `armeabi-v7a`
- Newer high-end Google TV / Nvidia Shield: `arm64-v8a`

## Cloud Build (No Local Go / NDK / Android Studio)
1. Push this folder to GitHub.
2. Go to **Actions** → **Build TvSentinel TV APK (Single ABI)** → **Run workflow**.
3. Pick `armeabi-v7a` or `arm64-v8a`.
4. Download `TvSentinel-TV-<abi>.apk` and install on your TV (`adb install` or *Send Files to TV*).

## Features
- **Built-in Tailscale (`tsnet`)**: no separate Tailscale TV app, no `VpnService` conflict.
- **QR Login or Auth Key** right on the TV setup screen.
- **Interactive Popups**: phone pushes a message → TV displays a rounded dark card with pre-focused **OK** button (or auto-hide banner + chime + TTS) → remote OK press sends live read-receipt back to phone.
- **Live Monitoring**: screen on/standby, RAM, storage, uptime, volume, currently open app (`UsageStatsManager`), active media title/state (`NotificationListenerService`).
- **Control & Relay**: volume/mute, app launcher, optional `AccessibilityService` remote actions, **and** automatic Tailscale relay for Android TV Remote v2 (`:6466`).
- **Optional Non-DRM Screen Preview**: throttled 1 fps JPEG/MJPEG stream via `MediaProjection`.
