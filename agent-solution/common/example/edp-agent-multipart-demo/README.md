# EDPAgent multipart 上传样例（FEAT-036 R-EDPAgent-1）

与 `edp-agent-integration-demo`（ABCDE 网关协议适配）互补：本工程**不自带协议适配器**，
直接复用引擎内置样例适配器 `com.openjiuwen.edp.config.EdpaCustomRestAdapter`，演示
multipart 文件上传在 custom-rest 入口的 Part 映射。

## 适配器映射

| HTTP 请求内容 | A2A Part |
| --- | --- |
| 表单字段 `message` | `Part(text)` |
| multipart 上传文件 | `Part(raw)`（宿主侧 base64，框架仅保留 raw bytes） |
| 其余表单/JSON 字段 | `Part(data)` |

## 必配项

```yaml
openjiuwen:
  service:
    custom-rest:
      query-path: /v1/projects/{project_id}/conversations/{conversation_id}

spring:
  servlet:
    multipart:
      max-file-size: 12MB    # 高于协议层单文件 10MB，为表单边界留余量
      max-request-size: 100MB
```

Spring Boot 默认 multipart 上限为 1MB/10MB，不配置则 10MB 文件上传不可达
（设计文档 FEAT-036 §6.2）。

## 构建与测试

前置：`edp-agent-engine` 及 OpenJiuwen 三件套已安装到本地 Maven 仓库。

```bash
mvn test          # 集成测试：multipart → parts 映射端到端（仅 mock 终端 agent）
```

## 运行

### 前置 1：Redis（硬依赖）

任务执行依赖 Redis KV store（todo 状态/会话 checkpoint），无 Redis 时应用可启动但任务必失败。请确保本机 `localhost:6379` 可访问一个 Redis 实例。

### 前置 2：模型三件套环境变量

| 环境变量 | 说明 |
| --- | --- |
| `EDP_AGENT_MODEL_API_KEY` | 模型 API key（需与 base_url 供应商匹配） |
| `EDP_AGENT_MODEL_BASE_URL` | OpenAI 兼容 base_url；缺失则启动报 "Backend api_base missing" |
| `EDP_AGENT_MODEL_NAME` | 模型名 |

### 前置 3：场景目录

指向同级 config-driven-demo 工程的现成场景（含完整 governance/agent 配置），以相对路径引用，不依赖本机 checkout 位置：

### 启动（PowerShell 示例，在 edp-agent-multipart-demo 目录）

```powershell
$env:EDP_AGENT_MODEL_API_KEY='<你的模型 API key>'
$env:EDP_AGENT_MODEL_BASE_URL='<OpenAI 兼容 base_url>'
$env:EDP_AGENT_MODEL_NAME='<模型名>'
$env:EDP_AGENT_SCENARIO_HOME='..\edp-agent-config-driven-demo\scenarios\smart-customer-service'
mvn spring-boot:run "-Dformatter.skip=true"   # 默认端口 8290
```

```bash
curl -X POST 'http://localhost:8290/v1/projects/p-1/conversations/conv-1' \
  -H 'Accept: application/json' \
  -F 'message=review the loan contract' \
  -F 'contract=@contract.pdf;type=application/pdf' \
  -F 'order_ref=ORD-2026-001'
```

响应（阻塞模式）：

```json
{"task_id":"task-1","context_id":"conv-1","state":"TASK_STATE_COMPLETED"}
```

SSE 流式模式将 `Accept` 改为 `text/event-stream` 即可。
