"""Local-only Paradee synthesis. stdout is bounded framed PCM, never logs or text.

usage: stream.py MODEL.onnx CONFIG.json VOICE      (one JSON line {"text": ...} on stdin)
Frames: 4-byte big-endian length, then that many bytes of 24 kHz mono signed 16-bit little-endian PCM.
A zero length ends the stream.
"""
import os
os.environ.update({"OPENBLAS_NUM_THREADS": "1", "OMP_NUM_THREADS": "1", "HF_HUB_OFFLINE": "1",
                   "TRANSFORMERS_OFFLINE": "1", "TOKENIZERS_PARALLELISM": "false"})
import sys, json, struct
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parent))

MAX_PCM_BYTES = 192000   # Four seconds.
MAX_FRAMES = 300
ENGLISH_VOICES = ("af_heart", "am_puck", "bf_isabella", "bm_fable")


def load_model(model_path, config_path, voice):
    import numpy as np, threading
    # The ONNX session (about half a second) loads while the English language set-up (spaCy and the lexicon) loads.
    box = {}
    def load_model():
        try:
            from paradee_tts import Paradee
            box["model"] = Paradee(model_path=model_path, config_path=config_path, threads=min(4, max(2, (os.cpu_count() or 2) // 2)))
        except BaseException as error:
            box["error"] = error
    loader = threading.Thread(target=load_model)
    loader.start()
    # A missing language model must fail here, never trigger a download.
    import spacy.cli
    def refuse_download(*args, **kwargs):
        raise RuntimeError("Model downloads are disabled")
    spacy.cli.download = refuse_download
    from misaki import en
    british = voice[0] == "b"

    class LazyEspeak:
        """eSpeak NG is only for words the lexicon lacks; load it (about 0.7 s) the first time one appears."""
        def __init__(self):
            self.inner = None
        def prepare(self):
            if self.inner is None:
                from misaki import espeak
                self.inner = espeak.EspeakFallback(british=british)
        def __call__(self, token):
            self.prepare()
            return self.inner(token)

    g2p = en.G2P(trf=False, british=british, fallback=LazyEspeak(), unk="")   # same set-up as Paradee.g2p()
    loader.join()
    if "error" in box:
        raise box["error"]
    model = box["model"]
    model._g2p[voice[0]] = g2p
    return model


def pcm_chunks(model, text, voice):
    import numpy as np
    from speech_text import pieces
    count = 0
    for piece in pieces(text):
        audio = model(piece, speed=1.0, voice=voice)
        if not len(audio):
            continue
        if not np.isfinite(audio).all():
            raise ValueError("Invalid audio")
        pcm = (np.clip(audio, -1, 1) * 32767).round().astype("<i2").tobytes()
        offset = 0
        while offset < len(pcm):
            count += 1
            if count > MAX_FRAMES:
                raise ValueError("Duration limit")
            chunk = pcm[offset:offset + MAX_PCM_BYTES]
            offset += len(chunk)
            yield chunk


def main():
    if len(sys.argv) != 4 or sys.argv[3] not in ENGLISH_VOICES:
        raise ValueError("Arguments")
    model_path, config_path, voice = sys.argv[1:]
    raw = sys.stdin.buffer.readline(100001)
    if len(raw) > 100000:
        raise ValueError("Input limit")
    text = json.loads(raw)["text"]
    if not isinstance(text, str) or not text.strip() or len(text) > 12000:
        raise ValueError("Text limit")
    model = load_model(model_path, config_path, voice)
    for chunk in pcm_chunks(model, text, voice):
        sys.stdout.buffer.write(struct.pack(">I", len(chunk)))
        sys.stdout.buffer.write(chunk)
        sys.stdout.buffer.flush()
    sys.stdout.buffer.write(struct.pack(">I", 0))
    sys.stdout.buffer.flush()


if __name__ == "__main__":
    try:
        main()
    except Exception:
        print("Paradee synthesis failed", file=sys.stderr)
        sys.exit(1)
