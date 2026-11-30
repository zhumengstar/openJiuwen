---
title: SkillHub SPI 二开指导
description: 更换技能材料来源、框架安装方式和可选技能目标解析的三个独立扩展边界。
audience: both
status: verified
---

# SkillHub SPI 二开指导

SkillHub 把“去哪儿取材料”和“材料交给谁”拆成两个用户 SPI，并用可选协议表达“哪个框架实例能接收技能”。这样更换技能中心不会迫使框架 adapter 改动，更换框架也不会迫使技能中心客户端改动。

先按 [SPI 二次开发](../quick-start/extend-openjiuwen.md)判断内建 Provider、Installer 或配置是否确实无法满足，再实现最窄的一个契约。

## 三个扩展边界

| SPI | 责任 | 不负责 |
|---|---|---|
| `SkillHubProvider` | 建立连接、下载材料、校验完整性、释放连接 | 把材料安装到 Agent |
| `SkillMaterialInstaller` | 把已校验的本地材料移交给目标框架实例 | 下载、解析或验证技能中心协议 |
| `SkillTargetResolver` | 可选地解析当前可接收技能的框架实例 | 扩张所有 `AgentHandler` 的方法面 |

Provider 的失败必须使用 `SkillHubErrorCategory` 分类，调用方按枚举分支，不解析异常文本。凭据使用掩码类型，明文只允许在构造认证请求头时显式读取。

## 选择规则

- 技能只是本地 Python 函数：使用 Tool，不引入 SkillHub。
- 技能由现有中心统一管理，但协议不变：使用内建 Provider。
- 企业技能中心协议不同：实现 `SkillHubProvider`。
- 同一技能材料要交给不同 Agent 框架：实现对应 `SkillMaterialInstaller`。
- 某类 adapter 能按请求解析目标实例：额外实现 `SkillTargetResolver`，不要修改 `AgentHandler`。

## 装配与配置

`skill_hub.enabled` 为假时整条链路不装配。启用后，`provider` 配置选择自定义实现名；指定但未发现、实例化失败、端点缺失或鉴权类型非法都应在启动期失败。

具体配置、下载重试、落盘上限和内建实现见 [SkillHub 技能注入](../how-to/skillhub.md)。本页只维护 SPI 分工和实现义务，不重复配置字段。

## 契约测试

1. Provider 启动、完整下载、部分成功、校验失败和幂等停止。
2. 每个错误分类走正确的阻断、降级或重试路径。
3. 下载条目位于配置根目录内，路径存在且可读。
4. Installer 只接收已验证材料；不支持技能的目标记录并放行。
5. TargetResolver 无目标时返回空，不让普通请求失败。
6. 日志、异常和遥测中不出现 token、认证头或预签名地址。

## API 锚点

- `agent_runtime.ports.skill_hub.SkillHubProvider`
- `agent_runtime.ports.skill_hub.SkillMaterialInstaller`
- `agent_runtime.ports.skill_hub.SkillTargetResolver`
- `agent_runtime.ports.skill_hub.SkillHubConfig` / `SkillDownloadReport`
- `agent_runtime.ports.skill_hub.SkillHubError` / `SkillHubErrorCategory`
- `agent_runtime.adapters.outbound.skillhub.factory.build_skill_hub_coordinator`

## See also

- [SkillHub 技能注入](../how-to/skillhub.md)
- [SPI 二次开发七步法](../quick-start/extend-openjiuwen.md)
- [通用契约测试矩阵](contract-testing.md)
- [Tool 指南](../how-to/tools.md)
- [runtime 扩展 API](../api/runtime-ext.md)
- [AgentHandler SPI](agent-handler.md)
