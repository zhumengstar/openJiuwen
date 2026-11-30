# coding: utf-8
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转，Markdown 表格断行即损坏。
# 对齐上游 checkstyle 对 Javadoc 续行的同类排除；代码行宽由 ruff formatter 保证。
# pylint: disable=line-too-long


"""默认 Skill Hub 访问实现的判据（Feat-Func-005b §6、§7.1、§8、§10.2）。

覆盖详设 §12.2 的 T-21（认证头二选一）、T-22（摘要不符不解压）、T-23／T-24 在下载链路
上的落点，以及 §12.1 的 V4（默认实现的接口契约）、V5（摘要校验）、V11（凭据不外泄）。

**期望值来源是独立事实源——兄弟模块的契约定义原文**，逐条可查：

| 期望值 | 出处 |
|---|---|
| `/plugins` 与 `/artifacts/{id}` 两个路径 | `openJiuwen/skillhub/marketplace/plugins_market/routers/plugin.py` 的 `plugin_router`／`artifact_router` 的 `prefix` |
| 每页条数上界 200、页码下界 1 | 同仓 `schemas/plugin.py` 的 `PluginListQuery` 两个字段约束 |
| 列举响应的四个字段 | 同文件 `PluginListResponse` |
| 制品响应的五个字段 | 同文件 `PluginDownloadData` |
| 统一信封 `{code, message, data}` | 同仓 `schemas/common.py` 的 `ResponseModel` |
| 两种认证头互斥、同传视为匿名 | 同仓 `core/auth.py` 的 `resolve_viewer_context` 文档串 |
| 不请求命令行形态的制品 | `routers/plugin.py` 的 `is_cli_download` 默认假 |

**这组判据必须能红**：把摘要核对去掉、把两种认证头都送出去、或给预签名下载地址附上
认证头，对应判据立刻失败。
"""
from __future__ import annotations

import hashlib
import json
import zipfile
from pathlib import Path
from typing import Optional

import pytest

from agent_runtime.adapters.outbound.skillhub.openjiuwen import OpenJiuwenSkillHubProvider
from agent_runtime.ports.secret import SecretValue
from agent_runtime.ports.skill_hub import (
    SkillHubConfig,
    SkillHubError,
    SkillHubErrorCategory,
    SkillHubFetchConfig,
)

_TOKEN = "plaintext-token-must-never-appear-anywhere"
_FRONT_MATTER = "---\nname: demo\ndescription: 判据用技能\n---\n正文\n"


def _skill_zip() -> bytes:
    import io

    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w", zipfile.ZIP_DEFLATED) as archive:
        archive.writestr("SKILL.md", _FRONT_MATTER)
        archive.writestr("reference.md", "参考")
    return buffer.getvalue()


class FakeResponse:
    def __init__(self, status_code: int, payload=None, body: bytes = b"") -> None:
        self.status_code = status_code
        self._payload = payload
        self._body = body

    def json(self):
        if self._payload is None:
            raise ValueError("响应体不是 JSON")
        return self._payload

    @property
    def text(self) -> str:
        return json.dumps(self._payload) if self._payload is not None else ""

    async def aiter_bytes(self, chunk_size: int = 65536):
        for start in range(0, len(self._body), chunk_size):
            yield self._body[start:start + chunk_size]

    async def __aenter__(self):
        return self

    async def __aexit__(self, *exc) -> None:
        return None


