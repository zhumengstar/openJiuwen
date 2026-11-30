#!/bin/bash
# 镜像构建脚本
# 用法:
#   ./build_docker.sh            # 构建原生架构镜像（本地开发，速度快）
#   ./build_docker.sh amd64      # 构建 x86_64 镜像（部署到 Linux 服务器）
#   ./build_docker.sh arm64      # 构建 ARM64 镜像

IMAGE_NAME="mantifake"
IMAGE_TAG="latest"

# 先编译前端
echo "========================================" 
echo "📦 开始编译前端页面 (React/Vite)"
echo "========================================" 
cd frontend
npm install
npm run build
cd ..
rm -rf web/*
cp -r frontend/dist/* web/
echo "✅ 前端编译完成并同步到 web/ 目录。"
echo ""

# 平台参数
if [ -n "$1" ]; then
    PLATFORM="linux/$1"
    echo "========================================" 
    echo "🚀 开始构建 MAntiFake Docker 镜像"
    echo "镜像名: ${IMAGE_NAME}:${IMAGE_TAG}"
    echo "目标平台: ${PLATFORM}"
    echo "========================================" 
    docker build --platform ${PLATFORM} -t ${IMAGE_NAME}:${IMAGE_TAG} .
else
    echo "========================================" 
    echo "🚀 开始构建 MAntiFake Docker 镜像"
    echo "镜像名: ${IMAGE_NAME}:${IMAGE_TAG}"
    echo "目标平台: 原生 ($(uname -m))"
    echo "========================================" 
    docker build -t ${IMAGE_NAME}:${IMAGE_TAG} .
fi

if [ $? -eq 0 ]; then
    echo "========================================" 
    echo "✅ 镜像构建成功！"
    echo "👉 运行 ./run_docker.sh [端口号] 来启动容器"
    echo "========================================" 
else
    echo "❌ 镜像构建失败，请检查上方日志。"
fi
