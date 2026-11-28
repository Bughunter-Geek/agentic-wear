"""Install the verified Paradee runtime in a private, isolated Mac directory.

Inputs come from fetch-assets.py and are checked again here. This installer does not use the network, does not
write user speech to disk, does not touch an existing Woof or Paradee install, and does not alter companion or relay
settings. The read-aloud voice only changes when runtime.json is written, as the very last step.
"""
from pathlib import Path
import argparse, datetime, hashlib, json, os, shutil, struct, subprocess, sys

REVISION = "b569f5efb789af5ba643a44af348427242ceb784"
MODEL_SHA256 = "f68ed87562d040693dd0dd34e99c11b35ca24294e2149b840503bd1f25a2199f"
MODEL_SIZE = 8_462_503
CONFIG_SHA256 = "021428dbdf35d2cc1d25f66e012ca2fef0439326eb3d60bea79955e223fdd713"
VOICES = ("af_heart", "am_puck", "bf_isabella", "bm_fable")
ENGINE_FILES = ["paradee_tts.py", "speech_text.py", "stream.py", "worker.py", "LICENSE", "NOTICE", "MODIFICATIONS.txt",
                "requirements.lock.txt", "assets.lock.json"]
# eSpeak NG keeps its data path in a fixed-size buffer; a longer path fails to start with a confusing message.
ESPEAK_PATH_LIMIT = 190


def digest(path):
    h = hashlib.sha256()
    with path.open("rb") as f:
        for block in iter(lambda: f.read(1024 * 1024), b""):
            h.update(block)
    return h.hexdigest()


