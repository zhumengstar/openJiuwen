# 特性 12：长期记忆与 Operation Evolution

## 特性概述

平台把跨会话的用户偏好/画像与知识包流程改进分成两个受控通道：普通长期记忆用于个性化上下文，Operation Evolution 用于收集流程改进建议并经人工评审后形成补丁。模型不能直接修改知识包正式版本。

## 普通长期记忆

- 记忆作用域目前为用户级，不是公共 Workspace 知识。
- 支持 preference、profile 等受控类型。
- Agent 可通过 `memory` 工具显式存储和检索；前端配置中心支持查看、新增、编辑和归档。
- 存储时执行去重、合并、命中计数和来源记录。
- API 返回稳定 ID，不公开内部存储 URI。

## Operation Evolution

- Agent 可将对 Operation 的改进建议写入 proposal buffer。
- 相似建议按 fingerprint 聚合并累计观察证据。
- 管理接口支持列表、导出、认可、拒绝、提升和暂存补丁。
- 补丁应用前执行路径、版本、内容和并发修订校验。
- 正式修改通过受控文件变更和知识包 mutation 流程完成，触发缓存/证据更新。

## 使用方式

- 用户记忆：配置中心个人设置，或在对话中明确要求记住偏好。
- Evolution：前端 Evolution 工作台查看候选建议，人工评审后再提升或应用。

## 前置条件

- Memory backend 已配置并可用。
- 用户已认证；只能管理自己的普通记忆。
- Evolution 需要明确的知识包、Operation 和版本上下文。
- 应用补丁需要管理权限以及目标版本仍与建议基线一致。

## 边界与注意事项

- Memory 不替代 Session/Run checkpoint，也不应保存密钥或一次性业务数据。
- 示例、历史记忆和旧请求不能作为当前脚本/确定性执行参数来源。
- Evolution proposal 是建议，不是正式知识；未经人工评审不会自动写入知识包。
- 知识包版本已变化时，旧补丁需要重新评估，不能强行套用。

## 主要代码依据

- `consumer/backend/agent/memory/`
- `consumer/backend/agent/tools/memory.py`
- `consumer/backend/api/routes/memories.py`
- `consumer/backend/agent/evolution/`
- `consumer/backend/api/routes/operations.py`
- `consumer/frontend/src/features/evolution/`
- `consumer/frontend/src/features/settings/`

