---
name: qupath-ci-dl-segmentation
description: Predict QuPath objects with the CI segmentation extension and expose optional measurements to a workflow.
---

# Dl Segmentation

Use `SEGMENTATION` with a model and channel names valid in the input set. Choose the model in the native Prediction window. Workflow predictions use saved area annotations when present, otherwise the first image plane. Enable shape and intensity measurements if Analysis consumes these results. Keep training in the Training workspace and reuse the resulting model for prediction.
