# coding: utf-8

"""Versatile 远端服务代理的配置模型（FEAT-002 §5.1.4）。

配置前缀由权威定死为 ``openjiuwen.service.versatile.*``（`CL-e2060a676275`）。

## 与权威规格的出入，此处如实登记

权威列了 8 项配置：URL、timeout、URL variables、query params、headers、
passthrough headers、input metadata keys、resultNodeName。其中 **query params 与
input metadata keys 两项在对标实现里不存在**（扩展仓 VersatileProperties 的 13 个
字段中无对应项），按「权威代码中还未实现的不跟进」不实现。

**URL variables 实现了**：判据是权威条款的等级，不是对标的进度。
权威把「必须支持 `{conversation_id}` 和部署配置中的 URL 变量替换」写成 MUST，
那就不因为 Java 还没做而不做；条款是两半，两半都要落。

反向的一项：对标实现有 intents / intentAgentMapping 等意图路由配置，属其特化能力，
权威规格未登记；按 `CL-5bbf89b1de8a`「实现里有但规格未声明的不构成对外承诺」，本模型不纳入。
沿革见台账 NAR-0439。
"""
from __future__ import annotations

import re
import string
from dataclasses import dataclass, field
from typing import Mapping

from agent_runtime.ports.secret import SecretValue

_URI_REJECT_CHAR_RE = re.compile(
    r'[\x00-\x20\x7f-\x9f\xa0  - \u2028\u2029  　"<>\[\]\\^`{|}]'
)
_MALFORMED_PERCENT_RE = re.compile(r'%(?![0-9A-Fa-f]{2})')


@dataclass(frozen=True)
class ResultExtraction:
    """结果提取规则（`CL-35ce03ead25b`，SHOULD）。

    匹配 ``node_name == node_name`` 且 ``node_type == node_type`` 的帧，取其 ``text``
    作为业务结果。提取只影响完成时的载荷组装，**不改变终态语义**（:127 明文约束）——
    提取不到不得反过来把完成改判成别的终态。
    """

    node_name: str = ""
    node_type: str = "QA"


class _FieldAccess(Exception):
    """地址模板的占位里出现了属性访问或下标（`build_url` 内部信号）。"""


def _reject_unsupported_placeholders(template: str) -> None:
    """只接受普通具名占位；Java 未替换的装饰占位会在 URI.create 拒绝，不能编码后出站。"""
    # 仅在校验副本标记空格式；真实渲染仍用原模板。转义文本只落入 literal，不会误拒普通占位。
    checked = template.replace(":}", ":__empty_format__}")
    for _literal, field_name, spec, conversion in string.Formatter().parse(checked):
        if field_name and ("." in field_name or "[" in field_name):
            raise _FieldAccess
        if field_name is not None and (conversion or spec):
            raise ValueError("占位不支持转换符或格式说明")


