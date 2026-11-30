# toolguardrail-verify-demo（SF-002 测试验证 Demo）

本模块是工具安全护栏（DFX-003 / DFX-004 / FEAT-040）的**动态验证 Demo**，属于测试资产而非产品代码。

## 定位与使用方式

- **不是产品模块**：未挂入任何父 pom 的 `<modules>`，不参与 CI 构建链与制品发布（`maven.deploy.skip=true`、`maven.install.skip=true`）。
- **使用方式**：需要复跑验证时，将仓库克隆到本地，在模块目录手工执行编译与运行：

```bash
cd common/example/toolguardrail-verify-demo
mvn compile
mvn exec:java -Dexec.mainClass=com.openjiuwen.example.guardrailverify.GuardrailVerifyDemo
# 期望输出：PASS=16 FAIL=0
```

## 验证主体

| 类 | 用途 |
|---|---|
| `GuardrailVerifyDemo` | 护栏端到端动态验证（Mock LLM + Mock 工具 + ReActAgent + 同款 rail 链），16 项断言 |
| `ChunkProbe` | StreamMode/chunk 类型探针（OBS-02 调试过程留档） |
| `RiskHintGapProbe` | BUG-05（riskHints 分级不生效）动态验证探针，修复后断言应变化 |

## 为什么没有运行产物入库

`demo-run.txt`、`probe-out.txt`、`logs/*.gz` 等运行输出**不属于代码提交内容**（模块 `.gitignore` 已忽略），历史版本中曾误提交、后续提交已删除。运行证据存档保存在 SF-002 测试仓 `issues清单/证据存档/`，按需复跑上述命令即可重新生成。

## 依赖说明

`agent-core-java` 0.1.15 与 `agent-core-ext-tool-guardrail` 0.1.2 需先安装到本地 Maven 仓库（见 testplan 复现环境说明），或使用可访问的远程仓库。
