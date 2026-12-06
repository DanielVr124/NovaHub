# NovaLink

NovaLink is a Meta Quest-compatible Android window app for streaming a Windows desktop from a PC running Sunshine. The first target is **Meta-managed Windowed Mode**: Horizon OS owns the floating panel (move/resize/placement); NovaLink owns PC discovery, streaming controls, and the desktop client.

## Current implementation

- NovaLink-only interface (the former NovaDrop, NovaClipboard, and NovaNotes prototype tiles have been removed).
- Wide-panel responsive UI designed for a Quest floating window.
- Sunshine host discovery using Android NSD/mDNS for `_nvstream._tcp.`.
- Native asynchronous Sunshine `/serverinfo` reachability checks with HTTP/HTTPS endpoint fallback and connection feedback in the UI.
- NovaStream device capability inspection using Android `MediaCodec` for AV1, HEVC, H.264, and VP9, including hardware-decoder preference and reported 720p60/1080p60/4K60 support.
- Native Sunshine PIN pairing (four-stage AES/RSA challenge-response, persistent client identity, pinned host certificate, and mutual-TLS verification).
- Windowed input: Mouse Mode by default, left Menu long-press mode toggle, absolute mouse position/clicks, vertical/horizontal scroll, basic keyboard forwarding, and GameStream single-controller packet encoding.
- Stereo Opus audio playback through Android MediaCodec and AudioTrack (Quest hardware validation pending).
- Dedicated low-delay ENet service loop for timely reliable-input acknowledgements; pointer updates are coalesced before sending.
- In-stream mode indicator and End Session control.
- Unit tests for GameStream mouse, scroll, gamepad and axis packet encoders.
- Authenticated Sunshine app-list retrieval and Desktop launch requests with configurable resolution, FPS, and bitrate parameters.
- Manual host entry and locally saved PC cards.
- Persistent client preferences for resolution, frame rate, bitrate, codec, and audio.
- Windowed-mode guidance: use Meta's system window controls for panel placement and resizing.

## Streaming status

NovaStream includes Sunshine PIN pairing, authenticated Desktop launch, RTSP OPTIONS/DESCRIBE/SETUP/ANNOUNCE/PLAY negotiation, an ENet reliable-UDP control transport, AES-GCM control messages, video/audio hole-punch pings, H.264 RTP data-shard reassembly, Android MediaCodec video decoding, and basic stereo Opus audio decoding/playback through MediaCodec and AudioTrack. This is still an early end-to-end implementation and needs a successful real Sunshine + Quest 3 test. Video and audio Reed-Solomon FEC recovery, robust automatic reconnect, and full performance telemetry are not complete; incomplete/lost FEC blocks are currently dropped rather than recovered. Stream stop now cancels an in-flight RTSP request and sends a best-effort RTSP TEARDOWN for an established session. Windowed input forwarding uses Android key, pointer, and joystick events, but exact Quest Touch event availability and focus behavior still require a real Quest 3 test.

Meta controls the standard Android app window. The standard Android window API does not expose a supported app-controlled curvature property; NovaLink therefore does not display a fake curvature slider. Resizing and positioning are done with Horizon OS controls.

## Build

GitHub Actions runs `testReleaseUnitTest` before building a signed release APK. Download the `NovaLink-signed-apk` artifact from the workflow run.

Requirements: JDK 17, Android SDK Platform 35, Gradle 8.9.

## Package compatibility

The Android application ID remains `com.novahub.app` so existing signed installs can be upgraded without changing package identity. The visible product name is NovaLink. The existing signing secret name is retained to avoid requiring a signing-key migration.
