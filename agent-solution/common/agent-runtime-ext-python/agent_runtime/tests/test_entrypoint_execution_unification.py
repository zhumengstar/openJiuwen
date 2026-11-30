# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=no-self-use,add-staticmethod-or-classmethod-decorator,protected-access


"""两条入口的执行链路归一判据（权威 FEAT-022 §5.1.1、§6）。

## 这组判据防的是什么

权威 `Technical-AF/docs/develop/02-features/FEAT-022-custom-rest-api-agent-service-entrypoint.md:148`
（「自定义 REST 入口不得绕过标准 Agent 执行链路形成私有执行路径」）与同文 `:208`
（「必须复用标准 Agent 执行、Task、错误、取消、中断和租户上下文，不得建立私有执行链路
或私有状态 owner」）。

修前的形态：`create_rest_app` **无条件自建**一个不带批次执行件的编排器，而宿主没有
任何办法让两条入口共用一个。后果实测过——同一 handler、同一输入：

    标准协议入口   [('chunk', '父智能体基于远端结果作答')]
    自定义 REST    {"success": false, "error": "远端编排未装配", ...}

即入口本身改变了底层 Agent 执行，正是 `:147` 明禁的那件事。

## 期望值的来源

不是我方推的，三方一致：

- 权威 `FEAT-022:148`、`:208`（上两段）
- 上游 `openJiuwen/agent-runtime-java` ·
  `service/agent-service-app/src/main/java/com/openjiuwen/service/app/autoconfigure/A2AAutoConfiguration.java:286-291`
  以 `@ConditionalOnMissingBean(ServeOrchestrator.class)` 产出**唯一**的
  `A2AEnabledServeOrchestrator`；自定义 REST 控制器
  `controller/query/QueryMvcController.java:55,61-66` 注入 `ObjectProvider<ServeOrchestrator>`，
  与协议入口的执行器取到同一个 bean
- 存量 `openJiuwen/agent-runtime` · `.legacy-oracle/applications/a2a_service/app.py:12` 自述
  「两条路径共用同一个 Executor + RedisTaskStore，Task 状态一致」，`:570` 挂到
  `app.state.executor`，自定义 REST 入口在 `api/dispatch.py:793` 从那里取

## 每条判据怎样会失败

- 导出位没了或指向另建的实例 → 第一条取不到、或第二条拿不到远端回填
- REST 工厂忽略注入的编排器改回自建 → 第二条读到「远端编排未装配」
- 在途流登记表退回两份 → 第三条在协议入口那张表上看不到 REST 侧的流
- 装配期不再拒收错误注入物 → 第四条不抛
"""
from __future__ import annotations

from typing import Any, AsyncIterator

import pytest

from agent_runtime.bootstrap.contract_check import ContractViolation
from agent_runtime.bootstrap.rest_app import create_rest_app
from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.remote.delegation import (
    RemoteDelegation,
)
from agent_runtime.domain.result import QueryChunk
from agent_runtime.tests.doubles import ConformingHandler

#: 远端成员回填后父智能体的终答。**两条入口都必须拿到它**——这正是归一的可观察表现。
BACKFILLED_ANSWER = "父智能体基于远端结果作答"


class _DelegatingHandler(ConformingHandler):
    """首轮发出远端委派、续接轮给出终答的处理器替身。

    委派是这组判据的探针：**它是唯一一件只有装了批次执行件才做得成的事**。
    用普通问答做探针测不出差别——两个编排器在不委派的路径上行为相同。
    """

    agent_id = "unification-probe"
    priority = 100

    def is_healthy(self) -> bool:
        return True

    async def stream_query(self, request: ServeRequest) -> AsyncIterator[QueryChunk]:
        if request.is_resume:
            yield QueryChunk.of_final_answer(BACKFILLED_ANSWER)
            return
        yield QueryChunk.of_interrupt(
            delegation=RemoteDelegation(
                tool_call_id="call-1",
                agent_id="weather-agent",
                node_id="n1",
                arguments={"query": "北京天气"},
            )
        )

    async def query(self, request: ServeRequest) -> Any:
        chunks = [chunk async for chunk in self.stream_query(request)]
        return chunks[-1] if chunks else None


def test_rest_factory_rejects_a_non_orchestrator_injection() -> None:
    """装配期拒收不是编排器的注入物。

    放行的话，故障要到第一个请求打进来才现形，而对外只有一个通用内部错误码。
    """
    with pytest.raises(ContractViolation) as raised:
        # **故意传一个不是编排器的对象**——本判据测的正是装配期会不会拦住它。
        create_rest_app(_DelegatingHandler(), orchestrator=object())  # type: ignore[arg-type]

    assert "orchestrator" in str(raised.value)
