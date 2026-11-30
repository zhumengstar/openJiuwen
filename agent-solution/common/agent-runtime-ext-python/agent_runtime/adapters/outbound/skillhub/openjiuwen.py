# coding: utf-8

"""默认 Skill Hub 访问实现（Feat-Func-005b §7.1、§8、§10.2）。

对接兄弟模块 Skill Hub 的服务 API：分页列举 skill 清单、取制品元信息、下载压缩包、
核对摘要、解压落盘。**HTTP 客户端库只在本文件出现**——换 Hub 只换本实现，
协调器与移交实现一行都不动（附录 A.3 的层次表）。

## 它请求什么

| 接口 | 用途 |
|---|---|
| `GET {endpoint}/api/v1/plugins` | 分页列举，按类型筛选 |
| `GET {endpoint}/api/v1/artifacts/{id}` | 取单个制品的下载地址、摘要与大小 |
| 制品下载地址 | 取压缩包本体；**直接 GET，不附带任何认证头** |

路径、查询参数与响应字段全部取自兄弟模块的路由与响应模型定义，实现者无需再去读服务端。

## 凭据只在一处现形

`token.reveal()` 在本文件里只出现在构造认证请求头的那一处，**那个调用点就是本特性
凭据审计的全部范围**。两种认证头**互斥，不得同时送出**：默认 Hub 的鉴权解析在同时
收到两种凭证时按匿名处理，「都带上以防万一」恰好得到最弱的结果。

## 一条受默认 Hub 限制的安全事实

该 Hub 的列举与制品两个接口都采用**可选鉴权**：无凭据、凭据无效、提供方标识非法
三种情形都被解析为匿名而**返回 200**。故凭据过期时本实现收不到任何失败信号，
会以匿名身份取到公开可见的那部分 skill 并正常就绪。这不是本实现可以单方面修复的
（无法从 200 响应里区分「匿名成功」与「认证成功」），已登记为详设 §13 的缺口。
"""
from __future__ import annotations

import asyncio
import logging
from pathlib import Path
from typing import Any, Callable, Optional
from urllib.parse import quote, urlencode

from agent_runtime.adapters.outbound.skillhub.package import (
    STAGING_PREFIX,
    digest_excerpt,
    extract_archive_atomically,
    resolve_child,
    safe_segment,
    sha256_of_file,
    verify_material_layout,
)
from agent_runtime.ports.secret import SecretValue
from agent_runtime.ports.skill_hub import (
    LocalSkillEntry,
    SkillDownloadReport,
    SkillHubConfig,
    SkillHubError,
    SkillHubErrorCategory,
    SkillHubProvider,
)

_logger = logging.getLogger(__name__)

_LIST_PATH = "/api/v1/plugins"
_ARTIFACT_PATH = "/api/v1/artifacts/"

#: 列举时的类型筛选取值。本特性当前纳入范围的中间件只有技能中心一种。
_PLUGIN_TYPE = "skill"

#: 凭据提供方标识。**与上游同值，也与服务端的缺省值同值**——服务端在该请求头缺省时
#: 就按这个值解析。写出来是为了与上游逐字对齐：将来服务端改了缺省值，两侧行为仍一致。
_OAUTH_PROVIDER = "gitcode"

#: 判为「请求本身非法、重发无用」的错误码前缀。服务端以 400 加该族错误码回参数类失败
#: （如版本号格式不合法）。分类为不可重试，理由见端口层 `NON_RETRYABLE_CATEGORIES`。
_INVALID_PARAM_MARK = "INVALID"


