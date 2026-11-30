"""真实 LLM 语义抽取端口。

- OpenAI 兼容 chat completions（DeepSeek 等），配置 key+base_url 才 available。
- 输出候选列表（dict），由 extraction.extract 做严格校验；本层不做语义判定。
- 超时抛 TimeoutError，坏 JSON/未识别形状抛 ValueError，由调用方降级到规则（partial）。


冻结请求/返回 schema——系统提示、response_format 与解析器一致。实测模型在
`response_format=json_object` 下会返回**单个断言对象**（非数组）；解析器统一
识别三种合法形状（数组 / {"assertions": [...]} 等封装 / 单个断言对象），
单对象按完整候选字段判别（必须含 assertion_type，避免把任意 dict 放行），
其余 dict 形状记 `unrecognized_shape` ValueError 降级规则，不再静默转 []。
"""

from __future__ import annotations

import json
from dataclasses import dataclass
from datetime import datetime

from openai import APIConnectionError, APITimeoutError, OpenAI

from app.config import get_settings

# （关联
# 解析合同不重开）：模型响应解析失败的最小诊断证据。
# 旧实现 ValueError 消息只在内存 notes 中即丢，落库 abstentions 仅裸标签
# `bad_json`，无法区分 JSON 语法错误 / 未识别返回形状 / 顶层类型异常
# （ext_764a…与 ext_bf1eb…两次降级均只有裸标签）。
# 本批：解析异常携带 parse_subtype；响应侧提取 finish_reason/response_id/
# output_chars 一并挂到异常上，由 extraction 层落入 abstentions.detail。
# 密钥、完整客户原文、完整原始响应不进异常消息与持久记录。
_PARSE_SUBTYPE_BAD_JSON = "bad_json_syntax"
_PARSE_SUBTYPE_UNRECOGNIZED = "unrecognized_shape"
_PARSE_SUBTYPE_UNEXPECTED_TYPE = "unexpected_type"
_DIAG_ATTRS = ("parse_subtype", "finish_reason", "response_id", "output_chars", "diag_keys")


@dataclass(frozen=True)
class ModelParseDiag:
    """模型响应解析失败的脱敏诊断（可安全持久化）。"""

    parse_subtype: str | None = None
    finish_reason: str | None = None
    response_id: str | None = None
    output_chars: int | None = None
    diag_keys: dict[str, str] | None = None

    def to_detail(self) -> dict:
        return {
            "parse_subtype": self.parse_subtype,
            "finish_reason": self.finish_reason,
            "response_id": self.response_id,
            "output_chars": self.output_chars,
            "diag_keys": self.diag_keys,
        }


def _attach_diag(
    exc: ValueError,
    *,
    parse_subtype: str,
    finish_reason: str | None = None,
    response_id: str | None = None,
    output_chars: int | None = None,
    diag_keys: dict[str, str] | None = None,
) -> ValueError:
    """把脱敏诊断挂到解析异常上（属性形态，extraction 层统一收集）。"""
    exc.parse_subtype = parse_subtype  # type: ignore[attr-defined]
    exc.finish_reason = finish_reason  # type: ignore[attr-defined]
    exc.response_id = response_id  # type: ignore[attr-defined]
    exc.output_chars = output_chars  # type: ignore[attr-defined]
    exc.diag_keys = diag_keys  # type: ignore[attr-defined]
    return exc


def diag_from_exception(exc: BaseException) -> ModelParseDiag:
    """从异常收集诊断属性；无属性（旧形态端口/其他实现）时字段全 None。"""
    return ModelParseDiag(
        parse_subtype=getattr(exc, "parse_subtype", None),
        finish_reason=getattr(exc, "finish_reason", None),
        response_id=getattr(exc, "response_id", None),
        output_chars=getattr(exc, "output_chars", None),
        diag_keys=getattr(exc, "diag_keys", None),
    )


