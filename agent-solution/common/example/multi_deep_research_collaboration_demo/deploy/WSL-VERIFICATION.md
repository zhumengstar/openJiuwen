# WSL 业务验证手册（双 Agent、多轮 A2A）

本文供拿到本 demo 源码的同事在 WSL/Linux 中复现业务验证。所有业务请求都访问具名 A2A URL：`/a2a/agents/agent-a` 或 `/a2a/agents/agent-b`，请求体不传 `agent_id`。Agent A 对 Agent B 的委派由同一 Runtime 自动完成；单独访问 B 只是验证 B 自身的追问能力。

验证目标：A 在人数、月预算、评估周期不全时挂起并追问；信息补齐后调用 B 核查打包资料、计算规划成本并给出选型建议；B 独立接收模糊请求时也会追问。资料是随 JAR 打包的官方文档摘要，成本为演示假设，不是实时联网搜索或真实性能测试。

本次已提供的 WSL 记录中，曾出现 Redis `NOAUTH Authentication required`；修正连接后，A 的首轮请求实际返回了 `TASK_STATE_INPUT_REQUIRED`、`task.id`、`task.contextId` 和 `ask_user` 问题。后续多轮已由操作者完成，但本手册未取得各轮完整响应文件，因此以下最终输出只写复现步骤和检查点，不冒充实测报告。

以下命令均在 **WSL 的 Bash** 执行，不需要 `jq`。示例密钥只写占位符，不要把真实密钥提交到仓库或发到聊天中。

## 1. 构建 JAR

准备 JDK 17+、Maven、Docker、curl、Python 3。示例依赖 Core 0.1.16、Runtime 0.1.3、Runtime Ext 0.1.2；若 Maven 报依赖不存在，先按仓库构建说明将对应制品安装到本地 Maven 仓库。

```bash
cd /mnt/d/code-agent/agent-solution  # 按实际源码位置修改
java -version
mvn -version
python3 --version
mvn -f common/example/multi_deep_research_collaboration_demo/pom.xml package
```

构建产物为 `common/example/multi_deep_research_collaboration_demo/target/multi-deep-research-collaboration-demo-0.1.1.jar`。在 WSL 的 Linux 文件系统中建运行目录，复制 JAR 和外部配置模板：

```bash
DEMO=common/example/multi_deep_research_collaboration_demo
APP="$HOME/apps/multi-deep-research-collaboration-demo"
mkdir -p "$APP/config"
cp "$DEMO/target/multi-deep-research-collaboration-demo-0.1.1.jar" "$APP/app.jar"
cp "$DEMO/deploy/config/application.yml.example" "$APP/config/application.yml"
cp "$DEMO/config/application-redis-checkpointer.yml.example" "$APP/config/application-redis-checkpointer.yml"
cd "$APP"
```

## 2. 启动 Redis 并填写外部配置

本例需要普通 Redis server 保存 checkpoint/A2A task；资料中被比较的 Redis Search 是另一用途，不要求在这个 Redis 容器安装 Search 模块。先检查 Docker 中是否已有同名容器或端口占用：

```bash
docker ps -a --format 'table {{.Names}}\t{{.Status}}\t{{.Ports}}'
```

首次创建时，下面把 WSL/Docker 宿主机的 `6380` 映射到容器的 `6379`。若已经有同名容器且配置正确，启动现有容器即可，不要重复 `docker run`。若 `6380` 也被占用，换一个宿主机端口，并同步修改 YAML 中的 `port`。

```bash
docker run -d \
  --name multi-deep-research-redis \
  --restart unless-stopped \
  -p 6380:6379 \
  -v multi-deep-research-redis-data:/data \
  redis:7-alpine \
  redis-server --requirepass '在此替换Redis密码' --appendonly yes
```

已有容器但处于停止状态时，可执行 `docker start multi-deep-research-redis`。用 `docker ps` 确认端口映射。编辑运行目录下的两个实际配置文件：

```bash
nano config/application.yml
nano config/application-redis-checkpointer.yml
chmod 600 config/application.yml config/application-redis-checkpointer.yml
```

在 `application.yml` 中把 `openjiuwen.demo.research.llm.api-key` 改为自己的有效 Key，并核对 `api-base`、`model-name`、`provider`、`ssl-verify` 是否与使用的 LLM 一致。在 `application-redis-checkpointer.yml` 中使用 `host: 127.0.0.1`、`port: 6380`，把 `encrypted-password` 改为与 `redis-server --requirepass` **完全相同**的密码。当前 Runtime 默认解密器是 passthrough，这个字段填写明文；含 `#` 等特殊字符的密码要用 YAML 引号包住。不要把实际配置文件复制回源码目录或打进 JAR。

