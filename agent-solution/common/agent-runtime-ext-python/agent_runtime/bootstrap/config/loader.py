# coding: utf-8

"""配置基座（Feat-Func-000b §4.3 的 K9、K10）。

## 它解决什么

声明式绑定：按模型定义加载、合并多个来源（含环境变量覆盖）、校验失败时报出
**字段路径**，而不是一个不知道出自哪个字段的类型错误。

## 为什么字段路径是硬要求

配置错误发生在启动期，而启动期的错误信息是运维唯一的线索。一条
「值不是整数」与一条「`redis.pool.max_connections` 的值 'abc' 不是整数」
之间的差距，是十分钟与一整天。

## 分层与惰性

本包是第三方配置库的**唯一接触点**（§4.3.3）。不引入配置库——模型即普通数据类，
校验按类型注解做；唯一的第三方依赖是解析 YAML 配置文件用的 `pyyaml`（只在 JSON
解析不了时才导入，见 `_parse_config_text`）。宿主想要更强的校验能力时可自行在外层加。

## 机密值

标注为机密的字段包装为机密值类型，其字符串化形式经遮蔽——配置对象被整体
打印到日志时（这是常见操作），机密不随之外泄。沿革见台账 NAR-0559。
"""
from __future__ import annotations

import collections.abc
import dataclasses
import json
import logging
import os
import types
from dataclasses import dataclass
from enum import Enum
from pathlib import Path
from typing import Any, Sequence, TypeVar, Union, get_args, get_origin, get_type_hints

from agent_runtime.bootstrap.errors import ConfigError
from agent_runtime.ports.secret import SecretValue

_logger = logging.getLogger(__name__)

C = TypeVar("C")

#: 环境变量层级分隔符。`OPENJIUWEN__SERVICE__REDIS__HOST` 对应字段路径 `redis.host`。
#: 用双下划线而非单个，是因为字段名本身常含单下划线（`max_connections`），
#: 用单个会把它切成两层。
ENV_NESTING_SEPARATOR = "__"

#: 环境变量默认前缀。由配置命名空间直接推出，不另起一个名字。
#:
#: 文件里的键是 `openjiuwen.service.middleware.standalone.host`，
#: 环境变量就是 `OPENJIUWEN__SERVICE__MIDDLEWARE__STANDALONE__HOST`——
#: 同一个配置项，两处写法可以互相推导。
#:
#: 这一条与上游对齐：上游 Java 的十一个 `@ConfigurationProperties` 全部挂在
#: `openjiuwen.service.*` 下，Spring 的宽松绑定下环境变量名同样由前缀推出，
#: 不存在一个独立的环境变量前缀。沿革见台账 NAR-0560。
DEFAULT_ENV_PREFIX = "OPENJIUWEN__SERVICE"

#: 旧前缀。读到即生效并告警，**不静默失效**。
#:
#: 按旧文档配了 `RUNTIME__*` 的部署方，如果这里直接不认，现象是「配了没生效、
#: 不报错」——升级场景里最危险的形态，与 `bootstrap/legacy_compat/env_bridge.py`
#: 防的是同一件事。故仍然读，但每个键打一条可见告警指出新名字。
LEGACY_ENV_PREFIX = "RUNTIME"

#: 配置文件的根前缀。与环境变量前缀 `OPENJIUWEN__SERVICE` 同一语义：
#: 两条来源都以 `openjiuwen.service` 为根，同一个字段在两边写法对称。
#:
#: 文件以这一前缀为根时先剥掉它再绑模型，按详设 §6「配置模型」写的嵌套 YAML
#: （`openjiuwen: service: …`）才读得到；不剥时各字段静默取默认值、加载器不报错，
#: 即「配置文件看起来配了，行为却是默认值」。沿革见台账 NAR-0561。
_FILE_ROOT_PATH = ("openjiuwen", "service")


class SourceKind(str, Enum):
    """配置来源类型。"""

    FILE = "file"
    ENV = "env"
    SECRET_DIR = "secret_dir"


@dataclass(frozen=True)
class ConfigSource:
    """一个配置来源。

    `location` 对文件与机密目录是路径；环境变量来源时为空。
    """

    kind: SourceKind
    location: str = ""


