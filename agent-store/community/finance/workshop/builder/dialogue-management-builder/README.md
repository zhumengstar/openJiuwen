# 银行外呼对话管理概念机

本资产使用合成数据演示受审核话术约束下的银行外呼对话管理，不接入真实电话或客户数据。交付包为 `openjiuwen-finance-dialogue-management-builder` 0.2.1。

## 已实现能力

- 话术资产版本治理：流程、节点和话术形成版本引用，发布时检查依赖闭包；输出须通过审核门禁。
- 对话态势与受控决策：结合业务阶段和意图，选择可追溯的动作与审核话术。
- 全局中断：投诉、错号、非本人等事件优先处置。
- 时延与降级：模拟分层处理、超时和降级，并记录原因。
- 双模式文本仿真：严格模式按流程与审核话术推进；自主模式按目标生成回复，并记录事实依据和缺口。
- 本地仿真工作台：使用合成场景进行多轮对话，展示决策和时延。
- 回放评测：复用 Base Evaluation，汇总规则指标和改进建议；建议需人工审核。

详细设计见 [版本治理](docs/architecture/dialogue-assets/L1-architecture.md)、[决策](docs/architecture/dialogue-decision/L1-architecture.md)、[中断](docs/architecture/dialogue-interruption/L1-architecture.md)、[时延](docs/architecture/dialogue-latency/L1-architecture.md)、[工作台](docs/architecture/dialogue-workbench/L1-architecture.md) 和 [评测](docs/architecture/evaluation/L1-architecture.md)。

## 安装和启动

使用 Python 3.11.4–3.13，建议创建独立虚拟环境；本包依赖 openJiuwen 0.1.19.post3，与现有 Intent、Scheduling 的 0.1.16 不同，不应放在同一环境强行安装。原工作台使用本地规则；双模式工作台需要单独配置模型，模型请求会发送合成对话内容。外部模型地址必须使用 HTTPS。

在本目录运行（先安装同目录的 Base）：

```powershell
python -m pip install ../base
python -m pip install ".[test]"
python examples/workbench/server.py
```

浏览器访问 `http://127.0.0.1:8810/`。可通过命令行参数更改端口；示例数据位于 `data/sample/`。服务仅供本机使用，不提供生产认证或多租户能力，请勿代理或暴露到共享网络。

运行概念机回归：

```powershell
python -m pytest tests -q
```

## 使用边界

不包含真实电话线路、生产客户数据、生产认证与多租户，自主模式生成的文本仅用于合成网页仿真，不得作为真实客户可听内容；不替代银行法务及合规审批。下一阶段 Candidate、Solution 构建与自动化交付能力不在本次范围。工作台产生的会话和评测结果仅用于本地演示，不构成真实业务验收。

启用双模式前请阅读 [双模式启动与边界](docs/dual-mode-quickstart.md)。真实电话、生产客户、生产身份、多进程和完整 Builder 自优化不在本次交付范围。