class FakeHub:
    """兄弟模块的替身：按其契约定义响应，并把收到的请求逐条记下来。

    **记下请求本身**，而不只是返回结果——V4 与 T-21 判的正是「我方构造的请求
    对不对」，那件事只能从请求上看，看不出的话判据就只是在验替身。
    """

    def __init__(self, *, items=None, artifact=None, body: Optional[bytes] = None) -> None:
        self._items = list(items or [])
        self._artifact = artifact
        self._body = body if body is not None else _skill_zip()
        #: 每次 GET 的 (url, headers)，按发生顺序。
        self.requests: list[tuple[str, dict]] = []
        self.closed = False
        #: 覆写某个 URL 前缀的响应；用于造错误码。
        self.overrides: dict[str, FakeResponse] = {}

    def _match_override(self, url: str) -> Optional[FakeResponse]:
        for prefix, response in self.overrides.items():
            if prefix in url:
                return response
        return None

    async def get(self, url: str, headers=None, timeout=None):
        self.requests.append((url, dict(headers or {})))
        override = self._match_override(url)
        if override is not None:
            return override
        if "/api/v1/plugins" in url:
            page_size = int(url.split("page_size=")[1].split("&")[0])
            page = int(url.split("page=")[1].split("&")[0])
            start = (page - 1) * page_size
            window = self._items[start:start + page_size]
            return FakeResponse(200, {
                "code": 200,
                "message": "ok",
                "data": {
                    "page": page,
                    "page_size": page_size,
                    "total": len(self._items),
                    "items": window,
                },
            })
        if "/api/v1/artifacts/" in url:
            return FakeResponse(200, {"code": 200, "message": "ok", "data": self._artifact})
        raise AssertionError(f"替身收到了契约之外的请求：{url}")

    def stream(self, method: str, url: str, headers=None, timeout=None):
        self.requests.append((url, dict(headers or {})))
        override = self._match_override(url)
        if override is not None:
            return override
        return FakeResponse(200, body=self._body)

    async def aclose(self) -> None:
        self.closed = True


def _config(tmp_path: Path, **kwargs) -> SkillHubConfig:
    base = dict(
        enabled=True,
        endpoint="https://hub.invalid/",
        local_dir=str(tmp_path),
        encrypted_token="ciphertext",
        fetch=SkillHubFetchConfig(page_size=200, concurrency=2),
    )
    base.update(kwargs)
    return SkillHubConfig(**base)  # type: ignore[arg-type]


def _artifact(body: bytes, *, name: str = "demo-skill", version: str = "1.0.0") -> dict:
    return {
        "download_url": "https://obs.invalid/presigned/demo.zip?sig=SECRET-SIGNATURE",
        "asset_id": "asset-1",
        "name": name,
        "display_name": "Demo",
        "version": version,
        "file_size": len(body),
        "checksum_sha256": hashlib.sha256(body).hexdigest(),
    }


async def _started(tmp_path, hub: FakeHub, **cfg_kwargs):
    config = _config(tmp_path, **cfg_kwargs)
    provider = OpenJiuwenSkillHubProvider(client_factory=lambda _cfg: hub)
    await provider.start(config, SecretValue(_TOKEN))
    return provider, config


# ── V4 接口契约 ─────────────────────────────────────────────────────────


async def test_v4_list_request_matches_the_sibling_module_contract(tmp_path):
    """列举请求的路径与查询参数与兄弟模块的查询模型一致（V4）。

    `FEAT-005:53` 要求默认 adapter 经 openJiuwen Skill Hub 的服务 API 完成 skill 查询；
    判据比对的是真实发出的请求行，不是实现内部的意图。
    """
    body = _skill_zip()
    hub = FakeHub(
        items=[{"asset_id": "asset-1", "name": "demo", "public_latest_version": "1.0.0"}],
        artifact=_artifact(body),
        body=body,
    )
    provider, config = await _started(tmp_path, hub)

    await provider.download(config, SecretValue(_TOKEN))

    list_url = hub.requests[0][0]
    assert list_url.startswith("https://hub.invalid/api/v1/plugins?")  # 尾斜杠已归一
    assert "plugin_type=skill" in list_url
    assert "page=1" in list_url          # 页码下界为 1
    assert "page_size=200" in list_url   # 每页条数取满服务端上界
    await provider.stop()


async def test_v4_artifact_request_uses_the_version_and_skips_cli_form(tmp_path):
    """制品请求带版本参数，且**不请求命令行形态**（`is_cli_download` 取默认假）。

    默认形态下服务端把首个 SKILL.md 所在目录**本身**打成压缩包，解压结果的根即含
    SKILL.md，正是接收方要的那一层；请求命令行形态会拿到发布时的原始压缩包，
    其包根可能多一层。
    """
    body = _skill_zip()
    hub = FakeHub(
        items=[{"asset_id": "asset-1", "name": "demo", "public_latest_version": "2.3.4"}],
        artifact=_artifact(body, version="2.3.4"),
        body=body,
    )
    provider, config = await _started(tmp_path, hub)

    await provider.download(config, SecretValue(_TOKEN))

    artifact_url = next(u for u, _ in hub.requests if "/api/v1/artifacts/" in u)
    assert artifact_url.startswith("https://hub.invalid/api/v1/artifacts/asset-1")
    assert "version=2.3.4" in artifact_url
    assert "is_cli_download" not in artifact_url
    await provider.stop()


