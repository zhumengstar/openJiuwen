"""HOP-2 承诺提取的 LLM 主实现：模型调用统一借用 openJiuwen 的 MaaS 管理。

设计约束（!81 R1 评审教训 + R2 复核补充）：
- 模型对象是 openjiuwen.core.foundation.llm.Model（provider 含 DeepSeek/
  OpenAI 等），端点与凭据由部署配置注入——本模块不自带任何 HTTP、
  密钥文件读取或端点常量；
- 配置来源：本地 JSON 配置文件和/或 TASK_DISCOVERY_LLM_* 环境变量，
  真实配置文件不入库（examples/concept-ui/.gitignore 已忽略）；
- LLM 只负责「选出哪些分钟段是承诺表达」，命中段的正文归一化与规则
  提取器共用 _normalize_commitment_body，保证 HOP-3 逐条回配一致；
- LLM 未配置或调用失败时回退规则提取器（计数可观测）；
- 用量上报：extract 返回携带 usage 的 ExtractResult，编排器按真实
  模型调用数（含重试）与实际 token 消耗记账，回退状态显式可见；
- 日志红线（#16）：分钟段属个人通信内容，build_model 默认抑制
  openJiuwen 的 prompt/响应内容日志，显式 content_logs=True 才放开。
"""

from __future__ import annotations

import asyncio
import json
import os
import threading
from dataclasses import dataclass, field
from pathlib import Path
from typing import TYPE_CHECKING, Any, Mapping
from urllib.parse import urlsplit

from .deep_search import (
    CommitmentExtractor,
    RuleBasedCommitmentExtractor,
    _normalize_commitment_body,
    est_tokens,
)

if TYPE_CHECKING:  # pragma: no cover - 仅类型标注，避免硬依赖
    from openjiuwen.core.foundation.llm import Model

_DEFAULT_CONFIG_FILENAME = "model.local.json"
_MAX_ATTEMPTS = 2
#: openJiuwen 日志级别：默认收敛到 WARNING——#16 禁止的 prompt/响应内容
#: 走 INFO，收敛后不再入日志；同进程其他模型调用的 WARNING/ERROR 诊断
#: 保留（!83 R2 残余风险：避免进程级全局设置误伤错误诊断）。
#: 显式 content_logs=True 才降回 INFO（intent 部署同款约定）。
_LOG_LEVEL_SUPPRESSED = 30
_LOG_LEVEL_VERBOSE = 20


@dataclass(frozen=True)
class ExtractUsage:
    """单次 extract 的真实用量账单（编排器据此记账，见 HOP-2）。"""

    llm_calls: int = 0  # 实际模型 API 调用次数（含重试）
    fallback_used: bool = False  # 是否回退到了规则提取器
    tokens_estimate: int = 0  # 实际 LLM 调用的 prompt+响应 token 估算合计
    backend: str = "none"  # llm | rule-fallback | none


class ExtractResult(list):
    """承诺正文列表 + 用量账单。对类型系统就是 list，规则路径不受影响。"""

    def __init__(self, bodies: list[str], *, usage: ExtractUsage) -> None:
        super().__init__(bodies)
        self.usage = usage


@dataclass
class _UsageBuilder:
    """extract 过程中的可变用量累积（结果经 snapshot 冻结上报）。"""

    llm_calls: int = 0
    fallback_used: bool = False
    tokens_estimate: int = 0
    backend: str = "none"

    def count_attempt(self, prompt_tokens: int) -> None:
        self.llm_calls += 1
        self.tokens_estimate += prompt_tokens

    def add_response_tokens(self, tokens: int) -> None:
        self.tokens_estimate += tokens

    def mark_fallback(self) -> None:
        self.fallback_used = True
        self.backend = "rule-fallback"

    def mark_noop(self) -> None:
        self.backend = "none"

    def snapshot(self) -> ExtractUsage:
        backend = self.backend
        if backend == "none" and self.llm_calls:
            backend = "llm"
        return ExtractUsage(
            llm_calls=self.llm_calls,
            fallback_used=self.fallback_used,
            tokens_estimate=self.tokens_estimate,
            backend=backend,
        )


def _run_in_worker_thread(func, /, *args: Any) -> Any:  # noqa: ANN001, ANN002
    """在无事件循环的工作线程里执行同步桥接，结果/异常回传当前线程。

    用于「调用方已在事件循环内」的场景：直接 asyncio.run 会抛
    RuntimeError 导致静默回退规则，这里显式投线程保持 LLM 主路径。
    """

    box: dict[str, Any] = {}

    def _runner() -> None:
        try:
            box["value"] = func(*args)
        except BaseException as exc:  # noqa: BLE001 - 必须跨线程原样回传
            box["error"] = exc

    worker = threading.Thread(target=_runner, daemon=True)
    worker.start()
    worker.join()
    if "error" in box:
        raise box["error"]
    return box["value"]


