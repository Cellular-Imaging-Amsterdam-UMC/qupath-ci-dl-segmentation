"""Run the model APIs for a single QuPath job."""
from collections import OrderedDict
import importlib
import inspect
import json
import logging
import math
import os
import re
import struct
import sys
from importlib.metadata import PackageNotFoundError, version
from pathlib import Path

import numpy as np


def report_loss(epoch, train=None, validation=None):
    def value(number):
        return "-" if number is None or not math.isfinite(float(number)) else f"{float(number):.9g}"

    # Lightning may leave a progress bar line open on stdout.
    print(f"\nCI_LOSS\t{epoch}\t{value(train)}\t{value(validation)}", flush=True)


def load_image(patch, config):
    data = np.fromfile(patch["image"], dtype="<f4")
    data = data.reshape(patch["height"], patch["width"], patch["channels"])
    if not np.isfinite(data).all():
        raise ValueError(f"Image patch {Path(patch['image']).name} contains non-finite intensities.")
    if config.get("mean") or config.get("gaussian"):
        from scipy.ndimage import gaussian_filter, uniform_filter

        if config.get("mean"):
            size = 2 * config["mean"] + 1
            data = uniform_filter(data, size=(size, size, 1))
        if config.get("gaussian"):
            sigma = config["gaussian"]
            data = gaussian_filter(data, sigma=(sigma, sigma, 0))
    return data


def select_device(requested):
    import torch

    if requested == "cuda" and not torch.cuda.is_available():
        raise RuntimeError("CUDA was requested, but it is unavailable in this Python environment.")
    if requested != "auto":
        return requested
    if torch.cuda.is_available():
        return "cuda"
    if torch.backends.mps.is_available():
        return "mps"
    return "cpu"


def cellpose_api(sam):
    if sam:
        installed = version("cellpose")
        if int(installed.split(".", 1)[0]) < 4:
            raise RuntimeError(f"Cellpose 4 or newer is required. This environment has Cellpose {installed}.")
        return "cellpose", installed
    try:
        return "cellpose3_legacy", version("cellpose3_legacy")
    except PackageNotFoundError:
        installed = version("cellpose")
        if installed.split(".", 1)[0] != "3":
            raise RuntimeError("Install cellpose3_legacy to use Cellpose 3 alongside Cellpose 4.")
        return "cellpose", installed


def cellpose_model(config, device, module, installed, sam):
    import torch

    models = importlib.import_module(f"{module}.models")
    name = config["model"]
    opts = {"gpu": device == "cuda", "device": torch.device(device)}
    if sam:
        if not name:
            raise ValueError("Choose a pretrained SAM or DINO checkpoint for Cellpose 4 fine-tuning.")
        if not Path(name).is_file() and name not in models.MODEL_NAMES:
            raise ValueError(f"Unknown Cellpose 4 model or checkpoint: {name}")
        opts["pretrained_model"] = name
        if "use_bfloat16" in inspect.signature(models.CellposeModel).parameters:
            opts["use_bfloat16"] = device == "cuda" and config["task"] == "predict"
    elif config["task"] == "train" and not name:
        opts.update(pretrained_model=False, diam_mean=config["diameter"] or 30.0)
    elif Path(name).is_file():
        opts["pretrained_model"] = name
    elif name in models.MODEL_NAMES:
        opts["model_type"] = name
    else:
        raise ValueError(f"Unknown Cellpose 3 model or file: {name}")
    if not sam and "transformer" in Path(name).name.lower():
        opts["backbone"] = "transformer"
    print(f"{module} {installed} · model {name or 'from scratch'} · {device}")
    return models.CellposeModel(**opts)


def cellpose_channels(patch):
    return [1, 2] if patch["channels"] == 2 else [0, 0]


_session = None


def step_model(config, device, factory):
    """Reuse weights within one workflow step only. Never cache pixels or masks."""
    if _session is None:
        return factory()
    key = config["engine"], config["model"], str(device)
    if not _session:
        _session[key] = factory()
        print("CI_MODEL_READY", key[0], flush=True)
    if key not in _session:
        raise ValueError("The workflow changed model within a step.")
    return _session[key]


def predict_cellpose(config, device):
    sam = config["engine"] == "cellpose-sam"
    module, installed = cellpose_api(sam)
    model = step_model(config, device, lambda: cellpose_model(config, device, module, installed, sam))
    for index, patch in enumerate(config["patches"], 1):
        print(f"Cellpose region {index} of {len(config['patches'])}")
        data = load_image(patch, config)
        opts = {} if sam else {"channels": cellpose_channels(patch)}
        masks, *_ = model.eval(
            data, channel_axis=-1, do_3D=False, diameter=config["diameter"] or None,
            cellprob_threshold=config.get("threshold", 0), flow_threshold=config["flow_threshold"], **opts,
        )
        save_instances(patch, masks)