class ConfigLoader:
    """声明式配置绑定。

    合并顺序固定且不可配：**文件 → 机密目录 → 环境变量**，后者覆盖前者。

    这个顺序不是随意排的：文件是基线（进版本库、可评审），机密目录承载不进
    版本库的凭据，环境变量是部署时最后一道调整手段。反过来会让部署方无法覆盖
    文件里写死的值——而那正是环境变量存在的理由。
    """

    def __init__(self, *, env_prefix: str = DEFAULT_ENV_PREFIX) -> None:
        self._env_prefix = env_prefix

    def load(
        self, model: type[C], *, sources: Sequence[ConfigSource] = ()
    ) -> C:
        """按模型定义加载配置。

        校验失败时抛出 `ConfigError`，消息含字段路径。
        """
        merged: dict[str, Any] = {}
        for source in sources:
            _deep_merge(merged, self._read(source, model=model), model=model, from_env=source.kind is SourceKind.ENV)
        # 环境变量始终参与，即使调用方没显式列它——部署方需要一个无需改调用代码
        # 就能覆盖任何字段的入口。
        env_data = self._read_env(model=model)
        # 列表字段不能由环境变量提供（Feat-DFX-003b T35）：环境变量天然是字符串，
        # 加载器没有「按分隔符拆成列表」的路径，静默当成单元素或报一句「应为列表」
        # 都会让部署方找不到出路。这里在合并前就给出说明该怎么配的错。
        _reject_env_scalars_for_list_fields(model, env_data, path="")
        _deep_merge(merged, env_data, model=model, from_env=True)
        return _bind(model, merged, path="")

    # ── 各来源的读取 ────────────────────────────────────────

    def _read(self, source: ConfigSource, *, model: Any = None) -> dict[str, Any]:
        if source.kind is SourceKind.FILE:
            return self._read_file(source.location)
        if source.kind is SourceKind.SECRET_DIR:
            return self._read_secret_dir(source.location)
        if source.kind is SourceKind.ENV:
            return self._read_env(model=model)
        raise ConfigError(f"未知的配置来源类型：{source.kind!r}")

    @staticmethod
    def _read_file(location: str) -> dict[str, Any]:
        path = Path(location)
        if not path.is_file():
            # 文件缺失不是错误：多环境部署里某些层的配置文件本就可选。
            _logger.debug("配置文件不存在，跳过：%s", location)
            return {}
        text = path.read_text(encoding="utf-8")
        try:
            data = _parse_config_text(text)
        except Exception as exc:
            raise ConfigError(f"配置文件 {location} 解析失败：{exc}") from exc
        if not isinstance(data, dict):
            raise ConfigError(f"配置文件 {location} 的顶层必须是对象，实得 {type(data).__name__}")
        return _strip_file_root(data)

    @staticmethod
    def _read_secret_dir(location: str) -> dict[str, Any]:
        """从机密目录读取：**一个文件一个值**，文件名即字段路径。

        这是容器编排注入机密的通行形态。它让机密不必进入配置文件——
        配置文件会进版本库，而机密不该。

        文件名用点分隔层级（`redis.password`）。读取失败只跳过该项：
        一个权限不对的文件不该让整个进程起不来，而缺失的字段会在校验阶段
        以字段路径报出来。
        """
        directory = Path(location)
        if not directory.is_dir():
            _logger.debug("机密目录不存在，跳过：%s", location)
            return {}
        collected: dict[str, Any] = {}
        for entry in sorted(directory.iterdir()):
            if not entry.is_file():
                continue
            try:
                value = entry.read_text(encoding="utf-8").strip()
            except Exception:  # noqa: BLE001
                _logger.warning("机密文件读取失败，已跳过：%s", entry.name, exc_info=True)
                continue
            _assign_path(collected, entry.name.split("."), value)
        return collected

    def _read_env(self, *, model: Any = None) -> dict[str, Any]:
        """从环境变量读取。`前缀__A__B=值` → 字段路径 `a.b`。

        **两个前缀都读，新的赢**：旧前缀 `RUNTIME__*` 仍生效并逐键告警。
        直接不认它的现象是「配了没生效、不报错」——升级场景里最危险的形态。
        两边都配了同一项时以新前缀为准，因为那是文档现在写的那个。
        """
        collected: dict[str, Any] = {}
        newer: dict[str, Any] = {}
        # 旧前缀收进 `collected`、新前缀收进 `newer`，最后让新的覆盖上去——顺序即优先级。
        for prefix, legacy in ((LEGACY_ENV_PREFIX, True), (self._env_prefix, False)):
            head = f"{prefix}{ENV_NESTING_SEPARATOR}"
            for key, value in sorted(os.environ.items()):
                if not key.startswith(head):
                    continue
                parts = [p for p in key[len(head):].split(ENV_NESTING_SEPARATOR) if p]
                if not legacy:
                    _assign_path(newer, [p.lower() for p in parts], value)
                    continue
                _logger.warning(
                    "环境变量 %s 用的是旧前缀 %s，请改用 %s——"
                    "新前缀由配置命名空间 openjiuwen.service 推出，与配置文件里的键一一对应。"
                    "本项**仍然生效**，两边都配时以新前缀为准。",
                    key,
                    LEGACY_ENV_PREFIX,
                    ENV_NESTING_SEPARATOR.join([self._env_prefix, *parts]),
                )
                _assign_path(collected, [p.lower() for p in parts], value)
        # **新前缀以规范形式压过旧前缀**（待修清单 N135）：同一项在两个前缀下拼法不同（新前缀 `X_SCOPE_ORGID`、
        # 旧前缀 `XSCOPEORGID`）时，按逐键覆盖两条都留下，随后值为标量的字典字段按宽松绑定把两条都认成
        # YAML 里的同一个键、固定先取去横杠拼法，于是旧前缀的值胜出。先删掉被新前缀同一规范键占用的旧前缀项，
        # 「两边都配以新前缀为准」才对请求头的任何拼法成立。literal 映射的标识符不同即是不同项，
        # 在这一步同样要读字段策略，不能先把 project_id 与 projectid 当成同一项删掉。
        _drop_legacy_shadowed(collected, newer, model=model)
        for parts, value in _leaf_paths(newer):
            _assign_path(collected, parts, value)
        return collected


