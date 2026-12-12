# Luma Camera

Luma Camera is a native Kotlin still and video camera with a Vivo-inspired viewfinder, a curved zoom wheel and an optional paired desktop processor. On the Galaxy A55 the ultrawide stays active from 0.6× to below 2× and the main camera takes over at 2× through 100×. Luma reads the available Camera2 streams, physical focal lengths and calibration from the device. [Acquisition and device profiles](docs/computational-acquisition.md)

**Settings → Computational photography** controls the still pipeline. Smart is the default for new installations. Choose Instant for a single frame, Smart for adaptive local development, Maximum for a longer burst when the scene permits, or Desktop Ultra for local capture with optional asynchronous desktop processing. Development retains the original and saves a separate JPEG. [Processing, measurements and limitations](docs/computational-photography.md)

## Use the camera

Install [the signed APK](builds/a55-lens.apk), open **Luma Camera** and grant camera access. On the authorized A55, `flock /tmp/a55-adb.lock adb -s RZCX90L84PH install -r builds/a55-lens.apk` updates an existing installation signed by this checkout's local key. Photos are retained during an update.

- Tap a zoom value, pinch in the viewfinder, or open the circular dial to the right of the shutter. Drag the dial for continuous framing or tap a marked preset. The inset from 10× shows the wider scene. The focal-length readout describes equivalent framing. EXIF on a digital derivative records the actual lens and digital crop.
- Tap to focus and meter. Drag vertically for exposure compensation. The main lens supports autofocus and the ultrawide has fixed focus. **Pro** exposes controls according to Camera2 capabilities. The A55 rear cameras advertise JPEG and burst support. RAW and manual sensor exposure are unavailable on this firmware.
- Use the shutter or a volume key for a still. Select **Burst** or hold the shutter for three frames. The lower-left thumbnail opens recent photos. Swipe in the gallery to review them. With a desktop paired and an enhancement mode selected, **Enhance** reprocesses a local capture using its saved original frames.
- Use **Settings → Computational photography → Processing mode → Instant** for a conventional local still. **NATURAL** uses conservative SwinIR restoration and burst fusion when enabled. **EXTREME** defaults to Real-ESRGAN and can invent detail. Each enhanced JPEG carries its mode, model, generative status, crop and frame counts. The phone retains the original frames in `DCIM/A55 Lens` and writes desktop results to `Pictures/A55 Lens/Enhanced`.
- **Settings → Camera diagnostics** shows public camera IDs and capabilities, the active lens, digital crop, measured exposure and preview metrics. The paired desktop queue resumes while the app process is running and on the next launch.

Tap **AI** for the on-device finder. **Low** uses a spatial filter, **Medium** uses conservative FSRCNN-small restoration, and **High** increases the neural contribution and resolution where the device can sustain it. **Auto** starts at a configurable zoom. The strength slider affects the finder only. Tap and hold the finder to lock exposure and focus where supported, then hold again or tap to unlock. You can show live metrics through **Settings → Performance overlay**.

Enable **Capture metadata sidecars** to export JSON into `Download/A55 Lens`. The app's photo viewer shows **Open in AI Gallery** when the separate gallery is installed. It opens the selected MediaStore URI with a read grant.

[On-device performance and verification](docs/preview.md)

### Record video

Select **Video** in the mode strip. Use the red shutter to start and stop, and **Pause** to pause or resume the same clip. **Tools** offers 720p or 1080p, 24 or 30 fps, microphone audio, adjustable zebras, false color, automatic horizon leveling, and a landscape orientation lock. Zebras and false color are exposure guides in the finder. Enable **Horizon lock** before recording to level the saved clip through a full 360° roll. The fixed crop narrows the view and reduces usable detail. On supported lenses **Horizon shutter** defaults to 1/250 s with adaptive ISO. Choose 1/500 s outdoors, 1/125 s for more light or Auto for dim scenes and flickering lamps. The selected time is a maximum so bright scenes can use faster exposures at minimum ISO. Start in the desired orientation. When pointing straight up or down the last observable roll is held. The app records H.264 MP4 locally and makes the file available in MediaStore. **Play video** opens it in an installed video player. The Video mode runs without AI. Crossing 2× reopens the other physical lens and can leave a brief freeze in the clip.

