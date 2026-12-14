---
name: qupath-ci-dl-segmentation
description: Predict QuPath objects with the CI segmentation extension and expose optional measurements to a workflow.
---

# Dl Segmentation

When measurements are enabled, `intensityMethod` defaults to `AUTO`. This uses NumPy for large batches of at least 1024 cells on full-resolution 8-bit images. Use `QUPATH` for native measurements or `PYTHON` to request batching on smaller sets, plain detections and unsigned 16-bit images as well. Unsupported cases stay native. Both routes use the input image channels, QuPath compartments and sample variance. Shape features always use QuPath.

Use `SEGMENTATION` with a model and channel names valid in the input set. Choose the model in the native Prediction window. Workflow predictions use saved area annotations when present, otherwise all Z and T planes. Enable shape and intensity measurements if Analysis consumes these results. Keep training in the Training workspace and reuse the resulting model for prediction.

For nucleus-to-cell expansion set a positive `expansion` with `expansionUnit` set to `um` on calibrated images. Leave `expansionMethod` at `AUTO` unless the user requests one method. Automatic chooses Python when either full-resolution axis exceeds 2048 pixels and QuPath otherwise. The `PYTHON` and `QUPATH` overrides in Advanced settings fix the method for every image. Python needs NumPy and SciPy, including for StarDist-QP expansion. Both methods return QuPath cells with nuclei and respect `maxCellSizeRatio` (default 3).

## Reference

https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/extensions.html#dl-segmentation

- SEGMENTATION (IMAGES → OBJECTS, MEASUREMENTS) https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-segmentation
