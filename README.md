# A55 Lens

A native Kotlin still camera for the Galaxy A55, with an independently drawn Vivo-style camera interface and an optional paired desktop processor. The app opens the ultrawide from 0.6× up to 5× and the main camera from exactly 5× through 100×. At 1× and 4.99× it still uses the ultrawide. The physical A55 test identified these as Camera2 IDs 2 and 0 respectively.

## Use the camera

Install [the signed APK](builds/a55-lens.apk), open **A55 Lens** and grant camera access. With ADB connected, `adb install -r builds/a55-lens.apk` updates an existing installation signed by this checkout's local key. Photos are retained during an update.

- Tap a zoom value, pinch in the viewfinder, or open the circular dial to the right of the shutter. Drag the dial for continuous framing or tap a marked preset. The inset from 10× shows the wider scene. The focal-length readout describes equivalent framing. EXIF on a digital derivative records the actual lens and digital crop.
- Tap to focus and meter. Drag vertically for exposure compensation. The main lens supports autofocus and the ultrawide has fixed focus. **Pro** exposes controls according to Camera2 capabilities. The A55 rear cameras advertise JPEG and burst support. RAW and manual sensor exposure are unavailable on this firmware.
- Use the shutter or a volume key for a still. Select **Burst** or hold the shutter for three frames. The lower-left thumbnail opens recent photos. Swipe in the gallery to review them. With a desktop paired and an enhancement mode selected, **Enhance** reprocesses a local capture using its saved original frames.
- Use **AI → OFF** for conventional local photos. **NATURAL** uses conservative SwinIR restoration and burst fusion when enabled. **EXTREME** defaults to Real-ESRGAN and can invent detail. Each enhanced JPEG carries its mode, model, generative status, crop and frame counts. The phone retains the original frames in `DCIM/A55 Lens` and writes desktop results to `Pictures/A55 Lens/Enhanced`.
- **Settings → Camera diagnostics** shows public camera IDs and capabilities, the active lens, digital crop, measured exposure and preview metrics. The paired desktop queue resumes while the app process is running and on the next launch.

## Run the desktop

On this workstation the Python environment and both verified weights are in `desktop/`. A user service named `a55-lens-desktop.service` was started on the Ethernet LAN address `192.168.0.18:8743` for this session. Connect the phone to the same LAN. Inspect it with `systemctl --user status a55-lens-desktop.service`. The transient unit lasts until the user service manager exits. For a new session, launch the server in a terminal.

```bash
desktop/start.sh serve --host 192.168.0.18
```

On a fresh Arch installation, install `uv` and a compatible NVIDIA driver, then run `desktop/install-arch.sh`. The installer creates a Python 3.11 environment with CUDA 12.8 PyTorch, verifies CUDA arithmetic, and acquires the two checksum-pinned checkpoints. For other LANs substitute the desktop's private IPv4 address. The default bind address is loopback.

For a new phone, run this local command, then open **Settings → Paired desktop** on the phone. Select the discovered desktop or enter its address. Enter the displayed certificate fingerprint and one-use code. The code expires after five minutes. Pairing is retained in Android Keystore-protected storage. The existing installation can reuse its pairing after an update.

```bash
desktop/start.sh pair-code
```

For live enhancement, enable **Settings → Live AI preview** after pairing. Preview width and JPEG quality are configurable. One frame is in flight at a time and still jobs take priority. The native finder remains available during network loss. An authenticated endpoint and the optional GPU metrics message supply latency and throughput diagnostics.

## Build and verification

Set `JAVA_HOME` to a JDK 17 or 21 installation. Run `scripts/build-android.sh` from Linux with curl, zip and unzip installed. The script verifies pinned SDK, compiler and library downloads and signs the result in `builds/`. Keep `.private/device-build.jks` local and backed up to update the same installation. A clean checkout generates a different signing key.

```bash
(cd desktop && .venv/bin/python -m unittest -v test_server)
desktop/.venv/bin/python tests/desktop_acceptance.py
desktop/.venv/bin/python desktop/benchmark.py --crop 5
```

The acceptance test starts an isolated HTTPS/WSS server on localhost, pairs two clients, verifies token isolation, processes stills on the GPU, cancels a job, and measures warm WebSocket preview performance. Supply `--camera-jpeg /path/to/capture.jpg` to exercise a real full-resolution sensor image. To repeat the physical camera probe, use `tests/camera2/run.sh` after building the APK. It creates photos and temporarily foregrounds a separate probe app.

[Original APK investigation](docs/compatibility.md) · [A55 camera inventory and device tests](docs/camera2.md) · [Desktop processing and benchmarks](desktop/README.md) · [Implementation log](docs/work-log.md)
