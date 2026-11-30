# OpenSearch启动命令
docker run -d \
--name opensearch \
-p 9200:9200 \
-p 9600:9600 \
-e "discovery.type=single-node" \
-e "OPENSEARCH_JAVA_OPTS=-Xms1g1g" \
-e "DISABLE_SECURITY=true" \
-e "OPENSEARCH_INITIAL_ADMIN_PASSWORD=__YOUR_PASSWORD__" \
opensearchproject/opensearch:2.15.0

# 测试命令（HTTPS连接）
curl -k -u admin:__YOUR_PASSWORD__ https://localhost:9200

# 网络配置（openjiuwen容器访问OpenSearch）
# 1. 放通openjiuwen与OpenSearch间网络（代码节点运行在Sandbox容器）
docker network connect docker_proxy_network opensearch
# 2. 验证网络连接（从openjiuwen API容器测试）
docker exec -it api-container curl -k -u admin:__YOUR_PASSWORD__ https://opensearch:9200/_cluster/health
# 3. 验证网络连接（从openjiuwen Sandbox容器测试 - 代码节点实际运行位置）
docker exec -it sandbox-container curl -k -u admin:__YOUR_PASSWORD__ https://opensearch:9200/_cluster/health
# 4. 查看OpenSearch在各网络中的IP地址
docker inspect opensearch --format='{{json .NetworkSettings.Networks}}' | python3 -m json.tool

