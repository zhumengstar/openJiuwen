# testcase — 财富客户经理助手测试

| 目录 | 类型 | 说明 |
|------|------|------|
| [ut/](ut/) | 单元测试 | JUnit 5 + Spring Boot Test，随 Maven 模块 `*/src/test/java` 分发 |
| [e2e/](e2e/) | 端到端验收 | 启动脚本 + curl 探针 + 前端冒烟（见 [e2e/README.md](e2e/README.md)） |

## UT

```bash
cd ../../agent
mvn test                    # 全模块
mvn test -pl wealthpilot-agent   # 单模块
```

## E2E

前置：已用 `workshop/mcp/wealth-mcp/scripts/make_templates.py` 生成数据模板并填入脱敏数据；`agent/.env` 已配置模型网关。详见 [e2e/README.md](e2e/README.md)。
