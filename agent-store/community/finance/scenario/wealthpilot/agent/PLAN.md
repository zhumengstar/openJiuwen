# WealthPilot Java 版本开发方案与计划

## 项目定位

将当前 Python/FastAPI 实现的 WealthPilot 整体迁移到 Java 技术栈，使用 openJiuwen 的 `agent-solution` 作为基础，保留 React 前端。

## 目录结构

```
c:/code/WealthPilot-java
├── pom.xml                          # 根聚合 POM
├── wealthpilot-boot/                # Spring Boot 启动模块
├── wealthpilot-api/                 # REST Controller + DTO + 鉴权
├── wealthpilot-agent/               # Agent 运行时、Rails、LLM 适配
├── wealthpilot-domain/              # Entity / Repository / Service
├── wealthpilot-mcp/                 # MCP 客户端
└── wealthpilot-common/              # 公共工具、常量、类型
```

## 技术栈

- Java 17+
- Spring Boot 3.2.5
- Maven 3.9+
- Spring Data JPA + SQLite
- Lombok
- openjiuwen `agent-runtime-java:0.1.2` + `agent-core-java:0.1.15`

## 开发阶段

### Phase 1：项目骨架（当前）

- [x] 创建 Maven 多模块结构
- [x] 编写根 pom.xml 和各模块 pom.xml
- [ ] 跑通 Spring Boot 启动
- [ ] 实现 `/api/health` 和 Bearer 鉴权

### Phase 2：业务 API 与存储层

- [ ] JPA Entity 与 Repository（Session/Message/Memory/McpServer/ModelConfig/AppConfig）
- [ ] StorageService 实现与 Python schema 兼容
- [ ] Customer/Product 透传 MCP 的 API
- [ ] 会话 CRUD API
- [ ] 初印象 SSE 接口（mock LLM 先跑通）

### Phase 3：AgentRuntime 与 LLM 适配

- [ ] 集成 openjiuwen Java SDK
- [ ] 实现 AgentRuntime
- [ ] 实现 CustomerConsistencyRail / ToolTrackingRail
- [ ] GLM 网关 Anthropic 适配
- [ ] 对话 SSE `/api/sessions/{id}/chat`

### Phase 4：管理页 API

- [ ] Skill 管理 API
- [ ] Model 管理 API
- [ ] MCP 管理 API

### Phase 5：前端联调与验证

- [ ] 前端 API 代理到 Java 后端
- [ ] SSE 协议对齐
- [ ] 端到端测试

## 关键文件规划

| 模块 | 文件 | 职责 |
|---|---|---|
| boot | `WealthPilotApplication.java` | 启动入口 |
| boot | `application.yml` | 配置 |
| api | `AuthInterceptor.java` | Bearer 鉴权 |
| api | `HealthController.java` | 健康检查 |
| api | `CustomerController.java` | 客户相关 API |
| api | `SessionController.java` | 会话/对话 API |
| api | `ProductController.java` | 产品 API |
| api | `FirstImpressionController.java` | 初印象 SSE |
| api/admin | `SkillAdminController.java` | 技能管理 |
| api/admin | `ModelAdminController.java` | 模型管理 |
| api/admin | `McpAdminController.java` | MCP 管理 |
| domain | `Store.java` 等实体 | 数据模型 |
| domain | `*Repository.java` | 数据访问 |
| agent | `AgentRuntime.java` | Agent 生命周期 |
| agent | `CustomerConsistencyRail.java` | 客户一致性 rail |
| agent | `ToolTrackingRail.java` | 工具追踪 rail |
| agent | `LlmAdapterFactory.java` | LLM 模型构建 |
| mcp | `WealthMcpClient.java` | MCP 客户端 |
| common | `SseEvent.java` | SSE 事件类型 |

## 下一步行动

由新的开发 agent 接手，继续完成 Phase 1 的剩余工作：
1. 编写 `application.yml`
2. 实现 `HealthController.java`
3. 实现 `AuthInterceptor.java`
4. 跑通 `mvn spring-boot:run` 并验证 `/api/health`
