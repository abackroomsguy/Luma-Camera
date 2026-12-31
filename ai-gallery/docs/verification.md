# Verification on the Galaxy A55 and desktop GPU

## Android

The optimized APK built with R8, passed APK Signature Scheme v2 verification and installed as `studio.luma.gallery` on Samsung SM-A556B, SDK 37. All seven gallery JVM regression tests passed (color grading and M43 marker guards). The separate A55 editor probe exported JPEG, PNG and WebP, checked orientation, dimensions and EXIF, and matched the original SHA-256 after each export. A 24 MP rotated chart verified tiled viewer alignment on the phone with an average sampled RGB difference of 1.33 out of 255 at native scale. [Editor measurements](editor.md)

The initial development build showed 78 janky frames in 99 during cold scrolling. The signed performance build, using MediaStore thumbnails and bounded prefetch, rendered 670 frames during eight upward swipes with 26 classified as janky and two missed vsyncs. Median frame time was 8 ms, p90 13 ms and p95 16 ms. Android reported the 120 Hz display mode. This workload exceeded the 8.33 ms frame budget on some frames. Build optimization, cache state and device workload also influence these measurements. [Release frame timings](a55-grid-release.json) · [Earlier optimized run](a55-grid.json)

## Remote access and integrity

The physical A55 paired over pinned HTTPS. Its real WorkManager queue uploaded a generated JPEG, received WebSocket progress, saved the PNG and JSON sidecar and preserved the original SHA-256. A phone-initiated balanced SUPIR job on a 271 × 193 fixture took 52.26 seconds of desktop processing. A separate instrumentation package checked rejection of an incorrect fingerprint, automatic address fallback, result dimensions, variant linkage, cancellation and original-file integrity. [Natural transfer](a55-transfer.json) · [Phone-initiated SUPIR](a55-supir-transfer.json)

The router's public TCP endpoint presented the gallery certificate. A test from the home network via the public hostname resumed a partial upload, submitted a processing job, browsed its results, fetched a thumbnail and PNG, and checked a partial HTTP response against the full file. Unauthenticated library access returned HTTP 401. The A55 could not resolve the router hostname on its current connection. With the numeric public IPv4 address saved under Remote access, the installed app authenticated against the public endpoint. The desktop-results screen also displayed the device's completed jobs and opened a full-resolution SwinIR output. [Phone public-route and viewer check](a55-public-route.json)

The A55 mobile-data probe requested a cellular transport with network-specific sockets and DNS. Android reported that transport unavailable during the test. An off-LAN cellular round trip remains unverified.

Nine desktop service and model tests passed. Coverage includes single-use pairing, per-device isolation, duplicate submission, cancellation before upload, resume across a server restart, checksum comparison, finite job progress, masked regions and HTTP Range. Headless Chromium exercised the actual authenticated dashboard, metrics, installed model list, and comparison images.

## Model measurements

Spandrel timings below are warm medians over three runs on a synthetic 257 × 193 chart. VRAM is peak PyTorch allocator reservation. [Run configuration and cold measurements](../desktop/models/benchmark-results.json)

| Model | Output | Warm time | Peak VRAM |
| --- | --- | ---: | ---: |
| Real-ESRGAN 2× | 514 × 386 | 70 ms | 184 MiB |
| Real-ESRGAN 4× | 1028 × 772 | 112 ms | 542 MiB |
| SwinIR 2× | 514 × 386 | 183 ms | 342 MiB |
| SwinIR color denoiser | 257 × 193 | 370 ms | 634 MiB |

Masked SUPIR used one region on a 385 × 257 synthetic image, seed 92, four sampler steps and CFG 5. All unselected pixels matched the input. Each precision was tested once. The figures include worker startup. NVML sampled the worker process and may miss a transient allocation.

| Precision | Elapsed | Sampled peak |
| --- | ---: | ---: |
| FP16 | 60.90 s | 5.09 GiB |
| BF16 | 36.11 s | 5.19 GiB |
| FP8 E4M3FN UNet weights | 39.59 s | 3.22 GiB |

The desktop decoder read JPEG, PNG, WebP, HEIF, AVIF and the rawpy Canon 40D sRAW fixture. The Canon fixture decoded to 1944 × 1296 RGB with identical input-file hashes before and after the operation. Tests on these fixtures establish pipeline operation. Restoration accuracy for lettering, wildlife, aircraft and distant detail requires separate evaluation on representative originals. [Canon fixture source](https://github.com/letmaik/rawpy/tree/main/test) · [Model details and licenses](../desktop/models/README.md)