async def test_version_prefers_the_publicly_downloadable_one(tmp_path):
    """两个版本字段同时存在时，取「对外可下载的已过审最新版本」那个。

    差别在兄弟模块的字段说明里逐字写着：`public_latest_version` 是「当前对外可下载／
    展示的已通过审最新版本；**非发布者／非审核员的列表与下载以此为准**」
    （`openJiuwen/skillhub/marketplace/plugins_market/schemas/plugin.py` 的
    `PluginListItem`）。runtime 以普通或匿名身份连接，取错会把一个尚未过审的版本号
    送上去，而服务端对指定了不可下载版本的请求回「不存在或暂不可下载」——
    那条响应在本实现的分类里是**致命**的，一个待审核的新版本会让整个 Agent 起不来。
    """
    body = _skill_zip()
    hub = FakeHub(
        items=[{
            "asset_id": "asset-1",
            "name": "demo",
            "latest_version": "9.9.9-pending",       # 最新，但可能尚未过审
            "public_latest_version": "1.0.0",        # 对外可下载的那个
        }],
        artifact=_artifact(body, version="1.0.0"),
        body=body,
    )
    provider, config = await _started(tmp_path, hub)

    await provider.download(config, SecretValue(_TOKEN))

    artifact_url = next(u for u, _ in hub.requests if "/api/v1/artifacts/" in u)
    assert "version=1.0.0" in artifact_url
    assert "9.9.9" not in artifact_url
    await provider.stop()


async def test_version_is_omitted_when_neither_field_is_present(tmp_path):
    """两个版本字段都没有时**整个省略版本参数**，由服务端自行解析。

    服务端在未指定版本时会解析该资产对外可下载的已过审版本，比客户端猜得准。
    """
    body = _skill_zip()
    hub = FakeHub(
        items=[{"asset_id": "asset-1", "name": "demo"}],
        artifact=_artifact(body),
        body=body,
    )
    provider, config = await _started(tmp_path, hub)

    await provider.download(config, SecretValue(_TOKEN))

    artifact_url = next(u for u, _ in hub.requests if "/api/v1/artifacts/" in u)
    assert "version=" not in artifact_url
    await provider.stop()


async def test_v4_pagination_stops_on_either_termination_condition(tmp_path):
    """翻页两条终止条件满足其一即止（§7.1 该行）。

    **两条并存**：只看总数时，服务端总数统计与实际返回不一致会导致死循环；
    只看本页条数时，恰好整除的最后一页会多请求一次。此处用「条目数恰好等于每页
    条数」这个整除边界验第一条——只靠本页条数的实现会多发一次请求。
    """
    body = _skill_zip()
    items = [{"asset_id": f"asset-{i}", "name": f"n{i}", "public_latest_version": "1.0.0"} for i in range(4)]
    hub = FakeHub(items=items, artifact=_artifact(body), body=body)
    provider, config = await _started(tmp_path, hub, fetch=SkillHubFetchConfig(page_size=4, concurrency=2))

    report = await provider.download(config, SecretValue(_TOKEN))

    list_requests = [u for u, _ in hub.requests if "/api/v1/plugins" in u]
    assert len(list_requests) == 1
    assert len(report.entries) == 4
    await provider.stop()


async def test_entries_carry_asset_id_and_a_real_readable_path(tmp_path):
    """产出条目的路径真实存在且可读，下载失败的条目不出现在里面（SPI 的两条必须保证）。

    `FEAT-005:37` 与 `FEAT-005:113` 要求 runtime 从 Skill Hub 获取并下载可注册材料；
    「下载到了」这句声称的可判形态就是**落盘产物真的读得出内容**，而不是调用发出去了。
    """
    body = _skill_zip()
    hub = FakeHub(
        items=[{"asset_id": "asset-1", "name": "demo", "public_latest_version": "1.0.0"}],
        artifact=_artifact(body),
        body=body,
    )
    provider, config = await _started(tmp_path, hub)

    report = await provider.download(config, SecretValue(_TOKEN))

    assert report.complete is True
    assert len(report.entries) == 1
    entry = report.entries[0]
    assert entry.skill_id == "asset-1"
    assert (entry.local_path / "SKILL.md").read_text(encoding="utf-8") == _FRONT_MATTER
    await provider.stop()


