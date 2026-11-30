# coding: utf-8

"""A2A wire 上与上游共用的元数据键。

## 为什么在适配层的根，而不在领域层、也不在任一侧适配器内

**不在领域层**：它是 A2A artifact 元数据的键面约定，取值含协议实现名——领域层的准入
是「L1 权威定义的领域对象」，wire 键不在其列；上游也把它放在 A2A 控制器层
（`A2aPartContent`），不放 `spec/dto/QueryChunk`。

**不在任一侧适配器内**：入站 A2A 执行器给终答 artifact 打标、出站远端客户端识标、
远端事件轨在多跳投射时剥标——三处共用一个来源。放进任一侧，其余两侧就要横向依赖它，
那是同层横向依赖（`layer_lateral_guard` 禁止）。

故落在适配层的根，与 `shadow.py`（影子任务标识）、`task_state_mapping.py` 同档：
**跨适配器共用的约定**。
"""
from __future__ import annotations

import logging
from typing import Any, Mapping, Optional, cast

from agent_runtime.domain.remote.delegation import FAILURE_SCHEMA_VERSION
from agent_runtime.domain.result import (
    ResponseMetadataCyclicError,
    response_metadata_plain_copy,
)

_logger = logging.getLogger(__name__)

#: 终答 artifact 的终态标记键，**逐字取自上游** `A2aPartContent.TERMINAL_RESULT_METADATA`
#: （`openJiuwen/agent-runtime-java` 的 `service/agent-service-app` 的 A2A 控制器层）。
#: 上游远端客户端 `extractTaskResult` 两级取结果的第一级只认这个键；多跳投射时上游
#: `RemoteInvocationBatchCoordinator.forwardRemoteArtifact` 剥的也是它。
TERMINAL_RESULT_META_KEY = "_agentcore_terminal"

#: 任务层失败的结构化错误码键，**逐字取自上游** `A2aErrorMetadata` 的 `KEY`
#: （`openJiuwen/agent-runtime-java` 的 `service/agent-service-app` 的 A2A 控制器层）。
#: 入站失败终态写它、出站读回对端失败时解析它，两侧共用一个来源，故与上面同档。
ERROR_METADATA_KEY = "openjiuwen.error"

#: 响应元数据保留键，**逐字取自上游** `A2aPartContent.RESPONSE_METADATA`
#: （`openJiuwen/agent-runtime-java` 的 A2A 控制器层）。A2A 完成态事件、Task、推送回调体
#: 与远端完成载体上的元数据都挂在这个键下（Feat-Func-001b §4.3/§4.4）。
#: 保留键名不可改（用例 48）。
RESPONSE_METADATA_META_KEY = "_agentcore_response_metadata"

#: 该键下的 schema 版本，逐字取自上游 `A2aErrorMetadata` 的 `SCHEMA_VERSION`。
#: **是字符串不是数字**：上游编码时写的就是字符串，取值形态不一致会让按上游
#: 实现写的调用方在类型判别上落空。
#:
#: **取值来自领域层，不在这里另写一份**：同一个编码还出现在回填给本地智能体的
#: `remoteError` 里（`domain/remote/delegation.py` 的 `RemoteFailureDescriptor.encode`），
#: 领域层够不着本模块，只能由这里向内取，两处的版本号才不会各自漂移。
ERROR_SCHEMA_VERSION = FAILURE_SCHEMA_VERSION

#: 取不到原生错误码时的兜底码，逐字取自上游 A2A 执行件的 `GENERIC_EXECUTION_ERROR`。
#: **无码时也要写这个键**：上游解码把「码为空」与「没有这个键」归成同一档，
#: 省略该键会让调用方分不清对端不支持这个通道与对端支持但这次没有码。
ERROR_FALLBACK_CODE = "AGENT_EXECUTION_FAILED"

#: 同一轮既有远端委派、又有别的中断时的失败原因，逐字取自上游
#: `A2AEnabledServeOrchestrator.handleInterrupt`
#: （`IllegalArgumentException(MIXED_INTERRUPT_ERROR + ": mixed A2A and non-A2A interrupts")`），
#: 「A2A」指远端委派那一类中断（`a2a_delegate`）。编排层不写协议名，由标准协议入口的组合根
#: 把这句注入编排器（`ServeOrchestrator` 的 `mixed_interrupts_error`），故与其余上游原文同放在这里。
MIXED_DELEGATION_INTERRUPTS = "CORE_INTERRUPT_KIND_MIXED_UNSUPPORTED: mixed A2A and non-A2A interrupts"


def response_metadata_of(metadata: Optional[Mapping[str, Any]], *, completed: bool) -> dict[str, Any]:
    """从载体 metadata 读保留键下的响应元数据（Feat-Func-001b §4.4）。

    **共享读取函数**：五种完成载体——流式状态更新、任务对象、终态查询、单消息响应、
    推送回调载荷——共用这一处，读侧容忍、导出侧严格（§10）。

    分支纪律（§4.4）：非完成态一律不读（返回空映射）；保留键缺失按空；读出的值
    不是映射一律按空——这几种情形元数据是附加结果，不拖垮正文的成功。**例外**：带环对象
    显式失败（环在 JSON 里不合法，只可能来自进程内构造的数据），此时成员失败、正文不保留。
    合规映射不设深度上限、原样读出。
    """
    if not completed or metadata is None:
        return {}
    value = metadata.get(RESPONSE_METADATA_META_KEY)
    # 读侧容忍（§10）：缺键或非映射按空、不拖垮正文；plain-copy 递归复制、不设深度上限；
    # 例外是带环对象显式失败（不在 JSON 里合法），成员随之失败。嵌套容器不与载体载荷共引用（改后不波及源）。
    if not isinstance(value, Mapping):
        return {}
    try:
        return cast("dict[str, Any]", response_metadata_plain_copy(value))
    except ResponseMetadataCyclicError:
        # 带环对象在 JSON 里不合法，显式失败优于静默丢弃（任务单 2026-10-21 第 2 节）。
        # **按类型分流，不按文字**（lead-0394）。
        _logger.warning("响应元数据存在循环引用，显式失败", exc_info=True)
        raise
    except Exception:  # noqa: BLE001
        # 宿主映射遍历异常：读取侧容忍（详设 §9.2「载体不合规时按空处理、不让成员失败」），
        # 原文进服务端日志、不外发。
        _logger.warning("响应元数据复制失败，按空处理", exc_info=True)
        return {}
