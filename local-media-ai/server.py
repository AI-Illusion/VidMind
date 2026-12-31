"""VidMind local speech recognition. Accepts audio only."""

from __future__ import annotations

import asyncio
import base64
import gc
import logging
import os
import shutil
import subprocess
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Any

import numpy as np
import torch
from inference_control import Blocked, Free, Governor, MIB, host_free
from fastapi import FastAPI, File, Form, HTTPException, Request, UploadFile
from qwen_asr import Qwen3ASRModel

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s %(levelname)s [local-media-ai] %(message)s",
)
log = logging.getLogger("local-media-ai")

ROOT_DIR = Path(__file__).resolve().parent.parent
MODEL_ROOT = Path(os.environ.get("LOCAL_MODEL_ROOT", str(ROOT_DIR / "local-models")))
ASR_MODEL_DIR = Path(
    os.environ.get("LOCAL_ASR_MODEL_DIR", str(MODEL_ROOT / "Qwen3-ASR-0.6B"))
)
ASR_MODEL_NAME = os.environ.get("LOCAL_ASR_MODEL_NAME", "qwen3-asr-0.6b")
ASR_MAX_NEW_TOKENS = int(os.environ.get("LOCAL_ASR_MAX_NEW_TOKENS", "1024"))
ASR_CHUNK_SECONDS = max(10, int(os.environ.get("LOCAL_ASR_CHUNK_SECONDS", "30")))
SILENCE_RMS_THRESHOLD = float(os.environ.get("LOCAL_ASR_SILENCE_RMS", "0.00015"))
FFMPEG_BIN = os.environ.get("FFMPEG_BIN") or shutil.which("ffmpeg") or "ffmpeg"

asr_model: Qwen3ASRModel | None = None
asr_executor = ThreadPoolExecutor(max_workers=1, thread_name_prefix="asr-gpu")


def sample_resources():
    ram, commit = host_free()
    gpu = None
    if torch.cuda.is_available():
        free, _ = torch.cuda.mem_get_info()
        # PyTorch can reuse its own inactive allocator blocks.
        reusable = max(0, torch.cuda.memory_reserved() - torch.cuda.memory_allocated())
        gpu = (free + reusable) // MIB
    return Free(ram, commit, gpu)


governor = Governor(sample_resources, {"asr": 1})


async def bounded_inference(audio: bytes, language: str | None):
    try:
        return await governor.run("asr", asr_executor, _transcribe_sync, audio, language)
    except Blocked as exc:
        headers = {"Retry-After": str(exc.seconds)}
        if exc.reason == "busy":
            raise HTTPException(status_code=429, detail="Inference queue full", headers=headers) from exc
        headers["X-VidMind-Circuit"] = exc.reason
        raise HTTPException(status_code=503, detail="Local inference suspended", headers=headers) from exc


def _load_asr() -> Qwen3ASRModel:
    if not ASR_MODEL_DIR.exists():
        raise RuntimeError(f"ASR model directory not found: {ASR_MODEL_DIR}")
    if not torch.cuda.is_available():
        raise RuntimeError("ASR requires NVIDIA GPU access. Check Docker Desktop GPU support.")
    device = "cuda:0"
    dtype = torch.bfloat16
    t0 = time.perf_counter()
    log.info("Loading Qwen3-ASR from %s on %s (%s)...", ASR_MODEL_DIR, device, dtype)
    # Read the mounted model locally before moving it to the GPU.
    model = Qwen3ASRModel.from_pretrained(
        str(ASR_MODEL_DIR),
        dtype=dtype,
        low_cpu_mem_usage=True,
        max_inference_batch_size=1,
        max_new_tokens=ASR_MAX_NEW_TOKENS,
    )
    model.model.to(device)
    model.device = torch.device(device)
    gc.collect()
    torch.cuda.empty_cache()
    elapsed = time.perf_counter() - t0
    vram_mb = (
        round(torch.cuda.memory_allocated() / 1024 / 1024, 1)
        if torch.cuda.is_available()
        else 0.0
    )
    log.info("Loaded Qwen3-ASR in %.2fs (CUDA allocated: %.1f MiB)", elapsed, vram_mb)
    return model


