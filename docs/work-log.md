# Implementation and test log

## 4 December 2026 · Europe/Paris

- Found one untracked 293,218,778-byte reference APK in the initially empty Git repository. Recorded its SHA-256, kept the original outside version control and used a separate package name and signing key for the new app.
- ADB identified an authorized, non-root SM-A556B running Android 17. Started the installed Vivo launcher with `am start -S -W`. Its task thread failed in `CameraApp.k`. The process log explicitly identifies hidden-API linking denial. The launch command returned success before the application died. See the original-crash and original-dependencies files under evidence.
- The APK carries a third-party open-source declaration. No app-wide grant to redistribute its code or artwork was established. Missing Vivo camera services and an empty facing map during this same launch informed the independent implementation.
- Downloaded the Android 35 platform, SDK build tools, Kotlin compiler and OkHttp libraries into a project-specific temporary cache. Built under the available JDK 21. Updated D8 after observing an older D8 parser emit Kotlin metadata warnings.
- Compared the independent controls against the original package's UI resources and the Photo-mode diagram on page 20 of the Vivo guide. Retained the horizontal shortcut row, active yellow zoom value, mode strip, viewfinder and concentric shutter. Exposed Photo, Burst and Pro. The dial button occupies the lower-right shortcut position.
- Wrote a public Camera2 inventory, EGL preview renderer, still-image store and Kotlin UI. Added local captures, photo review, zoom wheel, pairing, persistent enhancement queue and TLS-pinned transfers. The processing client keeps originals through upload and cancellation.
- Exercised the camera engine on the physical A55 and collected the app-visible camera inventory. See the device test report and evidence for exact resolutions, zoom routing and measured results.

