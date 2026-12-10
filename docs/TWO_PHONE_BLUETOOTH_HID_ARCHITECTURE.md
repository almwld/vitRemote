# Two-phone and Bluetooth HID architecture

Status: partially implemented on `feat/persistent-remote-access`. The unauthenticated IP-only LAN flow on port 8080, embedded controller WebView entry point, and critical-battery encoder pause are implemented in source. Native peer discovery, QR/mutual pairing, Bluetooth HID, and a fully native video/control surface remain planned and are not claimed as complete.

## Product behavior

Install vitRemote on both Android phones. Either phone can be selected as:

- **Controller**: discovers/connects to a target, displays its live stream, and sends input.
- **Target**: exposes an unauthenticated control endpoint, requests user-approved screen capture, streams H.264, and receives input commands.

The role is a runtime choice, not a build flavor and not a permanent Motorola/LG assignment. A phone may switch roles after stopping its current session. Do not start a second capture projection or a second control server when switching.

## Separate the three transports

1. **Video**: MediaProjection -> MediaCodec H.264 -> vitRemote session -> decoder on controller. Keep this independent from input transport.
2. **Network control**: plain HTTP/WebSocket session for session state, touch/keyboard commands, and telemetry. The current IP-only mode has no authentication or transport encryption; restrict it to a trusted LAN or private VPN. Never expose port 8080 directly to the public internet.
3. **Bluetooth HID**: optional local input bridge. The controller phone registers as a Bluetooth HID *device* using Android `BluetoothHidDevice`; the target phone is the HID *host* through its system Bluetooth stack. HID carries keyboard/mouse reports only; it does not carry video, capture screen pixels, or grant unrestricted Android control.

## Always-on target behavior and Android limits

- The target-side `RemoteService` is an Android `AccessibilityService`. After the user explicitly enables it in system Settings, Android owns its binding and normally rebinds it after process recreation and device reboot. vitRemote cannot silently enable this permission or force Android/OEM firmware to keep a process alive in every power state.
- The target AccessibilityService holds a partial CPU wake lock while the server is enabled and the battery is above 1% or the device is charging; it releases the lock at the unplugged 1% floor. The app also exposes the system battery-optimization exemption request. Users should grant it and keep the target device powered/charging for long sessions. A wake lock does not override Doze network policy or OEM task killers. OEM task killers, force-stop, revoked Accessibility access, network loss, shutdown, and battery depletion can still interrupt availability.
- `MediaProjection` consent is user-mediated and does not survive reboot or revocation. After reboot the control endpoint may return when Accessibility is rebound, but screen capture must be approved again by the target user. Lock-screen/system-secure surfaces are not guaranteed to be capturable.
- At 1% battery while unplugged, vitRemote releases the H.264 encoder to reduce power draw while retaining the control service where Android allows it. Charging or rising above the threshold permits a later stream request to start encoding again. Android may shut down before this can be sustained.
- The controller's in-app WebView uses the existing web control client and its reconnect/backoff logic. This is an embedded client, not yet a fully native peer-discovery/pairing implementation.

## LG WING dual-screen support

- The main vitRemote dashboard detects an active non-default Android display through `DisplayManager`. When one is present, it exposes an **Open controller on [display name]** action.
- The action launches `ControllerActivity` on the secondary display with `ActivityOptions.setLaunchDisplayId`, leaving the main dashboard on the primary display. The controller WebView can therefore render the remote phone on the LG WING second screen while the main screen remains available for status/settings.
- This is an Android multi-display launch path, not a pixel mirror of the LG screen. If the LG firmware does not expose the secondary panel as an active Android display, the action remains hidden. Validate on physical LG WING hardware before claiming OEM support.

## Bluetooth HID constraints

- Android `BluetoothHidDevice` is available from API 28, but API availability does not guarantee that every OEM build supports or reliably exposes the profile. Check adapter/profile availability at runtime and report a clear unsupported state.
- On Android 12+ request the applicable Nearby Devices runtime permission (`BLUETOOTH_CONNECT`); declare legacy Bluetooth permissions with appropriate maxSdk bounds for older releases. Do not request location unless a specific discovery implementation requires it.
- Registration requires an active Bluetooth adapter and user-mediated pairing/connection. Handle profile proxy disconnects, adapter off/on, app backgrounding, unpairing, and role teardown.
- HID sender must use a minimal, documented keyboard/mouse report descriptor, validate report ranges, and send only supported reports. Do not synthesize privileged system actions through HID.
- A HID connection can be occupied by another keyboard/mouse app. If registration fails or the profile is busy, keep network input available and explain the fallback; do not repeatedly steal/re-register the profile.
- Do not depend on Appground at runtime. It can be installed on the controller as an optional manual test/reference, but it is not needed on the target and must not compete with vitRemote's HID registration.