class OpenJiuwenSkillHubProvider(SkillHubProvider):
    """内建的 Skill Hub 访问实现。

    参数 client_factory：HTTP 客户端工厂，入参是连接配置。**可注入是为了判据能用替身**——
        判据不该依赖一个真实可达的 Hub，那会让红绿取决于本仓之外的状态（§12.3 首行）。
        不注入时惰性 import HTTP 客户端库并按配置的超时构造。
    """

    def __init__(self, *, client_factory: Optional[Callable[[SkillHubConfig], Any]] = None) -> None:
        self._factory = client_factory
        self._client: Optional[Any] = None
        self._endpoint = ""

    # ── 生命周期 ────────────────────────────────────────────────────────

    async def start(self, config: SkillHubConfig, token: SecretValue) -> None:
        self._endpoint = _normalize_endpoint(config.endpoint)
        self._client = self._new_client(config)
        auth_state = "已提供" if token else "未提供"  # 先算再进日志，理由见协调器同处
        _logger.info(
            "Skill Hub 访问实现已启动：目标=%s 认证方式=%s 凭据=%s",
            _host_only(self._endpoint), config.auth_type, auth_state,
        )

    async def stop(self) -> None:
        """释放连接资源。**可重复调用而不抛出**。"""
        client = self._client
        self._client = None
        if client is None:
            return
        closer = getattr(client, "aclose", None)
        if closer is not None:
            try:
                await closer()
            except Exception:  # noqa: BLE001  关停失败不该让宿主的关停流程中断
                _logger.warning("Skill Hub 客户端释放失败", exc_info=True)
        _logger.info("Skill Hub 访问实现已停止：目标=%s", _host_only(self._endpoint))

    def _new_client(self, config: SkillHubConfig) -> Any:
        if self._factory is not None:
            return self._factory(config)
        import httpx  # HTTP 客户端绑定隔离在本 adapter，不进内层

        fetch = config.fetch
        return httpx.AsyncClient(
            timeout=httpx.Timeout(fetch.request_timeout_s, connect=fetch.connect_timeout_s),
            follow_redirects=True,
        )

    # ── 取材 ────────────────────────────────────────────────────────────

    async def download(
        self, config: SkillHubConfig, token: SecretValue
    ) -> SkillDownloadReport:
        """列举 → 逐条取制品元信息 → 下载 → 核对摘要 → 解压 → 产出条目。

        **部分成功是合法结果**：某条失败时它不进 `entries`，`complete` 转假，
        调用方据此既移交已得材料、又启动后台重试。**致命分类直接抛出**——
        那与「部分失败」在调用方走的是相反的路径。
        """
        if self._client is None:
            raise SkillHubError(
                SkillHubErrorCategory.CONNECT_FAILED, "访问实现尚未启动，本次取材未发起"
            )
        root = _prepare_root(config)
        summaries = await self._list_skills(config, token)

        gate = asyncio.Semaphore(max(1, config.fetch.concurrency))
        results = await asyncio.gather(
            *(self._fetch_one(config, token, summary, root, gate) for summary in summaries),
            return_exceptions=True,
        )

        entries: list[LocalSkillEntry] = []
        complete = True
        # `strict=True`：两序列同长是 `gather` 的保证（它按入参顺序逐一对应）。
        # 显式写出来，是让「将来有人在中间过滤掉某些条目」这件事当场报错，
        # 而不是静默把某条产出配到另一条清单上去。
        for summary, outcome in zip(summaries, results, strict=True):
            if isinstance(outcome, LocalSkillEntry):
                entries.append(outcome)
                continue
            complete = False
            if isinstance(outcome, SkillHubError):
                if outcome.category in (
                    SkillHubErrorCategory.AUTH_FAILED,
                    SkillHubErrorCategory.ACCESS_DENIED,
                ):
                    # **认证与授权类原样上抛**：它们不是「这一条取不到」，
                    # 而是「这份凭据取不到任何东西」，逐条降级会把一次配置错误
                    # 摊成一批看不出共性的下载失败。
                    raise outcome
                _logger.warning(
                    "Skill Hub 单条取材失败：资产=%s 分类=%s", summary.asset_id, outcome.category.value
                )
                continue
            _logger.warning(
                "Skill Hub 单条取材抛出未分类异常：资产=%s 类型=%s",
                summary.asset_id, type(outcome).__name__,
            )
        _logger.info(
            "Skill Hub 取材完成：清单=%d 产出=%d 完整=%s", len(summaries), len(entries), complete
        )
        return SkillDownloadReport(entries=tuple(entries), complete=complete)

    async def verify(self, skill_path: Path) -> bool:
        """结构校验：材料目录是不是接收方能吃下的那一层。

        **摘要在下载阶段已核对过**，此处核的是解压产物的结构——两处校验各管一段：
        摘要核的是压缩包字节流（解压后原始字节流不复存在，无从核对），
        结构核的是接收方能不能真的把它注册进去。
        """
        return verify_material_layout(skill_path)

    # ── 列举 ────────────────────────────────────────────────────────────

    async def _list_skills(
        self, config: SkillHubConfig, token: SecretValue
    ) -> list["_SkillSummary"]:
        """分页取全部可见 skill。

        **翻页两条终止条件，满足其一即止**：已累计条目数达到总数；或本页条目数小于
        请求的每页条数。两条并存的理由——只看总数时，服务端总数统计与实际返回不一致
        会导致死循环；只看本页条数时，恰好整除的最后一页会多请求一次。
        """
        page_size = max(1, min(config.fetch.page_size, 200))
        summaries: list[_SkillSummary] = []
        page = 1
        while True:
            query = urlencode({"plugin_type": _PLUGIN_TYPE, "page": page, "page_size": page_size})
            data = await self._get_json(f"{_LIST_PATH}?{query}", config, token)
            items = data.get("items")
            if not isinstance(items, list) or not items:
                break
            for item in items:
                summary = _SkillSummary.of(item)
                if summary is not None:
                    summaries.append(summary)
                else:
                    _logger.warning("Skill Hub 列举条目缺资产标识，已丢弃")
            total = data.get("total")
            if isinstance(total, int) and len(summaries) >= total:
                break
            if len(items) < page_size:
                break
            page += 1
        _logger.info("Skill Hub 清单列举完成：条目=%d", len(summaries))
        return summaries

    # ── 单条取材 ────────────────────────────────────────────────────────

    async def _fetch_one(
        self,
        config: SkillHubConfig,
        token: SecretValue,
        summary: "_SkillSummary",
        root: Path,
        gate: asyncio.Semaphore,
    ) -> LocalSkillEntry:
        """取一条：元信息 → 下载 → 摘要 → 解压改名 → 删包。写序见 §5.4，不可调换。"""
        async with gate:
            artifact = await self._artifact_info(config, token, summary)
            asset_dir = resolve_child(root, summary.asset_id)
            asset_dir.mkdir(parents=True, exist_ok=True)

            material_name = safe_segment(artifact.name or summary.asset_id)
            # 暂存包名带前缀：与最终材料目录同级而不同名，扫描也认得出它不是材料。
            archive = asset_dir / f"{STAGING_PREFIX}{material_name}.zip"
            await self._download_to(artifact.download_url, archive, config)

            # 第 2 步：核对摘要。**必须在解压之前**——解压之后原始字节流不复存在。
            if artifact.checksum:
                actual = sha256_of_file(archive)
                if actual.lower() != artifact.checksum.lower():
                    archive.unlink(missing_ok=True)
                    raise SkillHubError(
                        SkillHubErrorCategory.CHECKSUM_MISMATCH,
                        f"下载摘要不符：资产={summary.asset_id} "
                        f"期望={digest_excerpt(artifact.checksum)} 实得={digest_excerpt(actual)}",
                    )
            else:
                # 服务端没给摘要时退化为常规校验（上位明许算法自选）。非空由下载那步保证，
                # 结构合格由随后的 `verify` 保证；此处只记一条诊断，不拒收。
                _logger.info("Skill Hub 服务端未提供摘要，改走常规校验：资产=%s", summary.asset_id)

            material = resolve_child(asset_dir, material_name)
            extract_archive_atomically(
                archive, material, max_bytes=config.fetch.max_extracted_bytes
            )
            archive.unlink(missing_ok=True)
            _logger.info(
                "Skill Hub 单条取材成功：资产=%s 版本=%s 大小=%s 材料=%s",
                summary.asset_id, artifact.version, artifact.size, material.name,
            )
            return LocalSkillEntry(skill_id=summary.asset_id, local_path=material)

    async def _artifact_info(
        self, config: SkillHubConfig, token: SecretValue, summary: "_SkillSummary"
    ) -> "_ArtifactInfo":
        """取制品元信息。

        **版本取「对外可下载的最新版本」，取不到就整个省略版本参数**。理由是服务端在
        未指定版本时会自行解析该资产对外可下载的已过审版本，比客户端猜得准；而客户端
        若把一个尚未过审的版本号送上去，服务端会以「不存在或暂不可下载」拒绝——那条
        响应在本实现的分类里是致命的，会阻断 Agent 就绪。
        """
        path = f"{_ARTIFACT_PATH}{quote(summary.asset_id, safe='')}"
        if summary.version:
            path = f"{path}?{urlencode({'version': summary.version})}"
        data = await self._get_json(path, config, token)
        info = _ArtifactInfo.of(data)
        if not info.download_url:
            raise SkillHubError(
                SkillHubErrorCategory.DOWNLOAD_FAILED,
                f"制品元信息里没有下载地址：资产={summary.asset_id}",
            )
        return info

    async def _download_to(self, url: str, target: Path, config: SkillHubConfig) -> None:
        """流式落盘。**不把整个压缩包读进内存**——包体大小不受 runtime 控制。

        **预签名地址不附带任何认证头**：认证信息已在地址内，附带既无用，
        又可能被对象存储判为签名冲突。
        """
        # **不用 assert 做类型收窄**：解释器带 `-O` 跑时 assert 整条被剔除，
        # 这条「客户端未启动」的检查随之消失，故障点后移到属性访问上。
        # 显式 raise 在两种模式下行为一致，mypy 同样认它收窄类型。
        if self._client is None:
            raise SkillHubError(
                SkillHubErrorCategory.CONNECT_FAILED, "访问实现尚未启动，本次取材未发起"
            )
        written = 0
        try:
            async with self._client.stream(
                "GET", url, headers={}, timeout=config.fetch.download_timeout_s
            ) as response:
                status = getattr(response, "status_code", 0)
                if not 200 <= status < 300:
                    raise SkillHubError(
                        SkillHubErrorCategory.DOWNLOAD_FAILED, f"下载响应码={status}"
                    )
                target.parent.mkdir(parents=True, exist_ok=True)
                with target.open("wb") as sink:
                    async for block in response.aiter_bytes():
                        written += len(block)
                        sink.write(block)
        except SkillHubError:
            target.unlink(missing_ok=True)
            raise
        except Exception as exc:  # noqa: BLE001  网络与写盘异常一律归下载失败
            target.unlink(missing_ok=True)
            raise SkillHubError(
                SkillHubErrorCategory.DOWNLOAD_FAILED, f"下载失败：类型={type(exc).__name__}"
            ) from exc
        if written <= 0:
            target.unlink(missing_ok=True)
            raise SkillHubError(SkillHubErrorCategory.DOWNLOAD_FAILED, "下载响应体为空")

    # ── HTTP 接缝 ───────────────────────────────────────────────────────

    async def _get_json(self, path: str, config: SkillHubConfig, token: SecretValue) -> dict:
        """GET 一个 JSON 接口并取出统一信封里的业务数据。"""
        # **不用 assert 做类型收窄**：解释器带 `-O` 跑时 assert 整条被剔除，
        # 这条「客户端未启动」的检查随之消失，故障点后移到属性访问上。
        # 显式 raise 在两种模式下行为一致，mypy 同样认它收窄类型。
        if self._client is None:
            raise SkillHubError(
                SkillHubErrorCategory.CONNECT_FAILED, "访问实现尚未启动，本次取材未发起"
            )
        url = f"{self._endpoint}{path}"
        try:
            response = await self._client.get(
                url, headers=self._auth_headers(config, token), timeout=config.fetch.request_timeout_s
            )
        except Exception as exc:  # noqa: BLE001  建连与传输异常归连接失败
            raise SkillHubError(
                SkillHubErrorCategory.CONNECT_FAILED, f"请求失败：类型={type(exc).__name__}"
            ) from exc

        status = getattr(response, "status_code", 0)
        payload = _safe_json(response)
        if status in (401, 403):
            raise SkillHubError(SkillHubErrorCategory.AUTH_FAILED, f"响应码={status}")
        if status == 404:
            raise SkillHubError(SkillHubErrorCategory.NOT_FOUND, f"响应码={status}")
        if status == 400 and _is_invalid_parameter(payload):
            # **请求本身被判为非法**：重发多少次都得到同样的结果，故归不可重试分类。
            raise SkillHubError(
                SkillHubErrorCategory.UNSUPPORTED,
                f"服务端判请求参数非法：错误码={_error_code(payload)}",
            )
        if not 200 <= status < 300:
            raise SkillHubError(SkillHubErrorCategory.CONNECT_FAILED, f"响应码={status}")
        if not isinstance(payload, dict):
            raise SkillHubError(SkillHubErrorCategory.CONNECT_FAILED, "响应体不可解析")
        data = payload.get("data")
        if not isinstance(data, dict):
            raise SkillHubError(SkillHubErrorCategory.CONNECT_FAILED, "响应信封缺业务数据")
        return data

    @staticmethod
    def _auth_headers(config: SkillHubConfig, token: SecretValue) -> dict:
        """构造认证请求头。**这里是 `reveal()` 的唯一调用点，也是凭据审计的全部范围**。

        两种方式**二选一，绝不同时送出**：默认 Hub 在同时收到两种凭证时按匿名处理。
        空凭据即匿名访问，一个头都不带。
        """
        if not token:
            return {}
        if (config.auth_type or "bearer").lower() == "system-token":
            return {"X-System-Token": token.reveal()}
        return {
            "Authorization": f"Bearer {token.reveal()}",
            "X-OAuth-Provider": _OAUTH_PROVIDER,
        }


