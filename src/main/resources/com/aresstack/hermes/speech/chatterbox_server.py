"""Hermes' lifelike voice: Chatterbox Multilingual (Resemble AI) on the graphics card.

Started by Hermes with the Python of ~/.hermes/tts. Listens on loopback only and keeps the model loaded:

    POST /speak   {"text": "...", "language": "de"}   ->  16-bit mono WAV
    GET  /        ->  {"status": "ready", "sample_rate": ...}

Arguments: port, the process id of Hermes, optionally a reference recording whose voice is to be spoken with,
optionally the guidance weight (cfg_weight).
The server ends itself when Hermes is gone, however Hermes ended, so the model never stays in graphics memory
without anyone using it.
"""
import ctypes
import io
import json
import os
import sys
import threading
import wave
from http.server import BaseHTTPRequestHandler, HTTPServer

import numpy as np
import torch
from chatterbox.mtl_tts import ChatterboxMultilingualTTS

PORT = int(sys.argv[1])
PARENT = int(sys.argv[2])
REFERENCE = sys.argv[3] if len(sys.argv) > 3 and sys.argv[3] else None
# 0 is what Resemble recommends against a foreign accent; the model's own default is 0.5.
CFG_WEIGHT = float(sys.argv[4]) if len(sys.argv) > 4 and sys.argv[4] else 0.0


def end_with_parent():
    synchronize = 0x00100000
    handle = ctypes.windll.kernel32.OpenProcess(synchronize, False, PARENT)
    if handle:
        ctypes.windll.kernel32.WaitForSingleObject(handle, 0xFFFFFFFF)
    os._exit(0)


threading.Thread(target=end_with_parent, daemon=True).start()

MODEL = ChatterboxMultilingualTTS.from_pretrained(device="cuda")


def synthesize(text, language):
    arguments = {"language_id": language, "cfg_weight": CFG_WEIGHT}
    if REFERENCE:
        arguments["audio_prompt_path"] = REFERENCE
    with torch.inference_mode():
        audio = MODEL.generate(text, **arguments)
    samples = np.clip(audio.squeeze().detach().float().cpu().numpy(), -1.0, 1.0)
    out = io.BytesIO()
    with wave.open(out, "wb") as wav:
        wav.setnchannels(1)
        wav.setsampwidth(2)
        wav.setframerate(MODEL.sr)
        wav.writeframes((samples * 32767).astype("<i2").tobytes())
    return out.getvalue()


class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        self.reply(200, "application/json", json.dumps({"status": "ready", "sample_rate": MODEL.sr}).encode())

    def do_POST(self):
        try:
            request = json.loads(self.rfile.read(int(self.headers.get("Content-Length", "0"))).decode("utf-8"))
            self.reply(200, "audio/wav", synthesize(request["text"], request.get("language", "de")))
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


# The first sentence after loading is much slower than every later one; spend it here.
synthesize("Bereit.", "de")
print("READY", flush=True)
HTTPServer(("127.0.0.1", PORT), Handler).serve_forever()
