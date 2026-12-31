# Desktop processing

## Installation and operation

Run `desktop/install-arch.sh` from the project directory on an Arch workstation with an NVIDIA driver and `uv`. It installs into `desktop/.venv`, downloads the two pinned model files into `desktop/models`, verifies their hashes and runs a CUDA arithmetic check. The reference measurements below were recorded with an NVIDIA RTX 5070, compute capability 12.0 and PyTorch 2.11.0+cu128. Run `desktop/download-models.py` to verify or reacquire the checkpoints.

Run `desktop/start.sh serve --host <desktop-lan-address>` with an address reachable from the phone (use `127.0.0.1` with an ADB reverse tunnel for USB-only testing). The app uses DNS-SD service type `_vivocam._tcp` and port 8743. It also accepts a manual address. The server binds to the specified interface. Run `desktop/start.sh pair-code` in a second terminal and enter the printed fingerprint and code in the app. Each code lasts five minutes, permits eight attempts and can be redeemed once. The Android client checks the exact certificate digest before sending credentials and stores its token encrypted with an Android Keystore key.

The default state directory is `~/.local/state/a55-camera`. This holds the TLS identity, hashed phone tokens, SQLite job records and temporary job files. Protect and retain this directory to preserve pairing. `desktop/start.sh revoke-all` invalidates saved phone tokens and pending codes. `A55_STATE`, `A55_HOST`, `A55_PORT` and `A55_MODELS` override defaults. Generated results and abandoned partial transfers expire after 24 hours. Original frames are retained on the phone and removed from the server after processing. Reopening the app resumes its on-device queue.

The optional [user service](a55-camera.service) is provided for login startup. Copy it to `~/.config/systemd/user/a55-camera.service` and create `~/.config/a55-camera/service.env` with two lines:

```ini
A55_DESKTOP=/absolute/path/to/checkout/desktop
A55_HOST=<desktop-lan-address>
```

Then run `systemctl --user daemon-reload` and `systemctl --user enable --now a55-camera.service`. The user service uses the same default state. Inspect logs with `journalctl --user -u a55-camera.service`.

## Pipeline

The desktop applies EXIF orientation, a centered digital crop and blur scoring. NATURAL and EXTREME burst processing use phase correlation for subpixel translation, reject poor matches, and weight the aligned frames by pixel agreement with the sharpest reference. For cropped bursts small enough for a finer grid, fusion samples the aligned originals onto a 2× grid. It uses edge-preserving denoising, optional bounded deconvolution, a neural restoration stage, unsharp masking, optional color balancing and JPEG encoding. JPEG dimensions match the upright full-resolution input. Moving/occluded regions lean on the reference frame. Large rotations, tracked subjects moving independently across a background, rolling shutter and atmospheric turbulence can still defeat the registration. Aircraft, wildlife and star-specific image quality have not been independently measured.

| Mode | Default processing | Output label |
|---|---|---|
| OFF | Native center crop and interpolation on phone. Desktop API also supports this mode. | Conventional digital crop |
| NATURAL | SwinIR x2 blended at 32% into the restored base. Multi-frame fusion when suitable frames are supplied. | Enhanced, with model and frame counts |
| EXTREME | RealESRGAN x2plus blended at 85%. SwinIR can also be explicitly selected. | GAN output is marked generative in EXIF |

