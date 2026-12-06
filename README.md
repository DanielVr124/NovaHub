# NovaLink

NovaLink is a Meta Quest-compatible Android window app for streaming a Windows desktop from a PC running Sunshine. The first target is **Meta-managed Windowed Mode**: Horizon OS owns the floating panel (move/resize/placement); NovaLink owns PC discovery, streaming controls, and the desktop client.

## Current implementation

- NovaLink-only interface (the former NovaDrop, NovaClipboard, and NovaNotes prototype tiles have been removed).
- Wide-panel responsive UI designed for a Quest floating window.
- Sunshine host discovery using Android NSD/mDNS for `_nvstream._tcp.`.
- Native asynchronous Sunshine `/serverinfo` reachability checks with HTTP/HTTPS endpoint fallback and connection feedback in the UI.
- Manual host entry and locally saved PC cards.
- Persistent client preferences for resolution, frame rate, bitrate, codec, and audio.
- Windowed-mode guidance: use Meta's system window controls for panel placement and resizing.

## Important status

This is an early client foundation, **not yet a functioning video-streaming client**. The current change implements the Quest-facing interface, network discovery, and a native Sunshine host reachability check. A successful check confirms only that the Sunshine control endpoint responds; it does not pair the client or start a desktop stream. Sunshine pairing, GameStream/Moonlight-compatible session negotiation, video/audio decoding, and controller/mouse/keyboard forwarding still need to be integrated from a native streaming backend. The UI does not claim those functions are already working.

Meta controls the standard Android app window. The standard Android window API does not expose a supported app-controlled curvature property; NovaLink therefore does not display a fake curvature slider. Resizing and positioning are done with Horizon OS controls.

## Build

GitHub Actions builds a signed release APK. Download the `NovaLink-signed-apk` artifact from the workflow run.

Requirements: JDK 17, Android SDK Platform 35, Gradle 8.9.

## Package compatibility

The Android application ID remains `com.novahub.app` so existing signed installs can be upgraded without changing package identity. The visible product name is NovaLink. The existing signing secret name is retained to avoid requiring a signing-key migration.