@asynccontextmanager
async def lifespan(_app: FastAPI):
    global asr_model
    asr_model = _load_asr()
    try:
        yield
    finally:
        asr_executor.shutdown(wait=False)


app = FastAPI(title="VidMind Local ASR", lifespan=lifespan)


def _decode_audio_to_16k_mono(audio_bytes: bytes) -> np.ndarray:
    proc = subprocess.run(
        [
            FFMPEG_BIN,
            "-nostdin",
            "-hide_banner",
            "-loglevel",
            "error",
            "-i",
            "pipe:0",
            "-ac",
            "1",
            "-ar",
            "16000",
            "-f",
            "f32le",
            "pipe:1",
        ],
        input=audio_bytes,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        timeout=60,
    )
    if proc.returncode != 0:
        err = proc.stderr.decode("utf-8", errors="ignore").strip()
        raise RuntimeError(f"ffmpeg audio decode failed: {err or proc.returncode}")
    if not proc.stdout:
        return np.zeros(0, dtype=np.float32)
    return np.frombuffer(proc.stdout, dtype=np.float32).copy()


def _transcribe_sync(audio_bytes: bytes, language: str | None = None) -> tuple[str, str, list[dict[str, Any]]]:
    if asr_model is None:
        raise RuntimeError("ASR model not initialized")
    t0 = time.perf_counter()
    wav = _decode_audio_to_16k_mono(audio_bytes)
    duration_sec = len(wav) / 16000.0
    if len(wav) < 1600:
        return "", "silence", []
    rms = float(np.sqrt(np.mean(np.square(wav, dtype=np.float64))))
    if rms < SILENCE_RMS_THRESHOLD:
        log.info("asr_skipped_silence duration=%.1fs rms=%.6f", duration_sec, rms)
        return "", "silence", []
    chunk_samples = ASR_CHUNK_SECONDS * 16000
    parts: list[dict[str, Any]] = []
    lang = "unknown"
    try:
        with torch.inference_mode():
            for offset in range(0, len(wav), chunk_samples):
                piece = wav[offset : offset + chunk_samples]
                if len(piece) < 1600:
                    continue
                piece_rms = float(np.sqrt(np.mean(np.square(piece, dtype=np.float64))))
                if piece_rms < SILENCE_RMS_THRESHOLD:
                    continue
                results = asr_model.transcribe(
                    audio=(piece, 16000),
                    language=language or None,
                    return_time_stamps=False,
                )
                if results:
                    piece_text = (results[0].text or "").strip()
                    if piece_text:
                        parts.append({
                            "startMs": offset // 16,
                            "endMs": (offset + len(piece)) // 16,
                            "text": piece_text,
                        })
                    if lang == "unknown" and results[0].language:
                        lang = results[0].language
    except Exception:
        log.exception("asr_worker_failed duration=%.1fs", duration_sec)
        raise
    finally:
        if torch.cuda.is_available():
            try:
                torch.cuda.empty_cache()
            except Exception:
                pass
    text = "".join(part["text"] for part in parts).strip()
    elapsed = time.perf_counter() - t0
    log.info(
        "asr_done duration=%.1fs lang=%s chars=%d elapsed=%.2fs",
        duration_sec,
        lang,
        len(text),
        elapsed,
    )
    return text, lang, parts


def _decode_data_uri(uri: str) -> bytes:
    if not uri:
        raise HTTPException(status_code=400, detail="empty data URI")
    if "," in uri and uri.startswith("data:"):
        _, b64 = uri.split(",", 1)
    else:
        b64 = uri
    try:
        return base64.b64decode(b64)
    except HTTPException:
        raise
    except Exception as exc:
        raise HTTPException(status_code=400, detail=f"invalid base64 payload: {exc}") from exc


