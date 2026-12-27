# CI Deep Learning Segmentation for QuPath 0.7

[QuPath CI catalog and documentation](https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/)

A Java extension with two English-language workspaces under **Extensions → CI Deep Learning Segmentation**. The layout follows the [CI Pixel Classifier](https://github.com/Cellular-Imaging-Amsterdam-UMC/qupath-ci-pixel-classifier). The workflows build on the [QuPath Day 3 lessons](https://github.com/Cellular-Imaging-Amsterdam-UMC/qp-lessons/tree/main/Day3).

| Workspace | Tabs |
| --- | --- |
| Prediction | Cellpose 3.x, Cellpose-SAM 4+, StarDist, StarDist-QP, InstanSeg, Spotiflow |
| Training | Cellpose 3.x, Cellpose-SAM 4+, StarDist, StarDist-QP, InstanSeg, Spotiflow |

## Workflow batches

CI Workflow keeps one Python process per multi-image segmentation step. InstanSeg, StarDist PyTorch, Cellpose and Spotiflow reuse weights between fields. Each field is still read, segmented and saved separately. The process ends after the step or on Stop. StarDist-QP remains a Java backend.

Enable **Replace detections previously created by this step** to rerun a saved workflow. The replacement scope is the combination of workflow name and step ID. It covers tagged detections and cells only. Earlier untagged results, manual objects, annotations and results from renamed workflows remain. Choose unique workflow names. Check the existing project before combining this option with broader cleanup at the input.

## Install

1. Open QuPath 0.7 and install the extension JAR from [Releases](https://github.com/Cellular-Imaging-Amsterdam-UMC/qupath-ci-dl-segmentation/releases). Restart QuPath.
2. For the Python backends, prepare an environment and select their Python executables in **Advanced settings** on the corresponding tabs. The executable is remembered for each engine across both windows. If left blank, the extension uses `python` from QuPath's environment.
3. For StarDist-QP prediction, install the [QuPath StarDist extension](https://github.com/qupath/qupath-extension-stardist) from QuPath's Extension Manager and choose a compatible local model, such as [`dsb2018_heavy_augment.pb`](https://github.com/qupath/models/tree/main/stardist).

The JAR includes the Python backend script. QuPath handles region export, annotation labels, and import of predictions directly. Cellpose and Spotiflow run through their Python packages.

A starting point for a Python 3.11 or 3.12 environment with PyTorch is:

```sh
python -m pip install "cellpose==4.2.1.1" "spotiflow==0.6.5" "cistardist-pytorch==0.4.1" "stardist==0.9.2" onnx "instanseg-torch==0.1.1" seaborn
python -m pip install "cellpose3_legacy @ git+https://github.com/Cellular-Imaging-Amsterdam-UMC/cellpose3_legacy.git@5789ad61c99a9e2fc8ea0a404f92d6ea1a6a9cd1"
python -m pip install "dinov3 @ git+https://github.com/facebookresearch/dinov3.git@6876159a11b4df116f30f667f8c9888617df0751"
```

Cellpose 3 and 4 can share this environment through cellpose3_legacy. The Cellpose 3 tab also accepts a separate environment with Cellpose 3.x installed directly. Choose **Auto**, **CPU**, or **CUDA** in **Advanced settings**. CUDA requires a compatible PyTorch installation. Each engine can use a separate environment.

### Portable installations

The extension recognizes `CELLPOSE_LOCAL_MODELS_PATH`, `STARDIST_LOCAL_MODELS_PATH`, and `SPOTIFLOW_LOCAL_MODELS_PATH` for the lesson model folders. Spotiflow searches both the configured model directory and `SPOTIFLOW_CACHE_DIR` for extracted models. Prediction and fine-tuning load the local `best.pt` and configuration directly. Choose an extracted local folder for Spotiflow prediction and fine-tuning. Standalone Full uses `models/spotiflow`, and Cellpose 3 uses `models/cellpose3`. Set `CI_DL_CELLPOSE_PYTHON` or `CI_DL_SPOTIFLOW_PYTHON` before launching QuPath to supply an initial Python path. A portable install with `QUPATH_BASE` can automatically pick up `PythonEnvs/qupathenv/python.exe`.

## Prediction

Choose a model with **Browse…** or **Presets**. In Prediction and Training, the model label shows a short name. Hover over it to see the full selection. Models that support training from scratch offer that option in **Presets**.

**Presets** and **Model Manager** use descriptive pretrained model names, for example **Cellpose 3 · Yeast, phase contrast** (`yeast_PhC_cp3`) and **InstanSeg · Fluorescence nuclei and cells** (`fluorescence_nuclei_and_cells`). Presets are available when the matching local assets are present. Workflows keep using model IDs or file paths. Cellpose 3 presets include the generalist and nuclei checkpoints, along with the TissueNet, LIVECell, Cellpose, DeepBacs, yeast and bacteria models.

1. Open an image. Select one or more area annotations or TMA cores in the viewer.
2. Open **Prediction**, choose a model tab, then set the model, channel, and downsample. Cellpose supports a built-in model name such as `cyto3` or a model file. Spotiflow supports a built-in 2D model name such as `general` or a model folder.
3. Click **Run prediction**. Watch the log or click **Stop** to cancel. Completed results are added under the original regions.

Cellpose and StarDist produce nucleus detections, expanded cells, or annotations depending on the selected settings. Spotiflow creates `Foci` detections with a probability measurement and adds `Foci: Count` to each parent. Cellpose and StarDist append results on rerun. Spotiflow can replace its own previous detections under the same parents.

In CI Workflow, the segmentation step uses the Z and T coordinates of any saved area annotations. With no saved area annotations it processes the full image on each Z/T plane and adds results on those planes.

Downsample applies to the XY resolution in the selected plane. A downsample of 2 uses half the native width and height. Model thresholds, peak distances, and diameters use the model input resolution. Cell expansion and spot-marker radius use the original image pixel coordinates. For Python prediction the extension reads overlapping XY tiles at the selected sampling, up to 2048 × 2048 pixels including 80 pixels of context per interior edge. It reduces this limit for constrained Java heaps and retries smaller cores after recognized Python allocation errors or InstanSeg rescaling limits, down to 512 pixels. It keeps instances by centroid, filters overlapping duplicates at seams, then expands nuclei on the joined region and measures objects. One model worker is reused. Keep RAM available for the completed object hierarchy. Changing tile context can affect predictions. Compare representative seams and low-signal areas before quantitative use. Training patches and the interactive microSAM tool still use the separate 16.8-megapixel region limit. StarDist-QP uses the QuPath engine's tile processing.

## Training

1. Open a project image and use **Add Training Rectangle** or **Add Validation Rectangle**. The extension places an unlocked rectangle near the current view on the active plane and avoids overlapping existing Training or Validation regions. Drag the rectangle into position with the QuPath Move tool. The default is 256 × 256 image pixels. Change **New rectangle size** on the active model tab to use a different preset and check its dimensions at the current downsample.
2. Use the padlock button to lock all Training and Validation rectangles in the active image before labeling. A closed padlock means all rectangles are locked. An open padlock means one or more are unlocked, or the active image has no rectangles. Click the closed padlock to unlock them together. For one rectangle, select it and use **Objects → Lock… → Toggle selected objects lock**. You can also draw and classify rectangles manually.
3. Label the objects in those rectangles. For Cellpose, draw one area annotation per instance. For Spotiflow, use point annotations (each point is a spot) or use area annotations (each centroid is a spot). Keep training and validation rectangles separate on the same image plane.
4. Creating a **Training** or **Validation** rectangle adds the current project image to the selection while the Training window is open. The **Images** row also lets you add the current image or change the selection manually. The channel selectors use the current selected image or the first selected image. Channel names are matched across all selected images. The toolbar totals use current annotations for open images and saved annotations for closed images. Both splits are required.
5. Open the Cellpose or Spotiflow tab. Enter a new model name and choose a base model to fine-tune, or leave it empty to train from scratch. Set the channel and training parameters, then click **Start training**.

The extension saves successful models under `models/` in the project folder. Cellpose produces a weights file. Spotiflow produces a folder containing the model configuration, weights, and thresholds. Pick this file or folder from the corresponding Prediction tab.

The log streams Python output. Spotiflow reports training and validation loss each epoch. Cellpose reports both on its native validation schedule during training and fills in per-epoch training loss at completion when the installed Cellpose version returns it. The chart starts with a zero baseline, then gradually fits the recent range with padding. Enable **Fit all epochs** to bring earlier values back into view.

Use the chevron in the Training header to collapse or expand the workspace. The training toolbar, selected image and rectangle totals, run status, and Stop button stay visible in the compact view.

### New model formats and training options

- **Cellpose-SAM 4+** fine-tunes a pretrained checkpoint. Choose **Cellpose-SAM v2 · ViT-L** (`cpsam_v2`), **Cellpose-DINO · ViT-L** (`cpdino`) or **Cellpose-DINO Compact · ViT-B** (`cpdino-vitb`). Compatible custom Cellpose 4 weights can also be used. SAM runs at 256 × 256 model pixels. DINO defaults to 384 × 384 and supports other compatible crop sizes. Training starts with a learning rate of 1e-5 and batch size one. [Cellpose model documentation](https://cellpose.readthedocs.io/en/latest/models.html)
- **StarDist** trains or fine-tunes a single-channel PyTorch model. **StarDist-QP** uses the same PyTorch workflow and additionally saves `model.onnx` for the QuPath Prediction tab. Use a local StarDist folder with weights, configuration and thresholds for PyTorch prediction.
- **InstanSeg** predicts nuclei or cells with a local TorchScript model that provides the chosen output. Training produces a single instance target using one to three selected channels. Select `weights.pt` from a previous CI DL InstanSeg run to fine-tune it. Use `instanseg.pt` or its containing model folder for prediction. Enter a pixel size override in Advanced settings when needed.
- Portable launchers can set `CELLPOSE3_LEGACY_LOCAL_MODELS_PATH`, `CELLPOSE_LOCAL_MODELS_PATH` for Cellpose 4, `CI_DL_STARDIST_MODELS` for PyTorch, `STARDIST_LOCAL_MODELS_PATH` for QuPath, and `CI_DL_INSTANSEG_MODELS` to expose local presets.

## Model Manager

Open **Extensions → CI Deep Learning Segmentation → Model Manager**, or open it from a method's **Presets** menu. Select a method on the left, filter by library, or search model names, versions, notes and preset names. Use **Import model…** to copy a checkpoint or model folder into a library, or register its existing location. Model details include source, version, notes, favorite status and saved presets.

- **Project** travels with the QuPath project when models are stored in its model folder. CI DL registers successful training runs here.
- **My library** is available across projects in the current QuPath user profile.
- **Shared** uses a folder selected with **Shared folder…**. Choose a team folder and use **Copy to → Shared** to publish the model files and its presets into that folder. Colleagues can select the same location in their own Model Manager.
- **Move to** transfers a trained model owned by its source library. QuPath verifies the destination copy before removing the original. If another library entry points to the same files, use **Copy to** or remove the other reference first.

Select a model and use **New preset…** to create named Prediction or Training settings for that method, including channel selection, resolution and the relevant inference or learning parameters. Use **Presets → Save as preset…** to capture the active tab's settings. Apply a saved preset from the manager or the method's **Presets** menu. The channel pickers show the colors from the image metadata. For a shared project, open a representative image before setting the channel mapping.

## Compare models

1. Open a test image and select one or more area annotations or TMA cores. For scoring, label the reference instances **Ground truth** inside fully labeled test regions.
2. Choose a pretrained or trained model on a Prediction tab and click **Set A** in **Compare models**. Choose the other model and click **Set B**. The two slots retain their own model and prediction settings.
3. Click **Compare**. Drag the divider in the viewer or move the **A/B** slider to see A in teal and B in orange. You can also show both contours together or show only one model. **Clear preview** removes the temporary contours.
4. Review object counts and runtime. For regions with reference annotations, scoring reports object F1 from single matches at IoU ≥ 0.5, missed and extra detections, and split and merge counts. Use test images held out from training.

## µSAM annotation

Install extra backends in the Python environment that QuPath uses:

```sh
python -m pip install "micro-sam==1.8.14"
```

- **µSAM quick annotation.** Enable **µSAM** from the Training toolbar or open **µSAM annotation…** from the extension menu. Alt-click inside an object to add its outline directly as an editable QuPath area annotation. Each click starts a separate annotation on the active image plane. Choose an image channel or RGB. Use **Presets** to choose the light microscopy ViT-B or ViT-Tiny model. The portable bundle includes both checkpoints. **Browse…** opens other compatible µSAM checkpoints. When enabled, µSAM loads the model and prepares the area at the center of the viewer. Channel changes prepare the new input with the model already loaded. µSAM can reuse the most recent image-area embeddings when returning to a previous channel. Change the Python executable under **Advanced settings**.

ViT-Tiny requires [MobileSAM](https://github.com/ChaoningZhang/MobileSAM). Install it in the same Python environment with `python -m pip install "mobile-sam @ git+https://github.com/ChaoningZhang/MobileSAM.git@f706ad9c4eb7f219c00d9050e46328518ffb65d2"`. The light microscopy weights are listed in the [µSAM documentation](https://computational-cell-analytics.github.io/micro-sam/).

## Build

Requires Java 25. Run `./gradlew build` on macOS or Linux, or `.\gradlew.bat build` on Windows. The extension JAR is written to `build/libs/`.

## License

GPL-3.0-or-later. See [LICENSE](LICENSE) and [THIRD-PARTY-NOTICES.txt](THIRD-PARTY-NOTICES.txt).

## CI Workflow

CI Workflow uses the extension's processing settings and runs the step on the
complete set of images routed to it. Install the workflow extension alongside
this build to use the step. [CI Workflow](https://github.com/Cellular-Imaging-Amsterdam-UMC/qupath-ci-workflow)

## Measurements and cell expansion

Every prediction method adds shape and intensity measurements by default.
Spotiflow also preserves its spot probability and counts.

**Advanced settings → Intensity measurement method** defaults to **Automatic**.
For 256 or more eligible 16-bit objects it uses **Fast histogram**.
For 1,024 or more cell detections on an 8-bit image at downsample 1, the
extension batches channel samples in Python. It reads complete objects across
tile boundaries using the same ImageJ masks as QuPath. A missing Python
runtime or failed automatic exchange falls back to native measurements and
is logged. **QuPath** keeps native measurements for all predictions.
**Python** can also process smaller batches, plain detections and unsigned
16-bit data. These calculations need NumPy in the selected Python executable.
Annotations, resampled data, other pixel types, objects wider or taller than
512 pixels, duplicate channel names and legacy naming use QuPath.

The six values are mean, median, minimum, maximum, sample standard deviation
and sample variance. The sample statistics use n − 1 for two or more pixels,
zero for one and missing values for empty compartments. The implementation
adapts CI Segmentation’s masked intensity measurements to QuPath conventions.
QuPath computes shape features in both modes. See the
[measurement guide](https://cellular-imaging-amsterdam-umc.github.io/qupath-ci-catalog/measurements.html)
for channels, compartments, units and worked examples.

Cell expansion uses micrometers with the X and Y pixel sizes applied
separately. Before an expansion run, both axes must be calibrated and
within 0.001–2.0 µm per pixel. A workflow preflights the entire image set
before starting model inference. Correct metadata in **CI Tools → Calibration**.
Stored presets and workflow settings that predate physical expansion retain
their legacy pixel values. Editing a workflow step in a calibrated image
converts its stored legacy value for display in micrometers.

**Advanced settings → Cell expansion method** defaults to **Automatic**.
With a positive expansion distance, the extension uses Python if the original
image width **or** height exceeds 2048 pixels. At 2048 × 2048 or smaller it
uses QuPath. The decision is per image, independent of the selected area and
downsample. Choose **QuPath** or **Python** to fix the method for an entire
experiment. Presets and workflow steps remember the selection. Older settings
use Automatic. The run log identifies the method for each image.

Python needs NumPy and SciPy in the engine's interpreter. For StarDist-QP,
set **Python for cell expansion** in Advanced settings if needed. Standalone
Full supplies these packages. The Python method assigns pixels to the nearest
nucleus within the requested distance using the calibrated Euclidean distance
transform from [CI Segmentation](https://github.com/Cellular-Imaging-Amsterdam-UMC/cisegmentation).
It processes overlapping 512-pixel tiles and joins each label before tracing.
Both methods produce QuPath cell detections with their original nucleus.
Pixel-based boundaries can differ from QuPath's vector expansion, especially
between nearby nuclei. Use a fixed method for directly comparable boundaries.

Set **Maximum cell size (× nucleus)** in **Advanced settings** to cap the
expanded boundary relative to the nucleus outline. The default of **3×**
scales the linear dimensions of the outline. The requested distance, the
prediction region and neighboring cells can further limit the resulting cell.
The cap applies to nucleus expansion in Cellpose 3, Cellpose-SAM, StarDist,
StarDist-QP and InstanSeg. InstanSeg's native **Cells** output and Spotiflow's
spot markers use their own boundaries. Saved presets and workflows can store
the ratio, and a missing ratio uses 3×.

## Workflow review in 0.4.17

CI Workflow records segmentation-metrics.json in the step folder with per-frame detection counts and elapsed seconds for opening image data, prediction including expansion, measurements and saving. Prediction includes pixel reads by the backend. CI Workflow 0.1.45 displays this breakdown in Inspect. Zero detections can be a valid result.

## Batch processing in 0.4.18

In Advanced settings, choose Fast histogram (intensityMethod HISTOGRAM) to compute all six statistics for eligible full-resolution unsigned 8-bit and 16-bit cells or detections in Java. Automatic selects it from 256 eligible 16-bit objects. The existing 8-bit Automatic rule and explicit Python and QuPath choices remain available. The pixel masks, pixel compartments and sample variance convention match the batched Python route. Shape measurements use QuPath.

On a multi-image workflow the CPU can measure a detached field while the same model worker processes the next field. This is limited to eligible histogram tasks, single-plane images up to 2048 pixels per side with at most 16 channels, at least 2 GiB Java heap and a device other than explicit CPU. At most two fields are in flight. Results are saved in input order. Use the JVM property qupath.ci.serialFields=true for a serial comparison.

For Python StarDist, CUDA uses deterministic cuDNN selection. A single-pixel instance or an instance filling at least 90% of a patch triggers verification. Two predictions must agree pixel for pixel in at most three attempts. A repeatable small object is preserved. If the predictions disagree or repeatedly contain non-finite polygon data, the step stops without accepting that mask. This check is independent of the tile overlap used for large inputs.