@dataclass(frozen=True)
class ModelSettings:
    """部署注入的模型配置（api_key 不参与 repr，防止日志扩散）。

    默认校验证书并使用 certifi 信任链；可通过 ssl_cert 指定自定义 CA。
    """

    provider: str
    model: str
    api_base: str
    api_key: str = field(repr=False)
    temperature: float = 0.0
    timeout: float = 60.0
    verify_ssl: bool = True
    ssl_cert: str = ""

    def __post_init__(self) -> None:
        if self.verify_ssl is not True:
            raise ValueError("模型连接必须启用 TLS 证书校验")
        try:
            endpoint = urlsplit(self.api_base)
            valid_port = endpoint.port is None or 1 <= endpoint.port <= 65535
        except ValueError as exc:
            raise ValueError("模型服务地址无效") from exc
        invalid_location = endpoint.scheme != "https" or not endpoint.hostname or not valid_port
        contains_credentials = endpoint.username is not None or endpoint.password is not None
        contains_parameters = bool(endpoint.query or endpoint.fragment)
        if invalid_location or contains_credentials or contains_parameters:
            raise ValueError("模型服务地址必须是不包含凭据、查询参数或片段的 HTTPS 地址")


_ENV_FIELDS: tuple[tuple[str, str, type], ...] = (
    ("TASK_DISCOVERY_LLM_PROVIDER", "provider", str),
    ("TASK_DISCOVERY_LLM_MODEL", "model", str),
    ("TASK_DISCOVERY_LLM_API_BASE", "api_base", str),
    ("TASK_DISCOVERY_LLM_API_KEY", "api_key", str),
    ("TASK_DISCOVERY_LLM_TEMPERATURE", "temperature", float),
    ("TASK_DISCOVERY_LLM_TIMEOUT", "timeout", float),
    ("TASK_DISCOVERY_LLM_SSL_CERT", "ssl_cert", str),
)


def load_model_settings(
    config_path: str | Path | None = None,
    env: Mapping[str, str] | None = None,
) -> ModelSettings | None:
    """读取模型配置：env 覆盖 JSON 文件；provider/model/api_base/api_key
    任一缺失即视为「未配置 LLM」（返回 None，调用方退回规则提取器）。
    """

    environ = os.environ if env is None else env
    values: dict[str, Any] = {}
    path = Path(config_path) if config_path is not None else None
    if path is not None and path.is_file():
        payload = json.loads(path.read_text(encoding="utf-8"))
        section = payload.get("llm") if isinstance(payload, dict) else None
        if isinstance(section, dict):
            values.update({k: v for k, v in section.items() if v not in (None, "")})
    for env_key, field_name, cast in _ENV_FIELDS:
        raw = environ.get(env_key, "")
        if str(raw).strip():
            values[field_name] = cast(raw)

    required = ("provider", "model", "api_base", "api_key")
    if any(not str(values.get(name, "")).strip() for name in required):
        return None
    return ModelSettings(
        provider=str(values["provider"]).strip(),
        model=str(values["model"]).strip(),
        api_base=str(values["api_base"]).strip(),
        api_key=str(values["api_key"]).strip(),
        temperature=float(values.get("temperature", 0.0)),
        timeout=float(values.get("timeout", 60.0)),
        verify_ssl=values.get("verify_ssl", True),
        ssl_cert=str(values.get("ssl_cert", "")).strip(),
    )


def build_model(settings: ModelSettings, *, content_logs: bool = False) -> Model:
    """按部署配置构造 openJiuwen Model（openjiuwen 未安装时报可操作错误）。

    集成边界强制日志收敛：openJiuwen 默认在 INFO 级打印完整 prompt 与
    响应，分钟段属个人通信内容，#16 禁止其进入日志——默认收敛到
    WARNING（内容日志是 INFO，被挡；WARNING/ERROR 诊断保留），仅显式
    content_logs=True 时降回 INFO（调试用）。
    """

    try:
        import certifi
        from openjiuwen.core.common.logging import llm_logger, prompt_logger
        from openjiuwen.core.foundation.llm import (  # noqa: PLC0415
            Model,
            ModelClientConfig,
            ModelRequestConfig,
        )
    except ImportError as exc:  # pragma: no cover - 环境缺依赖分支
        raise RuntimeError(
            "LLM 提取需要 openjiuwen（pip install 'task-discovery-builder[llm]'）"
        ) from exc

    level = _LOG_LEVEL_VERBOSE if content_logs else _LOG_LEVEL_SUPPRESSED
    llm_logger.set_level(level)
    prompt_logger.set_level(level)

    return Model(
        model_client_config=ModelClientConfig(
            client_id="task-discovery-commitment-extractor",
            client_provider=settings.provider,
            api_key=settings.api_key,
            api_base=settings.api_base,
            timeout=settings.timeout,
            verify_ssl=settings.verify_ssl,
            ssl_cert=settings.ssl_cert or certifi.where(),
        ),
        model_config=ModelRequestConfig(
            model=settings.model,
            temperature=settings.temperature,
        ),
    )


