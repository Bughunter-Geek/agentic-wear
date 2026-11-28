"""Local Agentic Wear JSON-line adapter for the pinned, already prepared Bark trial.

Decodes AAC/MP4 in memory. No microphone, file discovery, downloads, or audio logs.
"""
import argparse
import base64
import contextlib
import json
import os
from pathlib import Path
import subprocess
import sys
import time

MAX_AUDIO_BYTES = 1_300_000
MAX_SECONDS = 240
MAX_PCM_BYTES = (MAX_SECONDS + 1) * 16000 * 4


def emit(message):
    print(json.dumps(message), flush=True)


def offline_audit(event, args):
    if event in ("socket.connect", "socket.getaddrinfo", "socket.sendto"):
        raise RuntimeError("Network access disabled for local Bark audio")


def decode_audio(encoded, mime_type, ffmpeg):
    if mime_type not in ("audio/aac", "audio/mp4") or not isinstance(encoded, str):
        raise ValueError("Unsupported audio request")
    if len(encoded) > ((MAX_AUDIO_BYTES + 2) // 3) * 4:
        raise ValueError("Recording exceeds the audio size limit")
    audio = base64.b64decode(encoded, validate=True)
    if not 1024 <= len(audio) <= MAX_AUDIO_BYTES:
        raise ValueError("Recording exceeds the audio size limit")
    # Explicit demuxer plus pipe-only whitelist prevents playlists/file/network URLs.
    # Bound decode time and output duration; reject overlength rather than truncate.
    decoded = subprocess.run(
        [ffmpeg, "-nostdin", "-hide_banner", "-loglevel", "error",
         "-protocol_whitelist", "pipe", "-f", "aac" if mime_type == "audio/aac" else "mov",
         "-i", "pipe:0", "-t", str(MAX_SECONDS + 1), "-vn", "-ac", "1", "-ar", "16000",
         "-f", "f32le", "pipe:1"],
        input=audio, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=30, check=False,
    )
    if decoded.returncode or not decoded.stdout or len(decoded.stdout) > MAX_PCM_BYTES:
        raise ValueError("Audio could not be decoded")
    if len(decoded.stdout) > MAX_SECONDS * 16000 * 4:
        raise ValueError("Recordings must be at most four minutes")
    return decoded.stdout


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--model", type=Path, required=True, help="Isolated Bark trial directory")
    parser.add_argument("--ffmpeg", required=True)
    args = parser.parse_args()
    root = args.model.resolve(strict=True)
    cache = root / "cache/bark_mlx_fp16"
    if not (cache / "model.safetensors").is_file():
        raise RuntimeError("Run the isolated fp16 Bark trial before enabling this optional backend")
    for key in ("HF_HUB_OFFLINE", "TRANSFORMERS_OFFLINE", "HF_HUB_DISABLE_TELEMETRY", "DO_NOT_TRACK"):
        os.environ[key] = "1"
    sys.dont_write_bytecode = True
    sys.addaudithook(offline_audit)
    sys.path.insert(0, str(root / "source"))
    with contextlib.redirect_stdout(sys.stderr):
        import mlx.core as mx
        import numpy as np
        from bark_mlx import load_model, transcribe
        model = load_model(str(root / "source/model.bark"), bits=16, cache_dir=str(cache))
    emit({"type": "ready"})
    # Bound a protocol line before JSON/base64 allocation; retain request recovery.
    max_line = ((MAX_AUDIO_BYTES + 2) // 3) * 4 + 8192
    while True:
        line = sys.stdin.readline(max_line + 1)
        if not line:
            break
        if len(line) > max_line:
            while line and not line.endswith("\n"):
                line = sys.stdin.readline(max_line + 1)
            emit({"type": "error", "id": "", "message": "Recording exceeds the audio size limit"})
            continue
        request_id = ""
        try:
            request = json.loads(line)
            if not isinstance(request, dict):
                raise ValueError("Invalid audio request")
            request_id = request.get("id", "")
            if not isinstance(request_id, str) or not 1 <= len(request_id) <= 128:
                request_id = ""
                raise ValueError("Invalid request ID")
            start = time.perf_counter()
            pcm = decode_audio(request.get("audioBase64"), request.get("mimeType"), args.ffmpeg)
            decoded_at = time.perf_counter()
            wave = np.frombuffer(pcm, dtype="<f4")
            with contextlib.redirect_stdout(sys.stderr):
                text = transcribe(model, wave, 16000)
                mx.synchronize()
            if not text:
                raise ValueError("The recording did not contain recognizable speech")
            emit({"type": "result", "id": request_id, "text": text[:12000], "timing": {
                "decodeMs": (decoded_at - start) * 1000,
                "inferenceMs": (time.perf_counter() - decoded_at) * 1000,
            }})
            del wave, pcm
            mx.clear_cache()
        except Exception:
            # Fixed error avoids leaking waveform data, local paths, or transcripts.
            emit({"type": "error", "id": request_id, "message": "Local Bark Clean could not transcribe this recording; retry or choose Phonon-2"})
    del model
    mx.clear_cache()


if __name__ == "__main__":
    main()