# ── T-21 认证头二选一 ───────────────────────────────────────────────────


@pytest.mark.parametrize(
    "auth_type, expected, forbidden",
    [("bearer", "Authorization", "X-System-Token"), ("system-token", "X-System-Token", "Authorization")],
)
async def test_t21_exactly_one_auth_header_is_sent(tmp_path, auth_type, expected, forbidden):
    """两种认证头**互斥，不得同时送出**（T-21）。

    默认 Hub 的鉴权解析在同时收到两种凭证时**按匿名处理**——「都带上以防万一」
    恰好得到最弱的结果。期望值取自兄弟模块 `resolve_viewer_context` 的文档串。
    """
    body = _skill_zip()
    hub = FakeHub(
        items=[{"asset_id": "asset-1", "name": "demo", "public_latest_version": "1.0.0"}],
        artifact=_artifact(body),
        body=body,
    )
    provider, config = await _started(tmp_path, hub, auth_type=auth_type)

    await provider.download(config, SecretValue(_TOKEN))

    _, headers = hub.requests[0]
    assert expected in headers
    assert forbidden not in headers
    await provider.stop()


async def test_anonymous_access_sends_no_auth_header(tmp_path):
    """空凭据即匿名访问：一个认证头都不带。"""
    body = _skill_zip()
    hub = FakeHub(
        items=[{"asset_id": "asset-1", "name": "demo", "public_latest_version": "1.0.0"}],
        artifact=_artifact(body),
        body=body,
    )
    config = _config(tmp_path)
    provider = OpenJiuwenSkillHubProvider(client_factory=lambda _cfg: hub)
    await provider.start(config, SecretValue(""))

    await provider.download(config, SecretValue(""))

    _, headers = hub.requests[0]
    assert "Authorization" not in headers and "X-System-Token" not in headers
    await provider.stop()


async def test_presigned_download_url_carries_no_auth_header(tmp_path):
    """预签名下载地址**直接 GET，不附带任何认证头**（§7.1 末行）。

    它是服务端签发的地址，认证信息已在地址内；附带认证头既无用，又可能被对象存储
    判为签名冲突。
    """
    body = _skill_zip()
    hub = FakeHub(
        items=[{"asset_id": "asset-1", "name": "demo", "public_latest_version": "1.0.0"}],
        artifact=_artifact(body),
        body=body,
    )
    provider, config = await _started(tmp_path, hub)

    await provider.download(config, SecretValue(_TOKEN))

    presigned = [h for u, h in hub.requests if "presigned" in u]
    assert presigned, "没有发生下载"
    assert all(not h for h in presigned)
    await provider.stop()


# ── V5／T-22 摘要 ───────────────────────────────────────────────────────


async def test_t22_checksum_mismatch_deletes_the_archive_and_never_extracts(tmp_path):
    """摘要不符：压缩包被删、**不解压**、该条目不入产出（V5、T-22）。

    `FEAT-005:38` 的后半——「校验失败的材料不得移交、注册或使用」。判据不止看返回值，
    还看磁盘：坏字节连材料目录都没进去，也就没有任何一条后续路径可能用到它。
    """
    body = _skill_zip()
    artifact = _artifact(body)
    artifact["checksum_sha256"] = "0" * 64  # 与包体不符
    hub = FakeHub(
        items=[{"asset_id": "asset-1", "name": "demo", "public_latest_version": "1.0.0"}],
        artifact=artifact,
        body=body,
    )
    provider, config = await _started(tmp_path, hub)

    report = await provider.download(config, SecretValue(_TOKEN))

    assert report.entries == ()
    assert report.complete is False
    assert list(tmp_path.rglob("*.zip")) == []          # 坏包已删
    assert list(tmp_path.rglob("SKILL.md")) == []       # 坏字节没落到材料目录
    await provider.stop()


