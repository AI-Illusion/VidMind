FROM pytorch/pytorch:2.8.0-cuda12.8-cudnn9-runtime
WORKDIR /app
ENV PYTHONUNBUFFERED=1 PYTHONDONTWRITEBYTECODE=1 \
    HF_HUB_OFFLINE=1 TRANSFORMERS_OFFLINE=1 HF_HUB_DISABLE_TELEMETRY=1 \
    PIP_CACHE_DIR=/root/.cache/pip HOME=/tmp HF_HOME=/tmp/huggingface NUMBA_CACHE_DIR=/tmp/numba \
    LOCAL_ASR_MODEL_DIR=/models/asr LOCAL_MEDIA_PORT=18000 \
    LOCAL_MEDIA_HOST=0.0.0.0 TOKENIZERS_PARALLELISM=false
COPY requirements.txt .
# The upstream meta-package also pulls demo UIs and aligners. Install the inference
# dependencies explicitly to keep the CUDA-enabled torch supplied by the base.
RUN --mount=type=cache,target=/root/.cache/pip \
    python -m pip install --timeout 120 -r requirements.txt && \
    python -m pip install --timeout 120 --no-deps qwen-asr==0.0.6 && \
    ln -s "$(python -c 'import imageio_ffmpeg; print(imageio_ffmpeg.get_ffmpeg_exe())')" /usr/local/bin/ffmpeg && \
    ffmpeg -version >/dev/null && python -c 'from qwen_asr import Qwen3ASRModel'
COPY server.py inference_control.py healthcheck.py test_*.py ./
USER 10001:10001
EXPOSE 18000
CMD ["python", "server.py"]
