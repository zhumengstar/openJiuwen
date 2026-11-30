---
title: Java 最小 Agent Service 工程
description: 可独立执行测试和打包的 ReAct Agent working baseline，包含语义层、服务层、配置与测试
audience: ai-coding
---

# Minimal Agent Service

这是 Java Quick Start 的可独立构建基线：一个 ReAct Agent、一个无外部副作用的 Tool、runtime Handler、服务配置、语义测试和 Spring 装配测试。

## 先运行基线

```bash
mvn test
mvn package
```

以上命令不调用真实 LLM。要启动服务并完成 wire 验证，再设置 `LLM_API_KEY`、`LLM_API_BASE` 和 `LLM_MODEL`：

```bash
mvn spring-boot:run
curl http://127.0.0.1:18091/health
```

随后用 runtime 的 `/v1/query` 协议发送真实请求。没有凭据时不要把构建和装配测试通过描述为 LLM E2E 通过。

## 需要修改的文件

| 文件 | 何时修改 |
| --- | --- |
| `src/main/java/com/acme/notes/agent/NotesAgentDefinition.java` | 修改 Agent 身份、system prompt 和模型策略 |
| `src/main/java/com/acme/notes/agent/TextStatsTool.java` | 替换或增加业务 Tool；保持 ToolCard 与执行体两步注册 |
| `src/main/java/com/acme/notes/service/NotesAgentRuntimeConfiguration.java` | 修改 runtime 组合根和外部配置注入 |
| `src/main/resources/application.yml` | 修改服务身份、端口、A2A Card 和环境变量引用 |
| `src/test/java/com/acme/notes/**` | 同步修改语义和装配证据 |

`service/` 可以依赖 `agent/`，`agent/` 不能依赖 Spring、runtime 或协议层。生成业务工程时替换 `com.acme.notes`，不要改成框架实现包。
