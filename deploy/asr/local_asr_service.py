#!/usr/bin/env python3
"""
Local offline Whisper ASR service (OpenAI /v1/audio/transcriptions compatible).
Keeps sensitive enterprise meeting audio strictly inside the local intranet.
"""
import os
import tempfile
from fastapi import FastAPI, File, Form, UploadFile
from fastapi.responses import JSONResponse
import uvicorn

app = FastAPI(title="SmartDoc Local Whisper ASR")
_model = None


def get_model():
    global _model
    if _model is None:
        from faster_whisper import WhisperModel
        model_name = os.environ.get("WHISPER_MODEL", "small")
        device = os.environ.get("WHISPER_DEVICE", "cpu")
        compute_type = os.environ.get("WHISPER_COMPUTE", "int8")
        _model = WhisperModel(model_name, device=device, compute_type=compute_type)
    return _model


@app.get("/health")
def health():
    return {"status": "ok", "model": os.environ.get("WHISPER_MODEL", "small")}


@app.post("/v1/audio/transcriptions")
async def transcribe(
    file: UploadFile = File(...),
    language: str = Form(default=""),
    model: str = Form(default="whisper-1"),
):
    suffix = os.path.splitext(file.filename or "audio.mp3")[1] or ".mp3"
    with tempfile.NamedTemporaryFile(delete=False, suffix=suffix) as tmp:
        tmp.write(await file.read())
        tmp_path = tmp.name
    try:
        whisper = get_model()
        lang = None if not language or language.lower() == "auto" else language
        segments, info = whisper.transcribe(tmp_path, language=lang, vad_filter=True)
        text = "".join(seg.text for seg in segments).strip()
        return JSONResponse({"text": text, "language": getattr(info, "language", lang or "auto"), "model": os.environ.get("WHISPER_MODEL", "small")})
    finally:
        try:
            os.remove(tmp_path)
        except OSError:
            pass


if __name__ == "__main__":
    host = os.environ.get("ASR_HOST", "0.0.0.0")
    port = int(os.environ.get("ASR_PORT", "9000"))
    uvicorn.run(app, host=host, port=port)
