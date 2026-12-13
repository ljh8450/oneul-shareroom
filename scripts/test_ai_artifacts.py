"""Regression tests for compressed files in trusted Docker save archives."""
import io
import json
import runpy
import tarfile
import tempfile
import unittest
import zipfile
from pathlib import Path

scanner = runpy.run_path(str(Path(__file__).with_name("check-ai-artifacts.py")))


def archive(data):
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w", zipfile.ZIP_DEFLATED) as output:
        output.writestr("data", data)
    return buffer.getvalue()


def tar(files):
    buffer = io.BytesIO()
    with tarfile.open(fileobj=buffer, mode="w") as output:
        for name, data in files.items():
            info = tarfile.TarInfo(name)
            info.size = len(data)
            output.addfile(info, io.BytesIO(data))
    return buffer.getvalue()


class ImageScanTest(unittest.TestCase):
    def test_compressed_leak_beside_clean_jar(self):
        marker = scanner["MARKER"]
        manifest = json.dumps([{"Config": "config", "Layers": ["layer"]}]).encode()
        for suffix in [".zip", ".APK", ".jar"]:
            with self.subTest(suffix=suffix), tempfile.TemporaryDirectory() as directory:
                image = Path(directory) / "test.tar"
                layer = tar({"app.jar": archive(b"safe"), "other" + suffix: archive(marker)})
                self.assertNotIn(marker, layer)
                image.write_bytes(tar({"manifest.json": manifest, "config": b"{}", "layer": layer}))
                with self.assertRaisesRegex(ValueError, "Synthetic credential found"):
                    scanner["scan_image"](image)


if __name__ == "__main__":
    unittest.main()
