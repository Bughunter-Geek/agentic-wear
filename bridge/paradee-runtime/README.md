# Paradee read-aloud runtime (Mac)

The Mac companion reads replies aloud to the Watch with **Paradee-8M v1.3**, a small text-to-speech model
distilled from Kokoro-82M. It runs on the Mac only; the Watch receives 24 kHz audio.

| | |
|---|---|
| Model | `onnx/paradee_int8.onnx`, 8.5 MB, 7.88M parameters |
| Source | `sahilmahendrakar/Paradee-8M-v1.3`, revision `b569f5efb789af5ba643a44af348427242ceb784` |
| License | Apache 2.0 (no credit line or commercial restriction) |
| Voices used | `af_heart` (default), `am_puck`, `bf_isabella`, `bm_fable`: English only |
| Pins | model SHA-256 `f68ed875…2199f`, config SHA-256 `021428db…3b3e`, every Python wheel by SHA-256 in `requirements.lock.txt` |

## Install

```bash
python3 fetch-assets.py --out ~/paradee-assets            # the only step that uses the network; checks every hash
python3 install-local.py --python-home <python-3.12-home> --assets ~/paradee-assets
```

The installer works offline, creates `~/.agentic-wear/paradee/runtime-<date>-v13`, installs the hash-locked packages
into its own virtual environment, runs a real synthesis test, and writes `runtime.json` last. It never replaces an
existing install and never changes companion or relay settings. It refuses a path that is too long for eSpeak NG
(its data path lives in a fixed-size buffer).

The bridge checks the model and config hashes before every read-aloud and starts the runtime with `python -I`.
There is no fallback to another voice: if Paradee is missing or changed, read-aloud stops with an error.

## Files

| File | Purpose |
|---|---|
| `stream.py` | One JSON line in, length-prefixed 24 kHz PCM out (first frame 0.25 s, then up to 4 s) |
| `speech_text.py` | Turns links, file names, identifiers and symbols into speakable text; splits sentences |
| `paradee_tts.py` | Paradee's inference module, one import changed so it cannot download anything (`MODIFICATIONS.txt`) |
| `assets.lock.json`, `requirements.lock.txt` | Pinned wheels and the spaCy English model |
| `NOTICE`, `LICENSE` | Attribution (Paradee, Kokoro, misaki) and the Apache 2.0 text |

eSpeak NG (GPL-3.0-or-later) comes inside the `espeakng-loader` wheel, is installed on the user's own Mac at install
time, and is not part of this repository's source.
