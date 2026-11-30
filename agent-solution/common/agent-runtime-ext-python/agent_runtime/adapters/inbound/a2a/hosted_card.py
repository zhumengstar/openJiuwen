# coding: utf-8

"""托管实例的 Card 内容冻结与按请求地址视图（Feat-Func-037b §4.4.3）。

`HostedCardFactory` 在构造时冻结每实例的 Card 内容，之后只在每次请求计算
地址视图（T54：不缓存首个请求的主机）。对照上游 `HostedAgentCardFactory`
（冻结内容、`card` 现算地址、构造期校验 json-rpc-path 与未登记键）。

## 字段级继承，列表整体替换（§4.4.3 表）

| 字段 | 取值 |
|---|---|
| `name` | `a2a.agents.<id>.agent-name`；缺省取注册 ID；显式空白在配置绑定即失败 |
| `description` | 实例 `agent-description`；缺省空串，**不继承**全局描述 |
| `version` | 实例 `version`；缺省取全局版本 |
| `skills` | 仅取实例自身；缺省空列表，**不继承**全局技能 |
| 模态 | 实例列表整体替换；缺省取全局；实例侧空列表／空白项在配置绑定即失败 |
| `streaming` | 全局流式开关 且 实例值不为 `false` |
| `pushNotifications` | 该实例的推送能力位 且 实例值不为 `false`（实例 `true` 不能突破全局） |

地址：基地址取公开地址配置（规范化），未配则取请求推导（与旧模式同规则，
端口总是显式写出）；路径——默认入口与旧模式同形（公开地址配了是
`<基地址><json-rpc-path>/`，未配是请求推导的站点基址加尾斜杠），
实例入口是 `/a2a/agents/{注册ID}`、无尾斜杠。
"""

from __future__ import annotations

from dataclasses import dataclass
from typing import Callable
from urllib.parse import urlsplit

from a2a.types.a2a_pb2 import AgentCard

from agent_runtime.adapters.inbound.a2a.card import build_agent_card
from agent_runtime.ports.hosting import HostedAgentDefinitions, HostedCardSettings

#: 托管模式只接受这两个 JSON-RPC 路径（T96；上游构造期同判）。
_HOSTED_JSONRPC_PATHS = frozenset({"/a2a", "/a2a/"})

#: 实例入口路径前缀（实例 Card 地址无尾斜杠）。
_INSTANCE_PATH_PREFIX = "/a2a/agents/"


@dataclass(frozen=True)
class _FrozenCard:
    """冻结的 Card 内容：除地址外的全部字段（地址视图按请求现算）。"""

    name: str
    description: str
    version: str
    streaming: bool
    push_notifications: bool
    skills: tuple[dict, ...]
    default_input_modes: tuple[str, ...]
    default_output_modes: tuple[str, ...]


def _is_http_scheme(parts) -> bool:
    """协议是 HTTP(S)——公开地址只允许这两种。"""
    return parts.scheme in ("http", "https")


def _has_no_credentials_or_tail(value: str, parts) -> bool:
    """没有用户信息、查询串、片段——基地址只带协议、主机、端口与路径前缀。

    **判组件是否出现，不判它的值是否为空**（照 Java `normalizePublicUrl`：`getUserInfo()`、
    `getRawQuery()`、`getRawFragment()` 不为 null 即拒；C24）：`http://@h`、`https://h?`、
    `https://h#` 的组件值都是空串，按真值判会被放过，宣告的地址随之带上凭据位或把 RPC 路径
    拼进查询串与片段。
    """
    return "@" not in parts.netloc and "?" not in value and "#" not in value


def _normalize_public_url(value: str) -> str:
    """公开基地址规范化：必须是 HTTP(S) 基地址，尾斜杠剥掉（上游同判）。"""
    if not value or not value.strip():
        return ""
    parts = urlsplit(value)
    if not (
        _is_http_scheme(parts) and parts.hostname and _has_no_credentials_or_tail(value, parts)
    ):
        raise ValueError("Hosted a2a.public-url must be an HTTP(S) base URL")
    return value.rstrip("/")


def _skill_to_card_dict(skill) -> dict:
    """配置技能项 → Card 构造件的技能字典形态。

    模态列表为空时不写键：构造件按上游 `SkillProperties` 的默认 `["text"]`
    补齐（配置项默认是空元组，表示「没写这一项」）。
    """
    spec = {
        "id": skill.id,
        "name": skill.name,
        "description": skill.description,
        "tags": list(skill.tags),
        "examples": list(skill.examples),
    }
    if skill.input_modes:
        spec["inputModes"] = list(skill.input_modes)
    if skill.output_modes:
        spec["outputModes"] = list(skill.output_modes)
    return spec


