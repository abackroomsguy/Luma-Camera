# A55 Lens 1.3 viewfinder

> Historical benchmark note: the 2× handoff and physical ID mapping below
> describe the version 1.3 measurement run. Current builds discover the main,
> ultrawide and telephoto modules at runtime and anchor `1.0×` to main; see
> [computational-acquisition.md](computational-acquisition.md).

The existing activity, Camera2 engine, EGL presenter, MediaStore capture writer and desktop integration are the starting point. The Android package and signing identity permit an in-place update.

## Camera and rendering

The 2× route uses physical Camera2 ID 2 below 2.0× and ID 0 starting at exactly 2.0×. The gesture handler coalesces updates and waits 72 ms after crossing the boundary. Releasing the wheel or pinch, or selecting the 2× preset, commits immediately. A capture requires that the active Camera2 ID match the requested side of the boundary. The last preview frame covers camera reconfiguration and fades on the first frame from the new sensor. Camera2 distortion correction and OIS use the supported modes reported by each lens. The centered crop and 35 mm-equivalent calculation use the per-lens sensor geometry. The overview keeps the uncropped feed with a reticle based on actual digital crop.

A separate EGL thread consumes the camera stream, presents the newest camera image and then schedules optional GPU work. A pair of reused output textures and one in-flight compute fence bound the queue. GPU completion is polled without waiting. The completed model output contributes a limited luminance residual, faded by disagreement with the current native frame. Temporal blending favors stationary areas and resets on lens, orientation, mode, preview restart and large framing changes. A spatial shader applies bounded denoising, edge-preserving sharpening and local contrast. Severe Android thermal status selects the native finder. Moderate thermal status, recent GPU latency and digital crop reduce neural resolution. Repeated latency overruns also reduce neural cadence, with fallback to the spatial pass and periodic recovery probes.

OFF is the default. The black, white and gold controls retain the original app layout. Tap AI for the local modes and hold AI for still processing. Desktop preview remains accessible through Settings when the local mode is Off. Camera preview timing and UI refresh are independent. The app requests the fastest display mode at the current resolution, which was 120 Hz on the test handset.

## Model and backend

