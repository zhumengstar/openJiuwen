#!/bin/bash
# 容器启动脚本

IMAGE_NAME="mantifake"
IMAGE_TAG="latest"

# 默认端口 8080，如果提供了参数则使用参数
PORT=${1:-8080}
CONTAINER_NAME="${IMAGE_NAME}_${PORT}"

echo "========================================"
echo "🚀 准备启动 MAntiFake 容器"
echo "端口映射: 宿主机 ${PORT} -> 容器 8080"
echo "========================================"

# 自动增加版本号
echo "📦 自动更新前端版本号..."
python3 -c "
import re
with open('frontend/src/App.tsx', 'r') as f:
    content = f.read()
def replacer(match):
    version = float(match.group(1))
    new_version = f'{version + 0.01:.2f}'
    print(f'  - 版本已升级: v{version:.2f} -> v{new_version}')
    return f'v{new_version}<'
new_content = re.sub(r'v(\d+\.\d+)<', replacer, content)
with open('frontend/src/App.tsx', 'w') as f:
    f.write(new_content)
"

# 在启动容器前自动编译前端
echo ""
echo "📦 检查并编译前端代码..."
cd frontend
if [ ! -d "node_modules" ]; then
    echo "  - 正在安装依赖..."
    npm install
fi
echo "  - 正在执行 Build..."
npm run build
cd ..

echo "  - 同步到 web 目录..."
mkdir -p web
rm -rf web/*
cp -r frontend/dist/* web/
echo "✅ 前端编译与同步完成。"
echo ""

# 先清理同名容器（以防它正占据着我们要用的端口）
if docker ps -a --format '{{.Names}}' | grep -Eq "^${CONTAINER_NAME}\$"; then
    echo "🧹 清理已存在的同名容器: ${CONTAINER_NAME}"
    docker rm -f ${CONTAINER_NAME}
fi

# 再检查端口是否被其他不相关的服务占用
if lsof -Pi :$PORT -sTCP:LISTEN -t >/dev/null ; then
    echo "⚠️ 警告: 宿主机端口 $PORT 已被占用！"
    echo "请尝试使用其他端口，例如: ./run_docker.sh 8081"
    exit 1
fi

# 确保必要的目录存在，防止 docker 以 root 身份创建
mkdir -p models_backup/huggingface models_backup/paddlex uploads results ~/.cache/clip datasets

# 若本地无 mantifake:latest 镜像，则自动构建（首次运行或 Dockerfile 变更后）
if ! docker image inspect ${IMAGE_NAME}:${IMAGE_TAG} >/dev/null 2>&1; then
    echo "🔨 本地未找到 ${IMAGE_NAME}:${IMAGE_TAG} 镜像，开始自动构建..."
    docker build -t ${IMAGE_NAME}:${IMAGE_TAG} . || { echo "❌ 镜像构建失败，请检查 Dockerfile 与网络。"; exit 1; }
    echo "✅ 镜像构建完成。"
fi

# 启动容器
# 添加内存限制，防止模型过大导致崩溃
docker run -d \
  --name ${CONTAINER_NAME} \
  -p ${PORT}:8080 \
  -e HF_ENDPOINT="__YOUR_HF_ENDPOINT__" \
  -e HF_HOME="/root/.cache/huggingface" \
  -v ~/.cache/clip:/root/.cache/clip \
  -v $(pwd)/models_backup/paddlex:/root/.paddlex \
  -v $(pwd)/server/config:/app/server/config \
  -v $(pwd)/models_backup:/app/models_backup \
  -v $(pwd)/models_backup/huggingface:/root/.cache/huggingface \
  -v $(pwd)/uploads:/app/uploads \
  -v $(pwd)/results:/app/results \
  -v $(pwd)/web:/app/web \
  -v $(pwd)/server:/app/server \
  -v $(pwd)/datasets:/app/datasets \
  -v $(pwd)/test_images:/app/test_images \
  --restart unless-stopped \
  --memory=12g \
  --memory-swap=14g \
  ${IMAGE_NAME}:${IMAGE_TAG}

if [ $? -eq 0 ]; then
    echo "========================================"
    echo "✅ 容器已在后台成功启动！"
    echo "🔗 访问地址: http://localhost:${PORT}"
    echo "📜 查看实时日志: docker logs -f ${CONTAINER_NAME}"
    echo "⏹️  停止容器: docker stop ${CONTAINER_NAME}"
    echo "========================================"
else
    echo "❌ 容器启动失败，请检查 Docker 服务状态。"
fi