def run(cmd, **kwargs):
    return subprocess.run(cmd, check=True, **kwargs)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--python-home", required=True, type=Path, help="a relocatable Python 3.12 with bin/python3.12")
    ap.add_argument("--assets", required=True, type=Path, help="folder made by fetch-assets.py")
    ap.add_argument("--root", type=Path, default=Path.home() / ".agentic-wear/paradee")
    ap.add_argument("--voice", default="af_heart", choices=VOICES)
    a = ap.parse_args()
    here = Path(__file__).resolve().parent
    python, assets, root = a.python_home.resolve(), a.assets.resolve(), a.root
    model, config = assets / "model/onnx/paradee_int8.onnx", assets / "model/config.json"
    if model.stat().st_size != MODEL_SIZE or digest(model) != MODEL_SHA256:
        raise RuntimeError("Paradee model did not match the pinned release")
    if digest(config) != CONFIG_SHA256:
        raise RuntimeError("Paradee config did not match the pinned release")
    lock = json.loads((here / "assets.lock.json").read_text())
    for entry in lock.values():
        wheel = assets / "wheelhouse" / entry["file"]
        if not wheel.is_file() or digest(wheel) != entry["sha256"]:
            raise RuntimeError(f"{entry['file']} did not match its pinned hash")
    if not (python / "bin/python3.12").is_file():
        raise RuntimeError("Pinned Python is unavailable")
    root.mkdir(mode=0o700, parents=True, exist_ok=True)
    if root.is_symlink() or root.stat().st_uid != os.getuid():
        raise RuntimeError("Unsafe runtime directory")
    os.chmod(root, 0o700)
    config_file = root / "runtime.json"
    target = root / f"runtime-{datetime.date.today():%Y%m%d}-v13"
    if config_file.exists() or target.exists():
        raise RuntimeError("Existing Paradee installation requires inspection; it will not be replaced")
    espeak_dir = target / "venv/lib/python3.12/site-packages/espeakng_loader/espeak-ng-data"
    if len(str(espeak_dir)) > ESPEAK_PATH_LIMIT:
        raise RuntimeError("The install path is too long for eSpeak NG; use a shorter --root")
    target.mkdir(mode=0o700)
    try:
        shutil.copytree(python, target / "python", symlinks=True)
        run([str(target / "python/bin/python3.12"), "-m", "venv", str(target / "venv")], stdout=subprocess.DEVNULL)
        py = target / "venv/bin/python"
        run([str(py), "-m", "pip", "install", "--disable-pip-version-check", "--no-index", "--no-deps",
             "--require-hashes", "--find-links", str(assets / "wheelhouse"), "-r", str(here / "requirements.lock.txt")],
            stdout=subprocess.DEVNULL)
        run([str(py), "-m", "pip", "check", "--disable-pip-version-check"], stdout=subprocess.DEVNULL)
        engine = target / "engine"
        engine.mkdir()
        for name in ENGINE_FILES:
            shutil.copy2(here / name, engine / name)
        (target / "model").mkdir()
        shutil.copy2(model, target / "model/paradee_int8.onnx")
        shutil.copy2(config, target / "model/config.json")
        if digest(target / "model/paradee_int8.onnx") != MODEL_SHA256:
            raise RuntimeError("Installed model verification failed")
        if not espeak_dir.is_dir():
            raise RuntimeError("eSpeak data is missing")
        script, installed_model, installed_config = engine / "stream.py", target / "model/paradee_int8.onnx", target / "model/config.json"
        smoke = subprocess.run([str(py), "-I", str(script), str(installed_model), str(installed_config), a.voice],
                               input=b'{"text":"Agentic Wear is ready."}\n', capture_output=True, timeout=90)
        out = smoke.stdout
        if smoke.returncode != 0 or len(out) < 10:
            raise RuntimeError("Installed Paradee synthesis failed")
        first = struct.unpack(">I", out[:4])[0]
        if not 0 < first <= 192000 or first % 2 or not any(out[4:4 + first]) or out[-4:] != b"\0\0\0\0":
            raise RuntimeError("Installed Paradee audio was invalid")
        worker_smoke = subprocess.run([str(py), "-I", str(engine / "worker.py"), str(installed_model), str(installed_config), a.voice],
                                      input=b'{"request":1,"op":"ping"}\n', capture_output=True, timeout=90)
        if worker_smoke.returncode != 0 or json.loads(worker_smoke.stdout) != {"request": 1, "ready": True}:
            raise RuntimeError("Installed resident Paradee readiness failed")
        versions = subprocess.check_output([str(py), "-I", "-c",
            "import sys,numpy,onnxruntime,spacy,misaki; print(sys.version_info[:3],numpy.__version__,onnxruntime.__version__,spacy.__version__)"],
            text=True).strip()
        descriptor = {"schema": 2, "engine": "paradee", "revision": REVISION, "python": str(py), "script": str(script),
                      "model": str(installed_model), "config": str(installed_config), "voice": a.voice,
                      "workerProtocol": 1, "worker": str(engine / "worker.py")}
        (target / "install-receipt.json").write_text(json.dumps({
            "installed": datetime.datetime.now(datetime.timezone.utc).isoformat(), "versions": versions,
            "modelSha256": MODEL_SHA256, "configSha256": CONFIG_SHA256,
            "engineFiles": {n: digest(engine / n) for n in ENGINE_FILES}}, indent=2) + "\n")
    except BaseException:
        shutil.rmtree(target, ignore_errors=True)   # only the folder this run just created
        raise
    tmp = root / "runtime.json.new"
    fd = os.open(tmp, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
    with os.fdopen(fd, "w") as f:
        json.dump(descriptor, f, indent=2)
        f.write("\n")
        f.flush()
        os.fsync(f.fileno())
    if config_file.exists():
        raise RuntimeError("Runtime configuration appeared during install")
    os.replace(tmp, config_file)
    print(json.dumps({"installed": True, "path": str(target), "versions": versions, "modelSha256": MODEL_SHA256,
                      "firstPcmBytes": first, "voice": a.voice, "privateConfigMode": oct(config_file.stat().st_mode & 0o777)}))


if __name__ == "__main__":
    main()
