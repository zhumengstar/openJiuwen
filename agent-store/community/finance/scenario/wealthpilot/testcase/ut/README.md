# ut — JUnit 单元测试

单测与被测代码同仓同源，随 Maven 模块分发（不在本目录重复存放）：

| 模块 | 测试根 | 覆盖 |
|------|--------|------|
| wealthpilot-agent | `agent/wealthpilot-agent/src/test/java` | DeepAgent 运行时、`CustomerConsistencyRail` / `ToolTrackingRail`、初印象（提示词/事实压缩/服务）、MCP 与模型注册表 |
| wealthpilot-api | `agent/wealthpilot-api/src/test/java` | Controller 契约测试（客户/产品/会话/初印象/管理页）、DTO、全局异常 |
| wealthpilot-mcp / -domain / -common / -boot | 各自 `src/test/java` | MCP 客户端、存储、公共 DTO、启动配置 |

运行（需 JDK 17 + Maven 3.9+，无需外部服务，SQLite/内存即可）：

```bash
cd ../../agent
mvn test                              # 全量
mvn test -pl wealthpilot-agent -am    # 单模块（含依赖模块）
mvn test -Dtest=CustomerConsistencyRailTest   # 单测类
```
