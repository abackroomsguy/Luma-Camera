"""Install the pinned SmolVLM image captioner beside the restoration models."""
from pathlib import Path
from huggingface_hub import snapshot_download

snapshot_download("HuggingFaceTB/SmolVLM-500M-Instruct",
                  revision="753c1752602b5e739af7a7fa6947a635051897a3",
                  local_dir=Path(__file__).parent/"models"/"smolvlm",
                  ignore_patterns=["onnx/*"])