def _reject_env_scalars_for_list_fields(model: Any, data: Any, *, path: str) -> None:
    """环境变量给了列表字段一个标量时，报出「只能由配置文件提供」（Feat-DFX-003b T35）。

    **为什么单独判一次而不是靠 `_coerce` 的「应为列表」**：那条错误只说类型不对，
    部署方看不出这不是拼写问题而是环境变量的表达能力问题——`allowed-tools` 这类字段
    在环境变量里被设成 `a,b` 以后，要么被当成单个元素（静默放宽/收紧权限），要么
    反复改写法都过不去。设计 §12.1 的 `allowed-tools` 行写明「环境变量加载器没有把
    字符串拆成列表的路径，所以只能由配置文件提供」，此处把这句话变成确定的启动失败。

    只判**标量替列表**这一种；映射类字段（`rules`、`file-guard`）的环境变量写法照旧可用
    （`guardrail__rules__no_rm__pattern=...` 这类逐键写法由 `_read_env` 的嵌套分隔符表达）。
    """
    if not isinstance(data, dict):
        return
    hints = get_type_hints(model) if dataclasses.is_dataclass(model) else {}
    fields = {_canonical_key(f.name): f for f in dataclasses.fields(model)} if hints else {}
    for raw_key, value in data.items():
        field = fields.get(_canonical_key(raw_key))
        if field is None:
            continue
        declared = hints[field.name]
        field_path = f"{path}.{field.name}" if path else field.name
        # 可选类型剥掉 `None` 再判（`Optional[list[str]]` 同样是列表字段）。
        inner = _sole_non_none_arg(declared) if _is_optional_like(declared) else declared
        if inner is None:
            continue
        if get_origin(inner) in (list, tuple, set, frozenset) and isinstance(value, str):
            raise ConfigError(
                f"{field_path} 是列表字段，只能由配置文件提供：环境变量加载器没有把字符串"
                f"拆成列表的写法（实得字符串 {value!r}）。请改用配置文件或机密目录来源设置 "
                f"{field_path}。"
            )
        # 嵌套：只沿**数据类**往下走。
        #
        # **不走进映射值**（`rules.<标识>.tools`、`file-guard.<标签>.…`）：设计的原话是
        # 「映射类字段的环境变量写法可用」，映射值内部的列表（`rules.*.tools`）今天由
        # `_coerce` 报「应为列表」。把这里也判成「只能由配置文件提供」会与那句话相悖，
        # 且会把一条现存的映射写法整体判死。本判据的靶子是段内的直接列表字段
        # （`allowed-tools`），不是映射值内部。
        if dataclasses.is_dataclass(inner) and isinstance(value, dict):
            _reject_env_scalars_for_list_fields(inner, value, path=field_path)


# ── 绑定与校验 ──────────────────────────────────────────────


def _strip_file_root(data: dict[str, Any]) -> dict[str, Any]:
    """剥掉配置文件的 `openjiuwen.service` 根前缀，使文件与环境变量两条来源同构。

    **扁平形态原样放行**：前缀不完整就当作调用方直接给了该根之下的内容。
    这样既让按详设写的嵌套 YAML 生效，又不破坏既有的扁平配置文件与判据。

    **不做「两种形态都行」的宣传**：文档一律用嵌套形态（命名空间门禁守着），
    扁平只是兼容既有产物的过渡形态。
    """
    node: Any = data
    for key in _FILE_ROOT_PATH:
        if not isinstance(node, dict) or key not in node:
            return data
        node = node[key]
    if not isinstance(node, dict):
        raise ConfigError(
            f"配置文件的 {'.'.join(_FILE_ROOT_PATH)} 段必须是对象，实得 {type(node).__name__}"
        )
    return node


def _parse_config_text(text: str) -> Any:
    """解析配置文本。**先按 JSON，再按 YAML**。

    支持 YAML：权威 `CL-349aaf2b415a` 那一行的载体栏逐字是「**YAML 配置**」，只支持 JSON 时
    按权威写一份 YAML 的部署方启动即解析失败。

    先 JSON 后 YAML 只为报错质量，不为取值：合法 JSON 交给 `yaml.safe_load` 结果相同（YAML 1.1
    的裸标量规则落不到带引号的 JSON 字符串上）；畸形 JSON 交给 JSON 解析器能得到「第几行第几列」
    这类可定位的报错，交给 YAML 解析器常得到一句与真实问题无关的话。

    `pyyaml` 是本件的运行期依赖，装不上时给可诊断错误，不静默回落成「解析失败」——
    那会让部署方去查自己的 YAML 语法。沿革见台账 NAR-0562。
    """
    try:
        return json.loads(text)
    except json.JSONDecodeError:
        pass
    try:
        import yaml  # noqa: PLC0415  只在 JSON 解析不了时才需要
    except ImportError as exc:  # pragma: no cover - 依赖已在 pyproject 声明
        raise ConfigError(
            "配置文件不是合法 JSON，且解析 YAML 所需的 `pyyaml` 不可用——"
            "这不是配置文件的语法问题，是运行环境缺少该依赖。"
        ) from exc
    return yaml.safe_load(text)


def _canonical_key(name: str) -> str:
    """配置键的**规范形式**：只留小写字母与数字，丢掉分隔符与大小写差别。

    `push-notifications`、`pushNotifications`、`push_notifications`、
    `PUSH_NOTIFICATIONS` 归一到同一个 `pushnotifications`。

    与上游 Spring Boot 的宽松绑定（relaxed binding）同语义，所以权威 YAML 的横杠写法
    `openjiuwen.service.a2a.push-notifications` 能绑上。修的是绑定规则而非逐键加别名：
    65 个配置字段里有 37 个名字带下划线，在权威 YAML 里都写成横杠。
    """
    #: 非字符串键先转成文本：YAML 1.1 把裸的 `on`/`off` 解析成布尔，直接 `.lower()`
    #: 会抛 `AttributeError`，逃出加载器声明的 `ConfigError`。
    return "".join(ch for ch in str(name).lower() if ch.isalnum())


#: 严格段的类级标记属性名（Feat-DFX-003b §4.3.1 的机制）。
#: 配置数据类声明无注解的普通类属性 `strict_section = True`（不是配置字段），
#: 加载器绑定该段时把未知键改为抛 `ConfigError`；未打标记的段行为不变。
STRICT_SECTION_ATTR = "strict_section"


def _is_strict_model(model: Any) -> bool:
    """该配置数据类是否声明了严格段标记（类体无注解属性，非实例属性）。"""
    return bool(getattr(model, STRICT_SECTION_ATTR, False))