## Session and security contract

- The six-digit PIN and access token are removed. The target is reached directly at `http://<target-ip>:8080/`; the WebSocket endpoint is `/ws` with no credential query parameter. This mode has no authentication and no transport encryption, so only use it on a trusted LAN or private VPN.
- The current IP-only mode intentionally does not authenticate WebSocket sessions. Do not expose port 8080 publicly. A future secure mode would require explicit mutual pairing and authenticated TLS, but that is not part of this IP-only configuration.
- Show the connected peer identity, active role, transport state (network/HID), and a visible Stop/Disconnect action.
- Revoke session credentials on unpair. Rate-limit pairing attempts and reject replayed/expired pairing challenges.
- Ask the target user for MediaProjection consent using the Android system prompt. Consent is not transferable between devices or across reboot.
- AccessibilityService remains explicitly user-enabled. Explain the permissions and provide a network-input fallback when the service is disabled.
- Keep the existing browser client working during the transition; do not break the current single-phone web-controller flow.

## Proposed implementation sequence

### Phase A — role/session foundation (partially complete)
- Implemented: an unauthenticated IP-only LAN endpoint replaces the PIN/token flow; the controller enters the target IPv4 address and connects on port 8080.
- Implemented: an in-app controller WebView can open the target's existing H.264/control page.
- Implemented: the target encoder pauses at 1% unplugged and may resume when charging / above the threshold.
- Remaining: runtime role model, mutual pairing, native peer list/discovery, explicit session lifecycle, and Bluetooth-only screen/video transport.
- The LG WING secondary-display controller launch is implemented; device-level validation on the LG WING is still required.
- Add a persisted role preference: `AUTO`, `CONTROLLER`, or `TARGET`; default to `AUTO` for backward compatibility.
- Define a peer/session model with explicit lifecycle states: idle, discovering, pairing, connecting, streaming, reconnecting, stopping, failed.
- Make target server startup and capture startup idempotent. Make controller mode avoid starting the target server unless the user explicitly enables target availability.
- Add capability negotiation so older builds can still use the current browser protocol.

### Phase B — phone-to-phone network control
- Add optional secure peer pairing and device discovery for LAN.
- Add a native controller screen with a peer list, connect/disconnect, live video surface, and touch/keyboard controls.
- Reuse the existing H.264 capture pipeline and input command semantics; version the binary video config header rather than silently changing it for legacy clients.
- Preserve browser access as a separate client type.

### Phase C — Bluetooth-only media transport (not yet implemented)
- Bluetooth pairing alone is not a media transport. The existing LAN WebSocket/WebView client cannot connect over RFCOMM by itself.
- Add a dedicated RFCOMM (SPP) session with framed control messages and H.264 access units, plus a native controller decoder/render surface. Do not label Bluetooth HID as screen streaming.
- Keep the IP/WebSocket transport as a separate selectable mode; Bluetooth-only must work with Wi-Fi disabled and must report unsupported/low-throughput states honestly.
- Validate throughput, latency, reconnect, MTU/framing, Android 11/API 30, Android 14/API 34, and OEM Bluetooth profile behavior on physical devices.

### Phase D — optional Bluetooth HID
- Add a `BluetoothHidController` component that owns the HID profile proxy, registration, descriptor, connection, report serialization, and teardown.
- Add an explicit “Use Bluetooth keyboard/mouse” action on the controller. Never auto-register HID just because the app launches.
- Map physical/virtual pointer and keyboard events to HID reports only while a paired target is connected.
- Fall back to the network input channel when HID is unsupported, unavailable, or disconnected.
- Ensure only one component in the app owns `BluetoothHidDevice` registration.

### Phase E — device validation
- Validate both role directions on two physical Android devices.
- Test API 30 (LG WING) and API 34 (Motorola moto g play 2024) separately; record OEM/profile limitations instead of assuming support.
- Validate: pairing, role reversal, H.264 first frame and sustained rendering, tap/drag/scroll, text entry, reconnect, Bluetooth off/on, app process death, MediaProjection revocation, and network loss.
- Record browser/network counters (received, decoded, drawn, dropped, queue depth) and HID state. A successful APK build is not proof of device-level streaming or HID operation.

## Acceptance criteria

- Either phone can be selected as controller or target without reinstalling or changing APK variants.
- A controller can view the target's H.264 stream while sending input; the two paths fail/recover independently.
- When Bluetooth HID is available, the target receives ordinary keyboard/mouse input through the system HID host stack. When unavailable, vitRemote reports that fact and retains network input.
- No claim of full Android control is made beyond the explicitly granted MediaProjection and Accessibility capabilities.
- Existing browser control continues to work.