# ── 内部视图 ────────────────────────────────────────────────────────────


class _SkillSummary:
    """列举响应里一个条目的内部视图。"""

    __slots__ = ("asset_id", "name", "version")

    def __init__(self, asset_id: str, name: str, version: str) -> None:
        self.asset_id = asset_id
        self.name = name
        self.version = version

    @classmethod
    def of(cls, item: object) -> Optional["_SkillSummary"]:
        """从一个列举条目构造；**资产标识为空即返回空**（该条目定位不到任何东西）。

        版本**优先取「对外可下载的已过审最新版本」**，取不到才退到「最新版本」。
        两个字段的差别在服务端的字段说明里逐字写着：非发布者、非审核员的列表与下载
        以前者为准。取错会把一个待审核的新版本号送上去，换回一条「不存在或暂不可下载」。
        """
        if not isinstance(item, dict):
            return None
        asset_id = str(item.get("asset_id") or "").strip()
        if not asset_id:
            return None
        version = str(
            item.get("public_latest_version") or item.get("latest_version") or ""
        ).strip()
        return cls(asset_id, str(item.get("name") or "").strip(), version)


class _ArtifactInfo:
    """制品响应的内部视图：下载地址、摘要、大小、名称、版本五项。"""

    __slots__ = ("download_url", "checksum", "size", "name", "version")

    def __init__(self, download_url: str, checksum: str, size: int, name: str, version: str) -> None:
        self.download_url = download_url
        self.checksum = checksum
        self.size = size
        self.name = name
        self.version = version

    @classmethod
    def of(cls, data: dict) -> "_ArtifactInfo":
        size = data.get("file_size")
        return cls(
            download_url=str(data.get("download_url") or "").strip(),
            checksum=str(data.get("checksum_sha256") or "").strip(),
            size=size if isinstance(size, int) else 0,
            name=str(data.get("name") or "").strip(),
            version=str(data.get("version") or "").strip(),
        )