def _diag_keys(data: dict) -> dict[str, str] | None:
    """unrecognized_shape
    的脱敏结构证据——只取**第一层**键名与 JSON 类型名（depth 1，不递归、
    不含任何键值）。此前某次失败的具体 JSON 结构未
    保存，无法核对是模型输出偏离合同还是解析兼容缺口；本函数让下一次
    真实降级可直接读回结构形状（如 {"assertion": "dict"}），同时不泄漏
    客户原文/密钥/完整原始响应（脱敏边界与原文脱敏保持一致）。
    """
    return {str(k): type(v).__name__ for k, v in data.items()}


_SYSTEM_PROMPT = """你是银行客户画像系统的语义抽取器。从对话/纪要原文中抽取客户的意图断言候选。

输出 JSON（两种形状都接受）：
- 多个候选：JSON 数组，每个元素是一个断言对象
- 单个候选：一个断言对象
断言对象字段：
- assertion_type: ASSERT_NEED | WITHDRAW_NEED | REJECT_PRESENTATION | CONDITIONAL_CHANGE | UNCERTAIN_CHANGE | THIRD_PARTY_REPORT
- topic: education_fund | retirement | loan | wealth（原文主题；无明确主题则省略该候选）
- speaker: customer | assistant | third_party（谁说的；助手建议绝不是客户需求）
- polarity: positive | negative | unknown
- quote: 原文中支撑该断言的原句片段（必须是原文子串）
- span_start, span_end: quote 在原文中的 Unicode 码点半开区间 [start, end)
- confidence: 0~1 之间最多 4 位小数的数（可省略）
- condition_text: 条件句原文（仅 CONDITIONAL_CHANGE）
- evidence_time: ISO8601（可省略，默认用发生时间）
- valid_from, valid_to: ISO8601（可省略）。客户明示的需求适用期限，
  如"教育金需求到11月1日为止"→ valid_to=当年11月1日；"10月要准备教育金"
  → valid_from=当年10月1日。未明示期限就省略，不要编造日期。

规则：
- 不确定是否变化 → UNCERTAIN_CHANGE
- 拒绝产品介绍 ≠ 撤回需求
- 第三方（朋友/家人等）的陈述 speaker=third_party
- 客户经理/银行助手/理财经理/柜员等工作人员的建议、推荐、规划建议
  （如"客户经理建议我做养老规划""理财经理推荐我买基金"）：
  speaker=assistant，assertion_type=THIRD_PARTY_REPORT（转述第三方建议），
  绝不输出 ASSERT_NEED——建议不等于客户本人已表达的需求；
- 客户明确否认需求（如"我没有表达养老需求""这只是对方的建议，我没有
  这个需求"）：不要输出 ASSERT_NEED；无其它可抽取断言时输出 []；
- 没有相关断言输出 []
不要输出任何其他文字。"""

# 单断言对象必须携带的判别字段：含它才按"单个候选"解析，
# 避免把任意 dict（如错误对象/说明对象）当成候选放行。
_CANDIDATE_MARKER_FIELD = "assertion_type"


