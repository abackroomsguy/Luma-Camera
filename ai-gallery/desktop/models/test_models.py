import unittest
from unittest.mock import patch
from PIL import Image
from . import prompts
from .supir import mask_for, workflow


class ModelsTest(unittest.TestCase):
    def test_prompts(self):
        positive, negative = prompts({})
        self.assertNotIn("text reading", positive)
        self.assertNotIn(",,", positive)
        self.assertIn("garbled text", negative)
        self.assertIn('text reading "EOS R50"', prompts({"text_hint": " EOS R50 "})[0])
        self.assertEqual(
            prompts({"positive_prompt": "Custom", "negative_prompt": ""}),
            ("Custom", ""),
        )

    def test_mask(self):
        region = {
            "shapes": [
                {"tool": "rectangle", "points": [[0.8, 0.8], [0.2, 0.2]]},
                {"tool": "eraser", "width": 0.1, "points": [[0.5, 0.4], [0.5, 0.6]]},
            ],
            "feather": 0,
        }
        mask = mask_for((101, 101), region)
        self.assertEqual(mask.getbbox(), (20, 20, 81, 81))
        self.assertEqual(mask.getpixel((50, 50)), 0)
        self.assertEqual(mask.getpixel((35, 35)), 255)

    def test_workflow(self):
        graph = workflow(
            "test.png",
            dict(
                tile_size=512,
                steps=12,
                guidance_scale=5,
                strength=0.75,
                sampler="dpmpp_2m",
            ),
            77,
        )
        self.assertEqual(graph["8"]["inputs"]["seed"], 77)
        self.assertEqual(graph["8"]["inputs"]["denoise"], 0.75)
        self.assertEqual(graph["4"]["class_type"], "SUPIRApply")
        self.assertNotIn("LLaVA", str(graph))
