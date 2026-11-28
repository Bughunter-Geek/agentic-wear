"""Download the pinned Paradee model files and Python wheels into a folder, checking every SHA-256.

This is the only step that uses the network. install-local.py then installs from the folder offline.
Nothing is written to ~/.agentic-wear by this script.
"""
import argparse, hashlib, json, sys, urllib.request
from pathlib import Path

HF = "https://huggingface.co/sahilmahendrakar/Paradee-8M-v1.3/resolve/b569f5efb789af5ba643a44af348427242ceb784/"
MODEL_FILES = {   # path -> (sha256, size)
    "onnx/paradee_int8.onnx": ("f68ed87562d040693dd0dd34e99c11b35ca24294e2149b840503bd1f25a2199f", 8462503),
    "config.json": ("021428dbdf35d2cc1d25f66e012ca2fef0439326eb3d60bea79955e223fdd713", 2103),
}
SPACY_MODEL = "https://github.com/explosion/spacy-models/releases/download/en_core_web_sm-3.8.0/en_core_web_sm-3.8.0-py3-none-any.whl"


def fetch(url, limit=400_000_000):
    request = urllib.request.Request(url, headers={"User-Agent": "agentic-wear-installer"})
    with urllib.request.urlopen(request, timeout=120) as response:
        data = response.read(limit + 1)
    if len(data) > limit:
        raise RuntimeError("Download too large")
    return data


def put(path, data, sha256, size=None):
    if hashlib.sha256(data).hexdigest() != sha256 or (size is not None and len(data) != size):
        raise RuntimeError(f"{path.name} did not match its pinned hash")
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", required=True, type=Path)
    out = ap.parse_args().out
    lock = json.loads((Path(__file__).resolve().parent / "assets.lock.json").read_text())
    for name, (sha, size) in MODEL_FILES.items():
        put(out / "model" / name, fetch(HF + name), sha, size)
        print("model", name, "ok")
    for entry in lock.values():
        target = out / "wheelhouse" / entry["file"]
        if entry["name"] == "en-core-web-sm":
            url = SPACY_MODEL
        else:
            meta = json.loads(fetch(f"https://pypi.org/pypi/{entry['name']}/{entry['version']}/json", 5_000_000))
            urls = [u["url"] for u in meta["urls"] if u["filename"] == entry["file"]]
            if len(urls) != 1:
                raise RuntimeError(f"{entry['file']} is not on PyPI")
            url = urls[0]
        put(target, fetch(url), entry["sha256"], entry["size"])
        print("wheel", entry["file"], "ok")
    (out / "requirements.lock.txt").write_text((Path(__file__).resolve().parent / "requirements.lock.txt").read_text())
    print(json.dumps({"fetched": True, "folder": str(out)}))


if __name__ == "__main__":
    sys.exit(main())
