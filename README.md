# TvSentinel — Remote TV Monitor, Popups & Control Over Private Tailscale (in simple it is an software which can give you power to monitor or control your smart tv from worlds another corner)

Ever wondered what your child is actually watching on the living-room TV while you're in another room or away from home? Or tried calling someone down for dinner when they're glued to a loud movie and can't hear you?

**TvSentinel** turns any Android TV / Google TV into a privately connected smart display you can monitor, message, and control securely from your phone — from anywhere in the world, with zero port forwarding and no separate Tailscale app required on the TV.

![TvSentinel TV Pairing Screen](docs/screenshots/tv-pairing.png)

> Pair with the companion mobile app: **[TvSentinel Phone](https://github.com/gauravrajpurohit110-star/tvsentinel-phone)**

---

## Real-World Use Cases

- **Monitor What Your Child Is Watching** — Instantly see the active app (YouTube, Netflix, Prime Video, Hotstar, etc.), media title, playback state, screen on/standby status, and volume right from your phone. For non-DRM screens (Home screen, YouTube UI, settings, sideloaded apps), view a live ~1 fps screen preview.
- **Push On-Screen TV Notification Popups** — Type a message on your phone (*"Dinner is ready!"*, *"Time for homework"*, *"Turn off the TV in 5 mins"*) and pop it right over whatever is playing. Choose:
  - **Sticky Popup with OK Button** — stays visible until someone presses **OK** on the TV remote, sending a live **`✓ OK` read-receipt** straight back to your phone.
  - **Auto-Hide Banner** — gently floats in the corner without interrupting remote navigation.
  - Optional **Chime Sound** and **Read Aloud (Text-to-Speech)**.
- **Full Remote Control From Anywhere** — Adjust volume, mute, pause/play media, launch any installed TV app, or send Back/Home/D-pad/Sleep actions even when you're away from home.
- **Built-In Private Connectivity** — Tailscale runs directly inside the TV app as a lightweight userspace node (no `VpnService` slot used, no conflict with streaming VPNs, no public exposure).

---

## First-Time Setup (QR Pairing)

1. Download **`TvSentinel-TV-armeabi-v7a.apk`** from the [latest release](https://github.com/gauravrajpurohit110-star/tvsentinel-tv/releases/latest) (or trigger the GitHub Actions workflow for `arm64-v8a` if your TV is 64-bit).
2. Install on your TV via *Send Files to TV* or ADB:
   ```bash
   adb connect <TV_IP>:5555
   adb install -r TvSentinel-TV-armeabi-v7a.apk
   ```
3. Open **TvSentinel** on your TV — a full-screen QR code appears automatically:
   - **Step 1:** Scan with **TvSentinel Phone** (or your phone camera) to approve the TV in Tailscale. *(Tip: paste a reusable Tailscale Auth Key on the TV to skip Step 1.)*
   - **Step 2:** The TV automatically switches to the **Permanent Pair QR** — scan it inside **TvSentinel Phone** to stay permanently paired across restarts.
4. *(Recommended)* In your Tailscale Admin Console, open the TV node menu (`…`) and select **Disable key expiry** so the connection never expires after 180 days.

### Granting TV Permissions (Optional ADB Shortcut)
Some Android TVs hide overlay/usage toggles in Settings. You can grant them in seconds over ADB:
```bash
adb shell appops set com.tvsentinel SYSTEM_ALERT_WINDOW allow
adb shell appops set com.tvsentinel GET_USAGE_STATS allow
adb shell cmd notification allow_listener com.tvsentinel/com.tvsentinel.monitor.MediaMonitorService
adb shell dumpsys deviceidle whitelist +com.tvsentinel
```

### Privacy & Android TV Note
- All traffic between your phone and TV travels strictly inside your private encrypted Tailscale network — nothing is exposed to the public internet or untrusted Wi-Fi devices.
- Streaming apps with hardware DRM (Netflix, Prime Video, Disney+/Hotstar) enforce black frames for live screen preview at the OS level. Even during DRM playback, app name, media status, volume, uptime, and on-screen popups work normally.

---

## Tech Stack
- **Android TV App:** Kotlin, Material 3 (10-foot D-pad focus UI), Foreground Services, `UsageStatsManager`, `NotificationListenerService` / `MediaSessionManager`, `AccessibilityService`, `MediaProjection`, ZXing QR generation
- **Embedded Networking:** Go + `tailscale.com/tsnet` compiled via `gomobile` with a Java `NetworkInterface` bridge for Android 11+ compatibility
- **API & Realtime Sync:** Loopback-only HTTP/1.1 + RFC 6455 WebSocket server
- **Cloud Build:** GitHub Actions (single-ABI `armeabi-v7a` / `arm64-v8a` builds published directly to GitHub Releases)

---

**Developed by [Gaurav Rajpurohit](https://github.com/gauravrajpurohit110-star)** • [LinkedIn](https://www.linkedin.com/in/gaurav-rajpurohit-2795a53b7)