可在 Redis 容器内交互检查认证；输入密码时不要把真实密码写进可共享的命令记录：

```bash
docker exec -it multi-deep-research-redis redis-cli
# 在 redis-cli 提示符下依次输入：AUTH <Redis密码>、PING；预期 PONG，然后输入 QUIT。
```

## 3. 启动服务

在第一个 WSL 终端运行，保持终端打开：

```bash
cd "$HOME/apps/multi-deep-research-collaboration-demo"
java -Dfile.encoding=UTF-8 -jar app.jar \
  --spring.profiles.active=redis-checkpointer \
  --spring.config.additional-location=optional:file:./config/
```

确认日志显示两个 Agent 初始化且发现远端 `agent-b`。服务默认监听 `18098`。后续命令在**第二个 WSL 终端**执行；两个终端的 shell 变量不互通。配置文件放在工作目录 `config/`，因此启动命令必须在该工作目录执行。

## 4. 检查两个 Agent Card

```bash
BASE_URL=http://127.0.0.1:18098
curl -sS "$BASE_URL/a2a/agents/agent-a/.well-known/agent-card.json"
curl -sS "$BASE_URL/a2a/agents/agent-b/.well-known/agent-card.json"
```

两张 Card 都能返回，只能说明具名路由和服务已就绪，**不能**证明 Redis 认证、LLM 调用或 A→B 业务链路成功。

## 5. 准备无 jq 的响应查看命令

以下 Bash 函数用 Python 3 读取非流式 `SendMessage` 响应。每轮响应都保存在 `/tmp`；若 JSON-RPC 返回 `error`，函数会报错，先排障再续传。

```bash
task_id() {
  python3 -c 'import json,sys; d=json.load(open(sys.argv[1],encoding="utf-8")); print(d["result"]["task"]["id"])' "$1"
}
context_id() {
  python3 -c 'import json,sys; d=json.load(open(sys.argv[1],encoding="utf-8")); print(d["result"]["task"]["contextId"])' "$1"
}
show_task() {
  python3 - "$1" <<'PY'
import json, sys
with open(sys.argv[1], encoding="utf-8") as file:
    data = json.load(file)
if "error" in data:
    print("JSON-RPC error:", data["error"])
    sys.exit(1)
task = data["result"]["task"]
status = task.get("status", {})
print("state:", status.get("state"))
print("taskId:", task.get("id"))
print("contextId:", task.get("contextId"))
for part in (status.get("message") or {}).get("parts", []):
    if "text" in part:
        print(part["text"])
for artifact in task.get("artifacts", []):
    for part in artifact.get("parts", []):
        if "text" in part:
            print(part["text"])
PY
}
RUN_ID=$(date +%s)
```

如果机器连 Python 3 也没有，可直接查看保存的 JSON，手工把 `result.task.id`、`result.task.contextId` 复制到后续命令中的 `A_TASK_ID`/`A_CONTEXT_ID` 或 `B_TASK_ID`/`B_CONTEXT_ID`。**JSON-RPC 的 `id` 不是 taskId。**

## 6. 验证 Agent A 的四轮对话

每一轮都请求同一个 `/a2a/agents/agent-a`。首轮故意只给业务目标，不给人数、预算、周期。

```bash
A_CONTEXT_ID="wsl-a-$RUN_ID"
A_RESPONSE_1="/tmp/wsl-agent-a-r1-$RUN_ID.json"
curl -sS --max-time 900 -X POST "$BASE_URL/a2a/agents/agent-a" \
  -H 'Content-Type: application/json' \
  --data-binary @- <<JSON | tee "$A_RESPONSE_1"
{
  "jsonrpc": "2.0",
  "id": "wsl-a-$RUN_ID-r1",
  "method": "SendMessage",
  "params": {
    "message": {
      "role": "ROLE_USER",
      "messageId": "wsl-a-$RUN_ID-message-1",
      "contextId": "$A_CONTEXT_ID",
      "parts": [{"text": "请比较 PostgreSQL、OpenSearch 和 Redis Search 的企业知识库检索方案，重点关注中文全文检索和未来向量检索。"}]
    }
  }
}
JSON
show_task "$A_RESPONSE_1"
```