def train_cellpose(config, device):
    sam = config["engine"] == "cellpose-sam"
    module, installed = cellpose_api(sam)
    train = importlib.import_module(f"{module}.train")
    model = cellpose_model(config, device, module, installed, sam)
    train_images, train_masks, val_images, val_masks = [], [], [], []
    for patch in config["patches"]:
        images, masks = (train_images, train_masks) if patch["split"] == "training" else (val_images, val_masks)
        images.append(load_image(patch, config))
        masks.append(load_mask(patch))

    class CellposeLossHandler(logging.Handler):
        pattern = re.compile(r"^\s*(\d+),\s*train_loss=([^,]+),\s*test_loss=([^,]+)")

        def emit(self, record):
            match = self.pattern.match(record.getMessage())
            if match:
                epoch, training, validation = match.groups()
                report_loss(int(epoch) + 1, float(training), float(validation))

    handler = CellposeLossHandler()
    train.train_logger.addHandler(handler)
    artifact = Path(config["output"])
    try:
        opts = {} if sam else {"channels": cellpose_channels(config["patches"][0])}
        if "bsize" in inspect.signature(train.train_seg).parameters:
            if sam:
                backbone = getattr(model.net, "backbone", "sam_vitl")
                crop = config["crop"] or (384 if backbone.startswith("dino") else 256)
                if (backbone.startswith("dino") and (crop < 32 or crop % 16)) or (
                    not backbone.startswith("dino") and crop != 256
                ):
                    raise ValueError("SAM requires 256 px crops. DINO requires a multiple of 16 of at least 32 px.")
                opts["bsize"] = crop
                print(f"Fine-tuning {backbone} with {crop} × {crop} px crops.")
            else:
                opts["bsize"] = config["crop"]
        result = train.train_seg(
            model.net, train_data=train_images, train_labels=train_masks, test_data=val_images,
            test_labels=val_masks, channel_axis=-1,
            n_epochs=config["epochs"], batch_size=config["batch_size"], learning_rate=config["learning_rate"],
            min_train_masks=config["minimum_masks"], save_path=artifact.parent, model_name=config["name"],
            **opts,
        )
    finally:
        train.train_logger.removeHandler(handler)
    if isinstance(result, (tuple, list)):
        model_path, train_history, *_ = result
        if hasattr(train_history, "__iter__"):
            for epoch, loss in enumerate(train_history, 1):
                report_loss(epoch, train=loss)
    else:
        model_path = result
    Path(model_path).replace(artifact)


def local_spotiflow_model(name):
    path = Path(name)
    if path.is_dir():
        return path
    if path.name != name:
        return None

    for variable in ("SPOTIFLOW_LOCAL_MODELS_PATH", "SPOTIFLOW_CACHE_DIR", "QUPATH_BASE"):
        value = os.environ.get(variable)
        if not value:
            continue
        root = Path(value)
        roots = (root / "models" / "spotiflow", root / "spotiflow_models") if variable == "QUPATH_BASE" else (root,)
        for cache in roots:
            for folder in (cache / name, cache / "models" / name):
                if (folder / "config.yaml").is_file() and (folder / "best.pt").is_file():
                    return folder

    folder = Path.home() / ".spotiflow" / "models" / name
    if (folder / "config.yaml").is_file() and (folder / "best.pt").is_file():
        return folder
    return None


def spotiflow_model(config, device):
    from spotiflow.model import Spotiflow

    name = config["model"]
    if not name:
        from spotiflow.model.config import SpotiflowModelConfig

        model = Spotiflow(SpotiflowModelConfig(sigma=config["sigma"]))
    else:
        local = local_spotiflow_model(name)
        inference = config["task"] == "predict"
        if local is None:
            raise FileNotFoundError(f"Local Spotiflow model not found: {name}. Choose an extracted folder containing config.yaml and best.pt.")
        model = Spotiflow.from_folder(str(local), which="best", map_location=device, inference_mode=inference)
    if model.config.is_3d or model.config.in_channels != 1 or model.config.out_channels != 1:
        raise ValueError("Choose a single-channel, single-class 2D Spotiflow model.")
    print(f"Spotiflow {version('spotiflow')} · model {name or 'from scratch'} · {device}")
    return model


def predict_spotiflow(config, device):
    model = step_model(config, device, lambda: spotiflow_model(config, device))
    for index, patch in enumerate(config["patches"], 1):
        print(f"Spotiflow region {index} of {len(config['patches'])}")
        points, details = model.predict(
            load_image(patch, config)[..., 0], prob_thresh=config.get("threshold"), device=device,
            min_distance=config["min_distance"], exclude_border=config["exclude_border"],
        )
        np.savetxt(patch["target"], np.column_stack((points, details.prob)), fmt="%.9g", delimiter="\t")
        print(f"Spotiflow returned {len(points)} spot(s).")


