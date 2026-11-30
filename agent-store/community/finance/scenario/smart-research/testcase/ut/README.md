# smart-research 单元测试（UT）索引

> 本目录**不存放测试代码**，仅作为单元测试的统一入口与索引。
> Java 测试按 Maven 约定**就地**放在各模块 `src/test/java` 下，前端测试就地放在
> `dryrun/*/tests` 下；在此登记位置与运行命令，便于一处查全。

## 运行方式

### 一键脚本

`run-ut.ps1`（Windows）与 `run-ut.sh`（Linux/macOS/Git Bash）顺序执行：
Java 走根目录 `mvn test`（或按 `-Module` 单模块），前端自动遍历
`dryrun/*/package.json` 里的 `test:*` 脚本。清单见 [ut-manifest.json](ut-manifest.json)。

```powershell
# Windows（PowerShell 5+）
.\run-ut.ps1                              # Java + 前端 全量
.\run-ut.ps1 -Target java                 # 仅 Java
.\run-ut.ps1 -Module agents/lead-agent    # 仅单个 Java 模块
.\run-ut.ps1 -Target frontend             # 仅前端
```

```bash
# Linux / macOS / Git Bash
./run-ut.sh                               # Java + 前端 全量
./run-ut.sh java                          # 仅 Java
./run-ut.sh java agents/lead-agent        # 仅单个 Java 模块
./run-ut.sh frontend                      # 仅前端
```

### 手动执行

在 smart-research 根目录执行（Windows 用 `mvn.cmd`）。首次运行前需先本地
`mvn install` 上游两项目（`agent-core-java` 0.1.14 → `agent-runtime-java` 0.1.1，
二者未发布远程仓），再 install 本仓 `frc-sdk` 的 SDK 域模块（`sdk.version` = 0.2.0）。

```bash
# 全量（父 pom 聚合的全部模块）
mvn test

# 单模块（-am 一并构建其依赖模块）
mvn -pl <模块路径> -am test
```

用例数与通过/失败/跳过，见各模块 `target/surefire-reports/`。

## 清单

[ut-manifest.json](ut-manifest.json) 是机器可读的测试清单（Java 模块 + 前端包与脚本），
供脚本与 CI 读取；下方两张表为其可读版本。

## Java 模块索引

| 模块 | 测试根目录 | 框架 | 运行命令 |
|------|-----------|------|----------|
| agents/lead-agent | `agents/lead-agent/src/test/java` | JUnit 5 (Maven Surefire) | `mvn -pl agents/lead-agent -am test` |
| agents/model-gateway | `agents/model-gateway/src/test/java` | JUnit 5 (Maven Surefire) | `mvn -pl agents/model-gateway -am test` |
| tools/search-sdk | `tools/search-sdk/src/test/java` | JUnit 5 (Maven Surefire) | `mvn -pl tools/search-sdk -am test` |
| tools/fin-mcp-server | `tools/fin-mcp-server/src/test/java` | JUnit 5 (Maven Surefire) | `mvn -pl tools/fin-mcp-server -am test` |

> 父 pom（`fin-agent-framework`）当前聚合上述 4 个模块；六域（`framework-core/rag/citation/
> quality/rating/skill`）与 `standalone-mvp` 已随 SDK 出仓（`frc-sdk`），本仓不再包含其源码与单测。

## 前端（TypeScript）索引

前端测试沿用各包自身工具链（`node --test` + esbuild，部分用例用 jsdom），
入口为 `package.json` 的 `test:*` 脚本，**没有聚合的 `npm test`**；运行前需
`npm install`（一键脚本会自动补齐 `node_modules`）。

| 包 | 测试根目录 | 运行方式 | 测试文件数 |
|----|-----------|----------|--------|
| dryrun/admin | `dryrun/admin/tests` | `npm run test:definition` / `test:ledger` | 2 |
| dryrun/user | `dryrun/user/tests` | `npm run test:md-fold` / `test:md-stack` / `test:matcher` / `test:citations` / `test:graph` / `test:citations-ui` / `test:risk` / `test:qa-flow` / `test:qa-ui` / `test:risk-ui` / `test:progressbubble` / `test:retrievalcard` / `test:chatkeys` / `test:ui-tokens` / `test:rating-ui` / `test:idle-suggest` / `test:next-step` | 28 |

## 维护约定

- Java 新增单测：仍放该模块 `src/test/java`；前端新增单测：仍放该包 `tests/`，均不迁入本目录。
- 新增/删除有单测的模块或前端包：同步更新 [ut-manifest.json](ut-manifest.json) 与上表；
  前端新增 `test:*` 脚本会被一键脚本自动发现，但建议一并登记到清单。