The service serializes inference, keeps the selected model resident and frees the previous model before switching. Tiling uses overlapping margins, crops them before composing the result, and reduces tile size after CUDA allocation failure. The PyTorch path uses FP16 for Real-ESRGAN and FP32 for the SwinIR descriptor. Use `desktop/enable-tensorrt.sh` to build a local FP16 TensorRT engine for Real-ESRGAN. It tests numeric agreement with the trusted PyTorch checkpoint at three tile sizes before publishing the engine. A matching engine is automatically selected when the model is next loaded. Rebuild the engine after a GPU or TensorRT change. BasicVSR++ and SUPIR are outside the implemented model set. [Real-ESRGAN](https://github.com/xinntao/Real-ESRGAN) · [SwinIR](https://github.com/JingyunLiang/SwinIR)

## HTTP and WebSocket interface

All processing routes require a phone-scoped bearer token over TLS. The phone pins the DER certificate SHA-256 printed on the desktop. Each phone can access its own jobs.

| Operation | Request |
|---|---|
| Pair | `POST /pair` with JSON containing `code`. Returns `token`. |
| Round-trip timing | Authenticated `HEAD /ping`. |
| Start/resume upload | `POST /transfers` with `request_id`, JPEG byte `sizes`, `mode`, `crop` and `model`. Returns idempotent job ID. |
| Find offsets | `GET /transfers/{id}` returns per-frame received byte counts while uploading. |
| Upload bytes | `PUT /transfers/{id}/{frame}?offset=N` with up to 512 KiB. The Android client sends 384 KiB per chunk. An offset conflict requires refreshing offsets. |
| Enqueue complete burst | `POST /transfers/{id}/finish` validates the expected lengths and enqueues once. |
| Single-request compatibility | `POST /jobs` with form fields `mode`, `model`, `crop`, optional `request_id`, repeated JPEG `frames` and optional `deconvolve=1` or `color=1`. |
| Status, cancel, download | `GET /jobs/{id}`, `DELETE /jobs/{id}`, `GET /jobs/{id}/result`. |
| Preview | `WSS /preview?width=256&quality=75&metrics=1`; send a binary JPEG and receive a JSON timing message followed by an enhanced JPEG. Omit metrics for a binary-only reply. |

The server accepts 1–8 JPEGs, up to 40 MiB and 52 megapixels per frame, and 256 MiB per transfer. The app sends original JPEGs. DNG acquisition on capable phones is a local archival path. With a complete upload, jobs can restart from their saved originals after an interrupted desktop process. An interruption during the older single-request upload requires the client to resubmit. Preview uses a one-frame latest buffer, yields to still jobs, and blends only stable pixels with the previous output to limit flicker.

## Reference measurements

In the reproducible 4000×3000 three-frame synthetic burst at a digital crop of 5, PyTorch pipeline times on the second run were **106 ms OFF**, **5.08 s NATURAL** and **1.56 s EXTREME**. These measurements include desktop decoding through JPEG encoding. The fixture has known translations; use real subject bursts to evaluate quality separately. [Raw pipeline benchmark](../docs/evidence/desktop-pipeline.jsonl)

The TLS acceptance test processed a real 4080×3060 camera source, checked the full-resolution JPEG results and EXIF, tested pairing-code replay, cross-domain isolation, duplicate submission, cancellation and burst blur rejection. It exercised the staged upload with TensorRT. The WSS test used seven measured frames after warm-up at 256×192 input and 512×384 output on desktop loopback. Full timings are in the report. [TLS and GPU measurements](../docs/evidence/desktop-gpu.json) · [TensorRT numeric comparisons](../docs/evidence/desktop-tensorrt.json)

Over Wi-Fi a paired SM-A556B submitted three original frames per job. The 5× main-camera burst selected by the user for EXTREME with SwinIR took 8.38 s of desktop processing including model initialization, and produced a 3060×4080 JPEG. A subsequent, more tightly cropped burst on the same model took 733 ms. [Phone job metadata](../docs/evidence/phone-wifi.json)

## Luma Signature photographic development

The existing paired `POST /transfers` accepts `mode="SIGNATURE"`, `model="auto"`,
a `style` and an integer `strength` from 0 to 100. The same options work with
the multipart `POST /jobs` endpoint. Styles are `authentic`, `signature`, `vivid`,
`cinematic`, `portrait`, `night`, `aviation`, and `film`. The client retains its
originals and receives one new full-resolution JPEG. The result carries its
editable recipe, inferred scene, dimensions, and selected capture EXIF. A zero
strength skips development and fusion while retaining the requested digital crop.

Use `desktop/download-models.py` to install the pinned MobileNetV3 Small weights
alongside the two restoration checkpoints. Signature uses its offline CPU
classifier for some object categories and image statistics for luminance, haze,
skin-color and sky estimates. Explicit style choices use the selected recipe.
Statistics-only selection remains available when the weights are absent. The
model label and masks are estimates.

The renderer applies bounded linear-light exposure and white balance, shadow
lift, highlight compression, contrast, restrained color separation, color
noise reduction and texture control. It reduces vibrance and detail changes on
likely skin pixels. Burst inputs are aligned by translation and moving or
mismatched areas stay close to the sharp reference. Where the accepted burst
frames differ in brightness, approximate exposure matching favors usable shadow
or highlight samples. Already clipped detail in every source remains
unrecoverable. This JPEG pipeline produces normal SDR output and performs no
object synthesis, semantic inpainting, RAW development or 10-bit HDR export.

Camera clients share the desktop queue. CUDA work acquires
`$XDG_RUNTIME_DIR/luma-gpu.lock` with a per-user temporary-directory fallback.
Cooperating gallery jobs can use the same lock. GPU waits and still processing
have a ten-minute cooperative deadline checked at progress boundaries. Existing
SwinIR, Real-ESRGAN and WebSocket preview modes continue to use CUDA.
List paired credential IDs with `desktop/start.sh devices` and revoke a single
phone with `desktop/start.sh revoke-device --device ID`. The IDs are derived
from paired credentials and are independent of hardware identifiers.

Reproduce the desktop benchmark with
`desktop/.venv/bin/python desktop/benchmark_signature.py --gpu`. It generates
an exposure-varied burst and verifies full-resolution results and original file
integrity, without reading a personal gallery.
[MobileNetV3 Small model and preprocessing](https://docs.pytorch.org/vision/stable/models/generated/torchvision.models.mobilenet_v3_small.html)

## Desktop development of sensor DNGs

A RAW-capable camera can submit a single retained Bayer DNG through the existing
paired, resumable transfer. Send `mode="RAW"`, `model="auto"`, one byte count
in `sizes`, the digital `crop`, and optionally a `style` and integer `strength`
from 0 to 100. Styles are `natural` (default), `neutral`, `signature`, and
`vivid`. The desktop supports one 96 MiB input with a 52 MP unpacked sensor
limit. Client credentials, owner isolation, byte-offset acknowledgements, queue
and cancellation remain common to RAW and JPEG. The original DNG stays on the
phone. Temporary desktop input is removed after processing. Results use the
existing JPEG download and carry a development recipe in EXIF.

The RAW worker checks the TIFF DNG tag and Bayer sensor IFD before unpacking.
It applies supported calibration maps, repairs explicitly listed bad pixels,
and measures green-plane noise in relatively flat patches when the DNG has no
NoiseProfile. Calibrated noise or the image estimate gates light pre-demosaic
denoising. LibRaw applies black-level correction, camera white balance, AHD
demosaicing, color conversion and highlight blending. The renderer works from
16-bit linear sRGB in floating-point strips through tone mapping and final
sRGB encoding. Digital framing is applied to the developed photograph. The
original DNG retains the available exposure latitude.

The implementation handles Bayer stage-two gain grids and stage-one bad-pixel
point lists. It rejects unsupported mandatory DNG opcodes. Optional opcode
omissions are listed in the result. Missing shading calibration leaves shading
uncorrected. The developer currently accepts one mosaic per job. A fully
saturated photosite carries no recoverable measurement. Results use an 8-bit
SDR JPEG. The installed A55 camera report lists no RAW_SENSOR output on its
routed rear lenses. DNG verification uses a generated calibrated sensor file.

Run the regressions and chart comparison from the repository root.

```sh
(cd desktop && OMP_NUM_THREADS=6 .venv/bin/python -m unittest -q test_server test_signature test_raw)
OMP_NUM_THREADS=6 desktop/.venv/bin/python desktop/benchmark_raw.py --out /tmp/raw-metrics.json --comparison /tmp/raw-comparison.png
```

[Measured chart results](../docs/evidence/raw-chart.json) · [Matched demosaic crops](../docs/evidence/raw-chart-comparison.png) · [LibRaw processing controls](https://letmaik.github.io/rawpy/api/rawpy.Params.html) · [DNG specification](https://helpx.adobe.com/camera-raw/digital-negative.html)

## A55 Zoom studio

Install the updated requirements, existing SwinIR weights and run `desktop/.venv/bin/python desktop/download-zoom-model.py` from the repository root. Start the server on loopback for USB and use a one-use pairing QR. Use a free port and leave the first command running in another terminal if the service is not already active.

```sh
desktop/start.sh serve --host 127.0.0.1 --port 18743
flock -o /tmp/a55-adb.lock adb -s "$LUMA_TEST_SERIAL" reverse --no-rebind tcp:18743 tcp:18743
desktop/start.sh pair-qr --address 127.0.0.1:18743
```

Recreate the reverse tunnel after a USB reconnect. In Settings → Paired desktop, scan the QR. For a Luma main-camera zoom photo in recent shots choose Enhance → Zoom studio → Describe subject. This uploads the first uncropped original over authenticated TLS. SmolVLM examines the full main frame, half the recorded digital crop factor (minimum 1×), and the chosen crop from that exposure. At very high zoom these can contain very few real pixels. The caption may be wrong. Correct it or add context before choosing Restore with SwinIR. This sends the original frame set and note to the paired server. Explicit style words and recognized subjects select a grade. For unresolved notes the model can choose from supported profiles. The note guides grading, without text-to-image synthesis. SwinIR can infer detail. Use Hold for original to compare.

Run `TEST_GUIDED=1 tests/development/run.sh "$LUMA_TEST_SERIAL"` (after exporting `LUMA_TEST_SERIAL` for the authorized SM-A556B) to exercise a generated chart on an isolated client and server. In desktop/ run `LUMA_GPU_TEST=1 .venv/bin/python -m unittest test_zoom_guide test_server test_signature test_raw` for the GPU and regression suite.
