# 特性 10：JiuwenBox 沙箱与脚本安全

## 特性概述

JiuwenBox 将知识包脚本放入独立容器执行，隔离主后端进程、文件系统、网络、凭据和资源。普通脚本支持兼容策略；确定性执行要求沙箱和固定运行时修订可用，不能无声回退到本地进程。

## 核心控制

- 独立 JiuwenBox 容器和专用 Python 运行时。
- 知识包、策略和运行时以只读方式挂载。
- 后端与沙箱通过 Unix Domain Socket 通信，而不是暴露通用远程执行端口。
- 每次执行使用独立工作/产物目录，并限制文件数量、树深、单文件与总大小。
- 约束脚本路径、模块导入、子进程、环境变量、随机数、当前时间和网络访问。
- 设置执行超时、标准输出/错误大小和结果 JSON 大小限制。
- Provider 凭据留在后端，脚本只获得不透明能力 Broker。
- 执行前后复核知识包、策略、运行时和 Provider 修订，防止中途漂移。

## 执行模式

| 模式 | 行为 |
| --- | --- |
| `legacy` | 保持历史本地执行兼容路径 |
| `prefer` | 优先使用 JiuwenBox；对允许兼容的场景按审计规则回落 |
| 确定性执行 | 必须使用受控沙箱；不可用时直接失败 |

## 前置条件

- 已构建并启动与发布版本匹配的 JiuwenBox 镜像。
- `consumer/deploy/jiuwenbox-policy.yaml` 和运行时挂载可读。
- 后端与 JiuwenBox 共享约定的 UDS 和受控目录。
- Docker/Compose 环境支持容器隔离要求。

## 边界与注意事项

- 沙箱减少脚本影响面，但不能把未经审计的任意脚本自动变成可信逻辑。
- 确定性执行不能依赖当前时间、随机源或未锁定网络响应。
- 产物只允许写入指定目录；越界路径和符号链接会被拒绝。
- 兼容回落只适用于普通脚本策略，不能用于要求权威结果的确定性分支。

## 主要代码依据

- `consumer/backend/integration/sandbox/`
- `consumer/backend/onto_sandbox_runtime/`
- `consumer/backend/agent/tools/execute_script.py`
- `consumer/deploy/jiuwenbox/`
- `consumer/deploy/jiuwenbox-policy.yaml`
- `consumer/deploy/build_jiuwenbox.sh`
- `consumer/docs/jiuwenbox-sandbox-design.md`

