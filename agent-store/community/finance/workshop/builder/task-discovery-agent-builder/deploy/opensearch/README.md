# OpenSearch 本地开发组合

该组合只用于 FEAT-026 的本地开发、集成测试和试点前验证。它绑定 `127.0.0.1`，并关闭
安全插件，**不得原样用于共享或生产环境**。生产部署必须由行内平台提供 TLS、身份、网络
隔离、审计、备份、容量和高可用配置。

## 启动

```powershell
Copy-Item .env.example .env
docker compose up -d --wait
Invoke-RestMethod http://127.0.0.1:19200/_cluster/health
```

应用通过 `opensearch-py` 客户端构造 `OpenSearchProjectionStore`。摄取流程先写入版本化
staging index，校验映射、向量维度、批次和文档计数，再以单次 aliases 操作切换 read
alias。失败时 read alias 保持在上一版本。

## 集成测试

```powershell
$env:TASK_DISCOVERY_OPENSEARCH_URL = "http://127.0.0.1:19200"
python -m pytest -p no:cacheprovider -m opensearch tests/integration/test_hybrid_opensearch.py
```

测试只写入合成数据，完成后删除测试索引。不要把真实邮件、待办、制度正文或凭据放入本
地组合。

## 停止与清理

保留数据停止：

```powershell
docker compose down
```

确认不再需要本地投影后删除卷（不可恢复）：

```powershell
docker compose down -v
```
