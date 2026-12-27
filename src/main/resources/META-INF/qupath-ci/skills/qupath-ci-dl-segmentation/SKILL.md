---
name: qupath-ci-dl-segmentation
description: Predict QuPath objects with the CI segmentation extension and expose optional measurements to a workflow.
---

# Dl Segmentation

When measurements are enabled, `intensityMethod` defaults to `AUTO`. This uses HISTOGRAM for at least 256 eligible 16-bit objects and NumPy for large batches of at least 1024 cells on full-resolution 8-bit images. Use `QUPATH` for native measurements or `PYTHON` to request batching on smaller sets, plain detections and unsigned 16-bit images as well. Unsupported cases stay native. Both routes use the input image channels, QuPath compartments and sample variance. Shape features always use QuPath.

Use `SEGMENTATION` with a model and channel names valid in the input set. Choose the model in the native Prediction window. Workflow predictions use saved area annotations when present, otherwise all Z and T planes. Enable shape and intensity measurements if Analysis consumes these results. Keep training in the Training workspace and reuse the resulting model for prediction.

For nucleus-to-cell expansion set a positive `expansion` with `expansionUnit` set to `um` on calibrated images. Leave `expansionMethod` at `AUTO` unless the user requests one method. Automatic chooses Python when either full-resolution axis exceeds 2048 pixels and QuPath otherwise. The `PYTHON` and `QUPATH` overrides in Advanced settings fix the method for every image. Python needs NumPy and SciPy, including for StarDist-QP expansion. Both methods return QuPath cells with nuclei and respect `maxCellSizeRatio` (default 3).

When running multiple images in one SEGMENTATION step, the workflow loads one model into a step-local Python worker. Keep the same interpreter, device and model for all images in the step. Separate steps use different workers. Use optional `replacePrevious: true` only when replacing earlier tagged detections and cells of the same workflow name and step ID is intended. This does not clear unrelated objects. A workflow with two segmentation steps can send both OBJECTS outputs to EXTRA_MEASUREMENTS for assignment. Select cell expansion for the target branch and keep the child branch as detections.

## Reference

https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/extensions.html#dl-segmentation

- SEGMENTATION (IMAGES → OBJECTS, MEASUREMENTS) https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/workflow.html#step-segmentation

Python batch predictions use automatic overlapping XY tiles up to 2048 × 2048 including context. Repeated allocation errors can reduce the size to 512. No manual tiling annotations or cleanup script are needed. Check the original calibration and object measurements.

## Workflow review in 0.4.17

CI Workflow records segmentation-metrics.json in the step folder with per-frame detection counts and elapsed seconds for opening image data, prediction including expansion, measurements and saving. Prediction includes pixel reads by the backend. CI Workflow 0.1.45 displays this breakdown in Inspect. Zero detections can be a valid result.

## Batch processing in 0.4.18

In Advanced settings, choose Fast histogram (intensityMethod HISTOGRAM) to compute all six statistics for eligible full-resolution unsigned 8-bit and 16-bit cells or detections in Java. Automatic selects it from 256 eligible 16-bit objects. The existing 8-bit Automatic rule and explicit Python and QuPath choices remain available. The pixel masks, pixel compartments and sample variance convention match the batched Python route. Shape measurements use QuPath.

On a multi-image workflow the CPU can measure a detached field while the same model worker processes the next field. This is limited to eligible histogram tasks, single-plane images up to 2048 pixels per side with at most 16 channels, at least 2 GiB Java heap and a device other than explicit CPU. At most two fields are in flight. Results are saved in input order. Use the JVM property qupath.ci.serialFields=true for a serial comparison.

For Python StarDist, CUDA uses deterministic cuDNN selection. A single-pixel instance or an instance filling at least 90% of a patch triggers verification. Two predictions must agree pixel for pixel in at most three attempts. A repeatable small object is preserved. If the predictions disagree or repeatedly contain non-finite polygon data, the step stops without accepting that mask. This check is independent of the tile overlap used for large inputs.