@dataclass(frozen=True)
class VersatileConfig:
    """Versatile 远端代理配置。"""

    # 远端入口。支持 {conversation_id}/{agent_id} 及 url_variables 中的具名占位。
    # 转换符（!r）与格式说明（:>5、空 :）照 Java URI 校验的发送边界拒绝，不交给 HTTP 客户端编码。
    url_template: str = ""

    # 部署配置里的 URL 变量（权威 MUST 的后一半）。模板里 `{名字}` 取这里的值。
    #
    # **`conversation_id` 永远压过同名变量**：它是每次请求带进来的运行期事实，
    # 而这张表是部署期配置。让部署配置能覆盖运行期取值，等于允许一份配置把所有
    # 会话打到同一个远端会话上——那不是「可配置」，是把隔离配没了。
    url_variables: Mapping[str, str] = field(default_factory=dict, metadata={"env_mapping_keys": "literal"})

    # 连接/写入/取连接池的超时（秒）。存量与上游对标实现在**读超时**这一维度都不设上限
    # （存量 `.legacy-oracle/applications/a2a_service/app.py:548-553` 显式
    # `httpx.Timeout(timeout, read=None)`，注释引用真实生产故障排查记录：VA 跑批阶段
    # 事件流会出现 >5 秒静默间隔，固定读超时曾把正常运行中的子任务误判超时；上游
    # `VersatileHttpClient.java` 的 `HttpRequest.Builder.timeout()` 按 JDK 语义只管
    # 首响应到达，随后的逐行流读取本就不受它约束）。600 秒这个数字只管本层其余三个
    # 维度，不是帧间读取的上限——见 `client.py` 里 `httpx.Timeout(timeout_s, read=None)`
    # 的实际构造。
    timeout_s: float = 600.0

    # 出站头模板。默认值取自存量的实际报文，因为这是打到远端的内容、属南向对外 wire：
    #   Accept 同时声明 json 与 event-stream —— 远端据此决定返回流式还是整包
    #   stream: "true" 是**非标准头**，远端靠它开流，丢了就拿不到流式响应
    # Content-Type 在组装时 setdefault 为 application/json（模板已给则不覆盖）。
    headers_template: dict[str, str] = field(
        default_factory=lambda: {
            "Accept": "application/json, text/event-stream",
            "stream": "true",
        }
    )

    # 调用方请求头透传到出站头的允许列表（小写比较）。
    #
    # **空集合 = 未配置 = 转发全部**，与存量语义一致（其 `_build_headers` 用
    # `if whitelist:` 判空，未配即 `merged.update(headers)` 全量转发）。
    #
    # 这与权威 :124「不得默认透传所有调用方 metadata」直接冲突。按根设计的冲突处置
    # ——「对外兼容与遵从上位冲突且无法兼得者一律取兼容存量」——本版取存量，
    # 判定过程与结论登记在 §11 兼容章（根设计 §1.1 第 4 项要求）。
    #
    # **代价必须写明**：本版无法表达「明确不透传任何头」——存量也没有这个能力，
    # 空即全部。要收窄只能显式列出允许的头。
    forward_header_whitelist: frozenset[str] = frozenset()

    # 结果提取规则；node_name 为空表示不做提取，完成载荷取累积的增量文本。
    result_extraction: ResultExtraction = field(default_factory=ResultExtraction)

    # 远端调用凭据。类型是 SecretValue，字符串化恒为掩码。
    credential: SecretValue = field(default_factory=SecretValue)

    # 是否校验远端 TLS 证书。
    #
    # 默认**关闭**，与存量一致（`versatile_proxy.py` 的 verify=False）。这不是安全上的
    # 偏好，是对外兼容原则的直接后果：现网远端若使用自签或企业私有 CA 证书，开启校验会让
    # 本实现连不上而存量连得上——那是集成方式的破坏，属对外兼容的实质违反。
    #
    # 为什么不按「安全缺口遵从对标实现」处置：对标那一侧（VersatileHttpClient.java）
    # 只设了协议版本就构建客户端，**从未对证书校验做过选择**，开启只是运行时默认值的结果。
    # 遵从一个没做过的选择不构成遵从。
    #
    # 待收敛：验证环境确认现网远端的证书类型后再定是否翻转此默认值（见详设 §13）。
    verify_tls: bool = False

    # 遇到 SSE 字段行（event: message / id: 3 这类非 JSON 行）时是否丢弃。
    #
    # **默认不丢弃（透传）**，与存量一致——存量把这类行当数据帧送给前端。
    # 对标的行为相反（丢弃），但对外兼容是六原则之首：前端可能已依赖这些帧的到达，
    # 丢掉它们是对外可观察行为的破坏。
    #
    # 存量此处有一个可疑点，已如实登记而非自行判定为缺陷：其 docstring 自称
    # "跳过 id/event"，而代码实际不跳，且该路径零测试覆盖。本版取**代码的实际行为**
    # 而非其注释的声称——注释不构成对外契约。
    drop_sse_field_lines: bool = False

    def __post_init__(self) -> None:
        object.__setattr__(self, "credential", SecretValue.of(self.credential))
        object.__setattr__(
            self, "forward_header_whitelist", frozenset(h.lower() for h in self.forward_header_whitelist)
        )

    def build_url(self, conversation_id: str, agent_id: str = "") -> str:
        """按会话标识渲染远端地址（`CL-425b0555da31` MUST）。

        实现者必须保证：模板不含占位时原样返回，不因缺少占位而报错。

        **三种模板配置错误的报错都不带模板原文**：本方法每个请求都调，报错经处理器的兜底
        分支原样进对外错误帧与同步信封，而模板里有远端的主机、端口、路径与查询参数——
        与远端返回 4xx/5xx 时不得带远端 URL 是同一类（`VersatileHttpStatusError`）。
        报错只给出错的是哪一类、占位名（占位没取值时）与该去改的配置项，部署方据此对照
        自己的配置即可定位。
        """
        if not self.url_template:
            raise ValueError("openjiuwen.service.versatile.url-template 未配置")
        values = dict(self.url_variables)
        values["conversation_id"] = conversation_id or ""
        # **`{agent_id}` 照上游自动替换**：`VersatileRequestExtractor.extract` 取请求元数据
        # `agent_id`，没有时替换为空串。请求里没有而部署配置了同名变量时取配置（本侧判断：上游没有
        # 部署期地址变量）。只注入会话标识时，模板写了 `{agent_id}`
        # 而未配置同名变量即抛「占位没有取值」。沿革见台账 NAR-0440。
        resolved_agent_id = agent_id or str(values.get("agent_id") or "")
        values["agent_id"] = resolved_agent_id
        for name in ("conversation_id", "agent_id"):
            if "{" + name + "}" not in self.url_template:
                continue
            val = values.get(name, "")
            if not val:
                continue
            m = _URI_REJECT_CHAR_RE.search(val) or _MALFORMED_PERCENT_RE.search(val)
            if m:
                ch = m.group()
                detail = f"U+{ord(ch):04X}" if len(ch) == 1 else repr(ch)
                raise ValueError(
                    f"{name} 含 Java URI.create 不接受的字符 {detail}："
                    f"请检查 {name} 是否含空格、控制字符或不合法的百分号编码。"
                )
        try:
            _reject_unsupported_placeholders(self.url_template)
            return self.url_template.format(**values)
        except _FieldAccess:
            # **属性访问与下标不是占位**（待修清单 N17）：上游 `VersatileRequestExtractor.extract` 只做
            # 字面替换，`{a.b}`、`{a[0]}` 原样留在地址里、请求时因地址非法失败；`str.format` 却会解释
            # 它们——属性访问抛裸 AttributeError，下标静默取出一个字符拼错地址。本侧在发请求前按配置
            # 错误拒绝（本侧判断：与上游同样不发请求，报错可照着改）。
            raise ValueError(
                "URL 模板里的占位用了属性访问或下标，本实现只支持具名占位："
                "请把 openjiuwen.service.versatile.url-template 里的这类占位"
                "改成具名占位并在 url-variables 下配置取值。"
            ) from None
        except KeyError as exc:
            # **占位没取值时给出能照着改的错误**，不是让 `str.format` 抛一个
            # 只有变量名的裸 KeyError。部署方看到的应当是「哪个占位、去哪配」。
            raise ValueError(
                f"URL 模板里的占位 {exc} 没有取值："
                f"请在 openjiuwen.service.versatile.url-variables 下配置它，"
                f"或从模板里去掉。"
            ) from exc
        except IndexError as exc:
            # **位置占位（`{0}` 这类）同样要给指引**：`str.format` 只拿到具名实参，
            # 遇到位置占位抛的是裸 IndexError，部署方看不出问题在模板。
            raise ValueError(
                "URL 模板里出现了位置占位，本实现只支持具名占位："
                "请把 openjiuwen.service.versatile.url-template 里的位置占位"
                "改成具名占位并在 url-variables 下配置取值。"
            ) from exc
        except ValueError as exc:
            # **模板本身写坏（如落单的 `}`）时**，`str.format` 抛的原生 ValueError
            # 只有解析细节，没有配置路径——换成能照着改的说法。
            raise ValueError(
                f"URL 模板写法非法（{exc}）："
                f"请检查 openjiuwen.service.versatile.url-template，"
                f"字面花括号要写成 {{{{ 与 }}}}。"
            ) from exc

    def build_headers(self, caller_headers: dict[str, str] | None = None) -> dict[str, str]:
        """组装出站头（`CL-bc1484a05646` MUST）。

        顺序：模板 → 补 Content-Type（模板已给则不覆盖）→ 调用方头。

        **允许列表为空即转发全部**，与存量语义一致。这与权威 :124 冲突，按根设计的
        冲突处置取兼容存量并登记（见配置字段处的说明与详设 §11）。
        """
        merged = dict(self.headers_template)
        merged.setdefault("Content-Type", "application/json")
        if caller_headers:
            if self.forward_header_whitelist:
                merged.update(
                    {k: v for k, v in caller_headers.items() if k.lower() in self.forward_header_whitelist}
                )
            else:
                merged.update(caller_headers)
        return merged