The APK packages two Apache-2.0 pretrained luminance models through a deterministic GraphDef weight packer. FSRCNN-small is selected in normal operation. ESPCN can be exercised with the device probe. The OpenGL ES 3.1 compute implementation uses FP16 intermediate texture storage and FP32 accumulation. The test device reported Xclipse 530 through ANGLE, Vulkan 1.3.304 and OpenGL ES 3.2. The model stays within the existing GLES texture path. Legacy GLES falls back to the spatial pass. LiteRT GPU and NCNN Vulkan offer alternative accelerated paths, but would need additional runtime and graphics interoperation for this app. No NPU or INT8 performance was assumed. The upstream IMDN repository did not provide a clear license for its checkpoint in the inspected tree. The candidates had a common x2 luminance target and explicit licenses. [FSRCNN-small source](https://github.com/Saafke/FSRCNN_Tensorflow/tree/6a4812c4ef1c4f5947d79beafa32a05a6eb4a94d) · [ESPCN source](https://github.com/fannymonori/TF-ESPCN/tree/5c628eca82028161a53e1265cc3a5b571ab8625f) · [LiteRT GPU delegate](https://developers.google.com/edge/litert/android/gpu_native) · [NCNN hardware buffer integration](https://github.com/Tencent/ncnn/blob/master/docs/how-to-use-and-FAQ/use-ncnn-with-android-hardware-buffer.md)

## Physical A55 tests

The locked probe run used a 600×800 finder at 12× with the advertised fixed 30 FPS Camera2 range. It sampled five one-second windows per case. The latency metric is smoothed CPU submission-to-fence observation and includes GPU scheduling and the small crop pass. It excludes sensor exposure and screen scanout. The rows below describe samples, so inference FPS can vary with camera exposure. Thermal status was 0 on all samples. BatteryManager values were collected while USB was connected and cannot establish energy consumption. Independent GPU utilization and sustained battery/thermal measurements are unavailable.

| Device run | Neural input | Median neural latency | Median inference FPS | Median preview FPS |
|---|---:|---:|---:|---:|
| FSRCNN-small, fixed size | 96×128 | 4.7 ms | 25.9 | 30.8 |
| ESPCN, same fixed size | 96×128 | 30.3 ms | 22.3 | 30.1 |
| Production Medium | 96×128 | 5.0 ms | 26.0 | 29.2 |
| Production High | 126×168 | 7.9 ms | 25.6 | 29.9 |

Native capture stayed near 30 FPS during the fixed-range comparison. Exposure can reduce frame rate in production. The short comparison measured latency and throughput under these conditions. A host test compared the packed weights with checkpoint convolution on a synthetic texture, lines and lettering fixture. FSRCNN-small and ESPCN improved the fixture's bilinear PSNR by 0.58 dB and 0.66 dB respectively at the same bounded blend strength. This fixture has limited coverage of real motion and optics. [Device metrics](evidence/preview-a55-benchmark.txt) · [Model conversion and quality check](evidence/preview-model-quality.json)

The app saved a 2× burst of three 4080×3060 originals plus a separate 4080×3060 digital derivative. Android EXIF preserved the physical 5.54 mm focal length, time and orientation. The derivative included a 1.9069× digital crop and its actual JPEG bounds. The installed AI Gallery opened from the camera viewer using a MediaStore URI. Originals remain Camera2 JPEG bytes. Capture support for DNG remains gated on Camera2 RAW availability. [Capture EXIF](evidence/preview-capture-exif.json) · [Gallery launch evidence](evidence/ai-gallery-handoff.txt) · [Device-exported sidecar](evidence/capture-sidecar-example.json)

## Repeat

With the app built and an authorized A55 connected, run `tests/camera2/run.sh` for lens selection, captures and restart. Run `tests/camera2/run.sh --benchmark` for the six preview cases. Optional `--benchmark true` requests fixed FPS when the camera exposes the corresponding AE range. The probe holds the shared `/tmp/a55-adb.lock` with `flock` for install, launch, capture and measurements. Use `python3 scripts/pack-preview-models.py` to reproduce the bundled weights.

### Comparing local preview detail

Tap **AI → High** for the stronger on-device neural preview. Under **AI**, enable
**Compare · original left / enhanced right** to show both treatments on the same
live frame. Compare fabric, lettering or other stationary edges at moderate
digital zoom. Both halves retain the selected color profile. The split and
detail filter affect the viewfinder only.

The spatial filter now samples a radius that grows with digital crop and limits
edge corrections using neighboring luminance. High also blends more of the
motion-checked neural residual into the live image. The updated GLES shaders
passed host compilation and linking. Earlier device timings above describe
the previous filter revision.

## Galaxy A55, December 13

High runs FSRCNN-small with FP16 storage and motion-checked detail. A 600×800 preview probe at 12× recorded 29.73 median rendered FPS, 25.73 inference FPS and 8.91 ms median inference time at the adapted 126×168 input. Five samples, thermal status 0. See [measurements](evidence/computational-a55/preview-dec13.txt). These figures do not establish full-screen visual quality or sustained thermal performance.

A55 Camera2 lists no concurrent rear pair. The app closes the ordinary preview without an extra abort and animates the previous image until fresh frames arrive. Torch, recording and pending capture retain the flush path. A transition still has a live-image gap. [Gesture timings](evidence/computational-a55/handoff-dec13.txt) measure when the lens readout changed after injection. They do not measure sensor blackout directly. No Knox cause was established. No root is required.

Run `tests/camera2/run.sh --benchmark true` and `tests/zoom/run.sh "$LUMA_TEST_SERIAL"` with the authorized A55 connected and unlocked (after exporting `LUMA_TEST_SERIAL`). Keep the camera foregrounded for the whole test.
