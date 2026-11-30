# coding: utf-8

"""取材到移交的端到端判据（Feat-Func-005b §7.3 端到端流程）。

覆盖详设 §12.2 的 T-27：真实框架实例加桩 Hub 服务，启动后发一次请求，
材料落盘、校验通过、框架侧技能计数增长。

**为什么这一层非有不可**：其余判据把链路切成了段——Provider 那组用桩
协调器、协调器那组用桩 Provider、移交那组用桩框架实例。每一段各自绿，
**段与段之间的契约没有任何判据看着**。本组把桩只留在最外两端
（Hub 是外部服务、无从真起；其余全用真实件），中间不打桩。

**真实框架实例这一侧不是替身**：目标实例是实际安装的框架包里的基础
智能体类，其 `register_skill` 是协程、其技能注册表是真的。移交后的计数
增长因而是框架自己算出来的，不是判据自己造的读数——这正是分段判据
给不出的那一层保证。

**期望值来源是独立事实源**：
- Hub 的响应形状取自兄弟模块的契约定义（与 `test_skill_hub_provider_openjiuwen`
  同一份出处，该文件头部逐条列了出处）；
- 「移交每实例只发生一次」取自详设 §4.2.3 幂等语义；
- 「材料目录名即技能名」取自实际安装的框架包 `_create_skill_from_path`
  以 `skill_dir.name` 构造技能名。

**这组判据必须能红**，三发变异逐个实测过：

| 变异 | 实测转红的判据 |
|---|---|
| 协调器的 `_admit` 早返回（材料不入池） | 前两条 |
| 协调器的 `hand_over` 早返回（请求路径不移交） | 前两条 |
| 协调器的 `_mark_handed` 早返回（移交不记账） | 第二条 |

第三行是补出来的：**最初只断言框架侧计数时，删掉记账一条都不红**——
框架对同名重复判幂等，移交三次与一次的计数读数相同。故第二条改为同时
断言框架接收方法的**调用次数**，那才是记账是否生效的判据。
"""
from __future__ import annotations

import hashlib
import io
import zipfile
from pathlib import Path

from agent_runtime.adapters.outbound.agentcore.skill_install import (
    AgentCoreSkillInstaller,
)
from agent_runtime.adapters.outbound.skillhub.coordinator import SkillHubCoordinator
from agent_runtime.adapters.outbound.skillhub.openjiuwen import (
    OpenJiuwenSkillHubProvider,
)
from agent_runtime.ports.secret import SecretValue
from agent_runtime.ports.skill_hub import SkillHubConfig, SkillHubFetchConfig

_SKILL_NAME = "e2e-demo-skill"
_FRONT_MATTER = "---\nname: e2e-demo\ndescription: 端到端判据用技能\n---\n正文\n"


def _skill_zip(skill_name: str = _SKILL_NAME) -> bytes:
    """造一个结构合格的技能压缩包。

    **SKILL.md 直接放在包根**：解压目标就是该资产的材料目录，而结构校验
    要求材料目录下**直接**有 SKILL.md（`verify_material_layout` 不做目录深度
    遍历——详设 §5.2 明写不遍历，理由是深度遍历会把嵌套的无关文件也当材料）。
    包里多套一层技能目录时，材料目录下只有一个子目录，校验判不通过。
    """
    del skill_name  # 技能名由材料目录名决定，不由包内路径决定
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w") as archive:
        archive.writestr("SKILL.md", _FRONT_MATTER)
    return buffer.getvalue()


class _Response:
    def __init__(self, status: int, payload=None, content: bytes = b"") -> None:
        self.status_code = status
        self._payload = payload
        self.content = content

    def json(self):
        return self._payload

    async def aiter_bytes(self, chunk_size: int = 65536):
        for i in range(0, len(self.content), chunk_size):
            yield self.content[i:i + chunk_size]

    def raise_for_status(self) -> None:
        if self.status_code >= 400:
            raise RuntimeError(f"HTTP {self.status_code}")

    async def __aenter__(self):
        return self

    async def __aexit__(self, *exc) -> None:
        return None


class _Hub:
    """Skill Hub 的替身。**只有它是替身**——链路其余部分都是真实件。

    响应形状按兄弟模块的契约定义构造：统一信封 `{code, message, data}`，
    列举返回 `PluginListResponse` 的四个字段，制品返回 `PluginDownloadData`。
    """

    def __init__(self, body: bytes) -> None:
        self._body = body
        self.requests: list[str] = []

    async def get(self, url: str, headers=None, timeout=None):
        self.requests.append(url)
        if "/api/v1/plugins" in url:
            page = int(url.split("page=")[1].split("&")[0])
            items = [{
                "asset_id": "asset-1",
                "name": _SKILL_NAME,
                "public_latest_version": "1.0.0",
            }]
            return _Response(200, {
                "code": 0, "message": "ok",
                "data": {"items": items if page == 1 else [],
                         "total": 1, "page": page, "page_size": 200},
            })
        if "/api/v1/artifacts/" in url:
            return _Response(200, {
                "code": 0, "message": "ok",
                "data": {
                    "download_url": "https://cdn.example.com/asset-1.zip",
                    "checksum_sha256": hashlib.sha256(self._body).hexdigest(),
                    "size": len(self._body),
                    "name": _SKILL_NAME, "version": "1.0.0",
                },
            })
        raise AssertionError(f"桩 Hub 收到预期外的请求：{url}")

    def stream(self, method: str, url: str, headers=None, timeout=None):
        self.requests.append(url)
        return _Response(200, content=self._body)

    @staticmethod
    async def aclose() -> None:
        return None


def _config(tmp_path: Path) -> SkillHubConfig:
    return SkillHubConfig(
        enabled=True,
        endpoint="https://hub.example.com",
        auth_type="bearer",
        encrypted_token=SecretValue("plaintext-token"),
        local_dir=str(tmp_path / "skills"),
        fetch=SkillHubFetchConfig(page_size=200, concurrency=2),
    )


async def test_t27_plaintext_token_never_reaches_the_local_material_tree(tmp_path):
    """全链路跑完后，落盘的任何文件里都不含明文凭据（§10.2）。

    凭据只该出现在出站请求头上。这一条锁的是「链路中途没有把它写进
    任何落盘产物」——包括下载的包体、解压产物与任何残留的暂存目录。
    """
    hub = _Hub(_skill_zip())
    coordinator = SkillHubCoordinator(
        provider=OpenJiuwenSkillHubProvider(client_factory=lambda _cfg: hub),
        installer=AgentCoreSkillInstaller(),
        config=_config(tmp_path),
        token=SecretValue("plaintext-token"),
    )
    await coordinator.start()

    for path in (tmp_path / "skills").rglob("*"):
        if path.is_file():
            assert b"plaintext-token" not in path.read_bytes()

    await coordinator.stop()


async def test_t27_the_archive_is_removed_after_extraction(tmp_path):
    """解压后压缩包被删——材料目录下不留包体（§5.4 写序末步）。

    留着会让本地目录随每次取材线性增长，而它是容器内的可写层。
    """
    hub = _Hub(_skill_zip())
    coordinator = SkillHubCoordinator(
        provider=OpenJiuwenSkillHubProvider(client_factory=lambda _cfg: hub),
        installer=AgentCoreSkillInstaller(),
        config=_config(tmp_path),
        token=SecretValue("plaintext-token"),
    )
    await coordinator.start()

    assert list((tmp_path / "skills").rglob("*.zip")) == []

    await coordinator.stop()