async def test_missing_checksum_falls_back_to_conventional_checks(tmp_path):
    """服务端没给摘要时退化为常规校验（非空、可读、结构合格），而不是拒收。

    上位明许校验算法自选：**有可信摘要时核对摘要，没有时执行常规校验**。
    一律拒收会让没配摘要的部署整个用不了本特性。

    这正是 `FEAT-005:114` 的两分支：摘要可得时校验摘要，不可得时退化为常规校验。
    判据走的是后一支——前一支由摘要不符那条判据从反面锁住。
    """
    body = _skill_zip()
    artifact = _artifact(body)
    artifact["checksum_sha256"] = ""
    hub = FakeHub(
        items=[{"asset_id": "asset-1", "name": "demo", "public_latest_version": "1.0.0"}],
        artifact=artifact,
        body=body,
    )
    provider, config = await _started(tmp_path, hub)

    report = await provider.download(config, SecretValue(_TOKEN))

    assert len(report.entries) == 1
    assert await provider.verify(report.entries[0].local_path) is True
    await provider.stop()


# ── 错误分类（§8 的映射表） ─────────────────────────────────────────────


@pytest.mark.parametrize(
    "status_code, category",
    [
        (401, SkillHubErrorCategory.AUTH_FAILED),
        (403, SkillHubErrorCategory.AUTH_FAILED),
        (404, SkillHubErrorCategory.NOT_FOUND),
        (500, SkillHubErrorCategory.CONNECT_FAILED),
        (502, SkillHubErrorCategory.CONNECT_FAILED),
    ],
)
async def test_http_status_maps_to_the_designed_category(tmp_path, status_code, category):
    """响应码到失败分类的映射逐条对准 §8 的错误处理表。

    `FEAT-005:44` 要求六类失败各有**明确**的诊断。「明确」在本实现里的形态是枚举分类
    而非文本——文本会因语言、版本与脱敏策略而变，分类不会；判据据此比对分类而非消息。
    """
    hub = FakeHub(items=[], artifact=None)
    hub.overrides["/api/v1/plugins"] = FakeResponse(status_code, {"code": status_code})
    provider, config = await _started(tmp_path, hub)

    with pytest.raises(SkillHubError) as caught:
        await provider.download(config, SecretValue(_TOKEN))

    assert caught.value.category is category
    await provider.stop()


async def test_invalid_parameter_maps_to_the_non_retryable_category(tmp_path):
    """服务端判为参数非法（400 加参数类错误码）→ 不可重试分类（§4.3.1）。

    同样的请求重发多少次都得到同样的结果；而每次成功取到制品元信息还会让兄弟模块
    累加该资产的安装计数，无效重试会污染其运营统计。
    """
    hub = FakeHub(items=[], artifact=None)
    hub.overrides["/api/v1/plugins"] = FakeResponse(
        400, {"code": 400, "error_code": "SKILLHUB_PLUGIN_VERSION_INVALID", "message": "version 参数格式错误"}
    )
    provider, config = await _started(tmp_path, hub)

    with pytest.raises(SkillHubError) as caught:
        await provider.download(config, SecretValue(_TOKEN))

    assert caught.value.category is SkillHubErrorCategory.UNSUPPORTED
    await provider.stop()


async def test_missing_data_field_is_a_connect_failure(tmp_path):
    """统一信封里 `data` 缺失或为空视为响应异常，归连接失败分类（§7.1 该行）。"""
    hub = FakeHub(items=[], artifact=None)
    hub.overrides["/api/v1/plugins"] = FakeResponse(200, {"code": 200, "message": "ok"})
    provider, config = await _started(tmp_path, hub)

    with pytest.raises(SkillHubError) as caught:
        await provider.download(config, SecretValue(_TOKEN))

    assert caught.value.category is SkillHubErrorCategory.CONNECT_FAILED
    await provider.stop()


async def test_download_failure_of_one_entry_keeps_the_others(tmp_path):
    """单条下载失败不拖垮整批：其余条目照常产出，`complete` 转假（部分成功是合法结果）。"""
    body = _skill_zip()
    hub = FakeHub(
        items=[
            {"asset_id": "asset-1", "name": "good", "public_latest_version": "1.0.0"},
            {"asset_id": "asset-2", "name": "bad", "public_latest_version": "1.0.0"},
        ],
        artifact=_artifact(body),
        body=body,
    )
    original_get = hub.get

    async def flaky_get(url, headers=None, timeout=None):
        if "/artifacts/asset-2" in url:
            return FakeResponse(500, {"code": 500})
        return await original_get(url, headers=headers, timeout=timeout)

    hub.get = flaky_get  # type: ignore[assignment]
    provider, config = await _started(tmp_path, hub)

    report = await provider.download(config, SecretValue(_TOKEN))

    assert [e.skill_id for e in report.entries] == ["asset-1"]
    assert report.complete is False
    await provider.stop()


