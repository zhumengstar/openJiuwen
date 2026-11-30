# Scheduling Agent Builder

| 中文名称 | 日程智能体构建器                 |
| ---- | ------------------------ |
| 英文名称 | scheduling-agent-builder |

`v0.1.0` 是一个最小、可组合的 Scheduling Agent 适配构建器。它以调用方提供的
Built-in Solution 为只读输入，在隔离工作区生成、校验并交付适配后的 Solution；公共契约和
运行时公共能力由 `openjiuwen-finance-builder-base` 提供，并以 `openjiuwen==0.1.16` 作为基础依赖。

## 本版交付范围

- `SchedulingAgentOrchestrator`、`SchedulingAgentDeveloper` 和稳定的构建契约；
- 本地构建 CLI、候选产物结构与本地校验；
- 数据准备、评测、候选运行与 WebUI 的包内编排接口；
- 一个不含业务数据、凭据或真实服务地址的请求示例。

本版**不分发** Built-in Scheduling Solution、JiuwenSwarm 子模块、Schedule IT System、Knowledge
Service、Collaboration Gateway、身份模拟服务、数据集、真实运行记录或端到端联调脚本。这些均由
部署方在受控环境提供和管理。

## 安装

Base 是运行时依赖。源码安装时先安装 Base，再安装本 Builder：

```powershell
pip install ../base
pip install .
```

安装 Web 入口时使用：

```powershell
pip install ".[web]"
```

## 最小构建示例

复制并按自己的受控环境更新示例中的本地路径和服务描述：

```powershell
Copy-Item .\examples\builder-request.example.json .\builder-request.json
python -m scheduling_agent_builder build .\builder-request.json
```

`built_in_solution_ref` 必须指向调用方拥有并受控管理的 Built-in Solution。Builder 不接收 Secret，
不执行请求携带的命令，也不原地修改该 Solution。

## 已知限制

`evaluation_live` 和跨服务真实联调需要部署方另行提供身份、排程、知识和协作服务；它们不是本版
公开交付物，也不构成本地 CLI 成功的前提。A2A/真实模型运行时同样应由部署方按其已批准的
openJiuwen 兼容组合安装。

## 发布资料

- [0.1.0 Release Scope](./docs/releases/0.1.0/README.md)
- [文档总入口](./docs/README.md)
- [Minimal request example](./examples/builder-request.example.json)