def _bind(model: type, data: dict[str, Any], *, path: str, strict: bool = False) -> Any:
    """把字典按模型定义绑定为实例。

    **每一层都带着字段路径往下走**——这是错误消息能报出路径的唯一办法。
    绑定完才拼路径是做不到的：那时已经不知道出错的值来自哪一层。

    键按**规范形式**匹配（`_canonical_key`），与上游 Spring Boot 的宽松绑定同语义。

    参数 strict：严格段上下文（Feat-DFX-003b §4.3.1）。进入本层时「继承的严格性」与
    「本层模型自己的严格段标记」求或：一旦严格，其下的嵌套数据类与映射值内部的未知键
    同样失败；未打标记的模型只继承父段的严格性。
    """
    if not dataclasses.is_dataclass(model):
        raise ConfigError(f"{path or '<根>'} 的模型 {model!r} 不是配置数据类")

    strict = strict or _is_strict_model(model)

    hints = get_type_hints(model)
    kwargs: dict[str, Any] = {}
    #: 规范形式 → 本层写下的键。同一字段被多种拼法同时配置时**记告警、取最后一条**，
    #: 理由见下面那处告警。跨来源的覆盖（文件写横杠、环境变量写蛇形）在
    #: `_deep_merge` 就已经归并掉，到不了这里。
    by_canonical: dict[str, list[str]] = {}
    for raw_key in data:
        by_canonical.setdefault(_canonical_key(raw_key), []).append(raw_key)
    consumed: set[str] = set()

    for field in dataclasses.fields(model):
        field_path = f"{path}.{field.name}" if path else field.name
        declared = hints.get(field.name, Any)

        matches = by_canonical.get(_canonical_key(field.name), [])
        if len(matches) > 1:
            #: 同一个来源里写了同一项的多种拼法。**记告警、取文档顺序的最后一条，
            #: 不拒绝启动。**
            #:
            #: 上游 Spring 的宽松绑定没有重复拼法检测，拒绝启动是单方面加严；
            #: 告警把各拼法与最终取值一起列出，没有哪一条是静默失效的。
            _logger.warning(
                "%s 被多种拼法同时配置：%s——按上游的宽松绑定它们是同一项，"
                "本次取 %r。留一条即可，权威 YAML 用横杠写法。",
                field_path, "、".join(matches), matches[-1],
            )
            #: 落选的拼法也记进 `consumed`：它指向的字段确实绑上了，
            #: 再被下面那条「未声明的键」报一遍会让运维以为它没人读。
            consumed.update(matches[:-1])
            matches = matches[-1:]
        if not matches:
            if _has_default(field):
                continue
            raise ConfigError(f"缺少必填配置项：{field_path}")

        consumed.add(matches[0])
        kwargs[field.name] = _coerce(data[matches[0]], declared, path=field_path, strict=strict)

    if strict:
        _reject_unknown_keys(model, data, path=path, consumed=consumed)
    else:
        _warn_unknown_keys(model, data, path=path, consumed=consumed)

    try:
        return model(**kwargs)
    except Exception as exc:
        raise ConfigError(f"{path or '<根>'} 构造失败：{exc}") from exc


def _warn_unknown_keys(model: type, data: dict[str, Any], *, path: str,
                       consumed: set[str] | None = None) -> None:
    """配置里出现了模型没声明的键时**记一条告警**——不拒绝。

    绑定只遍历声明字段，拼错的键（多一个词、少一个词、放错层级）若无提示，配置文件看起来配了，
    跑的却是默认值。横杠、驼峰、下划线、大写之间的差别不算拼错：`_bind` 按规范形式匹配
    （与上游 Spring Boot 的宽松绑定同语义），已绑上的键由 `consumed` 传进来、不列进告警。

    告警而不拒绝：权威只要求「配置中未声明的字段必须有可解释的默认值」，上游的宽松绑定同样
    不拒未知键，单方面加严会让本可启动的部署起不来。同一份配置文件常被多个组件各取所需，
    故告警只列键名、不判对错，也不影响返回值。沿革见台账 NAR-0563。
    """
    bound = set(consumed or ())
    #: **按文本排序与拼接**：YAML 1.1 把裸的 `on`/`off`/`yes`/`no` 解析成布尔键，
    #: 直接 `sorted()` 会在布尔与字符串之间抛 `TypeError`，`join` 也会——
    #: 两者都不是加载器声明的 `ConfigError`，调用方按契约捕获不到。
    unknown = sorted((str(k) for k in data if k not in bound))
    if unknown:
        _logger.warning(
            "配置里有 %s 未声明的键，已忽略：%s。"
            "若它本该生效，检查拼写与层级——绑定不会因未知键失败。",
            path or "<根>",
            ", ".join(unknown),
        )


def _reject_unknown_keys(
    model: type, data: dict[str, Any], *, path: str, consumed: set[str] | None = None
) -> None:
    """严格段：出现模型没声明的键即启动失败（Feat-DFX-003b §4.3.1）。

    非严格段走 `_warn_unknown_keys`（只告警、不拒绝）；严格段把同一份「未声明的键」
    判定改为抛 `ConfigError`，消息含**完整键路径**——运维能直接定位到配置文件里
    哪一条拼错了（`guardrail.<键>`）。

    同层多个未知键按文本排序取第一个报出：报告确定，修一个再报下一个。
    """
    bound = set(consumed or ())
    #: 与 `_warn_unknown_keys` 同一套文本化：YAML 1.1 可能解析出布尔键。
    unknown = sorted((str(k) for k in data if k not in bound))
    if not unknown:
        return
    first = unknown[0]
    full_path = f"{path}.{first}" if path else first
    detail = f"（其余未声明键：{', '.join(unknown[1:])}）" if len(unknown) > 1 else ""
    raise ConfigError(f"{path or '<根>'} 段是严格段，{full_path} 未声明{detail}")


