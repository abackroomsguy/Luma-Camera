# Local restoration models

From the repository root, install the camera-independent gallery runtime first, then run `python3 ai-gallery/desktop/models/install.py --reuse desktop/models`. The reuse argument is optional. The installer copies a local checkpoint only after verifying its SHA-256 digest. Missing assets are downloaded directly from the model publishers. The service uses the gallery's copies. Checkpoint hashes and immutable release URLs are in [install.py](install.py).

| Adapter | Native operation | Checkpoint source and terms |
| --- | --- | --- |
| Real-ESRGAN | RRDBNet 2× and 4× GAN upscaling | x2plus v0.2.1, x4plus v0.1.0. Project uses the BSD 3-Clause license. [Real-ESRGAN](https://github.com/xinntao/Real-ESRGAN) |
| SwinIR | Lightweight SwinIR-S 2× classical super-resolution and SwinIR-M color denoising at 1× (training noise σ=15) | Authors’ v0.0 release. Project uses Apache 2.0. [SwinIR](https://github.com/JingyunLiang/SwinIR) |
| SUPIR | v0Q generative restoration conditioned on the original, positive and negative prompts, and an SDXL base | SUPIR's noncommercial terms require permission for commercial use. SDXL carries the CreativeML Open RAIL++-M license. [SUPIR](https://github.com/Fanghua-Yu/SUPIR) · [Kijai FP16 conversion](https://huggingface.co/Kijai/SUPIR_pruned) · [SDXL](https://huggingface.co/stabilityai/stable-diffusion-xl-base-1.0) |

The two deterministic-model families use PyTorch 2.11.0+cu128 and Spandrel 0.4.2. Inference serializes access, runs one GPU tile at a time, and halves tiles after CUDA allocation failure. Each tile has a configurable context border. Output assembly uses ordinary system memory. The PyTorch allocator budget leaves at least 1 GiB of VRAM available. The process can retain the most recently used checkpoint between jobs when caching is enabled.

## Prompt-guided restoration

Run `ai-gallery/desktop/models/install-supir.sh` to install a pinned ComfyUI revision and two hash-verified weight files totaling 9.60 GB. The installer requires Git and uv. Individual downloads are staged before publication. Leave additional space for the Python 3.11 environment and transient outputs. [Native SUPIR integration](https://github.com/Comfy-Org/ComfyUI/pull/13250)

The adapter launches its own offline ComfyUI process on an ephemeral loopback port per job. It uses ComfyUI core nodes, SDXL's CLIP encoders and the user's prompts. Temporary input tiles and rendered images are removed with the job's temporary directory. Sampling accepts independent CFG and denoise strength, a reproducible seed, sampling steps, Euler or DPM++ 2M, and SUPIR fidelity. FP16 is the default. CPU offloading and a configurable VRAM reserve are applied at process startup. Sampling uses overlapped source crops with tiled VAE encoding and decoding. Coordinates and dimensions are preserved through edge padding and output cropping. GPU OOM during tile execution restarts the isolated worker at a smaller tile size. Model weights can still exceed the available memory budget.

Regions are composited onto a fresh copy. Region coordinates range from 0 to 1. Brush width and feather radius use fractions of the shorter image dimension. Zero feathering preserves every pixel outside the selected area at 1×. At higher scales the background uses a Lanczos resize of the original. Each region can provide its own context and text hint. Outputs are labeled generative. A text hint is supplied conditioning and may yield incorrect lettering.

## Verification

Run the following using the gallery service environment from `ai-gallery/desktop`.

```sh
python -m unittest models.test_models
python -m models.benchmark
```

[Measured inference results](benchmark-results.json) use a synthetic 257 × 193 RGB chart with four tiles for a 192-pixel core. Cold measurements include model loading; warm measurements reuse resident weights. The Spandrel peak is the process-local PyTorch allocator reservation. SUPIR uses sampled NVML process allocation and may miss a short-lived high-water mark. Model timings do not include phone transfers or gallery-side PNG encoding.

The RTX 5070 completed regional SUPIR checks with FP16, BF16 and FP8 E4M3FN UNet weight storage. FP8 describes weight storage in this graph. Compute and intermediate tensors may use higher precision. A 385 × 257 synthetic chart, one rectangular region and four sampler steps took 60.90 s in FP16, 36.11 s in BF16 and 39.59 s with FP8 weights. These are individual runs with worker startup and differing filesystem cache conditions. Each verified equality of every unselected pixel. [FP16 run](supir-fp16-results.json) · [BF16 run](supir-bf16-results.json) · [FP8 run](supir-fp8-results.json)