def load_points(path):
    rows = Path(path).read_text(encoding="utf-8").splitlines()
    return np.asarray([line.split() for line in rows], dtype=np.float32).reshape(-1, 2)


def train_spotiflow(config, device):
    from spotiflow.model import spotiflow as api

    model = spotiflow_model(config, device)
    train_images, train_points, val_images, val_points = [], [], [], []
    for patch in config["patches"]:
        images, points = (train_images, train_points) if patch["split"] == "training" else (val_images, val_points)
        images.append(load_image(patch, config)[..., 0])
        points.append(load_points(patch["target"]))
    if not any(len(points) for points in train_points) or not any(len(points) for points in val_points):
        raise ValueError("Spotiflow requires at least one labeled spot in both splits.")
    min_size = 2 ** model.config.levels * max(model.config.grid)
    if min(min(image.shape) for image in train_images + val_images) < min_size:
        raise ValueError(f"This Spotiflow model requires patches at least {min_size} px wide and high.")

    class LossCallback(api.pl.Callback):
        def on_train_epoch_end(self, trainer, module):
            metrics = trainer.callback_metrics
            report_loss(trainer.current_epoch + 1, metrics.get("train_loss"), metrics.get("val_loss"))

    # Spotiflow's checkpoint callback expects a Lightning logger for its metrics.
    metrics_logger = api.pl.loggers.CSVLogger(save_dir=str(Path(config["output"]).parent), name="metrics")
    model.fit(
        train_images, train_points, val_images, val_points, save_dir=config["output"],
        train_config={
            "num_epochs": config["epochs"], "lr": config["learning_rate"],
            "batch_size": min(config["batch_size"], len(train_images)), "crop_size": config["crop"],
        },
        device="gpu" if device == "cuda" else device, callbacks=[LossCallback()],
        logger=metrics_logger, num_workers=0, default_root_dir=config["output"],
    )



def load_mask(patch):
    return np.fromfile(patch["target"], dtype="<i4").reshape(patch["height"], patch["width"])


def save_instances(patch, masks):
    masks = np.asarray(masks, dtype="<i4")
    if masks.shape != (patch["height"], patch["width"]):
        raise ValueError(f"Expected a 2D instance mask for {patch['width']} × {patch['height']} pixels, got {masks.shape}.")
    masks.tofile(patch["target"])
    print(f"Returned {np.unique(masks[masks > 0]).size} instance(s).")


def patch_pixel_size(patch, config):
    return config.get("pixel_size") or patch.get("pixelSize")


def verified_stardist(predict, shape):
    """Require pixel agreement on anomalous masks, without deleting small objects."""
    candidates = []
    for attempt in range(3):
        mask, details = predict()
        if mask.shape != shape or mask.dtype.kind not in "iu" or np.any(mask < 0):
            raise ValueError("Invalid StarDist label image")
        if not all(np.isfinite(details[key]).all() for key in ("prob", "dist") if key in details):
            print("StarDist verification: non-finite polygon, repeating inference.", flush=True)
            continue
        if attempt == 0:
            _, counts = np.unique(mask[mask > 0], return_counts=True)
            if not len(counts) or (counts.min() > 1 and counts.max() < mask.size * .90):
                return mask
            print("StarDist verification: single-pixel or near-field-sized instance. Rechecking.", flush=True)
        for previous in candidates:
            if np.array_equal(mask, previous):
                print(f"StarDist verification: confirmed mask after {attempt + 1} predictions.", flush=True)
                return mask
        candidates.append(mask.copy())
    raise RuntimeError("StarDist predictions disagree. No verified mask for this image. Check the image and device.")


def predict_stardist(config, device):
    from cistardist_pytorch import StarDist2D

    if str(device).startswith("cuda"):
        import torch
        # The worker is dedicated to one model and step. Keep its numerical precision.
        torch.backends.cudnn.benchmark = False
        torch.backends.cudnn.deterministic = True
    model = step_model(config, device, lambda: StarDist2D.from_folder(config["model"], device=device))
    print(f"StarDist PyTorch · {config['model']} · {device}")
    for index, patch in enumerate(config["patches"], 1):
        print(f"StarDist region {index} of {len(config['patches'])}")
        data = load_image(patch, config)[..., 0]
        labels = verified_stardist(
            lambda: model.predict_instances(data, prob_thresh=config.get("threshold"), nms_thresh=config.get("nms")),
            data.shape,
        )
        save_instances(patch, labels)


