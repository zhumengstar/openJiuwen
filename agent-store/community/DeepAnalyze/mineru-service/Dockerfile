# MinerU local service — based on opendatalab/MinerU (mineru package >= 2.0).
#
# Three build variants via DEVICE arg:
#   DEVICE=cpu   — CPU-only torch wheel
#   DEVICE=cuda  — CUDA torch wheel (NVIDIA)
#   DEVICE=npu   — torch_npu wheel (Ascend 910B3, requires CANN on host)
#
# The mineru package provides the `mineru-api` console script which runs a
# FastAPI server with /file_parse, /tasks, /tasks/{id}, /tasks/{id}/result,
# and /health endpoints — matching DA's mineru-client.ts contract.
#
# Out-of-the-box on Ascend: set DEVICE=npu and run on a host with CANN
# driver installed. The entrypoint auto-detects NPU and configures MinerU.
ARG BASE_IMAGE=python:3.11-slim
FROM ${BASE_IMAGE}

ARG DEVICE=cpu

# Clear inherited host proxy — inside the container, 127.0.0.1 proxy
# (Clash/V2Ray on the host) is unreachable. Chinese mirrors don't need a proxy.
ARG http_proxy=""
ARG https_proxy=""
ARG HTTP_PROXY=""
ARG HTTPS_PROXY=""

ENV DEBIAN_FRONTEND=noninteractive \
    PYTHONUNBUFFERED=1 \
    PIP_NO_CACHE_DIR=1 \
    HF_ENDPOINT=https://hf-mirror.com \
    PIP_INDEX_URL=https://pypi.tuna.tsinghua.edu.cn/simple

# Use Chinese mirrors for apt (Debian Bookworm DEB822 format + legacy format)
RUN sed -i 's|deb.debian.org|mirrors.tuna.tsinghua.edu.cn|g' /etc/apt/sources.list.d/debian.sources 2>/dev/null || true && \
    sed -i 's|deb.debian.org|mirrors.tuna.tsinghua.edu.cn|g' /etc/apt/sources.list 2>/dev/null || true

RUN apt-get update && apt-get install -y --no-install-recommends \
    build-essential \
    libgl1 libglib2.0-0 \
    libgomp1 \
    curl \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /app

# Install torch based on device variant.
# CPU: standard PyPI cpu wheel.
# CUDA: cu121 wheel from pytorch.org.
# NPU (Ascend): torch + torch_npu — pinned versions matching CANN 8.2.RC1.
# torch_npu must match the torch version exactly; for CANN 8.2.RC1 on aarch64
# we use torch 2.10.0 + torch_npu 2.10.0.post2 (same combination used on the
# Ascend 910B3 host). On x86_64 Ascend, use the matching torch_npu wheel.
# Versions are pinned so the NPU build is reproducible — torch_npu's setup.py
# does not tightly constrain torch, so unpinned `pip install torch` could pull
# a torch version that torch_npu cannot import.
RUN if [ "$DEVICE" = "cuda" ]; then \
        pip3 install --extra-index-url https://download.pytorch.org/whl/cu121 torch torchvision; \
    elif [ "$DEVICE" = "npu" ]; then \
        pip3 install torch==2.10.0 torchvision==0.25.0 \
            --index-url https://download.pytorch.org/whl/cpu ; \
        pip3 install torch_npu==2.10.0.post2 ; \
    else \
        pip3 install torch torchvision --index-url https://download.pytorch.org/whl/cpu; \
    fi

# Install MinerU (mineru package replaces magic-pdf as of v2.0).
# The mineru package pulls in fastapi, uvicorn, modelscope, huggingface_hub.
RUN pip3 install mineru==3.4.5 accelerate

# #223 + #241: Missing Python deps that mineru doesn't declare as hard deps.
# - shapely: required by mineru.model.ocr.seal_crop
# - six: required by mineru.model.utils.pytorchocr.data.imaug.operators
# - ftfy: required by unimernet (formula recognition)
# - pyclipper + paddleocr + paddlepaddle: required by OCR text detection
#   (db_postprocess.py imports pyclipper; paddleocr/paddlepaddle provide models)
# - transformers<5: 5.x removed find_pruneable_heads_and_indices (layout model)
RUN pip3 install shapely six ftfy pyclipper paddleocr paddlepaddle "transformers<5"

# Model source is controlled by MINERU_MODEL_SOURCE env var (read by entrypoint.sh).
# Supported values: auto, huggingface, modelscope, local.
# Default: auto (tries modelscope first, falls back to huggingface).
ENV MINERU_MODEL_SOURCE=auto

COPY entrypoint.sh /entrypoint.sh
RUN sed -i 's/\r$//' /entrypoint.sh && chmod +x /entrypoint.sh

EXPOSE 8001
HEALTHCHECK --interval=30s --timeout=10s --start-period=180s --retries=3 \
    CMD curl -f http://localhost:8001/health || exit 1

ENTRYPOINT ["/entrypoint.sh"]
