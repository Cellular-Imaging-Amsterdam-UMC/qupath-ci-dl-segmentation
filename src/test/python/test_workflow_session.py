"""Regression tests for the per-step worker, independent of GPU/model downloads."""
import importlib.util
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

BACKEND = Path(__file__).resolve().parents[2] / "main/resources/qupath/ext/cidl/backend.py"


class WorkflowSessionTest(unittest.TestCase):
    def test_stardist_outlier_verification(self):
        import numpy as np
        spec = importlib.util.spec_from_file_location("ci_backend", BACKEND)
        backend = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(backend)
        valid = np.zeros((32, 32), dtype=np.int32)
        valid[3:7, 5:9] = 1
        point = valid.copy()
        point[25, 30] = 2
        full = np.ones_like(valid)

        def infer(*masks):
            sequence = iter(masks)
            return backend.verified_stardist(lambda: (next(sequence), {}), valid.shape)

        for outlier in (full, point):
            np.testing.assert_array_equal(infer(outlier, valid, valid), valid)
        np.testing.assert_array_equal(infer(point, point), point)
        np.testing.assert_array_equal(infer(valid), valid)
        with self.assertRaises(RuntimeError):
            infer(full, point, valid)

    def test_isolated_step_model(self):
        spec = importlib.util.spec_from_file_location("ci_backend", BACKEND)
        backend = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(backend)
        config = dict(engine="instanseg", model="one")
        self.assertIsNot(backend.step_model(config, "cpu", object), backend.step_model(config, "cpu", object))
        backend._session = {}
        model = backend.step_model(config, "cpu", object)
        self.assertIs(model, backend.step_model(config, "cpu", lambda: self.fail("loaded twice")))
        with self.assertRaises(ValueError):
            backend.step_model(dict(config, model="two"), "cpu", object)

    def test_separate_exchange_directories_and_failure(self):
        with tempfile.TemporaryDirectory() as work:
            jobs = []
            for n in range(3):
                path = Path(work) / ("field " + str(n))
                path.mkdir()
                cfg = dict(task="expand_cells", width=4, height=4, dx=1, dy=1, distance=1, counts=[1])
                # Empty files cannot be mapped, so use a single labelled pixel.
                import struct
                (path / "nuclei.bin").write_bytes(struct.pack(">4i",n,0,1,1)+b"\x01")
                jobs.append(dict(work=str(path),config=cfg,done="READY_"+str(n)))
            def invoke():
                return subprocess.run([sys.executable, "-u", str(BACKEND), "--workflow"], cwd=work,
                    input="".join(json.dumps(j)+"\n" for j in jobs), capture_output=True, text=True, timeout=60)
            result=invoke()
            self.assertEqual(result.returncode,0,result.stderr)
            for j in jobs:
                self.assertIn(j["done"],result.stdout.splitlines())
            self.assertNotEqual((Path(jobs[0]["work"])/"cells.bin").read_bytes(),
                                (Path(jobs[1]["work"])/"cells.bin").read_bytes())
            (Path(jobs[1]["work"])/"nuclei.bin").write_bytes(b"bad")
            result=invoke()
            self.assertNotEqual(result.returncode,0)
            self.assertNotIn("READY_1",result.stdout)
            self.assertNotIn("READY_2",result.stdout)


if __name__ == "__main__":
    unittest.main()