def predict_instanseg(config, device):
    import torch
    from instanseg import InstanSeg

    path = Path(config["model"])
    if path.is_dir():
        path /= "instanseg.pt"
    if not path.is_file():
        raise FileNotFoundError("Choose a local InstanSeg model folder or instanseg.pt file.")
    def create():
        script = torch.jit.load(str(path), map_location="cpu")
        return script, InstanSeg(script, device=device, verbosity=0)

    script, model = step_model(config, device, create)
    cells = config.get("cells", False)
    if cells and not script.cells_and_nuclei:
        raise ValueError("Choose an InstanSeg model with a cell output for the Cells target.")
    target = "cells" if cells else "nuclei"
    print(f"InstanSeg · {path} · {target} · {device}")
    for index, patch in enumerate(config["patches"], 1):
        print(f"InstanSeg region {index} of {len(config['patches'])}")
        data = np.moveaxis(load_image(patch, config), -1, 0)
        pixel_size = patch_pixel_size(patch, config)
        if pixel_size is None:
            print("Image has no pixel calibration. Evaluating at the model's native scale.")
        else:
            factor = pixel_size / float(script.pixel_size)
            if np.prod(np.maximum(1, np.ceil(np.array(data.shape[-2:]) * factor))) > 2**24:
                raise ValueError("InstanSeg's rescaled region is too large. Use a smaller region or increase downsample.")
        with torch.inference_mode():
            result = model.eval_small_image(data, pixel_size=pixel_size, target=target, return_image_tensor=False)
        save_instances(patch, result.cpu().numpy().reshape(patch["height"], patch["width"]))


class MicroSamPredictor:
    def __init__(self, config, device):
        from micro_sam.util import get_sam_model

        weights = config["model"] or None
        if weights and not Path(weights).is_file():
            raise FileNotFoundError("Choose an accessible µSAM checkpoint file.")
        model_type = config.get("model_type", "vit_b_lm")
        print("µSAM · Loading checkpoint", flush=True)
        self.predictor = get_sam_model(model_type=model_type, device=device, checkpoint_path=weights)
        self.embedding_key = None
        self.embeddings = OrderedDict()

    def prepare(self, config):
        import torch
        from micro_sam.util import set_precomputed

        key = config.get("embedding_key")
        key = None if key is None else json.dumps(key)
        if key is not None and self.embedding_key == key:
            return
        with torch.inference_mode():
            if key is not None and key in self.embeddings:
                self.embeddings.move_to_end(key)
                set_precomputed(self.predictor, self.embeddings[key])
            else:
                print("µSAM · Preparing image area", flush=True)
                data = load_image(config["patches"][0], config)
                low, high = np.percentile(data, (1, 99.8), axis=(0, 1))
                normalized = np.uint8(255 * np.clip((data - low) / np.maximum(high - low, 1e-12), 0, 1))
                if data.shape[-1] == 1:
                    normalized = np.repeat(normalized, 3, axis=-1)
                self.predictor.set_image(normalized)
                if key is not None:
                    self.embeddings[key] = {
                        "features": self.predictor.get_image_embedding(),
                        "input_size": self.predictor.input_size,
                        "original_size": self.predictor.original_size,
                    }
                    if len(self.embeddings) > 4:
                        self.embeddings.popitem(last=False)
        self.embedding_key = key

    def predict(self, config):
        import torch
        from scipy.ndimage import label

        self.prepare(config)
        patch = config["patches"][0]
        points = np.array([[item["x"], item["y"]] for item in config["prompts"]], dtype=np.float32)
        labels = np.array([item["label"] for item in config["prompts"]], dtype=np.int32)
        with torch.inference_mode():
            masks, scores, _ = self.predictor.predict(point_coords=points, point_labels=labels, multimask_output=True)
        foreground = points[labels == 1][0]
        x, y = map(int, foreground)
        result = np.zeros(masks.shape[1:], dtype=np.int32)
        if 0 <= x < result.shape[1] and 0 <= y < result.shape[0]:
            for index in np.argsort(scores)[::-1]:
                if masks[index, y, x]:
                    components, _ = label(masks[index])
                    result = components == components[y, x]
                    break
        save_instances(patch, result)


def prompt_microsam(config, device):
    MicroSamPredictor(config, device).predict(config)


def microsam_session():
    predictor = None
    for line in sys.stdin:
        try:
            config = json.loads(line)
            if predictor is None:
                predictor = MicroSamPredictor(config, select_device(config["device"]))
            if config.get("prepare_only"):
                predictor.prepare(config)
            else:
                predictor.predict(config)
            result = {"ok": True}
        except Exception as exc:
            result = {"error": f"{type(exc).__name__}: {exc}"}
        print("CI_MICROSAM\t" + json.dumps(result), flush=True)