def _coerce(value: Any, declared: Any, *, path: str, strict: bool = False) -> Any:
    """把原始值转为声明类型。转不动就报出**字段路径与实际值**。

    参数 strict：严格段上下文（Feat-DFX-003b §4.3.1），原样传给嵌套的数据类、
    映射值与列表项；键不拿此标记（只有值参与严格段）。
    """
    if declared is SecretValue:
        # 机密字段与字符串字段同一套文本写法（`_scalar_text`）：YAML 里只写键不写值时
        # 绑成空串，而不是字面量 `"None"` 这种看似配了的非空凭据（否则 Skill Hub 会带着
        # `Bearer None` 出站、Redis 客户端拿到口令 `None`）。机密类型把空串视为「未配置」，
        # 与上游「空即匿名、空即不带口令」一致。沿革见台账 NAR-0564。
        return value if isinstance(value, SecretValue) else SecretValue(_scalar_text(value))

    # `Optional[T]`（即 `Union[T, None]`）：剥掉 `None` 之后按 `T` 转换。
    #
    # 不剥的话下面每一条分支都判不中（`Optional[int]` 既不是数据类、也不等于 `int`），
    # 值原样返回且不报错：`Optional[int]` 从环境变量得到字符串、`Optional[SomeConfig]`
    # 得到裸 `dict`，要到消费方按类型取值时才现形，而那时的错误信息不指向配置绑定。
    #
    # 需要 `Optional[嵌套数据类]`：配置类的字段都有默认值，绑完之后
    # 「整段没配」与「配成默认值」长得一模一样。要让这两种情形分得开，段本身就得
    # 能取 `None`（`bootstrap/config/runtime_config.py` 的 `concurrency` 即此形态：
    # 不写这一段＝特性不激活，写了 `-1`＝激活但不限流，两者行为不同）。
    #
    # `None` 直接放行：那是「显式配了空」，与「没配」殊途同归，都该是 `None`，
    # 不该被转成 `T` 的默认值。
    #
    # 多于一个非 `None` 分支的 Union 保持原样返回：本基座不表达那种类型，
    # 静默挑第一个分支去转会比不转更难排查。沿革见台账 NAR-0565。
    if _is_optional_like(declared):
        if value is None:
            return None
        inner = _sole_non_none_arg(declared)
        return value if inner is None else _coerce(value, inner, path=path, strict=strict)

    # **连类判定一起写**：数据类判定同时接纳类与实例，而此处的 `declared` 来自类型
    # 声明、必然是类。不加这一句时静态检查看到的是「类或实例」，与只收类的绑定函数不符。
    if dataclasses.is_dataclass(declared) and isinstance(declared, type):
        if not isinstance(value, dict):
            raise ConfigError(f"{path} 应为对象，实得 {type(value).__name__}")
        return _bind(declared, value, path=path, strict=strict)

    # 字典类型（`Mapping[K, V]`、`dict[K, V]`）：逐条按声明的键、值类型转换。
    #
    # 不逐条转换时值既不转换也不校验：例如 `otel.headers` 写 `x-scope-orgid: 1001` 绑成整数，
    # 启动照常成功，此后每次上报都在请求准备阶段失败、轨迹静默丢失；`extensions.<扩展点>`
    # 绑成裸字典，按名选取拿不到名字、静默返回空。
    #
    # 上游 Java 把这两类字段都声明为有类型的 Map（`OtelTrajectoryProperties.headers` 是
    # `Map<String, String>`，`A2AProperties.agents` 是 `Map<String, HostedCardProperties>`），
    # 由 Spring 的绑定器逐条绑定：值声明为字符串时数字转成它的文本，值声明为对象时逐字段绑定，
    # 标量顶替对象即启动失败。这里照它做——值的转换全部交回本函数，数据类值因此走上面那一支，
    # 拼错的内层键照样告警、缺省值照样生效。沿革见台账 NAR-0566。
    if _is_mapping_type(declared):
        return _coerce_mapping(value, declared, path=path, strict=strict)

    origin = get_origin(declared)
    if origin in (list, tuple, set):
        if not isinstance(value, (list, tuple)):
            raise ConfigError(f"{path} 应为列表，实得 {type(value).__name__}")
        args = get_args(declared)
        item_type = args[0] if args else Any
        items = [
            _coerce(item, item_type, path=f"{path}[{index}]", strict=strict)
            for index, item in enumerate(value)
        ]
        return origin(items)

    if declared is bool:
        return _coerce_bool(value, path=path)

    if declared is str:
        return _scalar_text(value)

    if declared in (int, float):
        # 布尔值与带小数的数不静默转成整数：`int(True)` 得 1、`int(2.5)` 得 2，
        # 配错的值看起来被接受了、实际换成了另一个数；`.inf` 转整数抛 `OverflowError`，须以本加载器
        # 声明的 `ConfigError` 报出、带字段路径。照上游 Spring 绑定：布尔值绑数字字段、非整数文本
        # 绑整数字段都转换失败、启动失败。整数值的浮点（`3.0`）照常接受。沿革见台账 NAR-0567。
        if isinstance(value, bool):
            raise ConfigError(f"{path} 的值 {value!r} 不是{_type_name(declared)}：布尔值不能当数字")
        if declared is int and isinstance(value, float) and not value.is_integer():
            raise ConfigError(f"{path} 的值 {value!r} 不是{_type_name(declared)}：带小数或不是有限数")
        try:
            return declared(value)
        except (TypeError, ValueError, OverflowError) as exc:
            raise ConfigError(
                f"{path} 的值 {value!r} 不是{_type_name(declared)}：{exc}"
            ) from exc

    return value


#: 字典类型声明的 origin。`typing.Mapping`／`typing.Dict` 取 origin 后落到这三者之一。
_MAPPING_ORIGINS = (dict, collections.abc.Mapping, collections.abc.MutableMapping)