class OpenAIExtractorPort:
    """真实模型候选端口（OpenAI 兼容协议）。"""

    def __init__(self, api_key: str | None = None, base_url: str | None = None, model: str | None = None):
        settings = get_settings()
        self._api_key = api_key or settings.llm_api_key
        self._base_url = base_url or settings.llm_base_url
        self._model = model or settings.llm_model
        self._timeout = settings.llm_timeout_seconds

    def available(self) -> bool:
        # 配置完整性——仅有 key 而无 base_url 不冒充已配置（SDK/OpenAI
        # 客户端缺省会采用默认第三方目的地，不向未授权地址试发客户数据）。
        return bool(self._api_key) and bool(self._base_url.strip())

    @property
    def model_version(self) -> str:
        return f"openai-compatible:{self._model}"

    def extract(self, text: str, *, occurred_at: datetime | None) -> list[dict]:
        if not self.available():
            return []
        client = OpenAI(api_key=self._api_key, base_url=self._base_url, timeout=self._timeout)
        try:
            resp = client.chat.completions.create(
                model=self._model,
                messages=[
                    {"role": "system", "content": _SYSTEM_PROMPT},
                    {
                        "role": "user",
                        "content": json.dumps(
                            {"text": text, "occurred_at": occurred_at.isoformat() if occurred_at else None},
                            ensure_ascii=False,
                        ),
                    },
                ],
                temperature=0.0,
                response_format={"type": "json_object"},
            )
        except APITimeoutError as exc:
            raise TimeoutError(str(exc)) from exc
        except APIConnectionError as exc:
            raise TimeoutError(str(exc)) from exc
        content = resp.choices[0].message.content or ""
        # 响应级脱敏元数据（finish_reason/response_id/output_chars），
        # 解析失败时随异常携带——评审要求"按需记录非敏感 request_id、响应状态、
        # finish_reason、输出长度/hash 与解析子类别"，完整响应体不入记录。
        finish_reason = getattr(resp.choices[0], "finish_reason", None)
        response_id = getattr(resp, "id", None)
        try:
            return self._parse(content, finish_reason=finish_reason, response_id=response_id)
        except ValueError as exc:
            # （沿 VA03-D1）：
            # 外层重挂诊断必须透传 `_parse` 已挂载的 diag_keys（unrecognized_shape 的
            # 脱敏结构证据）。此处未传该参数，默认 None 赋值把原属性覆盖丢失
            # ——评审实测真实 extract 包装后 diag_keys=null、持久 detail/model_diag
            # 同缺失。与 parse_subtype 同模式：先取异常已挂载值，无则 None。
            raise _attach_diag(
                exc,
                parse_subtype=getattr(exc, "parse_subtype", None) or _PARSE_SUBTYPE_BAD_JSON,
                finish_reason=finish_reason,
                response_id=response_id,
                output_chars=len(content),
                diag_keys=getattr(exc, "diag_keys", None),
            ) from None

    @staticmethod
    def _parse(content: str, *, finish_reason: str | None = None, response_id: str | None = None) -> list[dict]:
        """解析模型输出（冻结合同 + 诊断子类别）。

        合法形状（全部识别，不再丢候选）：
        1. JSON 数组：[{...}, ...]；
        2. 列表封装对象：{"assertions"|"candidates"|"results"|"items": [...] }；
        3. 单个断言对象：{"assertion_type": ...} → [该对象]。
        非法形状：
        - 坏 JSON → ValueError("bad model json: ...")，parse_subtype=bad_json_syntax；
        - 其他 dict（无判别字段、无封装键）→ ValueError("unrecognized_shape: ...")，
          附 diag_keys（第一层键名+类型，脱敏）；
        - 顶层其他类型 → ValueError("unexpected model json shape: ...")。
        不再静默返回 []（旧实现把真实候选转成空列表并误记模型拒答）。
        """
        stripped = content.strip()
        try:
            data = json.loads(stripped)
        except json.JSONDecodeError as exc:
            raise _attach_diag(
                ValueError(f"bad model json: {stripped[:200]}"),
                parse_subtype=_PARSE_SUBTYPE_BAD_JSON,
                finish_reason=finish_reason,
                response_id=response_id,
                output_chars=len(stripped),
            ) from exc
        if isinstance(data, list):
            return data
        if isinstance(data, dict):
            for key in ("assertions", "candidates", "results", "items"):
                if isinstance(data.get(key), list):
                    return data[key]
            if _CANDIDATE_MARKER_FIELD in data:
                return [data]
            raise _attach_diag(
                ValueError(f"unrecognized_shape: dict without candidate marker or list wrapper: {stripped[:200]}"),
                parse_subtype=_PARSE_SUBTYPE_UNRECOGNIZED,
                finish_reason=finish_reason,
                response_id=response_id,
                output_chars=len(stripped),
                diag_keys=_diag_keys(data),
            )
        raise _attach_diag(
            ValueError(f"unexpected model json shape: {type(data).__name__}"),
            parse_subtype=_PARSE_SUBTYPE_UNEXPECTED_TYPE,
            finish_reason=finish_reason,
            response_id=response_id,
            output_chars=len(stripped),
        )


def build_model_extractor_port():
    """构建模型端口：配置了 llm_api_key + llm_base_url 才返回真实端口，
    否则 None（规则降级）；有 key 无 base 的无效组合不进模型链。
    """
    port = OpenAIExtractorPort()
    return port if port.available() else None