# ── 工具 ────────────────────────────────────────────────────────────────


def _prepare_root(config: SkillHubConfig) -> Path:
    """确保落盘根存在。**建不出来归下载失败分类**——它可降级，不阻断就绪。

    目录可能由外部挂载在稍后就位，故这一步不在装配期做（§6.3 末段）。
    """
    if not config.local_dir:
        raise SkillHubError(SkillHubErrorCategory.CONNECT_FAILED, "未配置材料落盘目录")
    root = Path(config.local_dir)
    try:
        root.mkdir(parents=True, exist_ok=True)
    except OSError as exc:
        raise SkillHubError(
            SkillHubErrorCategory.DOWNLOAD_FAILED, f"材料落盘目录建不出来：类型={type(exc).__name__}"
        ) from exc
    return root.resolve()


def _normalize_endpoint(endpoint: str) -> str:
    """去掉尾部斜杠。不归一的话，拼出来的地址会带双斜杠，某些网关据此判 404。"""
    return (endpoint or "").strip().rstrip("/")


def _host_only(endpoint: str) -> str:
    """日志投影：**只到主机部分**，路径与查询串一律截断（§9.1 字段表）。"""
    if not endpoint:
        return ""
    scheme = endpoint.find("://")
    start = endpoint.find("/", scheme + 3) if scheme >= 0 else endpoint.find("/")
    return endpoint[:start] if start > 0 else endpoint


def _safe_json(response: object) -> object:
    """取响应的 JSON 体；取不出来返回空，由调用方按响应码决定怎么报。

    **不让解析失败盖过响应码**：一个 500 响应的体常常不是 JSON，
    先解析再判码的写法会把它报成「响应体不可解析」，而真实原因是服务端出错。
    """
    getter = getattr(response, "json", None)
    if getter is None:
        return None
    try:
        return getter()
    except Exception:  # noqa: BLE001  见文档字符串
        return None


def _error_code(payload: object) -> str:
    if isinstance(payload, dict):
        return str(payload.get("error_code") or payload.get("error") or "")
    return ""


def _is_invalid_parameter(payload: object) -> bool:
    """400 响应是不是「请求参数非法」这一类。判的是错误码而非消息文本——
    文本会因语言与版本而变，错误码不会。
    """
    return _INVALID_PARAM_MARK in _error_code(payload).upper()


__all__ = ["OpenJiuwenSkillHubProvider"]