async def test_download_before_start_is_a_connect_failure(tmp_path):
    """没启动就下载：给出明确的连接失败，**不静默返回空**。

    静默返回空会被调用方读成「Hub 上没有可见 skill」，与真实原因南辕北辙。
    """
    provider = OpenJiuwenSkillHubProvider(client_factory=lambda _cfg: FakeHub())

    with pytest.raises(SkillHubError) as caught:
        await provider.download(_config(tmp_path), SecretValue(_TOKEN))

    assert caught.value.category is SkillHubErrorCategory.CONNECT_FAILED


async def test_stop_is_repeatable_and_releases_the_client(tmp_path):
    """`stop()` 释放连接资源，且**可重复调用而不抛出**（SPI 的必须保证）。"""
    hub = FakeHub(items=[], artifact=None)
    provider, _ = await _started(tmp_path, hub)

    await provider.stop()
    await provider.stop()

    assert hub.closed is True


# ── V11 凭据与敏感信息不外泄 ────────────────────────────────────────────


async def test_v11_no_secret_reaches_logs_or_error_messages(tmp_path, caplog):
    """全链路日志、异常消息里都不含明文凭据、密文与预签名下载地址（V11）。

    **预签名地址本身就是一份短期凭据**——任何拿到它的人都能下载该制品，无需认证。

    `FEAT-005:43` 逐项列出的禁入面（密码、token、认证头、密钥、凭据密文与解密后的
    敏感值）在此一并比对：判据把成功与失败两条路径都跑过，再拿全量日志文本比。
    """
    caplog.set_level("DEBUG")
    body = _skill_zip()
    artifact = _artifact(body)
    artifact["checksum_sha256"] = "0" * 64  # 顺带把失败路径的日志也跑一遍
    hub = FakeHub(
        items=[{"asset_id": "asset-1", "name": "demo", "public_latest_version": "1.0.0"}],
        artifact=artifact,
        body=body,
    )
    provider, config = await _started(tmp_path, hub)

    await provider.download(config, SecretValue(_TOKEN))
    await provider.stop()

    blob = caplog.text + repr(config)
    assert _TOKEN not in blob
    assert "ciphertext" not in blob
    assert "SECRET-SIGNATURE" not in blob
    assert "presigned" not in blob
    # **第四项：完整本地路径**（§9.1 把它逐条列为禁入项，理由是暴露部署布局）。
    # 此前这一项在详设 T-20 的预期里写着、全仓却无判据——「痕迹与被测内容脱钩」：
    # 两处合起来读，后来者会认为这条禁入项有判据守着。
    # 代码侧的投影已实现（协调器的 `_sanitized` 取末段、Provider 的 `_host_only`
    # 只留主机部分），缺的只是这一条断言。
    #
    # **只判日志文本，不判 `repr(config)`**：§9.1 与 T-20 禁的是「日志里出现完整
    # 本地路径」，而配置对象本身当然持有落盘目录——那是它的职责。把配置的
    # `repr` 拼进比对面会让这条判据在一个正确的实现上恒红，那是判据写错不是
    # 实现有问题。前四项之所以能拼在一起判，是因为凭据类的值在配置对象里
    # 也**不该**以明文出现（掩码类型保证了这一点），落盘目录不适用同一条。
    assert str(tmp_path) not in caplog.text


async def test_v11_endpoint_in_logs_is_truncated_to_the_host(tmp_path, caplog):
    """连接目标只记到主机部分，路径与查询串一律截断（§9.1 字段表）。

    两条上位要求的同一个落点：`FEAT-005:54` 要求启动日志能让运维确认**连接目标摘要**
    而不泄露敏感内容，`FEAT-005:129` 把「内部敏感地址」逐字列为遥测禁入项。
    「摘要」在本实现里的形态就是只留主机——留全地址即同时违反这两条。
    """
    caplog.set_level("INFO")
    hub = FakeHub(items=[], artifact=None)
    config = _config(tmp_path, endpoint="https://hub.invalid/tenant-a/private-path?k=v")
    provider = OpenJiuwenSkillHubProvider(client_factory=lambda _cfg: hub)

    await provider.start(config, SecretValue(_TOKEN))

    assert "hub.invalid" in caplog.text
    assert "private-path" not in caplog.text
    assert "tenant-a" not in caplog.text
    await provider.stop()
