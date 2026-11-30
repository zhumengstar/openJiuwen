# 使用镜像加速，自动适配宿主机架构（ARM64/AMD64）
# 注：m.daocloud.io 已不可达，改用 docker.1ms.run
# 基镜像升至 3.12（3.9 已 EOL）；依赖版本见 requirements.txt 头注释
FROM docker.1ms.run/library/python:3.12-slim-bookworm

# 设置工作目录
WORKDIR /app

# 设置环境变量，避免交互式提示并保持日志输出
ENV PYTHONUNBUFFERED=1
ENV DEBIAN_FRONTEND=noninteractive

# 替换 Debian 源为清华大学开源软件镜像站，加速 apt 下载
RUN sed -i 's/deb.debian.org/mirrors.tuna.tsinghua.edu.cn/g' /etc/apt/sources.list.d/debian.sources

# 安装必要的系统依赖 (cv2 等需要)
RUN apt-get update && apt-get install -y \
    libgl1-mesa-glx \
    libglib2.0-0 \
    git \
    build-essential \
    cmake \
    libjpeg-dev \
    && rm -rf /var/lib/apt/lists/*

# 复制依赖列表并使用清华源加速安装
COPY requirements.txt .
# 本地 clip 包（避免 build 时 git clone github，离线可装）
COPY detectors/clip_pkg /app/detectors/clip_pkg
RUN pip install --progress-bar off --default-timeout=1000 \
    -i https://mirrors.aliyun.com/pypi/simple/ \
    --trusted-host mirrors.aliyun.com \
    Cython
RUN pip install --progress-bar off --default-timeout=1000 \
    -i https://mirrors.aliyun.com/pypi/simple/ \
    --trusted-host mirrors.aliyun.com \
    --extra-index-url https://mirror.sjtu.edu.cn/pytorch-wheels/cpu \
    -r requirements.txt

# 复制项目代码（.dockerignore 会自动过滤掉权重和缓存）
COPY . .

# 补充拉取 detectors 子模块源码（第三方检测器源码不随仓库入库，仅保留空目录壳；
# COPY . . 仅复制了空目录壳，此处检测为空时兜底 clone，失败不中断 build）
# 国内网络访问 github 不稳定，采用 github 直连 → gitclone.com 国内镜像 两级兜底
RUN if [ -z "$(ls -A detectors/cnn_detection 2>/dev/null)" ]; then \
      git clone --depth 1 https://github.com/peterwang512/CNNDetection.git detectors/cnn_detection \
        || git clone --depth 1 https://gitclone.com/github.com/peterwang512/CNNDetection.git detectors/cnn_detection \
        || echo "warn: clone cnn_detection failed, skip"; \
    fi && \
    if [ -z "$(ls -A detectors/aide 2>/dev/null)" ]; then \
      git clone --depth 1 https://github.com/ZhendongWang6/AIDE.git detectors/aide \
        || git clone --depth 1 https://gitclone.com/github.com/ZhendongWang6/AIDE.git detectors/aide \
        || echo "warn: clone aide failed, skip"; \
    fi && \
    if [ -z "$(ls -A detectors/dire 2>/dev/null)" ]; then \
      git clone --depth 1 https://github.com/ZhendongWang6/DIRE.git detectors/dire \
        || git clone --depth 1 https://gitclone.com/github.com/ZhendongWang6/DIRE.git detectors/dire \
        || echo "warn: clone dire failed, skip"; \
    fi && \
    if [ -z "$(ls -A detectors/universal_fake_detect 2>/dev/null)" ]; then \
      git clone --depth 1 https://github.com/ZhendongWang6/UniversalFakeDetect.git detectors/universal_fake_detect \
        || git clone --depth 1 https://gitclone.com/github.com/ZhendongWang6/UniversalFakeDetect.git detectors/universal_fake_detect \
        || echo "warn: clone universal_fake_detect failed, skip"; \
    fi && \
    if [ -z "$(ls -A detectors/BR-Gen 2>/dev/null)" ]; then \
      git clone --depth 1 https://github.com/clpbc/BR-Gen.git detectors/BR-Gen \
        || git clone --depth 1 https://gitclone.com/github.com/clpbc/BR-Gen.git detectors/BR-Gen \
        || echo "warn: clone BR-Gen failed, skip"; \
    fi

# 暴露服务端口
EXPOSE 8080

# 启动应用
CMD ["python", "server/app.py"]