def _is_mapping_type(declared: Any) -> bool:
    """声明是不是字典类型。**裸 `dict` 也算**——它的 origin 是空，只看 origin 会漏掉。"""
    return declared is dict or get_origin(declared) in _MAPPING_ORIGINS


def _coerce_mapping(value: Any, declared: Any, *, path: str, strict: bool = False) -> dict:
    """字典字段逐条绑定：键、值各按声明类型转换，路径带上键名往下走。

    **值不是对象即报错**，消息是「`<路径>` 应为对象」——与数据类那一支同一句话。
    把请求头写成 `headers: authorization=Bearer x` 这类形态时，在加载时就指出是哪一段，
    而不是到装配期以一条与配置无关的报错失败。

    **显式写空（YAML 里只写键不写值）绑成空字典**，不报错：那是「这一段有意留空」，
    例如把请求头逐条注释掉之后留下的 `headers:`；各消费方都把它当空处理，
    报错会让这类既有配置起不来。

    **不包成只读视图**：上游绑出来的同样是可变的 Map；只读视图做不了深拷贝，
    `dataclasses.asdict` 遇到它会失败。沿革见台账 NAR-0568。
    """
    if value is None:
        return {}
    if not isinstance(value, dict):
        raise ConfigError(f"{path} 应为对象，实得 {type(value).__name__}")
    args = get_args(declared)
    key_type, value_type = args if len(args) == 2 else (Any, Any)
    bound: dict = {}
    for raw_key, raw_value in value.items():
        entry_path = f"{path}.{_scalar_text(raw_key)}"
        key = _coerce(raw_key, key_type, path=entry_path)
        bound[key] = _coerce(raw_value, value_type, path=entry_path, strict=strict)
    return bound


def _scalar_text(value: Any) -> str:
    """把 YAML 解析出的标量写成文本，**写法与上游 Spring 绑定出的字符串一致**。

    声明为字符串的位置（标量字段、列表元素、字典的值）与机密字段都经这里。上游的 YAML 读取
    把空值写成空字符串，绑定器再用各类型自己的文本形式把数字、布尔转成字符串。
    Python 的 `str()` 在两处与之不同：

    | YAML 写法 | 上游绑成 | `str()` 给出 |
    |---|---|---|
    | `x-scope-orgid: 1001` | `"1001"` | `"1001"`（相同） |
    | `x-flag: true` | `"true"` | `"True"` |
    | `endpoint:`（空值） | `""` | `"None"` |

    后两处照上游改写。`"None"` 尤其不能留：它是一个看似正常的非空值，
    端点、协议这类「空即取默认」的字段会拿它当真实配置去用。
    """
    if value is None:
        return ""
    if isinstance(value, bool):
        return "true" if value else "false"
    return str(value)


def _coerce_bool(value: Any, *, path: str) -> bool:
    """布尔值单独处理。

    **不能直接用内建转换**：环境变量的值总是字符串，而非空字符串一律为真——
    `"false"` 会被转成真。那是一个不报错的配置反转。
    """
    if isinstance(value, bool):
        return value
    text = str(value).strip().lower()
    if text in ("1", "true", "yes", "on"):
        return True
    if text in ("0", "false", "no", "off"):
        return False
    raise ConfigError(
        f"{path} 的值 {value!r} 不是布尔值（可用：true/false、1/0、yes/no、on/off）"
    )


def _is_optional_like(declared: Any) -> bool:
    """是不是 Union 类型（`Optional[T]` 是它的特例）。

    **两种写法都认**：`Optional[T]`／`Union[T, None]` 的 origin 是 `typing.Union`，
    而 `T | None` 的 origin 是 `types.UnionType`。配置类里两种写法都合法，
    只认一种会让另一种静默走到"原样返回"那条路上去。
    """
    origin = get_origin(declared)
    return origin is Union or origin is types.UnionType


def _sole_non_none_arg(declared: Any) -> Any:
    """取 Union 里唯一那个非 `None` 分支；不是「恰好一个」时返回 `None`。"""
    # 用 `types.NoneType` 而不是 `type(None)`：两者同一对象，但后者被
    # pylint 的 unidiomatic-typecheck 认作类型比较（上游 CodeCheck 用的就是它）。
    args = [arg for arg in get_args(declared) if arg is not types.NoneType]
    return args[0] if len(args) == 1 else None


def _has_default(field: dataclasses.Field) -> bool:
    has_default = field.default is not dataclasses.MISSING
    has_factory = field.default_factory is not dataclasses.MISSING  # type: ignore[misc]
    return has_default or has_factory


def _type_name(declared: type) -> str:
    return {int: "整数", float: "小数", str: "字符串"}.get(declared, declared.__name__)


# ── 字典工具 ────────────────────────────────────────────────