预期 `TASK_STATE_INPUT_REQUIRED`，追问企业人数、每月预算、评估周期。它可能包含 `_interrupt` / `ask_user` 元数据，这是正常的挂起任务，不是业务失败。记录**响应里的** taskId、contextId 再续传。

```bash
A_TASK_ID=$(task_id "$A_RESPONSE_1")
A_CONTEXT_ID=$(context_id "$A_RESPONSE_1")
A_RESPONSE_2="/tmp/wsl-agent-a-r2-$RUN_ID.json"
curl -sS --max-time 900 -X POST "$BASE_URL/a2a/agents/agent-a" \
  -H 'Content-Type: application/json' \
  --data-binary @- <<JSON | tee "$A_RESPONSE_2"
{
  "jsonrpc": "2.0",
  "id": "wsl-a-$RUN_ID-r2",
  "method": "SendMessage",
  "params": {
    "message": {
      "role": "ROLE_USER",
      "messageId": "wsl-a-$RUN_ID-message-2",
      "taskId": "$A_TASK_ID",
      "contextId": "$A_CONTEXT_ID",
      "parts": [{"text": "企业规模200人。"}]
    }
  }
}
JSON
show_task "$A_RESPONSE_2"
```

第二轮只补人数，预期仍为 `TASK_STATE_INPUT_REQUIRED`，继续询问缺少的预算和周期。

```bash
A_TASK_ID=$(task_id "$A_RESPONSE_2")
A_CONTEXT_ID=$(context_id "$A_RESPONSE_2")
A_RESPONSE_3="/tmp/wsl-agent-a-r3-$RUN_ID.json"
curl -sS --max-time 900 -X POST "$BASE_URL/a2a/agents/agent-a" \
  -H 'Content-Type: application/json' \
  --data-binary @- <<JSON | tee "$A_RESPONSE_3"
{
  "jsonrpc": "2.0",
  "id": "wsl-a-$RUN_ID-r3",
  "method": "SendMessage",
  "params": {
    "message": {
      "role": "ROLE_USER",
      "messageId": "wsl-a-$RUN_ID-message-3",
      "taskId": "$A_TASK_ID",
      "contextId": "$A_CONTEXT_ID",
      "parts": [{"text": "每月预算4000元。"}]
    }
  }
}
JSON
show_task "$A_RESPONSE_3"
```

第三轮只补预算，预期仍为 `TASK_STATE_INPUT_REQUIRED`，继续询问评估周期。

```bash
A_TASK_ID=$(task_id "$A_RESPONSE_3")
A_CONTEXT_ID=$(context_id "$A_RESPONSE_3")
A_RESPONSE_4="/tmp/wsl-agent-a-r4-$RUN_ID.json"
curl -sS --max-time 900 -X POST "$BASE_URL/a2a/agents/agent-a" \
  -H 'Content-Type: application/json' \
  --data-binary @- <<JSON | tee "$A_RESPONSE_4"
{
  "jsonrpc": "2.0",
  "id": "wsl-a-$RUN_ID-r4",
  "method": "SendMessage",
  "params": {
    "message": {
      "role": "ROLE_USER",
      "messageId": "wsl-a-$RUN_ID-message-4",
      "taskId": "$A_TASK_ID",
      "contextId": "$A_CONTEXT_ID",
      "parts": [{"text": "评估周期36个月。"}]
    }
  }
}
JSON
show_task "$A_RESPONSE_4"
```

字段齐全后应结束追问，执行 A→B 资料核查和 A 的成本计算。最终文本应以 `【选型建议】` 开头，包含方案能力/限制、规划成本、推荐理由和来源；具体措辞由模型生成，不要求逐字相同。检查服务日志里 B 的 `search_sources`、`read_source` 以及 A 的 `calculate_tco`。如果第四轮仍是 `TASK_STATE_INPUT_REQUIRED`，按响应中的问题继续在**同一 task/context/Agent A URL** 补充，不要新建会话，也不要把 A 的续传请求发给 B。

## 7. 独立验证 Agent B 的两轮对话

B 使用**新的** context，首轮只说“帮我查一下资料”，验证它会追问产品范围/研究目标。

