"""One exposure, three nested views. No generated image pixels."""
from functools import lru_cache
from pathlib import Path
from PIL import Image, ImageOps

@lru_cache(maxsize=1)
def load_model(directory):
    import torch
    from transformers import AutoProcessor, AutoModelForImageTextToText
    processor = AutoProcessor.from_pretrained(directory, local_files_only=True)
    model = AutoModelForImageTextToText.from_pretrained(
        directory, local_files_only=True, dtype=torch.float16, attn_implementation="sdpa")
    return processor, model.eval().to("cuda")


def views(source, crop):
    with Image.open(source) as image:
        if image.format != "JPEG" or image.width * image.height > 64_000_000:
            raise ValueError("Expected a sensor JPEG up to 64 MP")
        frame = ImageOps.exif_transpose(image).convert("RGB")
    result = []
    for scale in (1, max(1, crop / 2), crop):
        w, h = max(1, round(frame.width / scale)), max(1, round(frame.height / scale))
        x, y = (frame.width-w)//2, (frame.height-h)//2
        patch = frame.crop((x,y,x+w,y+h))
        patch.thumbnail((512,512), Image.Resampling.LANCZOS)
        result.append(ImageOps.pad(patch,(384,384), color=(96,96,96)))
    return result


def describe(source, crop, models, guidance=None):
    import torch
    images = views(source,crop)
    processor, model = load_model(Path(models)/"smolvlm")
    question = ("These are the full scene, intermediate zoom and final zoom of one photo. "
                "Briefly describe the central subject in the final view and its surroundings. "
                "Mention uncertainty when details are blurred. Do not guess names or text.")
    if guidance:
        question = ("Choose the best photo processing style for the center of the last image. "
                    "The photographer says: " + guidance +
                    ". Reply with one word from: aviation, night, portrait, vivid, cinematic, film, authentic, signature.")
    content = [{"type":"image"} for _ in images] + [{"type":"text","text":question}]
    prompt = processor.apply_chat_template([{"role":"user","content":content}],add_generation_prompt=True)
    inputs = processor(text=prompt, images=images, return_tensors="pt")
    inputs = inputs.to("cuda", dtype=torch.float16)
    with torch.inference_mode():
        output = model.generate(**inputs, max_new_tokens=8 if guidance else 65, do_sample=False)
    return processor.decode(output[0,inputs.input_ids.shape[1]:],skip_special_tokens=True).strip()