class LlmCommitmentExtractor(CommitmentExtractor):
    """LLM 主提取 + 规则兜底：LLM 选段，正文归一化与规则版同源。

    契约与 RuleBasedCommitmentExtractor 相同（extract 返回归一化承诺
    正文），因此可直接参与 commitment_eval 的 P/R/F1 评测与 HOP-3 回配。
    返回值是携带 usage 的 ExtractResult（list 子类），编排器据此按
    真实模型调用数（含重试）与实际消耗记账。

    openjiwen Model.invoke 是协程接口而编排器契约是同步方法；已在
    事件循环线程内时自动改投工作线程执行，不静默降级到规则。
    """

    def __init__(
        self,
        model: Any,
        *,
        fallback: CommitmentExtractor | None = None,
    ) -> None:
        self._model = model
        self._fallback = fallback
        self._lock = threading.Lock()
        self.llm_calls = 0
        self.fallback_calls = 0

    def extract(self, segments: list[dict[str, str]]) -> list[str]:
        usage = _UsageBuilder()
        try:
            asyncio.get_running_loop()
        except RuntimeError:
            bodies = self._extract_sync(segments, usage)
        else:
            bodies = _run_in_worker_thread(self._extract_sync, segments, usage)
        with self._lock:
            self.llm_calls += usage.llm_calls
            self.fallback_calls += 1 if usage.fallback_used else 0
        return ExtractResult(bodies, usage=usage.snapshot())

    def _extract_sync(
        self, segments: list[dict[str, str]], usage: _UsageBuilder
    ) -> list[str]:
        try:
            bodies = asyncio.run(self._extract_via_llm(segments, usage))
        except Exception:
            bodies = None
        if bodies is None:
            usage.mark_fallback()
            if self._fallback is None:
                return []
            return list(self._fallback.extract(segments))
        return bodies

    async def _extract_via_llm(
        self, segments: list[dict[str, str]], usage: _UsageBuilder
    ) -> list[str] | None:
        texts = [str(seg.get("text", "")).strip() for seg in segments]
        texts = [text for text in texts if text]
        if not texts:
            usage.mark_noop()
            return []
        last_error: Exception | None = None
        for _attempt in range(_MAX_ATTEMPTS):
            prompt = _prompt(texts)
            usage.count_attempt(est_tokens(prompt))
            try:
                response = await self._model.invoke(
                    [{"role": "user", "content": prompt}],
                    temperature=0.0,
                    max_tokens=2000,
                )
                usage.add_response_tokens(est_tokens(_message_text(response)))
                selected = _selected_commitments(response)
                return self._resolve_bodies(selected, texts)
            except Exception as exc:
                last_error = exc
        raise last_error if last_error is not None else RuntimeError("LLM extract failed")

    def _resolve_bodies(
        self, selected: list[str], texts: list[str]
    ) -> list[str]:
        """把 LLM 摘出的原文快照到其所在分钟段的归一化全文。

        LLM 只决定「哪些段是承诺」；快照到整段正文与规则提取器的输出
        形态一致，HOP-3 的归一化等值回配才必然命中。LLM 返回的原文若
        不在任何段中（幻觉/改写），该选择作废。
        """

        bodies: list[str] = []
        seen: set[str] = set()
        for span in selected:
            for text in texts:
                if span in text:
                    body = _normalize_commitment_body(text)
                    if body and body not in seen:
                        bodies.append(body)
                        seen.add(body)
                    break
        return bodies


def _prompt(texts: list[str]) -> str:
    return (
        "你是会议纪要的承诺提取器。从下列分钟段中逐字摘出表达承诺或"
        "跟进义务的完整句子（保留原触发词与截止日期，不得改写、不得"
        "新增、不得拼接）。没有承诺表达就返回空数组。只返回 JSON："
        '{"commitments":["逐字原文"]}。分钟段：\n'
        + json.dumps(texts, ensure_ascii=False)
    )


def _message_text(response: Any) -> str:
    """统一取出模型响应文本（parser_content / 字符串 / 分片列表）。"""

    parsed = getattr(response, "parser_content", None)
    if isinstance(parsed, dict):
        return json.dumps(parsed, ensure_ascii=False)
    content = getattr(response, "content", None)
    if isinstance(content, list):
        content = "".join(str(piece) for piece in content)
    return str(content or "").strip()


def _selected_commitments(response: Any) -> list[str]:
    text = _message_text(response)
    if text.startswith("```"):
        text = text.strip("`")
        if text.startswith("json"):
            text = text[4:]
    try:
        payload = json.loads(text)
    except json.JSONDecodeError as exc:
        raise ValueError("模型响应不是 JSON 对象") from exc
    if not isinstance(payload, dict):
        raise ValueError("模型响应不是 JSON 对象")
    raw = payload.get("commitments")
    if not isinstance(raw, list):
        raise ValueError("commitments 必须是列表")
    return [str(item) for item in raw if str(item).strip()]


def extractor_from_settings(
    settings: ModelSettings | None,
    *,
    fallback: CommitmentExtractor | None = None,
) -> CommitmentExtractor:
    """装配 LLM 提取器；无配置或缺少 openjiuwen 时使用规则提取器。"""

    rule = fallback if fallback is not None else RuleBasedCommitmentExtractor()
    if settings is None:
        return rule
    try:
        model = build_model(settings)
    except RuntimeError:
        return rule
    return LlmCommitmentExtractor(model, fallback=rule)
