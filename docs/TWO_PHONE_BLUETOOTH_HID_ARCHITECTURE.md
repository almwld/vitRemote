# vitRemote: Bluetooth-only transport and LG WING dual-screen behavior

## Bluetooth-only connection (RFCOMM tunnel)

The app now has a transparent RFCOMM-to-local-TCP tunnel. It reuses the existing HTTP/WebSocket server and the existing H.264 capture/control protocol; no Wi-Fi network is required after the two Android phones have been paired.

- Target phone: start the normal vitRemote web server on port 8080, enable Accessibility and approve MediaProjection, then tap **Enable Bluetooth receiver (target phone)**.
- Controller phone: pair with the target in Android Bluetooth settings, open **Control another phone**, tap **Connect using Bluetooth (no Wi-Fi)**, and choose the paired target.
- The controller starts a loopback-only TCP proxy at 127.0.0.1:8081. Each local HTTP/WebSocket connection is carried over an RFCOMM socket to the target, then forwarded to 127.0.0.1:8080.
- The WebView uses a Bluetooth-friendly automatic profile (360p, about 600 kbps, 20 fps). The lower/medium/high options remain available, but higher bitrates may exceed real Bluetooth throughput.
- Bluetooth is transport only; it does not bypass Accessibility, MediaProjection consent, Android background limits, or screen security restrictions.

The service uses a fixed RFCOMM UUID and Android's secure RFCOMM socket APIs. The devices must already be bonded. The user must explicitly start the target receiver.

## LG WING dual-screen controller

When Android exposes an active secondary display, ControllerActivity launches:
- Main display: the remote phone screen in a full-display, phone-aspect-preserving viewer.
- Secondary display: a compact control deck for Back, Home, Recents, Power, Volume, and Expand/Fit.

The control deck is designed to reflow within the small lower LG WING display in portrait or landscape. If no secondary display is exposed or Android refuses the launch, the app remains in the normal single-screen layout with the remote screen and controls together.

The expand button toggles the remote viewer between the normal controller layout and full-display mode. Video remains aspect-fit so the complete remote phone screen is visible rather than cropped.

## Limitations and validation

- RFCOMM throughput varies by handset and Bluetooth generation. The automatic profile is deliberately conservative; smooth high-resolution video is not guaranteed over Bluetooth.
- Pairing is performed in Android Settings; the app lists already paired devices.
- The target's HTTP server must be enabled because the RFCOMM tunnel forwards to its loopback port 8080.
- Port 8081 is bound only to 127.0.0.1 on the controller phone and is not exposed to the LAN.
- The IP-only Wi-Fi mode remains available at http://<target-ip>:8080/ and has no authentication or encryption. Use only on a trusted private network.
- LG WING secondary display behavior and Bluetooth-only video/control still require physical-device testing. CI compilation does not prove real-device interoperability.
