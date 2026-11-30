# 使用轻量的Python 3.10镜像作为基础
FROM python:3.10

# 设置工作目录
WORKDIR /app

# 复制依赖文件
COPY requirements.txt .

# 禁用 pip rich 进度条：Docker 18.09 + 较新 glibc 镜像下，rich 进度条会起刷新线程，
# 触发默认 seccomp 拦截 clone3 导致 "can't start new thread" 失败。
ENV PIP_PROGRESS_BAR=off

# 安装依赖（使用清华源加速，提高安装速度）
RUN pip install --no-cache-dir -r requirements.txt -i https://pypi.tuna.tsinghua.edu.cn/simple

# 复制项目代码
COPY main.py .

# 设置Python无缓冲输出，确保日志实时打印
ENV PYTHONUNBUFFERED=1

# 启动服务：通过脚本读取环境变量端口启动
CMD ["sh", "-c", "uvicorn main:app --host 0.0.0.0 --port $SERVICE_PORT"]
