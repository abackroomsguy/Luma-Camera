# Luma Gallery

Luma is a standalone Android gallery and local desktop restoration service. Install the [signed APK](dist/luma-gallery.apk) on Android 12 or later. Its application ID is `studio.luma.gallery`. The app uses MediaStore and Android's photo picker to read work from other camera apps. All gallery components and model installations live in this directory.

## On the phone

**Photos** groups the library by capture day. Use the overflow menu to change grid density, import photographs or open Desktop studio. **Albums** includes physical folders, camera sources where MediaStore supplies the owner, favorites, recent imports, RAW, screenshots, videos and enhanced results. Long-press a thumbnail for multi-select, sharing, enhancement and the Android trash confirmation.

Open a photograph to inspect it. Pinch or double-tap for detail, swipe at fitted size to change photos and pull down to dismiss. Tap once to hide the controls. The inspector uses a preview and a bounded region cache for supported formats. File information includes EXIF and an **Export original file** action that makes a byte-for-byte copy. Android codecs and embedded previews determine which RAW files can be viewed on a particular phone.

**Edit** stores adjustment recipes locally and exports new JPEG, PNG or WebP files. **Style** offers eight offline grades. **Enhance → Luma Signature** applies scene-aware development to a separate version using the paired desktop. See the [development workflow and Pixel tests](docs/pixel-integration.md). **Enhance** sends originals to the paired desktop. Select multiple photos for individual batch jobs or select **Multi-frame fusion** for a sequence of the same subject. After an export, open the versions control in the viewer for a synchronized split, slider or hold-to-reveal comparison. [Editor controls and device measurements](docs/editor.md) · [Viewer interaction references](docs/design.md)

## Desktop setup

The tested Arch environment uses Python 3.11, PyTorch with CUDA 12.8 and an RTX 5070. From this directory, the following commands install isolated environments, acquire hash-checked checkpoints and launch the HTTPS server. Replace the bind address with the desktop's private Ethernet address.

```sh
desktop/install.sh
desktop/models/install-supir.sh
desktop/start.sh serve --host 192.168.0.18
```

In a second terminal, run `desktop/start.sh pair`. In **Desktop studio**, enter the discovered or manual address, the displayed certificate fingerprint and the one-use code. The Android Keystore protects the saved token. Pass the same `--state` directory to every command when using a custom state location. The optional [systemd user unit](desktop/luma-gallery.service) assumes this checkout location. Set `LUMA_HOST` in `~/.config/luma-gallery/service.env` for LAN binding.

Run `desktop/start.sh dashboard --host 192.168.0.18` for the private dashboard URL. Its fragment contains a dashboard credential. Open it on your own desktop. Check the local certificate fingerprint before trusting the self-signed HTTPS identity in the browser. The dashboard shows recent results, comparisons, job stages, logs and hardware usage. Its settings include model, precision, VRAM budget, tiles, cache, queue capacity, an additional output directory and a public address for the phone. [Dashboard screenshot](docs/desktop-studio.png)

## Remote access and resumable uploads

Keep TCP **8743** for A55 Lens. Luma's HTTPS listener uses TCP **8766**. For a Freebox with external TCP **40000** already mapped to the camera, add this distinct mapping in Freebox OS under port forwarding. Use an external port in your assigned range.

| Protocol | External start | External end | Destination address | Destination port |
| --- | ---: | ---: | --- | ---: |
| TCP | 40001 | 40001 | 192.168.0.18 | 8766 |

Give the desktop a stable LAN address. Enter the Freebox's public hostname and the gallery's external port in the dashboard's **Public gallery address**, or in **Desktop studio → Remote access** on the phone. Pair once and open Enhance at home to cache installed models. The phone tries the public address first on cellular and the local address first on Wi-Fi. A numeric public IPv4 address also works when the phone cannot resolve the router hostname. Update a numeric address if the ISP changes it. Both paths use the same desktop certificate pin and device token. **Test public address** verifies the configured endpoint directly.

Select one or more local photographs, choose **Enhance** and queue them. After the first capabilities sync, the phone can queue with the desktop offline. WorkManager retries when connectivity returns. Files of known length transfer in acknowledged 1 MiB chunks. The receiver persists its offsets across reconnects and restarts. The phone supplies full-file checksums at completion. Providers that cannot supply a length use a streamed multipart upload and restart that upload after an interruption. Active processing progress uses authenticated WebSockets with an HTTP polling fallback.

**Desktop studio → Browse desktop results** lists completed jobs belonging to this device pairing. The phone first requests small previews. Opening a result streams the full PNG into a private, bounded cache for zoom inspection and sharing. Reopening an interrupted stream resumes at its saved byte range. Re-pairing issues a new device identity with a separate server-side history. Photo transfers go directly between phone and desktop.

## Restoration and storage

Natural uses conservative edge-preserving denoising, bounded deconvolution and sharpening. SwinIR provides denoising and 2× classical super-resolution. Real-ESRGAN has native 2× and 4× variants with adjustable blending. SUPIR uses an offline, loopback-only ComfyUI worker, explicit text conditioning, a seed, configurable guidance, fidelity, sampling, CPU offloading and tiled VAE processing. Rectangles, freehand shapes, brush and eraser strokes form featherable masks. Each region can carry its own user-supplied context and text hint. Generative outputs carry a reconstruction label in EXIF. Spelling and physical detail can change during restoration. [Models, terms and checkpoint sources](desktop/models/README.md)

MediaStore edits use pending rows and unique names. AI outputs go to `Pictures/Luma/Enhanced` with matching JSON under `Download/Luma/Metadata`. The phone keeps variant links, recipes, favorites and job history. The desktop keeps its TLS keys, queue and completed artifacts in `~/.local/state/luma-gallery`. A completed desktop job contains `result.png`, `result.json` and small comparison previews. The worker removes its temporary uploaded source copies after processing. Reprocessing starts from the original on the phone.

The conventional editor and desktop neural pipeline produce 8-bit sRGB derivatives. Original file bytes retain capture metadata, resolution, profiles and RAW data. The desktop uses Pillow, libheif and LibRaw for supported inputs. Very large photos are subject to codec, heap and output-pixel limits. Full-size Android editing can require a smaller export on memory-constrained devices. The gallery's single-worker queue serializes its GPU jobs. Gallery and Camera share an exclusive GPU lease when their desktop services run under the same user and runtime directory.

## Build and verification

With JDK 17 or 21, Android SDK Platform 35 and Build Tools 35.0.0 installed, run the following from this directory.

```sh
./gradlew :app:assemblePerformance :app:testDebugUnitTest
(cd desktop && .venv/bin/python -m unittest -v test_service test_remote models.test_models)
(cd desktop && .venv/bin/python -m models.check_job)
```

The performance APK is R8-optimized and non-debuggable. It is signed with this workstation's Android development key for local sideloading. A different signing key requires a different installation or an Android-supported signing-key migration for updates. The Gradle artifact is at `app/build/outputs/apk/performance/app-performance.apk`.

All gallery device test scripts take the shared exclusive flock at `/tmp/a55-adb.lock` before using ADB and hold it through the complete test. Run them directly so they can acquire the lock themselves.

```sh
python scripts/profile-android.py --install dist/luma-gallery.apk
desktop/.venv/bin/python scripts/test-transfer-device.py --model swinir --browse
./gradlew :app:assembleNetworkProbe
python scripts/test-queue-device.py
```

The transfer test uses a generated photograph on the paired phone. The queue probe uses a separate package, temporary desktop identity and an ADB reverse connection. [Verification results and benchmark scope](docs/verification.md)
