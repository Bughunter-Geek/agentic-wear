"""One private, pull-driven speech worker. No sockets, disk audio or queued replies.

JSON lines on stdin/stdout. One response per command; PCM <=192000 bytes.
EOF exits. A new start replaces the current generator; stop names an exact token.
"""
import sys
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parent))
from stream import load_model, pcm_chunks, ENGLISH_VOICES
import base64
import json


def serve(model, voice, source, sink):
    active, chunks = None, None
    def clear():
        nonlocal active, chunks
        if chunks is not None:
            chunks.close()
        active, chunks = None, None
    try:
        for raw in iter(lambda: source.readline(100001), b""):
            if len(raw) > 100000:
                raise ValueError("Input limit")
            request = json.loads(raw)
            rid, op = request["request"], request["op"]
            if not isinstance(rid, int) or isinstance(rid, bool) or rid < 1:
                raise ValueError("Request identity")
            response = {"request": rid}
            try:
                token = request.get("token")
                if op != "ping" and (not isinstance(token, str) or not 1 <= len(token) <= 128):
                    raise ValueError("Token")
                if op == "ping":
                    response["ready"] = True
                elif op == "stop":
                    if token == active:
                        clear()
                    response["stopped"] = True
                elif op in ("start", "next"):
                    if op == "start":
                        text = request.get("text")
                        if not isinstance(text, str) or not text.strip() or len(text) > 12000:
                            raise ValueError("Text limit")
                        clear()
                        active, chunks = token, pcm_chunks(model, text, voice)
                    if active != token or chunks is None:
                        raise ValueError("Inactive request")
                    pcm = next(chunks, None)
                    if pcm is None:
                        clear()
                    response.update(done=pcm is None, pcm=base64.b64encode(pcm).decode("ascii") if pcm is not None else "")
                else:
                    raise ValueError("Operation")
            except Exception:
                clear()
                response = {"request": rid, "error": "Speech request failed"}
            sink.write((json.dumps(response, separators=(",", ":")) + "\n").encode())
            sink.flush()
    finally:
        clear()


def main():
    if len(sys.argv) != 4 or sys.argv[3] not in ENGLISH_VOICES:
        raise ValueError("Arguments")
    model_path, config_path, voice = sys.argv[1:]
    model = load_model(model_path, config_path, voice)
    model._g2p[voice[0]].fallback.prepare()
    # Exercise the actual voice once, without output/audio playback.
    for _ in pcm_chunks(model, "The quokka is ready.", voice):
        pass
    serve(model, voice, sys.stdin.buffer, sys.stdout.buffer)


if __name__ == "__main__":
    try:
        main()
    except Exception:
        print("Paradee worker failed", file=sys.stderr)
        sys.exit(1)
