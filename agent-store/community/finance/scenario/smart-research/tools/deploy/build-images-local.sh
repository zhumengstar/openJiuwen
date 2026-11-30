#!/usr/bin/env bash
# fin-agent-framework 本地容器化构建脚本（mac 开发机）
# 前置：JDK17 + Maven + Node + Docker；上游制品已 install 到 ~/.m2（见 doc/技术架构选型.md §7.3）
set -e
cd "$(dirname "$0")/../.."  # 到 smart-research 根

export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@17}"
export PATH="$JAVA_HOME/bin:$PATH"

# 步骤 1：装配 frc-sdk 单 jar（E1 后两棵树同构——lead 只依赖 frc-sdk 坐标；framework 六域
#   + standalone-mvp 已 shade 进单 jar，SDK 源码 reactor 在 pom-sdk.xml 归 SDK 流水线，应用
#   reactor 不构建它们。按 agents/framework 目录存在性判「开发树」会踩坑：目录仍在（SDK
#   流水线输入）但根 reactor 无这些模块，-pl 直接报 Could not find the selected project）。
#   m2 已有 → 跳过；否则 install-sdk-jars 取件装配（交付树 conf 自带 TAG；源码仓需
#   SDK_RELEASE_TAG 环境变量，或先跑 SDK 流水线）。SDK_ASSETS 指手工目录（离线场景）。
SDK_VER="$(sed -n 's:.*<sdk.version>\(.*\)</sdk.version>.*:\1:p' pom.xml | head -1 | tr -d ' \t')"
if [ -f "$HOME/.m2/repository/com/openjiuwen/frc-sdk/$SDK_VER/frc-sdk-$SDK_VER.jar" ]; then
  echo "=== 1. m2 已有 frc-sdk $SDK_VER，跳过装配 ==="
elif [ -n "${SDK_ASSETS:-}" ]; then
  echo "=== 1. 装配 frc-sdk 单 jar（手工目录 $SDK_ASSETS）==="
  sh tools/deploy/install-sdk-jars.sh --d2 --assets "$SDK_ASSETS"
else
  echo "=== 1. 装配 frc-sdk 单 jar（取件）==="
  sh tools/deploy/install-sdk-jars.sh --d2
fi

echo "=== 2. 构建 lead-agent fat jar ==="
# clean 不能省：源码 mtime 被刷新后 jar 插件的时间戳比对会跳过重打包，留下陈旧 jar（-q 下无痕迹）。
mvn -pl agents/lead-agent -am clean package -DskipTests -q

echo "=== 3. 构建前端（admin → static 根，user → static/user）==="
(cd dryrun/admin && npm install --silent && npm run build)
(cd dryrun/user && npm install --silent && npm run build)

echo "=== 4. 组织 lead-agent 镜像 context（jar + static）==="
# 先清空 static 再铺：vite 产物名带 hash，直接 cp 会让旧资源无限堆积。
rm -rf agents/lead-agent/static
mkdir -p agents/lead-agent/static/user
cp -r dryrun/admin/dist/* agents/lead-agent/static/
cp -r dryrun/user/dist/* agents/lead-agent/static/user/

echo "=== 构建完成 ==="
echo "下一步：docker compose -f tools/deploy/docker-compose.local.yml up -d --build"
