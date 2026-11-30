# coding: utf-8

"""northbound 暴露配置的判据（权威 FEAT-001 §4）。

## 这组判据防的是什么

权威 `Technical-AF/docs/develop/02-features/FEAT-001-standardized-agent-service-entrypoint.md:52`
（MUST）「Agent Card 必须支持由**运行时配置**与服务身份信息生成；配置中未声明的字段
必须有可解释的默认值」；同文 `:80`（MUST）「A2A access 配置**必须承载**公开 base URL、
Agent Card 元数据、skills、capabilities、固定 callback receiver path 等 northbound 暴露配置」。

修前的形态是一条**断在中间**的链路：配置化构造件（`agent_runtime/adapters/inbound/a2a/card.py`
里一个只有测试调用的设置类，2026-10-25 已删）在，配置加载器也在，而
`agent_runtime/bootstrap/config/runtime_config.py` 的 `RuntimeConfig`
只有扩展点、生命周期、凭据三段——**没有任何 A2A access 段**。
两端都在、断的是中间：卡片的每一项都只能由宿主编程式传入，配置文件里配什么都不生效。

## 期望值的来源

- 权威 `FEAT-001:52`、`:80`（上引）
- 上游 `openJiuwen/agent-runtime-java` ·
  `service/agent-service-app/src/main/java/com/openjiuwen/service/app/config/A2AProperties.java:27`
  （`publicUrl`）、`:29`（`agentDescription`）、`:35`（`isStreaming`）、`:37`
  （`isPushNotifications`）、`:49`（`skills`）、`:53`（`jsonRpcPath`）、`:73-86`
  （`SkillProperties` 的七个字段）——配置字段面逐项照它
- 回调接收路径**不做成配置项**：权威原文写的是「**固定** callback receiver path」，
  上游落成常量 `service/spec/paths/A2AServicePaths.java:29`，没有对应配置属性

## 每条判据怎样会失败

- 配置段被删或字段改名 → 第一条加载即报
- 组合根不消费配置 → 第二条读到默认卡片
- 显式参数与配置的优先级反了 → 第三条读到配置值
- 空技能列表被当成「没意见」 → 第四条读到配置里的技能
- 回调能力门不读权威键 `openjiuwen.service.a2a.push-notifications` → 第五条红
"""
from __future__ import annotations

import json
import os
import tempfile

from agent_runtime.bootstrap.config.loader import ConfigLoader, ConfigSource, SourceKind
from agent_runtime.bootstrap.config.runtime_config import (
    AgentCardCapabilitiesConfig,
    AgentSkillConfig,
    RuntimeConfig,
)


def _load(document: dict) -> RuntimeConfig:
    """把一份配置文档经**真加载器**绑定成配置对象。

    **不直接构造配置对象**：那样测的是数据类本身，测不到「这一段能不能从
    配置文件读进来」——而链路断的正是那一环。
    """
    # **用上下文管理器而不是 `mkdtemp`**：后者留下的目录没人删，被判 G.FIO.04。
    with tempfile.TemporaryDirectory() as directory:
        path = os.path.join(directory, "runtime.json")
        with open(path, "w", encoding="utf-8") as handle:
            json.dump(document, handle)
        return ConfigLoader().load(
        RuntimeConfig, sources=[ConfigSource(kind=SourceKind.FILE, location=path)]
    )


def test_access_section_loads_from_a_configuration_document() -> None:
    """northbound 暴露配置能从配置文件读进来，字段名即属性路径。

    配置段不存在、或字段改名时，加载器在绑定这一步就报——本条即红。

    权威 `FEAT-001:80`：A2A access 配置须承载公开 base URL、Agent Card 元数据、skills、
    capabilities 与固定 callback receiver path 等北向暴露配置。本判据从一份配置文档里
    把这几项逐个读出来核对——少一项，对外暴露面就有一块由代码默认值代替配置说了算。
    """
    config = _load(
        {
            "a2a_access": {
                "public_url": "https://gw.corp.example/",
                "json_rpc_path": "/a2a",
                "description": "企业网关后的智能体",
                "version": "2.3.0",
                # 取非默认值：取默认值时「这一段没读进来」与「读进来了」读数相同。
                "capabilities": {"streaming": False},
                "skills": [
                    {
                        "id": "balance",
                        "name": "查余额",
                        "description": "查询账户余额",
                        "tags": ["finance"],
                        "input_modes": ["text"],
                    }
                ],
            }
        }
    )

    access = config.a2a_access
    assert access.public_url == "https://gw.corp.example/"
    assert access.description == "企业网关后的智能体"
    assert access.version == "2.3.0"
    assert access.capabilities == AgentCardCapabilitiesConfig(streaming=False)
    assert access.skills == (
        AgentSkillConfig(
            id="balance",
            name="查余额",
            description="查询账户余额",
            tags=("finance",),
            input_modes=("text",),
        ),
    )