def _chat_completion_response(model_name: str, content: str) -> dict[str, Any]:
    return {
        "id": f"chatcmpl-{uuid.uuid4().hex[:16]}",
        "object": "chat.completion",
        "created": int(time.time()),
        "model": model_name,
        "choices": [
            {
                "index": 0,
                "message": {"role": "assistant", "content": content},
                "finish_reason": "stop",
            }
        ],
        "usage": {"prompt_tokens": 0, "completion_tokens": 0, "total_tokens": 0},
    }


@app.get("/health")
async def health() -> dict[str, Any]:
    control = governor.report()
    cuda_ok = torch.cuda.is_available()
    return {
        "status": "loading" if asr_model is None else
                  "degraded" if control["maxConcurrent"] == 0 else "ok",
        "inference": control,
        "asrModel": ASR_MODEL_NAME,
        "speechWindowSeconds": ASR_CHUNK_SECONDS,
        "cudaAvailable": cuda_ok,
        "gpu": torch.cuda.get_device_name(0) if cuda_ok else None,
        "vramAllocatedMiB": round(torch.cuda.memory_allocated() / 1024 / 1024, 1)
        if cuda_ok
        else 0,
        "vramReservedMiB": round(torch.cuda.memory_reserved() / 1024 / 1024, 1)
        if cuda_ok
        else 0,
    }


@app.get("/v1/models")
def list_models() -> dict[str, Any]:
    models = [
        {"id": ASR_MODEL_NAME, "object": "model", "owned_by": "local"},
    ]
    return {"object": "list", "data": models}


@app.post("/v1/audio/transcriptions")
async def audio_transcriptions(
    file: UploadFile = File(...),
    model: str = Form(default=ASR_MODEL_NAME),
    language: str | None = Form(default=None),
) -> dict[str, Any]:
    if model != ASR_MODEL_NAME:
        raise HTTPException(status_code=400, detail="Unsupported ASR model")
    audio_bytes = await file.read()
    if not audio_bytes:
        raise HTTPException(status_code=400, detail="empty audio file")
    try:
        text, lang, parts = await bounded_inference(audio_bytes, language)
    except HTTPException:
        raise
    except Exception as exc:
        log.exception("asr_transcription_failed")
        raise HTTPException(status_code=500, detail=str(exc)) from exc
    return {"text": text, "language": lang, "model": model, "segments": parts}


@app.post("/v1/chat/completions")
async def chat_completions(request: Request) -> dict[str, Any]:
    body = await request.json()
    model_name = str(body.get("model") or "")
    messages = body.get("messages") or []
    audio_data: str | None = None
    if model_name and model_name != ASR_MODEL_NAME:
        raise HTTPException(status_code=400, detail="Unsupported ASR model")
    for msg in messages:
        content = msg.get("content")
        if isinstance(content, list):
            for part in content:
                if isinstance(part, dict) and part.get("type") == "input_audio":
                    audio_data = (part.get("input_audio") or {}).get("data")

    if audio_data:
        audio_bytes = _decode_data_uri(audio_data)
        try:
            text, _, parts = await bounded_inference(audio_bytes, None)
        except HTTPException:
            raise
        except Exception as exc:
            log.exception("asr_chat_failed")
            raise HTTPException(status_code=500, detail=str(exc)) from exc
        return {**_chat_completion_response(model_name or ASR_MODEL_NAME, text), "segments": parts}

    raise HTTPException(status_code=400, detail="Local ASR expects input_audio content")


if __name__ == "__main__":
    import uvicorn

    host = os.environ.get("LOCAL_MEDIA_HOST", "0.0.0.0")
    port = int(os.environ.get("LOCAL_MEDIA_PORT", "18000"))
    uvicorn.run(app, host=host, port=port, log_level="info")