## Run the desktop

On this workstation the Python environment and both verified weights are in `desktop/`. A user service named `a55-lens-desktop.service` was started on the Ethernet LAN address `192.168.0.18:8743` for this session. Connect the phone to the same LAN. Inspect it with `systemctl --user status a55-lens-desktop.service`. The transient unit lasts until the user service manager exits. For a new session, launch the server in a terminal.

```bash
desktop/start.sh serve --host 192.168.0.18
```

On a fresh Arch installation, install `uv` and a compatible NVIDIA driver, then run `desktop/install-arch.sh`. The installer creates a Python 3.11 environment with CUDA 12.8 PyTorch, verifies CUDA arithmetic, and acquires the two checksum-pinned checkpoints. For other LANs substitute the desktop's private IPv4 address. The default bind address is loopback.

An already paired phone signs in automatically. On a new phone, run this command and scan the on-screen QR from **Settings → Paired desktop → Scan pairing QR**. Substitute the host if the desktop has another LAN address. Add `--away HOST:PORT` to configure the forwarded route in the same scan. The QR contains a one-use code that expires after five minutes. The phone pins the desktop certificate and saves its own token encrypted with an Android Keystore key.

```bash
desktop/start.sh pair-qr --address 192.168.0.18:8743
```

Manual pairing with `desktop/start.sh pair-code` remains available.

For the legacy remote finder, enable **Settings → Desktop live preview** after pairing and set the on-device preview to Off. Preview width and JPEG quality are configurable. One frame is in flight at a time and still jobs take priority. The native finder remains available during network loss. An authenticated endpoint and the optional GPU metrics message supply latency and throughput diagnostics.

## Use the desktop away from home

Pair while on the home network. In **Settings → Away address**, save your router's public IPv4 or hostname and the external port, such as `photos.example.net:8743`. Forward that **one TCP port** to the desktop's LAN address on port 8743. On this workstation the target is `192.168.0.18:8743`. Keep the processing service running. The app alternates between its home and away addresses on connection failure. Both routes authenticate to the same pinned certificate and use the same paired token, queued jobs, and uploaded byte offsets. **Test saved address** verifies the TLS connection and token and temporarily selects that route on a successful test.

Use mobile data to test outside the LAN, since some routers cannot forward connections from their own Wi-Fi to the public address. If your ISP shares ports, choose an external TCP port within the assigned range and use that external port in the app. A service running behind carrier NAT without inbound forwarding needs another route, such as a private VPN or a relay.

Enable **Desktop live preview** and set the local AI preview to Off to stream the finder over the chosen connection. In **Computational photography → Desktop Ultra**, enable **Automatically send originals** to queue new Photo captures, or **Enhance** from the camera gallery to queue a saved capture. Offline jobs resume when the app is running and a route becomes reachable.

## Build and verification

Set `JAVA_HOME` to a JDK 17 or 21 installation. Run `scripts/build-android.sh` from Linux with curl, zip and unzip installed. The script verifies pinned SDK, compiler and library downloads and signs the result in `builds/`. Keep `.private/device-build.jks` local and backed up to update the same installation. A clean checkout generates a different signing key.

```bash
(cd desktop && .venv/bin/python -m unittest -v test_server)
desktop/.venv/bin/python tests/desktop_acceptance.py
desktop/.venv/bin/python desktop/benchmark.py --crop 5
```

The acceptance test starts an isolated HTTPS/WSS server on localhost, pairs two clients, verifies token isolation, processes stills on the GPU, cancels a job, and measures warm WebSocket preview performance. Supply `--camera-jpeg /path/to/capture.jpg` to exercise a real full-resolution sensor image. To repeat the physical camera probe, use `tests/camera2/run.sh` after building the APK. It creates photos and temporarily foregrounds a separate probe app.

[Original APK investigation](docs/compatibility.md) · [A55 camera inventory and device tests](docs/camera2.md) · [Desktop processing and benchmarks](desktop/README.md) · [Implementation log](docs/work-log.md)
