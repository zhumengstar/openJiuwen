# 测试说明

本目录存放手机银行场景的测试资产与测试运行入口，工具实现真源位于 `workshop/tools/`。

## 目录结构

```
testcase/
├── agent-auto-test-platform/   # 智能体自动化测试平台：UT/E2E 与启动脚本
├── dryrun/                     # DryRun 演示环境测试：UT/E2E 与启动脚本
└── test-case-generate/         # 测试用例生成器：UT/E2E
```

## workshop 真源引用

`agent-auto-test-platform` 与 `test-case-generate` 的实现位于
`community/finance/workshop/tools/`（场景根目录 `tools/*.ref.yaml` 声明引用）；
本目录维护场景侧配套的 UT/E2E 测试与运行入口（`run-ut.bat` / `run-e2e.bat` /
`start-backend.bat`）。

## 快速开始

```bash
# 单元测试（进入对应子目录）
cd agent-auto-test-platform && run-ut.bat

# 端到端测试（需先启动被测环境，参见 ../dryrun/README.md）
cd dryrun && start-backend.bat && run-e2e.bat
```
