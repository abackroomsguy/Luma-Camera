# Matched still comparison

From the repository root, `tests/quality/run-stock.sh /tmp/stock-comparison.json`
makes a new private reference pair on the authorized A55. The Luma test package
captures a full-size, uncropped original from rear main Camera2 ID 0. It launches
Samsung Camera with ACTION_IMAGE_CAPTURE and grants a temporary URI for one
output file. The runner uses the stock capture shutter and confirm action. It
compares only these two newly created JPEGs and deletes them after the run. Point
the phone at a dedicated stationary chart and keep lighting and position constant.

For explicitly supplied, independently acquired reference captures:

```sh
desktop/.venv/bin/python tests/quality/compare.py stock.jpg luma.jpg --out /tmp/metrics.json --crops /tmp/aligned-crop.png
desktop/.venv/bin/python -m unittest discover -s tests/quality -q
```

The report declines comparisons when the recorded optical focal length,
exposure, aspect ratio, geometric alignment, scene texture, or common local
structure is inadequate. The optional crop aligns both pictures in a single
coordinate space. For accepted pairs, metrics use a common output of at most
1600 pixels on the long edge. Relative flat-region residual and edge energy can
include demosaic texture, sharpening, alignment interpolation and residual
motion. Neither scene serves as a noise-free ground truth. Treat the results
as descriptive image measurements. The app always keeps its original on a
normal camera shutter. The dedicated test removes its own originals.