def _deep_merge(
    target: dict[str, Any], incoming: dict[str, Any], *, model: Any = None, from_env: bool = False
) -> None:
    """就地深合并。**同键时后来者覆盖**，嵌套对象逐层合并而不整体替换。

    整体替换会让部署方为了改一个字段而不得不重述整个嵌套结构。

    ## 「同键」对配置字段按规范形式算，对用户数据逐字算

    环境变量读进来的键一律是蛇形（`_read_env` 逐段小写），而配置文件照权威写的是横杠。
    按逐字比对时两者是**两个键**，合并后并存——于是「文件给默认、环境变量覆盖」
    这个部署时最常用的做法，在下游变成了「同一字段被两种拼法同时配置」。
    所以对**配置模型声明的字段**，后来者按规范形式替换掉先前那个拼法（删旧键、写新键）。

    **只对声明的字段这么做**。字典类型的字段（请求头、扩展条目等）里的键是用户数据，
    `X-Auth-Token` 与 `x_auth_token` 是两个不同的请求头名，归一会把前者改写成后者；
    模型里没有声明的键同样逐字合并，交给绑定那一步报未知键。

    **归一只和本次合并之前已有的键比**：同一个来源内部写了同一字段的两种拼法，
    两条都留下，由 `_bind` 记告警、取最后一条——在这里互相覆盖就是静默丢掉一条。

    **例外：环境变量来源进值为标量的字典字段**（请求头这类 `Map<String, String>`，待修清单 N19）
    照上游 Spring 的宽松绑定，见 `_merge_env_into_scalar_mapping`。字段以
    `metadata={"env_mapping_keys": "literal"}` 声明其键是用户标识符时保留原键，
    如 `url_variables` 的 `project_id` 必须与模板占位逐字相同。

    参数 model：本层对应的配置数据类；不是数据类（或是字典类型的字段）时按逐字合并。
    参数 from_env：本次合并进来的是环境变量来源（键已逐段小写，见 `_read_env`）。
    """
    fields = _fields_by_canonical(model)
    before = set(target)
    #: 本次合并写入过的键：它们来自同一个来源，不能再被当成「旧拼法」删掉。
    #: 只看 `before` 不够——后到来源里恰好也有一条与先前同名的拼法时，它会先覆盖
    #: 那个同名键，随后另一种拼法又把它当旧拼法删掉，值静默丢失、不告警。
    written: set[str] = set()
    for key, value in incoming.items():
        field, field_type = fields.get(_canonical_key(key), (None, None))
        if field_type is not None:
            canonical = _canonical_key(key)
            existing = next(
                (k for k in target
                 if k in before and k not in written and _canonical_key(k) == canonical),
                None,
            )
        else:
            existing = key if key in target else None
        scalar_env_map = from_env and isinstance(value, dict) and _is_scalar_mapping(field_type)
        literal_keys = field is not None and field.metadata.get("env_mapping_keys") == "literal"
        if scalar_env_map and not literal_keys:
            slot = existing if existing is not None and isinstance(target[existing], dict) else key
            if slot == key and not isinstance(target.get(key), dict):
                target[key] = {}
            _merge_env_into_scalar_mapping(target[slot], value)
            written.add(slot)
            continue
        nested_model = _nested_model(field_type)
        has_mapping = existing is not None and isinstance(target[existing], dict)
        needs_recursive_bind = from_env and nested_model is not None
        if isinstance(value, dict) and (has_mapping or needs_recursive_bind):
            # 环境变量可独立提供整段配置；父段尚不存在（或显式置空）也须下钻识别叶字段。
            slot = existing if existing is not None else key
            if not isinstance(target.get(slot), dict):
                target[slot] = {}
            _deep_merge(target[slot], value, model=nested_model, from_env=from_env)
            written.add(slot)
            continue
        if existing is not None and existing != key:
            del target[existing]  # 同一字段的旧拼法让位，不与新拼法并存
        target[key] = value
        written.add(key)


def _mapping_value_type(declared: Any) -> Any:
    """取可空映射的值类型，未注明值类型时为 Any；不是映射则返回 None。"""
    if declared is None:
        return None
    if _is_optional_like(declared):
        declared = _sole_non_none_arg(declared)
    if not _is_mapping_type(declared):
        return None
    args = get_args(declared)
    return args[1] if len(args) == 2 else Any


def _is_scalar_mapping(declared: Any) -> bool:
    """声明是不是值为标量的字典；值是数据类或字典的不算。"""
    value_type = _mapping_value_type(declared)
    return value_type is not None and not (
        _nested_model(value_type) is not None or _mapping_value_type(value_type) is not None
    )


def _merge_env_into_scalar_mapping(target: dict[str, Any], incoming: dict[str, Any]) -> None:
    """环境变量来源并进值为标量的字典字段，照上游 Spring 宽松绑定（待修清单 N19）。

    依据：上游 `OtelTrajectoryProperties.headers`（`Map<String, String>`，前缀
    `openjiuwen.service.otel`）在 Spring Boot 4.0.7 下，YAML 写 `x-scope-orgid: a`、环境变量覆盖时绑出：

    | 环境变量 | 绑出的键 |
    |---|---|
    | `…_HEADERS_X_SCOPE_ORGID=b` | `x-scope-orgid=b`、`x.scope.orgid=b` |
    | `…_HEADERS_XSCOPEORGID=b` | `x-scope-orgid=b`、`xscopeorgid=b` |
    | 两个同时设，分别 b、c | `x-scope-orgid=c`、`x.scope.orgid=b`、`xscopeorgid=c` |
    | 无 YAML，只设 `…_X_SCOPE_ORGID=b` | `x.scope.orgid=b` |
    | 无 YAML，只设 `…_XSCOPEORGID=b` | `xscopeorgid=b` |

    本侧环境变量以双下划线分段（`_read_env`），键段内部的单下划线对应 Spring 环境变量名里的下划线，
    于是规则是：

    - **派生键**：每个环境变量键段都按 Spring 把下划线换成点，作为一个键写入（`x_scope_orgid` 得
      `x.scope.orgid`，`xscopeorgid` 不变）
    - **覆盖既有键**：本次合并之前已有的键 `K`（文件或机密目录写的），若有环境变量键段等于 `K` 去掉
      横杠并转小写（`xscopeorgid`），或等于 `K` 横杠换下划线并转小写（`x_scope_orgid`），`K` 取该值；
      两种都有时取前者（上表第三行）

    于是 YAML 里的键被覆盖、同时多出一个派生键，与上游相同。值为对象的条目不在此列，逐字并入。
    沿革见台账 NAR-0569。
    """
    before = list(target)
    scalars: dict[str, Any] = {}
    for key, value in incoming.items():
        if isinstance(value, dict):
            existing = target.get(key)
            if isinstance(existing, dict):
                _deep_merge(existing, value, from_env=True)
            else:
                target[key] = value
            continue
        scalars[key] = value
        target[key.replace("_", ".")] = value
    for known in before:
        if isinstance(target[known], dict):
            continue
        spelled = str(known).lower()
        for candidate in (spelled.replace("-", ""), spelled.replace("-", "_")):
            if candidate in scalars:
                target[known] = scalars[candidate]
                break


