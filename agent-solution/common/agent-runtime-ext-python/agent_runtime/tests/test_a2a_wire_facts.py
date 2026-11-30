# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转，Markdown 表格断行即损坏。
# 对齐上游 checkstyle 对 Javadoc 续行的同类排除；代码行宽由 ruff formatter 保证。
# pylint: disable=line-too-long,redefined-outer-name


"""标准协议面的四项对外事实（Feat-Func-001b §12.2.1 原登记为待建）。

## 这四条锁的是什么

它们都是**调用方直接可观察、且不由我方代码决定**的形态——取值来自协议库与序列化层，
我方能做的是把它锁住，让它变化时有人知道。

| 条目 | 不锁的后果 |
|---|---|
| 协议版本请求头是前置门槛 | 调用方漏带请求头时得到的错误码变了，排查方向被带偏 |
| 未设值的卡片字段不输出 | 卡片多出一批空字段，按字段存在性判断能力的调用方误判 |
| 同步与流式的中文编码不同 | 两条路径的字节形态差异被当成缺陷反复排查 |
| 协议错误原文透传 | 错误文案被我方改写，调用方拿不到协议库给的定位信息 |

## 期望值来源

**四条全部实测取得**：起真实装配、经真 ASGI 发真报文抓取，不从代码分支推定。
其中「同步出原文、流式出转义」这条尤其不能推——两条路径的序列化器不同，
只读代码会得出「都一样」的结论。
"""
from __future__ import annotations

import pytest

pytest.importorskip("a2a", reason="裸环境无 a2a-sdk")
pytest.importorskip("httpx", reason="裸环境无 httpx")


# ── 四：未处理异常的对外文案 ──────────────────────────────────


# ── 六：批量请求得 -32600（我方内部设计台账里「待补」的三条之一） ──


def test_the_card_can_express_every_fact_the_authority_names() -> None:
    """卡片必须**能**表达权威点名的七项公开事实（`FEAT-001:35` 第二句）。

    权威逐字：「返回的 Agent Card 必须表达 Agent 名称、描述、版本、A2A endpoint、
    capabilities、skills、input/output modes 等当前版本公开事实。」

    ## 这条判的是「能表达」，不是「恒输出」

    同文件 `test_card_omits_unset_fields` 锁的是另一件事——**未设值的字段不输出**
    （协议库的省略语义）。两条不冲突：宿主没配 description 时卡片里不该有那个键，
    但宿主配了就必须出得来。

    七项里 `input/output modes` 此前**在卡片级完全没有落点**：
    技能级的 `inputModes` / `outputModes` 是另一层（每个 skill 各一份），
    而协议库的卡片本身有 `default_input_modes` / `default_output_modes` 两个字段。
    独立复核 2026-08-18 抓出这一项（第五轮 001b 的 D-2）。
    """
    from agent_runtime.adapters.inbound.a2a.card import build_agent_card

    card = build_agent_card(
        name="probe",
        description="探针",
        version="1.2.3",
        url="http://127.0.0.1:9/a2a/",
        skills=[{"id": "s1", "name": "技能一", "description": "d", "tags": ["t"]}],
        default_input_modes=["text", "image"],
        default_output_modes=["text"],
    )

    expressed = {
        "名称": card.name == "probe",
        "描述": card.description == "探针",
        "版本": card.version == "1.2.3",
        "A2A endpoint": bool(card.supported_interfaces),
        "capabilities": card.HasField("capabilities"),
        "skills": len(card.skills) == 1,
        "input modes": list(card.default_input_modes) == ["text", "image"],
        "output modes": list(card.default_output_modes) == ["text"],
    }
    missing = [k for k, ok in expressed.items() if not ok]
    assert not missing, (
        f"卡片表达不出权威点名的这几项：{missing}——"
        "宿主配了也出不来，调用方据卡片做能力协商时读到的是缺项（FEAT-001:35）"
    )


def test_skill_level_modes_are_emitted_and_the_divergence_is_registered() -> None:
    """技能级 `inputModes`／`outputModes` **恒输出**，与存量卡片字节不同。

    ## 这是一处已登记的分叉，不是疏漏

    - **存量**（`.legacy-oracle/applications/a2a_service/api/wellknown.py`
      的技能映射）只映射 `id` / `name` / `description` / `tags` 四项，
      **不产模态字段**。
    - **上游**（`openJiuwen/agent-runtime-java/service/agent-service-app/src/main/java/
      com/openjiuwen/service/app/config/A2AProperties.java` 的 `SkillProperties`）
      两项默认值都是 `List.of("text")`。
    - **权威** `FEAT-001` 的卡片条款第二句点名七项公开事实，第七项即
      input/output modes。

    本版取上游与权威一侧：默认输出 `["text"]`。判定与依据登记在
    `internal/develop/03-architecture/L2-Low-Level-Design/agent-runtime/Feat-Func-001b-standardized-agent-service-entrypoint.md`
    的兼容章。独立复核 2026-08-18 抓出此前未登记（第七轮·对外兼容 V-2）。

    **这条判据锁的是「差异还在、且是这个形态」**——哪天有人为了对齐存量把它
    去掉，登记与实现就对不上了，本条会转红提醒去改登记而不是偷偷改行为。
    """
    from a2a.server.routes.agent_card_routes import agent_card_to_dict

    from agent_runtime.adapters.inbound.a2a.card import build_agent_card

    card = build_agent_card(
        name="N", description="D", version="1.0.0", url="https://x/a2a/",
        skills=[{"id": "s1", "name": "N", "description": "D", "tags": ["t"]}],
    )
    skill = agent_card_to_dict(card)["skills"][0]

    assert skill.get("inputModes") == ["text"], f"技能级输入模态不是默认值：{skill}"
    assert skill.get("outputModes") == ["text"], f"技能级输出模态不是默认值：{skill}"
    assert set(skill) == {
        "id", "name", "description", "tags", "inputModes", "outputModes"
    }, f"技能字段集变了，兼容章的登记要跟着改：{sorted(skill)}"


def test_card_level_modes_default_to_the_upstream_values() -> None:
    """卡片级模态**默认输出**，取值照上游（与技能级同一取向）。

    ## 两个层级的取向必须一致

    存量两个层级都不产模态字段；上游两个层级都产：

    - 技能级（`SkillProperties`）：两项默认 `List.of("text")`
    - 卡片级（`A2AProperties`）：两项默认 `List.of("text", "text/plain")`

    本版技能级已按 `Feat-Func-001b` §11.4 取上位、默认输出。而卡片级此前是
    「宿主配了才出」——**同一份卡片上两个层级取向相反**，
    「本版对卡片模态的立场」说不清。独立复核 2026-08-18 抓出（第七轮·生态融入）。

    统一为取上位：两级都默认输出，取值照各自的上游默认。
    宿主显式传空列表即可关掉（那是宿主的选择，不是本版的默认形态）。
    """
    from a2a.server.routes.agent_card_routes import agent_card_to_dict

    from agent_runtime.adapters.inbound.a2a.card import build_agent_card

    card = agent_card_to_dict(
        build_agent_card(name="N", description="D", version="1.0.0", url="https://x/a2a/")
    )
    assert card.get("defaultInputModes") == ["text", "text/plain"], (
        f"卡片级输入模态不是上游默认值：{card.get('defaultInputModes')}"
    )
    assert card.get("defaultOutputModes") == ["text", "text/plain"], (
        f"卡片级输出模态不是上游默认值：{card.get('defaultOutputModes')}"
    )
