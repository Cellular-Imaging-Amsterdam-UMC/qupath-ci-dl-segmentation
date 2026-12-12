"""Compare every output pixel against a single full-size transform."""
import json
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
import unittest

import numpy as np
from scipy.ndimage import distance_transform_edt


class ExpansionTest(unittest.TestCase):
    def test_tiled_expansion_and_competing_labels(self):
        backend = Path(__file__).resolve().parents[2] / "main/resources/qupath/ext/cidl/backend.py"
        # Include a corner, two competing nuclei across a seam, edges and empty tiles.
        seeds = [(0, 0), (494, 122), (518, 122), (508, 509), (2040, 1020), (1030, 20)]
        spec = dict(task="expand_cells", width=2049, height=1025, dx=0.25, dy=0.5,
                    distance=6, counts=[len(seeds)])
        source = np.zeros((spec["height"], spec["width"]), dtype=np.int32)
        with tempfile.TemporaryDirectory() as work:
            folder = Path(work)
            (folder / "job.json").write_text(json.dumps(spec), encoding="utf-8")
            with (folder / "nuclei.bin").open("wb") as file:
                for label, (x, y) in enumerate(seeds, 1):
                    mask = source[y:y + 10, x:x + 10]
                    mask[:, :] = label
                    mask[0, 0] = 0
                    file.write(struct.pack(">4i", x, y, mask.shape[1], mask.shape[0]))
                    file.write((mask == label).tobytes())
            subprocess.run([sys.executable, str(backend), "job.json"], cwd=folder, check=True)
            runs = np.fromfile(folder / "cells.bin", dtype=">i4").reshape(-1, 4)
        np.testing.assert_array_equal(runs[-1], [0, 0, 0, 0])
        actual = np.zeros_like(source)
        for label, y, start, end in runs[:-1]:
            self.assertFalse(actual[y, start:end].any())
            actual[y, start:end] = label
        dist, indices = distance_transform_edt(source == 0, sampling=(spec["dy"], spec["dx"]), return_indices=True)
        reference = source[tuple(indices)]
        reference[dist > spec["distance"]] = 0
        np.testing.assert_array_equal(reference, actual)


if __name__ == "__main__":
    unittest.main()
