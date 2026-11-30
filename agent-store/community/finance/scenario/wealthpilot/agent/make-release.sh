#!/bin/bash
# 组装独立发布包：release/wealthpilot-java-<version>.zip
# 产物自包含（JDK 17 + Python 3.11+ 目标机即可运行）：boot jar + 启动脚本 +
# skills / mcp（均自 workshop 真源拷贝）+ frontend/dist + .env.example。
# 用法：bash make-release.sh [--skip-build]
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$ROOT"

VERSION="$(grep -m1 -o '<version>[^<]*</version>' pom.xml | sed 's/<[^>]*>//g')"
STAGE="release/wealthpilot-java-$VERSION"
ZIP="release/wealthpilot-java-$VERSION.zip"

# JDK/Maven：不硬编码机器特定安装路径；仅在需要构建时要求已配置
if [[ "${1:-}" != "--skip-build" && -z "${WEALTHPILOT_SKIP_BUILD:-}" ]]; then
  if [[ -z "${JAVA_HOME:-}" ]]; then
    echo "未设置 JAVA_HOME：请先 export JAVA_HOME 指向 JDK 17 安装目录（如 /path/to/jdk-17）" >&2
    exit 1
  fi
  export PATH="$JAVA_HOME/bin:$PATH"
  command -v mvn >/dev/null 2>&1 || {
    echo "未找到 mvn：请安装 Maven 并将其 bin 目录加入 PATH" >&2
    exit 1
  }
  echo "== mvn package（--skip-build 可跳过）"
  mvn -q package -DskipTests
fi

JAR="$(ls wealthpilot-boot/target/wealthpilot-boot*.jar 2>/dev/null | grep -v '\.original' | head -1 || true)"
if [[ -z "$JAR" ]]; then
  echo "未找到 boot jar：先构建（mvn -q package -DskipTests）或传 --skip-build 复用已有产物" >&2
  exit 1
fi
if [[ ! -d frontend/dist ]]; then
  echo "缺少 frontend/dist：先构建前端（cd frontend && npm install --registry=https://registry.npmmirror.com && npm run build）" >&2
  exit 1
fi

echo "== 组装 $STAGE"
rm -rf "$STAGE" "$ZIP"
mkdir -p "$STAGE/mcp" "$STAGE/frontend"

cp "$JAR" "$STAGE/wealthpilot-boot.jar"
cp start-backend.sh start-mcp.sh "$STAGE/"
# 技能真源在 workshop 组合包（场景侧 skills/*.ref.yaml 仅引用声明），发布包内嵌副本
SKILLS_SRC="$ROOT/../../../workshop/skills/wealthpilot"
if [[ ! -d "$SKILLS_SRC" ]]; then
  echo "缺少技能真源目录：$SKILLS_SRC" >&2
  exit 1
fi
cp -r "$SKILLS_SRC" "$STAGE/skills"
# MCP 真源同在 workshop（场景侧 mcp/*.ref.yaml 仅引用声明），发布包内嵌副本
MCP_SRC="$ROOT/../../../workshop/mcp/wealth-mcp"
if [[ ! -d "$MCP_SRC" ]]; then
  echo "缺少 MCP 真源目录：$MCP_SRC" >&2
  exit 1
fi
cp -r "$MCP_SRC" "$STAGE/mcp/wealth-mcp"
cp -r frontend/dist "$STAGE/frontend/dist"
cp .env.example "$STAGE/"
# 清理 Python 缓存与开发残留
find "$STAGE" -name __pycache__ -type d -exec rm -rf {} + 2>/dev/null || true
find "$STAGE" -name '*.pyc' -delete 2>/dev/null || true

# 发布包入口：jar 模式 + 预建 data/logs（SQLite 不自建父目录）
cat > "$STAGE/start.sh" <<'EOF'
#!/bin/bash
# 发布包入口：jar 模式启动后端。
# 前置：1) cp .env.example .env 并填入真实凭证；2) 先启动数据面（bash start-mcp.sh）。
DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
mkdir -p "$DIR/data" "$DIR/logs"
export WEALTHPILOT_RUN_MODE=jar
exec bash "$DIR/start-backend.sh"
EOF

echo "== 打包 $ZIP"
powershell.exe -NoProfile -Command "Compress-Archive -Path '$(echo "$STAGE" | sed 's|^|./|')/*' -DestinationPath './$ZIP' -Force" >/dev/null

echo "== 完成：$ZIP"
ls -lh "$ZIP"
echo "部署：解压 → cp .env.example .env 填凭证 → pip install -r mcp/wealth-mcp/requirements.txt（清华源）→ bash start-mcp.sh → bash start.sh"