[Vivo camera guide, page 20](https://asia-exstatic-vivofs.vivo.com/PSee2l50xoirPK7y/1785307864115/8d576394902ae52d05c9dd06148bc502.pdf#page=20)
- Installed version 1.0 using ADB. Fixed an Android 17 startup exception caused by requesting window insets before creating the decor view. The corrected build opened its finder, received live Camera2 frames and saved an original plus a zoomed derivative.
- Changed the lens policy on request. Version 1.1 uses ultrawide below 5× and main from exactly 5×. The updated physical probe saved eight capture groups, including the 4.99× three-frame burst and 5× main image, and returned to ultrawide on the downward crossing. See the 1.1 probe log. An in-place installation preserved app data and earlier photos.
- Exercised the full pairing UI. Android discovered the desktop over mDNS. The A55 redeemed a certificate-pinned, single-use code and subsequently submitted full-resolution bursts over Wi-Fi. Observed the phone temporarily lose its Wi-Fi IPv4 route during an upload. Its multipart job retried, and the server completed it after connectivity recovered. Source JPEGs remained on the A55.
- Updated the desktop and version 1.2 client to persist acknowledged upload offsets. Added interrupted upload, restart, duplicate submission, invalid size, authentication, cancellation, and owner-isolation tests. Enhanced JPEG publication uses MediaStore's real display-name column, a pending row and image validation before publication. Added a gallery action to reprocess retained original groups.
- Fixed a FastAPI/OpenTelemetry dependency mismatch observed as an HTTP 500 on the first TLS test. Pinned the working telemetry API. Completed authenticated HTTP/WSS testing with a real A55 JPEG, both GPU networks and a motion/blur fixture. Added a CUDA 12 TensorRT option and verified the compiled engine against the PyTorch checkpoint at three input sizes, followed by full-image processing.
- A service restart interrupted one legacy multipart enhancement during development. The phone retained its originals. New jobs persist the frame sizes and processing options for recovery when the service restarts. The runnable scripts and evidence contain no private pairing tokens, private keys or camera pixels.
- Verified six desktop regression tests, package compatibility in the Python environment, shell syntax and the signed APK. Packaged Kotlin, Square and AndroidX dependency notices alongside the independent Android code. The release build publishes its APK after signature verification.
- After the restart the paired phone also sent a three-frame ultrawide burst at full field of view. The service fused three frames and returned a 3000×4000 Real-ESRGAN result using TensorRT in 8.82 s of processing. The Wi-Fi evidence records seven finished phone jobs through this point.

## 4 December 2026 · A55 Lens 1.3

- Reused the existing camera, controls, desktop client, MediaStore writer and package identity. Changed the physical route to 2× and tested both directions on the SM-A556B.
- Implemented OpenGL ES compute preview restoration with bounded GPU work and conservative spatial and temporal processing. Measured FSRCNN-small and ESPCN on the Xclipse 530. The app defaults to Off and permits Low, Medium, High and Auto.
- Tested the installed APK, fixed a startup crash from a malformed gallery icon coordinate pair, and verified a 2× full-resolution burst, separate JPEG crop metadata and the AI Gallery launch. Exported a sample sidecar from the device. Added the shared ADB lock to the test entry point.
- Repeated the complete routing, capture and preview restart sequence under the shared exclusive ADB lock. The fixed-30-FPS model comparison also held the lock through all 30 measurement windows and returned to the installed camera app before releasing it.

## 4 December 2026 · Away access

- Added an optional second desktop route. Home and away connections share the certificate pin, paired token, queued job IDs and upload offsets. The client switches routes after a network failure. The away settings include a connection test that authenticates before selecting the route.
- Built and installed A55 Lens 1.4 in place. Verified the new setting and authenticated TLS connection from the physical A55 through a temporary USB TCP relay to the running desktop service. The six desktop protocol regression tests passed.
- The router mapped external TCP 40000 to the paired desktop. Verified 401 for a request without credentials. A paired test client received an enhanced WebSocket frame, finished a 14.8 MB staged photo upload and downloaded the 4096×3072 GPU result through the forwarded address. The physical A55 then saved the away endpoint and passed its authenticated connection test over Wi-Fi while holding the shared ADB lock. Mobile data was off during that test.

## A55 Lens 1.5

- Added on-device ZXing scanning and a desktop one-use QR command. The QR carries the certificate pin and optional away route. Android retains existing Keystore-encrypted credentials when the desktop still accepts them. The scanner suspends desktop live preview while open. Verified generated-QR decoding with the same ZXing version, authenticated use of the redeemed code, and replay rejection in an isolated service.
- Added local H.264 recording through the existing EGL preview path and Android MediaRecorder. Tested the 1080p MP4 with AAC sound, pause/resume, and the 2× physical handoff. Tested a silent 720p/24 clip with horizon leveling enabled and false color visible in the finder. Both clips were published in MediaStore. The output check confirmed increasing timestamps and no false-color overlay in the sampled frame. See [the video evidence](evidence/a55-video-recording.json).
- Horizon correction is bounded to roughly 12° of roll, with cropping to cover the corners. The landscape option locks device orientation. Quantitative leveling accuracy, long-run thermal behavior, and optical QR acquisition from a physical screen remain unmeasured.

### 2026-12-13 · Galaxy A55

Refined the shutter, presets, curved dial and transition animation. Corrected resampled pinch release after observing a 100× gesture end at 96.8×. Signed, installed and verified the APK hash on the A55. Final gesture test passed at 0.6×, 1×, 1.98×, 2× and 100×. 11 of 428 sampled UI frames missed deadline. Main readout took 1264 and 1209 ms, reverse 714 ms. No demonstrated latency gain. See preview.md for benchmark scope. Acquisition and cancellation probe passed. Test probes use private result files because logcat was unavailable. Camera media writes target primary internal storage.

Added opt-in three-view Zoom studio. 13 desktop tests passed including GPU execution. Generated red-circle test returned “Red circle on light blue background.” A separate A55 generated 960×720 chart completed TLS pairing, captioning, guided SwinIR processing, download and original hash validation in 11850 ms total. This tests the Kotlin transfer client, not the gallery taps or real-world subject accuracy. No personal photographs were used for desktop tests.

### A55 full-turn Horizon lock

Video → Tools → Horizon lock replaces the earlier small-tilt correction. A constant crop fits the output diagonal inside the short source edge. The GLES preview and H.264 recording use the same roll, with tap metering mapped back through the crop and rotation. A bounded history interpolates game rotation vector readings at Camera2 REALTIME frame timestamps. Other timestamp sources use the latest sample. Gravity and accelerometer are fallback sensors.

Installed and launched builds/luma-a55-horizon.apk on SM-A556B after verifying the installed hash. Reproduce the synthetic test with tests/horizon/run.sh. The isolated test recorded a rotating chart through LensRenderer in private cache. Host OpenCV decoded 91 frames of 1280×720 AVC through a 360° turn. Maximum measured absolute tilt was 0.024°, upright marker width was 96–98 px, and the corner checks passed. The host Geometry.kt test passed across four display rotations and four source aspects. The chart supplies synchronized roll. Real handheld sensor latency, rolling shutter and the transition through straight-up or straight-down views remain unmeasured. Test physically by filming a level grid through a full roll in each starting orientation.

### A55 Horizon shutter priority

The SM-A556B omits manual sensor capability and the exposure/ISO request keys on IDs 0 and 2. Exposure compensation often changed ISO alone. A constrained high-speed session failed with camera error 4 and a second encoder experiment timed out. Neither high-speed path ships. Direct AE-off Camera2 requests returned 8, 4 and 2 ms on both lenses at ISO 800. Allow this exception only on the verified model and IDs. Check exposure results and fall back to auto on persistent mismatch. Standard manual-capable direct cameras use their published ranges.

Use Video → Tools → Horizon lock → Horizon shutter. Default 1/250 s, optional 1/125 s, 1/500 s or Auto. The controller seeds from AE and meters the existing ungraded RGB sample. Locking exposure holds the adjustments. ISO can saturate in low light. For REALTIME cameras use measured shutter and readout skew for the middle row's estimated exposure midpoint, and sensor timing for encoder timestamps.

[Device results](evidence/computational-a55/horizon-shutter.txt) from tests/shutter/run.sh Probe and tests/shutter/run.sh Recording. Both silent portrait 1080p clips used the production camera/encoder path, and the probe removed the test URIs after timing. At 1/250 s, ultrawide recorded 30.001 fps with p95 interval 33.344 ms, main 29.994 fps with p95 33.355 ms. ISO reached 2500 and 3200 respectively. These short tests did not measure handheld blur, audio sync or long-term noise and stability. Host exposure and horizon geometry tests passed. Installed and verified builds/luma-a55-horizon.apk.
