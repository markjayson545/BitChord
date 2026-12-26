FROM python:3.11-slim

ARG ENABLE_CUDA=1

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    OMP_NUM_THREADS=1 \
    OPENBLAS_NUM_THREADS=1 \
    MKL_NUM_THREADS=1 \
    KARAOKE_BACKEND=scnet_q8 \
    KARAOKE_FORMAT=opus \
    KARAOKE_DEVICE=auto \
    INFERENCE_WORKERS=0 \
    GPU_MEM_LIMIT_MB=2560 \
    ORT_THREADS=4 \
    MAX_CACHE_GB=10 \
    MAX_UPLOAD_MB=100 \
    KARAOKE_API_TOKEN="" \
    PORT=8765 \
    CACHE_DIR=/cache \
    MODELS_DIR=/models

RUN apt-get update \
    && apt-get install -y --no-install-recommends ffmpeg curl \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /app

COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt

RUN if [ "$ENABLE_CUDA" = "1" ]; then \
        pip install --no-cache-dir \
            nvidia-cuda-runtime-cu12 \
            nvidia-cublas-cu12 \
            nvidia-cudnn-cu12 \
            nvidia-cufft-cu12 \
            nvidia-curand-cu12 \
        && find /usr/local/lib/python3.11/site-packages/nvidia -maxdepth 2 -type d -name lib > /etc/ld.so.conf.d/nvidia-pip.conf \
        && ldconfig; \
    fi

RUN if [ "$ENABLE_CUDA" = "1" ]; then \
        pip install --no-cache-dir "onnxruntime-gpu[cuda,cudnn]>=1.19,<1.24"; \
    else \
        pip install --no-cache-dir "onnxruntime>=1.19,<2.0"; \
    fi

RUN if [ "$ENABLE_CUDA" = "1" ]; then \
        pip install --no-cache-dir "onnx>=1.16,<2.0"; \
    fi

ENV RESOLVE_TRACK_TITLES=1 \
    KARAOKE_PRECISION=fp32 \
    ORT_THREADS=6

COPY cache.py separator.py app.py ./

RUN mkdir -p /cache /models

VOLUME ["/cache", "/models"]
EXPOSE 8765

HEALTHCHECK --interval=30s --timeout=5s --start-period=60s --retries=3 \
    CMD sh -c 'if [ -n "$KARAOKE_API_TOKEN" ]; then curl -fsS -H "Authorization: Bearer $KARAOKE_API_TOKEN" http://localhost:${PORT:-8765}/v1/health; else curl -fsS http://localhost:${PORT:-8765}/v1/health; fi' || exit 1

CMD ["sh", "-c", "uvicorn app:app --host 0.0.0.0 --port ${PORT:-8765} --timeout-keep-alive 30 --limit-concurrency 64 --no-access-log"]
