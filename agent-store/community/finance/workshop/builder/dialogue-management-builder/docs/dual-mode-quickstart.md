# 外呼双模式工作台

使用 Python 3.11 或 3.12，在 `community/finance/workshop/builder/dialogue-management-builder` 目录操作。

## 1. 安装

```powershell
python -m venv .venv
.venv\Scripts\Activate.ps1
python -m pip install -e ../base -e .
```

Linux 激活环境使用 `source .venv/bin/activate`，其余 Python 命令相同。

## 2. 配置与启动

模型配置由服务进程的环境变量读取，对应字段见 `config/models.example.yaml`。

| 环境变量 | 用途与示例 |
|---|---|
| `DIALOGUE_MODEL_BASE_URL` | 由使用者提供的 HTTPS 模型 API 地址 |
| `DIALOGUE_MODEL_NAME` | 所配置模型服务支持的模型标识 |
| `DIALOGUE_MODEL_API_KEY` | 服务端进程内的模型凭据 |
| `DIALOGUE_MODEL_HEADER_ENV_BINDINGS` | 额外 Header 的环境名称映射，例如 `{"userId":"BANK_MODEL_USER","token":"BANK_MODEL_TOKEN"}`；值从对应环境读取 |
| `DIALOGUE_MODEL_TIMEOUT_SECONDS` | 单次模型请求等待时限，默认 20 秒 |
| `DIALOGUE_STATE_DIR` | 本机会话数据目录，保存 SQLite 数据库 |
| `DIALOGUE_DUAL_MODE` | 设置为 `1` 后根页面打开新版工作台，并在启动时预热实际工作流 |

PowerShell：

```powershell
$env:DIALOGUE_DUAL_MODE = '1'
$env:DIALOGUE_STATE_DIR = Join-Path $env:LOCALAPPDATA 'DialogueStudio'
$env:DIALOGUE_MODEL_BASE_URL = '__YOUR_BASE_URL__'
$env:DIALOGUE_MODEL_NAME = '__YOUR_MODEL_NAME__'
$env:DIALOGUE_MODEL_TIMEOUT_SECONDS = '25'
python examples/workbench/server.py
```

请在启动前通过受保护的运行环境设置 `DIALOGUE_MODEL_API_KEY`，并将示例地址和模型名称替换为自己的配置。浏览器进入 `http://127.0.0.1:8810/`。端口占用时，可先设置相同环境，再运行 `python examples/workbench/server.py 8812`，并由启动环境提供 `DIALOGUE_MODEL_API_KEY`。

v2严格和自主模式均需配置对话模型。未配置时，页面会明确报错，本轮状态不更新。模型配置在服务启动时装配，修改后重启服务。

Linux 设置同名变量：

```bash
export DIALOGUE_DUAL_MODE=1
export DIALOGUE_STATE_DIR="$HOME/.local/share/dialogue-studio"
export DIALOGUE_MODEL_BASE_URL=__YOUR_BASE_URL__
export DIALOGUE_MODEL_NAME=__YOUR_MODEL_NAME__
python examples/workbench/server.py
```

本轮实测环境为 Windows 11、Python 3.11；Linux 命令尚未在本轮验收。

## 3. 逐轮演练

1. 选择“还款提醒”，选择严格模式，点击“新建会话”。页面明确标出你正在扮演客户。
2. 依次输入“是我，现在可以说”“我计划周五处理，下午联系我”“对的”。预期前两轮收集信息，第三轮确认后完成全部目标。
3. 新建自主会话，使用相同输入。观察模型合并确认的回复，以及每项进度的客户依据。
4. 测试改口：计划确认后、联系安排尚未提供时输入“改成周一处理”。预期旧计划确认失效，重新确认后继续。
5. 测试“不是本人”“不想聊了”“我要投诉”“再见”。预期停止普通目标推进，未完成事项保留。
6. 点击事实旁的“第 N 轮”定位客户发言；“运行详情”展示实际执行节点、真实耗时及模型调用回执。
7. 刷新页面应恢复保存会话。“会话记录”可载入历史；“对照验收”可分别展示两个独立会话。场景或输入不同会明确提示，不计算改善差值。

## 4. 命令验收

服务运行后，在模块目录执行：

```powershell
python scripts/verify_dual_mode.py --base-url http://127.0.0.1:8810
```

预期输出两行 JSON，严格和自主各自 `result=PASS`、`status=complete`。两种模式记录均包含理解与语义核验的实际模型调用。合成样例位于 `data/evaluation/dual-mode-cases.json`，属于开发演示样例。

## 5. 故障恢复与数据边界

- 模型超时或输出核验失败：页面显示失败原因，已确认信息保持不变。读取最新会话后补充或重试。
- 请求断连：先刷新读取保存结果，确认本轮是否已提交。服务端用操作标识和版本避免重复写入。
- 服务重启：使用同一个 `DIALOGUE_STATE_DIR` 读取既有记录；切换模式会建立新会话。
- 入口监听本机回环地址并校验 Host/同源。本版采用单活进程和合成资料，生产身份、电话线路及多进程部署另行设计。