class HostedCardFactory:
    """构造时冻结每实例 Card 内容并校验；`card` 每次现算地址视图（§2.3.2）。"""

    def __init__(
        self,
        definitions: HostedAgentDefinitions,
        config: HostedCardSettings,
        push_capability_of: Callable[[str], bool],
    ) -> None:
        if config.json_rpc_path not in _HOSTED_JSONRPC_PATHS:
            raise ValueError("Hosted a2a.json-rpc-path must be /a2a")
        self._json_rpc_path = config.json_rpc_path.rstrip("/")
        self._public_base = _normalize_public_url(config.public_url)
        self._push_capability_of = push_capability_of
        #: 冻结内容按登记顺序（注册 ID → 内容）。
        self._frozen: dict[str, _FrozenCard] = {}
        for entry in definitions.entries:
            self._frozen[entry.agent_id] = self._freeze(entry.agent_id, config)
        #: 配置引用了未登记的实例即装配期失败（上游同判）。
        for configured in config.instances:
            if configured not in self._frozen:
                raise ValueError(
                    f"Instance configuration references an unregistered agent: {configured}"
                )

    def _freeze(self, agent_id: str, config: HostedCardSettings) -> _FrozenCard:
        override = config.instances.get(agent_id)
        name = override.agent_name if override is not None and override.agent_name else agent_id
        version = (
            override.version
            if override is not None and override.version is not None
            else config.version
        )
        input_modes = self._modes(
            override.default_input_modes if override is not None else None,
            config.default_input_modes,
        )
        output_modes = self._modes(
            override.default_output_modes if override is not None else None,
            config.default_output_modes,
        )
        return _FrozenCard(
            name=name,
            #: 实例描述缺省空串，不继承全局描述（§4.4.3）。
            description=override.agent_description if override is not None else "",
            version=version,
            streaming=config.streaming and not (override is not None and override.streaming is False),
            push_notifications=self._push_capability_of(agent_id)
            and not (override is not None and override.push_notifications is False),
            skills=tuple(
                _skill_to_card_dict(s) for s in (override.skills if override is not None else ())
            ),
            default_input_modes=input_modes,
            default_output_modes=output_modes,
        )

    @staticmethod
    def _modes(override, global_modes) -> tuple[str, ...]:
        """整体替换：实例列表给了就用实例的，否则全局（§4.4.3）。

        实例侧的空列表与空白项在配置绑定（`HostedCardConfig.__post_init__`）
        即失败，到这里只剩「给了非空合法列表」或「没给」两种。
        """
        if override is not None:
            return tuple(override)
        return tuple(global_modes)

    def card(self, agent_id: str, request_base_url: str, *, is_default_entry: bool) -> AgentCard:
        """按已选定的实例与本次请求的基地址给一张 Card（不缓存请求主机）。

        参数 request_base_url：请求推导的站点基地址（含挂载前缀，尾斜杠可有可无）；
        配了公开地址时不使用它。

        未知实例是调用方的选路错误（选路件已先报），这里按内部错误拒答。
        """
        frozen = self._frozen.get(agent_id)
        if frozen is None:
            raise KeyError(f"Unknown hosted agent: {agent_id}")
        if is_default_entry:
            if self._public_base:
                url = f"{self._public_base}{self._json_rpc_path}/"
            else:
                # 请求推导的基址同样拼上 RPC 路径（照 Java `HostedAgentCardFactory.card`：
                # `url = base + path`）：RPC 挂在 `/a2a`，只宣告站点根会让发现得到的地址调不通。
                # 沿革见台账 NAR-0050。
                url = f"{request_base_url.rstrip('/')}{self._json_rpc_path}/"
        else:
            base = self._public_base or request_base_url.rstrip("/")
            url = f"{base}{_INSTANCE_PATH_PREFIX}{agent_id}"
        return build_agent_card(
            name=frozen.name,
            description=frozen.description,
            version=frozen.version,
            url=url,
            streaming=frozen.streaming,
            push_notifications=frozen.push_notifications,
            skills=[dict(spec) for spec in frozen.skills],
            default_input_modes=None
            if not frozen.default_input_modes
            else list(frozen.default_input_modes),
            default_output_modes=None
            if not frozen.default_output_modes
            else list(frozen.default_output_modes),
        )


__all__ = ["HostedCardFactory"]
