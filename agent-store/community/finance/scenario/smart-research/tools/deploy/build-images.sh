#!/usr/bin/env bash
# fin-agent-framework 容器化镜像构建脚本（本地执行，构建后 save 传 124）
# 前置：本地有 mvn + jdk17 + node + docker
set -e
cd "$(dirname "$0")/../.."  # 到 smart-research 根

# Java 构建（需 JDK17）：未显式给 JAVA_HOME 时从 PATH 上的 java 反推
if [ -z "${JAVA_HOME:-}" ] && command -v java >/dev/null 2>&1; then
  JAVA_HOME="$(dirname "$(dirname "$(readlink -f "$(command -v java)")")")"
fi
export JAVA_HOME
export PATH="$JAVA_HOME/bin:$PATH"
MVN="${MVN:-mvn}"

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
# clean 不能省：git checkout / rsync 刷新源码 mtime 后，maven-jar-plugin 的时间戳比对会被骗过，
# 只重编 classes 不重打包 target/*.jar ⇒ 下游模块取到旧 jar，报 cannot find symbol（-q 下无任何痕迹）。
"$MVN" -pl agents/lead-agent -am clean package -DskipTests -q

echo "=== 3. 构建前端（admin → static 根，user → static/user）==="
(cd dryrun/admin && npm install --silent && npm run build)
(cd dryrun/user && npm install --silent && npm run build)

# 组织 lead-agent 镜像 context：jar + static
echo "=== 4. 组织 lead-agent 镜像 context ==="
# 先整体清空 static 再铺：vite 产物名带 hash，直接 cp 会让历次构建的旧资源无限堆积进镜像。
rm -rf agents/lead-agent/static
mkdir -p agents/lead-agent/static/user
cp -r dryrun/admin/dist/* agents/lead-agent/static/
cp -r dryrun/user/dist/* agents/lead-agent/static/user/

echo "=== 5. 构建 Docker 镜像 ==="
docker build -t fin-lead-agent:0.2.0 agents/lead-agent/

echo "=== 6. 导出镜像 tar（传 124 用 docker load）==="
mkdir -p /tmp/fin-images
docker save fin-lead-agent:0.2.0 -o /tmp/fin-images/fin-lead-agent.tar
ls -lh /tmp/fin-images/

echo "=== 完成 ==="
echo "传 124：scp /tmp/fin-images/*.tar baogu@124.70.111.29:/tmp/"
echo "124 加载：sudo docker load -i /tmp/fin-lead-agent.tar ..."
echo "起服务：docker compose -f /home/baogu/fin-framework/docker-compose.yml up -d"