def labeled_crop(image, labels, size, rng):
    h, w = labels.shape
    ys, xs = np.nonzero(labels)
    if ys.size == 0:
        raise ValueError("A training region contains no labeled pixels after rescaling.")
    i = rng.integers(ys.size) if rng is not None else ys.size // 2
    y = int(np.clip(ys[i] - size // 2, 0, max(0, h - size)))
    x = int(np.clip(xs[i] - size // 2, 0, max(0, w - size)))
    image = image[y:y+size, x:x+size]
    labels = labels[y:y+size, x:x+size]
    height, width = labels.shape
    pad = ((0, size - height), (0, size - width))
    image = np.pad(image, (*pad, (0, 0)), mode="edge")
    labels = np.pad(labels, pad)
    if rng is not None:
        if rng.random() < 0.5:
            image, labels = image[::-1], labels[::-1]
        if rng.random() < 0.5:
            image, labels = image[:, ::-1], labels[:, ::-1]
    return np.ascontiguousarray(image), np.ascontiguousarray(labels)


def instance_patches(config):
    return [
        (patch, load_image(patch, config), load_mask(patch))
        for patch in config["patches"]
    ]


def optimize_instances(net, optimizer, examples, config, crop, loss_for, best_path):
    import torch

    rng = np.random.default_rng(11)
    training = [(image, labels) for patch, image, labels in examples if patch["split"] == "training"]
    validation = [(image, labels) for patch, image, labels in examples if patch["split"] == "validation"]
    best = math.inf
    batch_size = config["batch_size"]
    for epoch in range(1, config["epochs"] + 1):
        values = []
        for updating, examples in ((True, training), (False, validation)):
            net.train(updating)
            order = rng.permutation(len(examples)) if updating else range(len(examples))
            total = 0.0
            for offset in range(0, len(examples), batch_size):
                indices = order[offset:offset + batch_size]
                pairs = [labeled_crop(*examples[i], crop, rng if updating else None) for i in indices]
                with torch.set_grad_enabled(updating):
                    loss = loss_for(pairs)
                if not torch.isfinite(loss):
                    raise ValueError("Training stopped because the loss was not finite.")
                if updating:
                    optimizer.zero_grad(set_to_none=True)
                    loss.backward()
                    optimizer.step()
                total += loss.item() * len(indices)
            values.append(total / len(examples))
        report_loss(epoch, *values)
        print(f"Epoch {epoch}: training loss={values[0]:.5f}, validation loss={values[1]:.5f}")
        if values[1] < best:
            best = values[1]
            torch.save(net.state_dict(), best_path)


def train_stardist(config, device):
    import torch
    import torch.nn.functional as functional
    from cistardist_pytorch import StarDist2D
    from cistardist_pytorch.config import StarDist2DConfig
    from cistardist_pytorch.net import StarDist2DNet
    from cistardist_pytorch.model import normalize_percentile
    from stardist.geometry import star_dist
    from stardist.utils import edt_prob

    if config["model"]:
        model = StarDist2D.from_folder(config["model"], device=device)
    else:
        settings = StarDist2DConfig.from_dict({
            "n_dim": 2, "axes": "YXC", "n_channel_in": 1, "n_channel_out": 33, "n_rays": 32,
            "grid": [2, 2], "backbone": "unet", "unet_n_depth": 3, "unet_kernel_size": [3, 3],
            "unet_n_filter_base": 32, "unet_n_conv_per_depth": 2, "unet_pool": [2, 2],
            "unet_activation": "relu", "unet_last_activation": "relu", "unet_batch_norm": False,
            "unet_dropout": 0.0, "net_conv_after_unet": 32, "train_checkpoint": "weights_best.pt",
        })
        model = StarDist2D(StarDist2DNet(settings), settings, device=device)
    settings = model.config
    if settings.n_channel_in != 1:
        raise ValueError("Choose a single-channel StarDist 2D model.")
    stride = max(settings.axes_div_by())
    crop = config["crop"]
    if crop < stride or crop % stride:
        raise ValueError(f"StarDist needs a crop size that is a multiple of {stride}.")
    net = model.net
    out = Path(config["output"])
    out.mkdir()
    checkpoint = out / "weights_best.pt"
    print(f"Training StarDist PyTorch · {config['model'] or 'from scratch'} · {device}")

    def loss_for(pairs):
        images, probabilities, distances = [], [], []
        gy, gx = settings.grid
        for image, labels in pairs:
            images.append(normalize_percentile(image[..., 0]))
            probabilities.append(edt_prob(labels)[::gy, ::gx])
            distances.append(np.moveaxis(star_dist(labels, settings.n_rays, grid=settings.grid), -1, 0))
        array = lambda items: torch.from_numpy(np.asarray(items, dtype=np.float32)).to(device)
        prob, dist = net(array(images)[:, None])
        ref_prob = array(probabilities)[:, None]
        ref_dist = array(distances)
        weights = ref_prob.expand_as(dist)
        rays = (weights * torch.abs(dist - ref_dist)).sum() / weights.sum().clamp_min(1)
        background = (dist.abs() * (1 - weights)).mean()
        return functional.binary_cross_entropy(prob, ref_prob) + 0.2 * rays + 0.0001 * background

    optimize_instances(net, torch.optim.AdamW(net.parameters(), lr=config["learning_rate"]),
                       instance_patches(config), config, crop, loss_for, checkpoint)
    (out / "config.json").write_text(json.dumps(settings.as_dict(), indent=2), encoding="utf-8")
    (out / "thresholds.json").write_text(json.dumps(model.thresholds, indent=2), encoding="utf-8")
    if config["engine"] == "stardist-qp":
        export_stardist_onnx(net, checkpoint, out / "model.onnx", crop)


def export_stardist_onnx(net, checkpoint, output, crop):
    import torch

    class CombinedOutput(torch.nn.Module):
        def __init__(self, model):
            super().__init__()
            self.model = model

        def forward(self, image):
            probability, rays = self.model(image)
            return torch.cat((probability, rays.clamp_min(0.001)), dim=1)

    net = net.to("cpu").eval()
    net.load_state_dict(torch.load(checkpoint, map_location="cpu", weights_only=True))
    torch.onnx.export(
        CombinedOutput(net), torch.zeros((1, 1, crop, crop)), str(output), dynamo=False,
        input_names=["input"], output_names=["prediction"], opset_version=13,
        dynamic_axes={"input": {2: "height", 3: "width"}, "prediction": {2: "output_height", 3: "output_width"}},
    )
    print("Exported the trained probability and ray maps as model.onnx for StarDist-QP.")


def train_instanseg(config, device):
    import torch
    from instanseg.utils.loss.instanseg_loss import InstanSeg, InstanSeg_Torchscript
    from instanseg.utils.models.InstanSeg_UNet import InstanSeg_UNet
    from instanseg.utils.utils import percentile_normalize
    from skimage.transform import resize

    crop = config["crop"]
    if crop < 32 or crop % 16:
        raise ValueError("InstanSeg needs crops of at least 32 px and a multiple of 16.")
    examples = instance_patches(config)
    channels = examples[0][0]["channels"]
    sizes = [patch_pixel_size(patch, config) for patch, _, _ in examples]
    if any(sizes) and any(size is None for size in sizes):
        raise ValueError("Selected images mix calibrated and uncalibrated patches. Enter a pixel size override.")
    reference_size = float(np.median(sizes)) if all(sizes) else 0.5
    if not any(sizes):
        print("Images are uncalibrated. Saving the model with an assumed pixel size of 0.5 µm.")
    prepared = []
    for (patch, image, labels), size in zip(examples, sizes):
        if size is not None and not math.isclose(size, reference_size):
            shape = tuple(max(1, round(axis * size / reference_size)) for axis in labels.shape)
            if np.prod(shape) > 2**24:
                raise ValueError("An InstanSeg training patch exceeds the supported size after calibration.")
            image = resize(image, (*shape, channels), preserve_range=True).astype(np.float32)
            labels = resize(labels, shape, order=0, preserve_range=True, anti_aliasing=False).astype(np.int32)
        prepared.append((patch, image, labels))
    criterion = InstanSeg(n_sigma=2, device=device, window_size=min(crop, 64))
    net = criterion.initialize_pixel_classifier(InstanSeg_UNet(channels, criterion.dim_out)).to(device)
    base = config["model"]
    if base:
        path = Path(base)
        checkpoint = torch.load(path / "weights.pt" if path.is_dir() else path, map_location="cpu", weights_only=True)
        net.load_state_dict(checkpoint)
    print(f"Training InstanSeg at {reference_size:g} µm/pixel · {channels} channel(s) · {device}")
    out = Path(config["output"])
    out.mkdir()
    checkpoint = out / "weights.pt"

    def loss_for(pairs):
        images, masks = zip(*pairs)
        images = torch.from_numpy(np.moveaxis(np.stack(images), -1, 1)).to(device)
        images = torch.stack([percentile_normalize(image) for image in images])
        masks = torch.from_numpy(np.stack(masks)).to(device, dtype=torch.long)[:, None]
        return criterion(net(images), masks).mean()

    optimize_instances(net, torch.optim.AdamW(net.parameters(), lr=config["learning_rate"]),
                       prepared, config, crop, loss_for, checkpoint)
    net = net.cpu().eval()
    net.load_state_dict(torch.load(checkpoint, map_location="cpu", weights_only=True))
    scripted = InstanSeg_Torchscript(model=net, pixel_size=reference_size, n_sigma=2, backbone_dim_in=channels)
    torch.jit.script(scripted).save(str(out / "instanseg.pt"))
    print("Exported instanseg.pt for prediction and weights.pt for fine-tuning.")


def _nucleus_tiles(source, offset, count, width, height, margin_x, margin_y, tile_size):
    """Index tight QuPath masks in each tile that can receive their pixels."""
    tiles = {}
    for label in range(1, count + 1):
        x, y, w, h = struct.unpack_from(">4i", source, offset)
        offset += 16
        mask = source[offset:offset + w * h].reshape(h, w)
        offset += w * h
        patch = label, x, y, mask
        x0, x1 = max(x - margin_x, 0), min(x + w + margin_x, width)
        y0, y1 = max(y - margin_y, 0), min(y + h + margin_y, height)
        for ty in range(y0 // tile_size, (y1 - 1) // tile_size + 1):
            for tx in range(x0 // tile_size, (x1 - 1) // tile_size + 1):
                tiles.setdefault((ty, tx), []).append(patch)
    return tiles, offset


def _cell_runs(labels, x, y):
    """Encode each nonzero span as (label, y, start x, exclusive end x)."""
    first = np.ones(labels.shape, dtype=bool)
    first[:, 1:] = labels[:, 1:] != labels[:, :-1]
    rows, starts = np.nonzero(first)
    ends = np.roll(starts, -1)
    ends[ends == 0] = labels.shape[1]
    ids = labels[rows, starts]
    return np.column_stack((ids, rows + y, starts + x, ends + x))[ids != 0].astype(">i4")


def expand_cells(config, tile_size=512):
    """CI Segmentation's nearest-nucleus EDT with anisotropic tile margins."""
    from scipy.ndimage import distance_transform_edt

    width, height = config["width"], config["height"]
    dx, dy, distance = config["dx"], config["dy"], config["distance"]
    margin_x = math.ceil(distance / dx) + 1
    margin_y = math.ceil(distance / dy) + 1
    if min(width, tile_size + 2 * margin_x) * min(height, tile_size + 2 * margin_y) > 2**24:
        raise ValueError("Cell expansion radius too large for a tile. Check calibration and distance.")
    source = np.memmap("nuclei.bin", mode="r", dtype=np.uint8)
    offset = 0
    with open("cells.bin", "wb") as out:
        for region, count in enumerate(config["counts"], 1):
            tiles, offset = _nucleus_tiles(source, offset, count, width, height, margin_x, margin_y, tile_size)
            for index, (ty, tx) in enumerate(sorted(tiles)):
                if index % 100 == 0:
                    print(f"Cell expansion · region {region} · tile {index + 1} of {len(tiles)}")
                x, y = tx * tile_size, ty * tile_size
                x1, y1 = min(x + tile_size, width), min(y + tile_size, height)
                left, top = max(x - margin_x, 0), max(y - margin_y, 0)
                right, bottom = min(x1 + margin_x, width), min(y1 + margin_y, height)
                nuclei = np.zeros((bottom - top, right - left), dtype=np.int32)
                for label, px, py, mask in tiles[ty, tx]:
                    a, b = max(px, left), max(py, top)
                    c, d = min(px + mask.shape[1], right), min(py + mask.shape[0], bottom)
                    part = mask[b - py:d - py, a - px:c - px]
                    target = nuclei[b - top:d - top, a - left:c - left]
                    target[part != 0] = label
                if not nuclei.any():
                    continue
                # Only the central tile is written. Neighbours contribute seeds from the halo.
                distances, nearest = distance_transform_edt(nuclei == 0, sampling=(dy, dx), return_indices=True)
                core = np.s_[y - top:y1 - top, x - left:x1 - left]
                cells = nuclei[nearest[0][core], nearest[1][core]]
                cells[distances[core] > distance] = 0
                out.write(_cell_runs(cells, x, y).tobytes())
            out.write(bytes(16))  # End of this region, including empty planes.
    if offset != source.size:
        raise ValueError("Unexpected trailing nucleus data.")


def _histogram_stats(hist):
    """Vectorized equivalent of CI Segmentation's _intensity_row for byte samples.

    Keep both middle ranks for even counts. QuPath uses sample variance, zero
    for a single pixel and NaN throughout for an empty compartment.
    """
    levels = np.arange(256, dtype=np.float64)
    cumulative = hist.cumsum(axis=-1)
    n = cumulative[..., -1]
    total = np.einsum("...i,i->...", hist, levels)
    mean = total / n.clip(min=1)
    centered = levels - mean[..., None]
    variance = np.einsum("...i,...i,...i->...", hist, centered, centered) / (n - 1).clip(min=1)
    lo = (cumulative > ((n - 1) // 2)[..., None]).argmax(axis=-1)
    hi = (cumulative > (n // 2)[..., None]).argmax(axis=-1)
    minimum = (hist > 0).argmax(axis=-1)
    maximum = 255 - (hist[..., ::-1] > 0).argmax(axis=-1)
    stats = np.stack((mean, (lo + hi) / 2, minimum, maximum, np.sqrt(variance), variance), axis=-1)
    stats[n == 0] = np.nan
    return stats


def _byte_intensities(samples, counts):
    rows = np.repeat(np.arange(counts.size, dtype=np.int32) * 256, counts.ravel())
    parts = counts.shape[1]
    results = []
    for channel in samples.T:
        hist = np.bincount(rows + channel, minlength=counts.size * 256).reshape(-1, parts, 256)
        if parts == 3:
            exclusive, shared, cytoplasm = hist.transpose(1, 0, 2)
            hist = np.stack((exclusive + shared, cytoplasm, shared + cytoplasm), axis=1)
        results.append(_histogram_stats(hist))
    return np.stack(results, axis=2)


def _intensity_rows(samples, counts):
    """CI Segmentation _intensity_row for batches of equally sized pixel selections."""
    sizes = counts.sum(axis=1)
    starts = sizes.cumsum() - sizes
    if counts.shape[1] == 3:
        exclusive, shared, cytoplasm = counts.T
        starts = np.stack((starts, starts + exclusive + shared, starts + exclusive), axis=1)
        sizes = np.stack((exclusive + shared, cytoplasm, shared + cytoplasm), axis=1)
    starts, sizes = starts.ravel(), sizes.ravel()
    output = np.full((len(sizes), samples.shape[1], 6), np.nan)
    order = np.argsort(sizes)
    for indices in np.split(order, np.flatnonzero(np.diff(sizes[order])) + 1):
        n = sizes[indices[0]]
        if n == 0:
            continue
        selected = samples[starts[indices, None] + np.arange(n)]
        values = np.asarray(selected.transpose(0, 2, 1), dtype=np.float64, order="C")
        mean = np.mean(values, axis=-1)
        variance = np.var(values, axis=-1, ddof=1 if n > 1 else 0)
        median = np.median(values, axis=-1, overwrite_input=True)
        output[indices] = np.stack((mean, median, np.min(values, axis=-1), np.max(values, axis=-1),
                                    np.sqrt(variance), variance), axis=-1)
    return output.reshape(*counts.shape, samples.shape[1], 6)


def measure_intensities(config):
    parts = 3 if config["cells"] else 1
    counts = np.fromfile("counts.bin", dtype=">i4").astype(np.int64).reshape(config["objects"], parts)
    dtype = np.dtype("u1" if config["bytes"] == 1 else "<u2")
    channels = config["channels"]
    # Bound batch memory even if individual cells cover many pixels or channels.
    ends = counts.sum(axis=1).cumsum() * channels
    with open("samples.bin", "rb") as source, open("intensity.bin", "wb") as target:
        i = 0
        while i < len(counts):
            limit = (ends[i - 1] if i else 0) + 4_194_304
            stop = min(i + 1024, max(i + 1, int(ends.searchsorted(limit, side="right"))))
            chunk = counts[i:stop]
            n = int(chunk.sum())
            samples = np.fromfile(source, dtype=dtype, count=n * channels).reshape(n, channels)
            result = _byte_intensities(samples, chunk) if dtype.itemsize == 1 else _intensity_rows(samples, chunk)
            result.astype(">f8").tofile(target)
            i = stop
        if source.read(1):
            raise ValueError("Unexpected trailing intensity samples.")


def main():
    if sys.argv[1] == "--microsam-session":
        microsam_session()
        return
    if sys.argv[1] == "--workflow":
        global _session
        _session = {}
        home = Path.cwd()
        for request in sys.stdin:
            job = json.loads(request)
            try:
                os.chdir(job["work"])
                dispatch(job["config"])
            finally:
                os.chdir(home)
            print("\n" + job["done"], flush=True)
        return
    dispatch(json.loads(Path(sys.argv[1]).read_text(encoding="utf-8")))


def dispatch(config):
    if config["task"] == "intensity":
        measure_intensities(config)
        return
    if config["task"] == "expand_cells":
        expand_cells(config)
        return
    logging.basicConfig(level=logging.INFO, format="%(name)s · %(message)s", stream=sys.stdout)
    device = select_device(config["device"])
    runners = {
        ("prompt", "microsam"): prompt_microsam,
        ("predict", "cellpose"): predict_cellpose,
        ("train", "cellpose"): train_cellpose,
        ("predict", "cellpose-sam"): predict_cellpose,
        ("train", "cellpose-sam"): train_cellpose,
        ("predict", "stardist"): predict_stardist,
        ("train", "stardist"): train_stardist,
        ("train", "stardist-qp"): train_stardist,
        ("predict", "instanseg"): predict_instanseg,
        ("train", "instanseg"): train_instanseg,
        ("predict", "spotiflow"): predict_spotiflow,
        ("train", "spotiflow"): train_spotiflow,
    }
    runners[config["task"], config["engine"]](config, device)


if __name__ == "__main__":
    main()
