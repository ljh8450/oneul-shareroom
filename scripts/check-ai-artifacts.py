"""Check only locally built trusted artifacts. Never supply a real credential."""
import io
import json
import sys
import tarfile
import zipfile
from pathlib import Path

MARKER = b"oneul-synthetic-131-no-credential"
PATTERNS = (MARKER, MARKER.decode().encode("utf-16le"), b"revoked-test-sentinel")


def check(data):
    if any(p in data for p in PATTERNS):
        raise ValueError("Synthetic credential found")


ARCHIVES = (".jar", ".zip", ".apk")


def scan_zip(data):
    check(data)
    with zipfile.ZipFile(io.BytesIO(data)) as archive:
        for entry in archive.infolist():
            check(entry.filename.encode())
            content = archive.read(entry)
            if entry.filename.lower().endswith(ARCHIVES):
                scan_zip(content)
            else:
                check(content)


def scan_image(path):
    jars = 0
    with tarfile.open(path) as image:
        manifest = image.extractfile("manifest.json").read()
        check(manifest)
        entries = json.loads(manifest)
        if len(entries) != 1 or not entries[0]["Layers"]:
            raise ValueError("Expected one docker save image")
        check(image.extractfile(entries[0]["Config"]).read())
        for name in entries[0]["Layers"]:
            data = image.extractfile(name).read()
            check(data)
            with tarfile.open(fileobj=io.BytesIO(data)) as layer:
                for entry in layer:
                    check(entry.name.encode())
                    check(entry.linkname.encode())
                    if entry.isfile():
                        content = layer.extractfile(entry).read()
                        check(content)
                        if entry.name.lower().endswith(ARCHIVES):
                            scan_zip(content)
                            if entry.name.lower().endswith(".jar"):
                                jars += 1
        if not jars:
            raise ValueError("No JAR files in image")
        print("PASS image layers", len(entries[0]["Layers"]), "JAR files", jars)


if __name__ == "__main__":
    if len(sys.argv) < 2:
        raise SystemExit("Pass one or more build output paths")
    for arg in sys.argv[1:]:
        root = Path(arg)
        paths = [p for p in root.rglob("*") if p.is_file()] if root.is_dir() else [root]
        if not paths:
            raise ValueError("Empty artifact directory")
        for path in paths:
            if path.suffix == ".tar":
                scan_image(path)
            elif path.suffix.lower() in ARCHIVES:
                scan_zip(path.read_bytes())
            else:
                check(path.read_bytes())
        print("PASS", root.name, len(paths), "files")
