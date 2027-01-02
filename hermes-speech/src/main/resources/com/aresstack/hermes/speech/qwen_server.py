"""Hermes' Qwen3-TTS voices (Alibaba Qwen, Apache 2.0) on the graphics card.

Started by Hermes with the Python of ~/.hermes/qwen. Listens on loopback only and keeps the model loaded:

    POST /speak   {"text": "...", "speaker": "Serena", "language": "German"}  ->  16-bit mono WAV
    GET  /        ->  {"status": "ready", "speakers": [...]}

The speaker can change from one request to the next: all of them are in the one CustomVoice model.

Arguments: port, the folder of the model. All programs that speak with this model share the one server, so it
belongs to none of them: Hermes ends it when the last one has gone (GraphicsCard, ProcessGuard).

Computed by faster-qwen3-tts (MIT), which replays the model's steps as CUDA graphs and is several times faster
than the reference code.
"""
import io
import json
import sys
import threading
import wave
from http.server import BaseHTTPRequestHandler, HTTPServer

import numpy as np
from faster_qwen3_tts import FasterQwen3TTS

PORT = int(sys.argv[1])
MODEL_FOLDER = sys.argv[2]

MODEL = FasterQwen3TTS.from_pretrained(MODEL_FOLDER)
LOCK = threading.Lock()


def speakers():
    for holder in (MODEL, getattr(MODEL, "model", None)):
        listing = getattr(holder, "get_supported_speakers", None)
        if listing:
            try:
                return sorted(listing())
            except Exception:
                pass
    return []


def synthesize(text, speaker, language):
    with LOCK:
        audio, rate = MODEL.generate_custom_voice(text=text, speaker=speaker, language=language)
    samples = audio[0] if isinstance(audio, (list, tuple)) else audio
    if hasattr(samples, "detach"):
        samples = samples.detach().float().cpu().numpy()
    samples = np.clip(np.asarray(samples, dtype=np.float32).reshape(-1), -1.0, 1.0)
    out = io.BytesIO()
    with wave.open(out, "wb") as wav:
        wav.setnchannels(1)
        wav.setsampwidth(2)
        wav.setframerate(int(rate))
        wav.writeframes((samples * 32767).astype("<i2").tobytes())
    return out.getvalue()


class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        self.reply(200, "application/json", json.dumps({"status": "ready", "speakers": speakers()}).encode())

    def do_POST(self):
        try:
            request = json.loads(self.rfile.read(int(self.headers.get("Content-Length", "0"))).decode("utf-8"))
            self.reply(200, "audio/wav", synthesize(request["text"], request.get("speaker", "Serena"),
                                                     request.get("language", "German")))
        except Exception as failure:  # the caller needs the reason, the server keeps running
            self.reply(500, "text/plain; charset=utf-8", str(failure).encode("utf-8"))

    def reply(self, status, content_type, body):
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *ignored):
        pass


# The first sentence captures the CUDA graphs and is much slower than every later one; spend it here.
synthesize("Bereit.", "Serena", "German")
print("READY", flush=True)
HTTPServer(("127.0.0.1", PORT), Handler).serve_forever()