```bash
B_CONTEXT_ID="wsl-b-$RUN_ID"
B_RESPONSE_1="/tmp/wsl-agent-b-r1-$RUN_ID.json"
curl -sS --max-time 900 -X POST "$BASE_URL/a2a/agents/agent-b" \
  -H 'Content-Type: application/json' \
  --data-binary @- <<JSON | tee "$B_RESPONSE_1"
{
  "jsonrpc": "2.0",
  "id": "wsl-b-$RUN_ID-r1",
  "method": "SendMessage",
  "params": {
    "message": {
      "role": "ROLE_USER",
      "messageId": "wsl-b-$RUN_ID-message-1",
      "contextId": "$B_CONTEXT_ID",
      "parts": [{"text": "帮我查一下资料。"}]
    }
  }
}
JSON
show_task "$B_RESPONSE_1"
```

预期 `TASK_STATE_INPUT_REQUIRED`。第二轮在原任务中同时补齐候选产品和检索目标：

```bash
B_TASK_ID=$(task_id "$B_RESPONSE_1")
B_CONTEXT_ID=$(context_id "$B_RESPONSE_1")
B_RESPONSE_2="/tmp/wsl-agent-b-r2-$RUN_ID.json"
curl -sS --max-time 900 -X POST "$BASE_URL/a2a/agents/agent-b" \
  -H 'Content-Type: application/json' \
  --data-binary @- <<JSON | tee "$B_RESPONSE_2"
{
  "jsonrpc": "2.0",
  "id": "wsl-b-$RUN_ID-r2",
  "method": "SendMessage",
  "params": {
    "message": {
      "role": "ROLE_USER",
      "messageId": "wsl-b-$RUN_ID-message-2",
      "taskId": "$B_TASK_ID",
      "contextId": "$B_CONTEXT_ID",
      "parts": [{"text": "请核查 PostgreSQL、OpenSearch 和 Redis Search，场景是200人企业知识库，重点比较中文全文检索能力与未来向量检索的扩展性。"}]
    }
  }
}
JSON
show_task "$B_RESPONSE_2"
```

B 的最终文本应以 `【资料核查】` 开头，包含产品、来源 ID/URL、能力、限制和 `planningEstimate`；日志应出现 B 的 `search_sources`、`read_source`。模型输出可能因调用环境不同而变化，应以实际状态、工具日志和资料字段为准。

## 8. 故障定位与验收

| 现象 | 检查点 |
| --- | --- |
| Card 正常，但业务请求返回 `NOAUTH Authentication required` | 检查 Redis 容器的 `--requirepass` 与外部 `encrypted-password` 是否一致；确认在正确工作目录启动、激活了 `redis-checkpointer` profile，且外部配置目录已加载。修改配置后重启应用。 |
| Docker 提示 `6379`/`6380` 端口已占用 | 查看 `docker ps -a` 和端口映射；本例默认用宿主机 `6380:6379`，换端口时同步修改 YAML。 |
| 业务返回 JSON-RPC `error` | 先看 `error.code`/`error.message` 和服务日志，不要从错误响应提取 taskId。 |
| A 最终只说“B 回显了输入”或缺少来源 | 检查 A→B 的 Runtime 发现/调用日志，以及 B 的 `search_sources`/`read_source` 日志；不能把回显当作有效核查材料。 |
| 第四轮仍追问或续传失败 | 检查每轮取的是否为**上一轮响应**的 `result.task.id`/`contextId`，endpoint 是否未变、`messageId` 是否新值；按最新追问补充。 |
| 无法调用 LLM | 核对外部 `application.yml` 中的 Key、模型、Base URL、网络和 SSL 参数；不要在故障记录中贴出真实 Key。 |

验收时至少保留 A/B 各轮的 JSON 响应、应用日志和两张 Card，确认：A 与 B 首轮各自进入 `TASK_STATE_INPUT_REQUIRED`；同一 task/context 可续传；A 的字段齐全后确实出现 B 的资料工具调用和 A 的成本计算；B 可独立完成资料核查。以上是复现步骤与检查点，不代表本文持有你本机的实际最终响应文件。

停止应用可在第一个终端按 `Ctrl+C`。Redis 若暂不使用可执行 `docker stop multi-deep-research-redis`；不要随意删除 volume，里面可能还有验证状态。需要交付 Docker 部署包时，参见 [Docker 部署说明](README.md)：容器内的 `127.0.0.1` 与 WSL 直跑 JAR 时含义不同，需要按部署网络修改 Redis host。

已在对话或日志中暴露过的 LLM/Redis 凭据应轮换，再交付给部署同事。