def _fields_by_canonical(model: Any) -> dict[str, tuple[dataclasses.Field, Any]]:
    """配置字段的规范名 → 字段与声明类型；保留字段元数据里的映射键绑定策略。"""
    if not (isinstance(model, type) and dataclasses.is_dataclass(model)):
        return {}
    hints = get_type_hints(model)
    return {_canonical_key(f.name): (f, hints.get(f.name, Any)) for f in dataclasses.fields(model)}


def _nested_model(declared: Any) -> Any:
    """字段声明类型若是（可空的）配置数据类，返回它；字典等其余类型返回 None。"""
    if declared is None:
        return None
    if _is_optional_like(declared):
        declared = _sole_non_none_arg(declared)
    return declared if isinstance(declared, type) and dataclasses.is_dataclass(declared) else None


def _drop_legacy_shadowed(
    legacy: dict[str, Any], newer: dict[str, Any], *, model: Any = None, literal_keys: bool = False
) -> None:
    """新前缀覆盖同项；literal／对象映射逐字认键，对象内的配置字段仍按声明规范匹配。"""
    fields = _fields_by_canonical(model)
    mapping_value_type = _mapping_value_type(model)
    counterparts: dict[str, list[Any]] = {}
    for key, value in newer.items():
        identity = key if literal_keys else _canonical_key(key)
        counterparts.setdefault(identity, []).append(value)
    for key in list(legacy):
        identity = key if literal_keys else _canonical_key(key)
        matched = counterparts.get(identity)
        if not matched:
            continue
        value = legacy[key]
        if isinstance(value, dict):
            field, field_type = fields.get(_canonical_key(key), (None, None))
            # 当前层是映射时，下一层是映射值；当前层是数据类时，下一层由字段声明决定。
            # 保留映射类型穿过条目名，才能在进入对象后重新识别其中的配置字段。
            child_model = mapping_value_type if mapping_value_type is not None else field_type
            child_literal = (
                field is not None and field.metadata.get("env_mapping_keys") == "literal"
            ) or (_mapping_value_type(child_model) is not None and not _is_scalar_mapping(child_model))
            for counterpart in matched:
                if isinstance(counterpart, dict):
                    _drop_legacy_shadowed(
                        value, counterpart, model=child_model, literal_keys=child_literal,
                    )
            continue
        del legacy[key]


def _leaf_paths(tree: dict[str, Any], prefix: tuple[str, ...] = ()) -> list[tuple[list[str], Any]]:
    """嵌套字典的全部叶子：`(路径, 值)`，按插入次序。"""
    leaves: list[tuple[list[str], Any]] = []
    for key, value in tree.items():
        if isinstance(value, dict):
            leaves.extend(_leaf_paths(value, (*prefix, key)))
        else:
            leaves.append(([*prefix, key], value))
    return leaves


def _assign_path(target: dict[str, Any], parts: Sequence[str], value: Any) -> None:
    """按路径逐层写入。中途遇到非字典时**覆盖它**——后来的层级化声明胜过先前的标量。"""
    if not parts:
        return
    cursor = target
    for part in parts[:-1]:
        nxt = cursor.get(part)
        if not isinstance(nxt, dict):
            nxt = {}
            cursor[part] = nxt
        cursor = nxt
    cursor[parts[-1]] = value


#: 凭据解密实现的扩展点名。宿主把自己的实现注册到该点即可被按名选中。
CREDENTIAL_DECRYPTOR_EXTENSION_POINT = "credential_decryptor"


def resolve_decryptor(name: str = "", *, discovered: Any = None) -> Any:
    """按配置名解析凭据解密实现（`runtime.credential.decryptor`）。

    参数 name：配置里指定的实现名；**留空即用内建透传实现**（§4.4.1）。
    参数 discovered：已发现的扩展条目序列；不传则现场发现。

    **指定但未发现即抛出**（设计 §9 配置属性表）——静默回落到透传会让宿主
    以为密文已解密，而实际把密文原样传给了下游连接。那种失败发生在运行期、
    表现为认证失败，排查时不会有人想到解密器压根没装上。

    留空与指定失败是两种情形：前者是宿主明确表示「配置里没有密文」，
    后者是宿主装了但装错了。二者不可合并处置。
    """
    if not name:
        return PassthroughDecryptor()

    from agent_runtime.bootstrap.discovery import ExtensionDiscoverer  # noqa: PLC0415
    from agent_runtime.bootstrap.loading import ExtensionLoader  # noqa: PLC0415

    entries = (
        list(discovered)
        if discovered is not None
        else ExtensionDiscoverer().discover(CREDENTIAL_DECRYPTOR_EXTENSION_POINT)
    )
    for entry in entries:
        if entry.name == name:
            return ExtensionLoader().load(entry)
    raise ConfigError(
        f"配置指定了凭据解密实现 {name!r}，但在已发现的扩展点中找不到它。"
        f"已发现：{sorted(e.name for e in entries) or '（空）'}"
    )


class PassthroughDecryptor:
    """内建凭据解密实现：**透传**。

    runtime 不提供解密能力（§13 已登记为刻意取舍）——密钥管理是宿主的事，
    把它放进 runtime 会让 runtime 成为密钥的经手方。宿主经自有解密能力
    实现同名契约并注入即可。
    """

    @staticmethod
    def decrypt(ciphertext: str, *, scene: str = "") -> str:
        del scene  # 透传实现不区分场景；宿主实现据它选密钥
        return ciphertext
