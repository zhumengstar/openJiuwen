# Modified by 钟河东 — 下架 Docling 运行时依赖

FROM oven/bun:1

WORKDIR /app

# Install Python3 and system libraries
# libreoffice-writer: required for .doc → .docx conversion (legacy Word format)
RUN apt-get update -qq && \
    apt-get install -y -qq --no-install-recommends \
      python3 python3-pip curl libreoffice-writer && \
    rm -rf /var/lib/apt/lists/*

# Install Python packages for local ASR and runtime model support.
# Step 1: Install torch CPU-only first (avoids pulling 2GB+ CUDA libs)
RUN pip3 install --break-system-packages --no-cache-dir \
      torch torchvision \
      --index-url https://download.pytorch.org/whl/cpu && \
    # Step 2: Install remaining packages from Chinese mirror
    pip3 install --break-system-packages --no-cache-dir \
      -i https://mirrors.aliyun.com/pypi/simple/ \
      --trusted-host mirrors.aliyun.com \
      opencv-python-headless \
      onnxruntime \
      openai-whisper>=20230314 && \
    # Step 3: Clean up pip cache
    rm -rf /root/.cache/pip

COPY package.json bun.lockb* ./
RUN bun install --frozen-lockfile --production

COPY . .

RUN mkdir -p /app/data

# Set HF_ENDPOINT for runtime model downloads
ENV HF_ENDPOINT=https://hf-mirror.com
ENV NODE_ENV=production
ENV PORT=21000
ENV DATA_DIR=/app/data

EXPOSE 21000

HEALTHCHECK --interval=30s --timeout=5s --start-period=10s --retries=3 \
  CMD curl -f http://localhost:21000/api/health || exit 1

CMD ["bun", "run", "src/main.ts"]
