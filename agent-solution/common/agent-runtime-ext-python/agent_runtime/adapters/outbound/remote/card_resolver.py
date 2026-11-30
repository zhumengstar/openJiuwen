# coding: utf-8

"""远端 Agent Card 拉取 + 目录刷新（FEAT-004 §2：启动/运行期按配置端点拉取 Card）。

httpx GET 远端 card 端点（对齐本项目 card 挂载路径），提取 skills（框架中立 dict）。拉取成功
→ 目录 mark_available；失败/不可达 → mark_unavailable 降级（**不冒充可用**，§5 红线）。httpx
绑定隔离在本 adapter；a2a Card 的 JSON 表面即对外契约（我方 card 端点由 FEAT-001 create_a2a_app 提供）。
"""
from __future__ import annotations

from typing import Any, Optional

from agent_runtime.ports.remote import RemoteAgentCardResolver, normalize_card_url

# a2a Card 端点候选路径（SDK mount /a2a 下的标准路径 + 根路径兼容）。
_CARD_PATHS = ("/a2a/.well-known/agent-card.json", "/.well-known/agent-card.json")


def _first_interface_url(card: dict) -> str:
    """取卡片声明的首个接口 URL。缺失返回空串，由调用方决定回退。"""
    for iface in card.get("supportedInterfaces") or []:
        url = (iface or {}).get("url") or ""
        if url:
            return url
    return ""


class RemoteCardResolver(RemoteAgentCardResolver):
    """拉取远端 A2A Agent Card 并提取 skills（httpx 客户端注入）。

    显式继承端口 `RemoteAgentCardResolver`，端口契约才能在静态检查与装配期被核对。
    沿革见台账 NAR-0337。
    """

    def __init__(self, httpx_client: Any) -> None:
        self._client = httpx_client

    async def fetch(self, base_url: str) -> Optional[dict]:
        """GET 远端 card；返回 {name, description, skills:[...]}；不可达/失败→None。

        description 与 name 一并提取。description 是工具占位描述在技能都没有描述时的回落
        （§4.1）；name 只作诊断标识，不进描述。
        """
        # 归一走端口上的 `normalize_card_url`：它是契约的一部分，不同实现须归一到同一形式，否则同一
        # 远端会因有无尾斜杠在目录里占两个位置。沿革见台账 NAR-0338。
        base = normalize_card_url(base_url)
        # base_url 可能已含 /a2a/ 后缀；同时试去掉该后缀的根。
        roots = [base]
        if base.endswith("/a2a"):
            roots.append(base[: -len("/a2a")])
        for root in roots:
            for path in _CARD_PATHS:
                try:
                    resp = await self._client.get(root + path)
                except Exception:  # noqa: BLE001  网络错误 → 试下一个/降级
                    continue
                if getattr(resp, "status_code", None) == 200:
                    return self._extract(resp.json())
        return None

    @staticmethod
    def _extract(card: dict) -> dict:
        skills_raw = card.get("skills") or []
        skills = [
            {
                "id": s.get("id", ""),
                "name": s.get("name", ""),
                "description": s.get("description", ""),
                "tags": list(s.get("tags", []) or []),
            }
            for s in skills_raw
        ]
        return {
            "name": card.get("name", ""),
            "description": card.get("description", ""),
            "skills": skills,
            # 调用地址取自卡片自述的接口，不是发现时用的那个地址。
            # 二者在 A2A 里职责不同：发现用站点根（well-known 按 RFC 8615 相对根定义），
            # 调用用卡片 supportedInterfaces 里的 URL。取不到则由调用方回退到发现地址。
            "invoke_url": _first_interface_url(card),
        }
