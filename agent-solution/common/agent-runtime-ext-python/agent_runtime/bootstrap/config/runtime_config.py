# coding: utf-8

"""runtime 的配置对象（洋葱外圈，装配期消费）。

## 它解决什么

配置基座（加载器）建好之后**一直没有消费方**——它能从文件、环境变量、密文目录读配置
并绑定到模型上，而生产代码里没有一处调用它。后果是详设 §6.2 的配置表里那些属性路径
在实现里没有对应的对象，宿主无从按文档配置。

其中关停宽限期那项还与部署强绑定——宿主义务要求「容器编排的优雅停止时长不小于此值」。
宿主配不了这个值，那条义务就无从落地。

## 形态照详设 §6.3，不自造

字段名、类型、默认值逐项取自 `Feat-Func-000b` §6.3 的配置对象定义与 §6.2 的配置表。
**属性路径以那张表为准**：配置表是配置项的定义处，别处的引用与它不一致时订正别处。
关停宽限期曾在总纲与宿主义务清单里写作另一个路径，已按定义处统一。

## 全部不可变

冻结数据类。配置在组合根加载一次后传入各组件；若可变，某个组件改了它，
其余组件读到的值就取决于调用顺序。
"""

from __future__ import annotations

import posixpath
import re
from dataclasses import dataclass, field
from typing import Mapping, Optional, Tuple

from agent_runtime.ports.guardrail import SHELL_TOOL_NAMES
from agent_runtime.ports.outbound_security import GlobalTlsSettings, TlsSettings


@dataclass(frozen=True)
class ExtensionConfig:
    """扩展点选型。留空按优先级选取；指定但未发现该名称即启动失败，不回退。"""

    impl: str = ""


@dataclass(frozen=True)
class LifecycleConfig:
    """生命周期配置。"""

    #: 初始化钩子失败时是否中止启动。默认真，对齐上游同名字段。
    #:
    #: 初始化失败而静默启动，会让部署方以为服务正常，直到首个请求才发现装载态为假。
    init_fail_fast: bool = True

    #: 关停排水的宽限期（秒）。默认 30，对齐上游的关停超时。
    #:
    #: **容器编排的优雅停止时长应不小于此值**（宿主义务 H-LIFE-3）：小于它的话，
    #: 排水还没走完进程就被强杀，在途的流被静默切断而非收尾。
    shutdown_timeout_s: float = 30.0


@dataclass(frozen=True)
class CredentialConfig:
    """凭据解密选型。留空用内建透传实现；指定但未发现即启动失败。"""

    decryptor: str = ""


@dataclass(frozen=True)
class AgentSkillConfig:
    """Card 声明的单个技能项。

    字段面逐字取自上游 `A2AProperties.SkillProperties`
    （`openJiuwen/agent-runtime-java/service/agent-service-app/src/main/java/
    com/openjiuwen/service/app/config/A2AProperties.java` 的 `SkillProperties`），七项一个不多一个不少。
    多出来的键在卡片构造处即被拒（`adapters/inbound/a2a/card.py` 的键白名单）——
    配置侧与构造侧用同一份字段面，拼错的键在启动时就报，不会静默丢进卡片。
    """

    id: str = ""
    name: str = ""
    description: str = ""
    tags: Tuple[str, ...] = ()
    examples: Tuple[str, ...] = ()
    input_modes: Tuple[str, ...] = ()
    output_modes: Tuple[str, ...] = ()


@dataclass(frozen=True)
class AgentCardCapabilitiesConfig:
    """Card 的能力位。"""

    #: 流式能力。对齐上游 `A2AProperties.java` 的 `A2AProperties` 的同名字段，默认真。
    streaming: bool = True

    # 完成回调能力的开关不在本段：它是权威键 `openjiuwen.service.a2a.push-notifications`，
    # 落在 `A2AConfig.push_notifications`，与上游 `A2AProperties` 同段。


@dataclass(frozen=True)
class A2AAccessConfig:
    """northbound 暴露配置（权威 `CL-d3fb32b6d4f1`）。

    该行 MUST 要求这一段**承载**公开 base URL、Agent Card 元数据、skills、
    capabilities、固定 callback receiver path 等 northbound 暴露配置。

    **回调接收路径不做成配置项**：权威原文是「**固定** callback receiver path」，
    上游把它落成常量 `A2AServicePaths.java` 的 `/a2a/push-notifications/callback`，
    没有对应的配置属性。造一个只能填一个值的配置项不增加任何能力，只增加一处
    可以填错的地方。

    **不含 provider / documentation / icon 三类元数据**：上游的
    `A2AProperties.java` 的 `A2AProperties` 有它们，而我方的卡片构造件
    `adapters/inbound/a2a/card.py` 的 `build_agent_card` 不表达这些字段。
    先加配置项会造出一个**无消费方**的配置面——宿主配了却不生效，
    而这正是本配置段要修的那个病（构造件与配置面各自都在，中间却没接上）。
    卡片支持它们时再一并加。
    """

    #: 公开 base URL。留空即未配置，卡片端点地址改按请求地址推导
    #:（权威 `CL-72445263acf0`、`:104`；上游 `AgentCardController.java` 的 `buildCard` 同形）。
    public_url: str = ""

    #: JSON-RPC 挂载路径。对齐上游 `A2AProperties.java` 的 `A2AProperties` 的默认值。
    json_rpc_path: str = "/a2a"

    #: Card 的描述文本。对齐上游 `A2AProperties.java` 的 `agentDescription`。
    description: str = ""

    #: Card 声明的版本。
    version: str = "1.0.0"

    capabilities: AgentCardCapabilitiesConfig = field(default_factory=AgentCardCapabilitiesConfig)
    skills: Tuple[AgentSkillConfig, ...] = ()
    #: 卡片级默认输入／输出模态（`CL-2311ca1cd63c` 点名的七项公开事实之一）。
    #: 空则不输出该字段，与协议库「未设值不出现」的省略语义一致。
    default_input_modes: tuple[str, ...] = ()
    default_output_modes: tuple[str, ...] = ()


@dataclass(frozen=True)
class OtelConfig:
    """OTel 轨迹采集上报配置（`openjiuwen.service.otel.*`，DFX-001 批一）。

    字段面与 Java 版 `openjiuwen.service.otel.*` 逐字对齐——跨端配置方式一致是
    version-scope DFX-001 的硬要求（同一 Collector 后端可消费各端数据）。

    **默认关闭**：`enabled` 默认假——未显式开启时不产生任何轨迹行为与可感知
    性能开销（version-scope DFX-001 的 MUST）。
    """

    #: 总开关。默认关闭；开启才装配轨迹组件。
    enabled: bool = False

    #: OTLP Collector 端点。留空按协议推导：grpc→`http://localhost:4317`，
    #: http→`http://localhost:4318`（HTTP 自动补 `/v1/traces`）。
    endpoint: str = ""

    #: OTLP 传输协议：`grpc` / `http`。非法值在装配期抛错（不静默退回）。
    protocol: str = "grpc"

    #: 导出请求头（鉴权等）。yaml 为 map 形态；
    #: 环境变量回退 `OTEL_EXPORTER_OTLP_HEADERS`（`k1=v1,k2=v2`）。
    #: **加载器逐条绑成字符串**，写法与上游 Spring 绑定 `Map<String, String>` 一致：
    #: `x-scope-orgid: 1001` 绑成 `"1001"`、`true` 绑成 `"true"`、只写键不写值绑成 `""`；
    #: 整段写成一行字符串（环境变量的写法）即加载失败并点名 `otel.headers`。
    headers: Mapping[str, str] = field(default_factory=dict)

    #: Resource `service.name`——平台侧按部署实例检索的第一维度。
    #: **留空才读 `OTEL_SERVICE_NAME`，再缺省为 `agent-runtime`**（空是"未配置"哨兵，
    #: 非空即配置树值——OTEL_* 回退因此对它真实生效）。
    service_name: str = ""

    #: Resource `service.version`（可选）。
    service_version: str = ""

    #: Resource `service.instance.id`。留空则启动时生成 UUID。
    service_instance_id: str = ""

    #: 单次导出超时（秒）。**0 为"未配置"哨兵**——0 才读 `OTEL_EXPORTER_OTLP_TIMEOUT`，
    #: 再缺省 10s。
    timeout_s: float = 0.0

    #: 采样率 [0.0, 1.0]，parentBased 继承（父采样决策传递，整棵树同去同留）。
    #: **-1 为"未配置"哨兵**——-1 才读 `OTEL_TRACES_SAMPLER_ARG`，再缺省 1.0。
    #: 越界装配期抛错。注意 0.0 是合法值（全不采），不能用 0 当哨兵。
    sample_rate: float = -1.0


@dataclass(frozen=True)
class TrajectoryLinkConfig:
    """全链路与审计配置（`openjiuwen.service.trajectory.link.*`，DFX-001 批二）。

    字段面与 Java 批二 `openjiuwen.service.trajectory.link.*` 逐字对齐。
    与批一 `otel.*` 可独立启停——批一管 span 采集上报，批二管链路标识与审计存储。
    """

    #: 批二开关。默认关闭；`enabled=true` 但 Redis 未配置时启动 WARN 并保持关闭
    #:（执行树/审计存储没有落点，开着也是假开启）。
    enabled: bool = False

    #: 执行树/审计记录的 TTL（秒）。默认 7 天，与 Task 快照同源；
    #: 索引 key 的 TTL 不短于记录 key。
    ttl_seconds: int = 604800

    #: 异步写队列背压上限（条）。队列满时丢弃新记录并 WARN 计数，
    #: 绝不阻塞执行线程（故障隔离语义）。
    queue_capacity: int = 10000

    #: 单后台任务批量刷写间隔（毫秒）。
    flush_interval_ms: int = 1000


@dataclass(frozen=True)
class TrajectoryConfig:
    """轨迹配置段（`openjiuwen.service.trajectory.*`）。批二配置在 `link` 子段。"""

    link: TrajectoryLinkConfig = field(default_factory=TrajectoryLinkConfig)


@dataclass(frozen=True)
class RuntimeDbConfig:
    """Task 快照的**数据库档**（存量可选档，默认关）。

    **字段名逐字取存量**（`.legacy-oracle/applications/a2a_service/config.py` 的
    `runtime_db_*`）：装配层的 `build_db_handler` 就按这些名字 `getattr`，
    改名会让它读不到、静默退回 sqlite 默认。宿主把存量 `.env` 原样迁过来即生效。

    `enabled` 为假时不构造、不连库——与存量默认形态逐字一致。
    """

    runtime_db_enabled: bool = False
    runtime_db_type: str = ""
    runtime_db_host: str = ""
    runtime_db_port: str = ""
    runtime_db_name: str = ""
    runtime_db_user: str = ""
    runtime_db_password: str = ""
    runtime_db_sqlite_path: str = ""


@dataclass(frozen=True)
class RemoteEndpointConfig:
    """配置文件里一条远端端点声明。

    **与 `adapters/outbound/remote/config.py` 的 `RemoteEndpoint` 分开定义**，
    不是重复：那个是适配层的运行期结构（可能带传输件才关心的字段），
    这个是配置层的对外形态——部署方在 YAML 里写的就是这几项。
    配置层依赖适配层的数据类会让配置模型反向依赖出站适配层，正是依赖倒置要防的方向。

    字段 agent_id：本地目录键，也是委托里指名的那个标识。
    字段 url：端点地址。
    字段 timeout_s：单次下游调用的整体超时（详设 §6.2 取存量的 1800）。
    字段 forward_metadata_keys：受控 metadata 转发白名单。
        **空表示不转发，不是全透传**——默认全透传会把入站请求里的任意键
        原样送到远端，那是对外可观察的新行为。
    """

    agent_id: str = ""
    url: str = ""
    timeout_s: float = 1800.0
    forward_metadata_keys: tuple[str, ...] = ()
    #: **端点级 TLS/mTLS**（详设 `Feat-Func-043b` §6.1）。端口层数据类，加载器同一套
    #: 反射绑定。空即不启用、行为与引入前一致；取值检查在装配期（详设 §6.3 第二档）。
    tls: Optional[TlsSettings] = None

    def __post_init__(self) -> None:
        """配错的端点在读配置时就拒收，不留到第一次委派才暴露。

        端点地址写空等配错若留到运行期，第一次委派会以「连不上」的形态出现，
        排查方向被引向网络。

        **全默认的实例仍然合法**：`RemoteEndpointConfig()` 是「这一段没配」的表达，
        配置加载器与判据都要构造得出它。只有写了一半才是配错。沿革见台账 NAR-0570。
        """
        if bool(self.agent_id) != bool(self.url):
            raise ValueError(
                f"远端端点只写了一半：名称 `{self.agent_id}`、地址 `{self.url}`——"
                f"两者要么都写，要么都不写。只写一个的那条目录项永远选不中，"
                f"而失败会以「连不上」的形态出现在第一次委派时。"
            )
        if self.timeout_s <= 0:
            raise ValueError(
                f"远端端点 `{self.agent_id}` 的超时秒数是 {self.timeout_s}——"
                f"必须为正数。零或负数会让每一次下游调用立即超时，"
                f"而那个表现与「远端不可达」在日志上分不出来。"
            )
        if any(not str(k).strip() for k in self.forward_metadata_keys):
            raise ValueError(
                f"远端端点 `{self.agent_id}` 的 metadata 转发白名单里有空键——"
                f"空键匹配不到任何入站键，写它多半是配置写漏了。"
            )


@dataclass(frozen=True)
class RemoteInvocationConfig:
    """远端委派的上限与开关（Feat-Func-004b §6.2）。

    段名对齐上游 `openjiuwen.service.a2a.remote-invocation.*`（`A2AProperties` 的
    `remoteInvocation`：`maxConcurrency=16`、`maxQueueSize=256`、`queueTimeoutSeconds=30`）。
    **深度取存量**（3）：它存量有对应项，改默认值就是改对外行为。
    **并发取上游**（16）：照 Java，进程级、默认 16、≤0 拒收（待修清单 B29）；
    存量 v0.1.1 是 3，要保留就把本段 `max_concurrency` 配成 3（`upgrade/UPGRADE-GUIDE.md`）。
    **队列上限与排队超时取上游**（256、30）：存量没有排队机制，无值可对齐（问题台账 P2-04b）。
    `cancel_on_failure` 是我方自补的出站动作开关（§8.5.1），按绞杀者迁移的要求可独立关掉。
    沿革见台账 NAR-0571。
    """

    #: 并发预算，权威键 `max-concurrency`，**必须为正数**（上游 `createDispatcher` 同此，见 `__post_init__`）。
    #: 作用域是本执行器的所有批次（上游进程级 `RemoteInvocationDispatcher`），不是一次批次。
    max_concurrency: int = 16
    #: 等待队列上限，权威键 `max-queue-size`。**0 合法**：不排队，超出并发预算的委托
    #: 当场判过载失败；负数拒收（上游 `createDispatcher` 同此，见 `__post_init__`）。
    max_queue_size: int = 256
    #: 排队等待超时秒数，权威键 `queue-timeout-seconds`（上游 `long`，必须大于 0）。
    #: 入队后这么久还没轮到发起，该委托判失败、类别 `REMOTE_OVERLOADED`。
    queue_timeout_seconds: int = 30
    max_call_depth: int = 3
    cancel_on_failure: bool = True
    #: **会话请求头模式**（详设 `Feat-Func-043b` §6.1）：`sensitive-excluded` 按前缀
    #: 默认剔除；`legacy-full` 全量转发、须按名登记（装配期校验 E17）。
    #: 取值检查在装配函数里（详设 §6.3 第二档），此处只绑定类型。
    session_headers: str = "sensitive-excluded"
    #: 远程智能体清单（详设 `Feat-Func-004b` §6.2 表首行「远程智能体清单｜空｜
    #: 每项含名称、地址、超时秒数」），部署方在此声明远端端点。
    #:
    #: 空即不启用，与 `RemoteAgentConfig.endpoints` 的既有语义一致：
    #: 不配就不构造，而不是构造一个空目录的执行器——后者会把「未装配即报错」
    #: 变成「装配了但永远查不到目标」，两者的排查路径完全不同（详设 §3.4.6）。
    #: 沿革见台账 NAR-0572。
    endpoints: tuple[RemoteEndpointConfig, ...] = field(default_factory=tuple)
    #: 目标寻址的来源：`static` 取上面的 `endpoints` 清单，`dynamic` 经
    #: 发现中心拉取卡片清单。权威 `CL-36c02840fa3d`（MUST）要求
    #: 「runtime 必须提供配置项控制静态/动态发现两种方式，
    #: 两种来源取得 agent card 后的后续接入与处理机制一致」。
    #:
    #: `dynamic` 目前未实现，配了会在装配期拒跑而不是静默按静态走：
    #: 静默退化的表现是「配了动态发现却只连得上配置里那几个」，
    #: 而部署方会以为发现在工作。沿革见台账 NAR-0573。
    discovery: str = "static"

    def __post_init__(self) -> None:
        """两类取值当场拒收：并发预算、队列上限与排队超时的非法值，清单里的同名端点。

        **并发预算必须为正、队列上限不得为负、排队超时必须为正**：照上游 `RemoteInvocationBatchCoordinator`
        的 `createDispatcher`（`maxConcurrency <= 0`、`maxQueueSize < 0`、`queueTimeoutSeconds <= 0` 抛
        `IllegalArgumentException`，启动失败）。放行的话非法值会落到执行器上才报错，
        而那时配置文件的哪一项写错了已经看不出来。

        **清单里不允许两个端点同名。**

        名称是本地目录键：同名的第二项会在建目录时覆盖第一项，而覆盖不报错。
        部署方看到的是「配了三个端点，只有两个能调到」，且被吃掉的那个
        既不在日志里也不在错误里——**静默覆盖比拒绝启动难查得多**。

        单个端点那层（`RemoteEndpointConfig`）判的是它自己填没填全、超时是否为正，
        判不到跨端点的重名；这一层持有清单，是唯一判得到的地方。沿革见台账 NAR-0574。
        """
        if self.max_concurrency <= 0:
            raise ValueError(
                f"远端调用的并发预算是 {self.max_concurrency}——必须为正数。"
                f"零或负数下没有一个委托能发起（上游启动即拒收：maxConcurrency must be greater than zero）。"
            )
        if self.max_queue_size < 0:
            raise ValueError(
                f"远端调用的等待队列上限是 {self.max_queue_size}——不能为负数。"
                f"0 表示不排队（超出并发预算的委托直接判过载失败）。"
            )
        if self.queue_timeout_seconds <= 0:
            raise ValueError(
                f"远端调用的排队等待超时是 {self.queue_timeout_seconds} 秒——必须为正数。"
                f"零或负数会让每一个排队的委托立即判过载失败。"
            )
        if self.max_call_depth <= 0:
            # 深度上限非正即拒收，不夹成 1：配 0 的部署方以为关掉了远端委派，夹成 1 会实际放行
            # 一层（与并发预算同类处理）。沿革见台账 NAR-0575。
            raise ValueError(
                f"远端调用的深度上限（max_call_depth）是 {self.max_call_depth}——必须为正数。"
                f"不想发起远端委派就不配远端端点。"
            )
        seen: set[str] = set()
        for endpoint in self.endpoints:
            if not endpoint.agent_id:
                continue  # 名称与地址都空 = 占位项，由端点那层的成对性校验管
            if endpoint.agent_id in seen:
                raise ValueError(
                    f"远端端点清单里有两项都叫 `{endpoint.agent_id}`——"
                    f"名称是目录键，同名的后一项会静默覆盖前一项，"
                    f"部署方会看到「配了却调不到」。请改名或删掉多余的那一项。"
                )
            seen.add(endpoint.agent_id)


#: 媒体类型语法（RFC 6838 的 type/subtype 加可选参数，与 Java `MediaType.parseMediaType` 同口径）。
_MEDIA_TYPE = re.compile(
    r"[A-Za-z0-9!#$&^_.+*-]+/[A-Za-z0-9!#$&^_.+*-]+(\s*;\s*[A-Za-z0-9!#$&^_.+-]+=[^;]+)*"
)


@dataclass(frozen=True)
class HostedCardConfig:
    """`openjiuwen.service.a2a.agents.<注册ID>`——单个托管实例的 Card 声明与局部远端目录
    （Feat-Func-037b §6.2 配置属性表）。

    **严格段**：`strict_section` 类级标记（Feat-DFX-003b §4.3.1 的机制，本篇先落地）——
    加载器绑定本段时把未知键（拼错字段、放不支持的覆盖项）改为抛 `ConfigError` 并
    定位配置路径，启动失败；其余旧段保持未知键只告警的宽松绑定不变（T99）。

    **继承规则逐字段定死**（§6.2 末行总理由：凡「实例业务内容」默认不继承、
    凡「公共外观」默认继承）：

    - `agent_name`：缺省（`None`）取注册 ID；显式空白非法。
    - `agent_description`：缺省空串，**不继承**全局描述。
    - `version`：缺省取全局版本。
    - `skills`：仅取本实例，缺省空列表，**不继承**全局技能。
    - `default_input_modes`／`default_output_modes`：缺省取全局；整体替换，
      空列表或含空白项非法。
    - `streaming`／`push_notifications`：可空布尔，只能关闭（`false`）、
      不能突破全局（`true` 取全局开关）。
    - `remote_agents`：实例局部远端目录，键名取上游实例级键名；空表示继承全局，
      不表示禁用全部（§4.8）。
    """

    #: 严格段标记：无注解的普通类属性，不是配置字段（加载器据此判段，DFX-003b §4.3.1）。
    strict_section = True

    agent_name: Optional[str] = None
    agent_description: str = ""
    version: Optional[str] = None
    skills: Tuple[AgentSkillConfig, ...] = ()
    default_input_modes: Optional[Tuple[str, ...]] = None
    default_output_modes: Optional[Tuple[str, ...]] = None
    streaming: Optional[bool] = None
    push_notifications: Optional[bool] = None
    remote_agents: Tuple[RemoteEndpointConfig, ...] = ()

    def __post_init__(self) -> None:
        """配错的实例 Card 声明在读配置时即拒收（E19），定位配置路径由加载器包上。"""
        if self.agent_name is not None and not str(self.agent_name).strip():
            raise ValueError(
                "agent-name 显式写空白：空白 Card 名无法寻址与展示——"
                "要取注册 ID 就整项不写，不要写空串。"
            )
        for label, modes in (
            ("default-input-modes", self.default_input_modes),
            ("default-output-modes", self.default_output_modes),
        ):
            if modes is None:
                continue
            if not modes:
                raise ValueError(
                    f"{label} 写成了空列表：模态列表是整体替换，空列表等于把该实例的模态清空——"
                    "要取全局模态就整项不写。"
                )
            if any(not str(m).strip() for m in modes):
                raise ValueError(f"{label} 里含空白项：空白模态匹配不到任何内容。")
            # **媒体类型语法**（照 Java `HostedAgentCardFactory.modes`：除兼容值 `text` 外按媒体类型
            # 解析；C25）：非法值不得进入公开 Card。
            bad = [m for m in modes if str(m).strip() != "text" and not _MEDIA_TYPE.fullmatch(str(m).strip())]
            if bad:
                raise ValueError(f"{label} 里含非法媒体类型：{bad[0]!r}（应为 type/subtype，或 text）。")
        seen: set[str] = set()
        for endpoint in self.remote_agents:
            if endpoint.agent_id in seen:
                raise ValueError(
                    f"实例局部远端目录里 `{endpoint.agent_id}` 重复："
                    "同名第二项会覆盖第一项而覆盖不报错，静默覆盖比拒绝启动难查得多。"
                )
            seen.add(endpoint.agent_id)


@dataclass(frozen=True)
class A2AConfig:
    """`openjiuwen.service.a2a.*`——与上游同名的段；northbound 暴露仍在 `a2a_access`（既有命名不动）。"""

    remote_invocation: RemoteInvocationConfig = field(default_factory=RemoteInvocationConfig)
    #: 托管实例的 Card 声明与局部远端目录（Feat-Func-037b §6）：键必须是已登记的
    #: 注册 ID，未登记键在托管入口装配期失败（E18）。整段可省；**配置含合法的
    #: agents 不激活托管**——激活的是入口（`create_hosted_a2a_app`），不是配置。
    agents: Mapping[str, HostedCardConfig] = field(default_factory=dict)
    #: 单条 A2A 消息（JSON-RPC 请求体）整体大小上限，`/a2a` 入口按 Content-Length 预检，
    #: 缺失或超限回 HTTP 413（Func-036 §2.2 步骤 1、§6.2 `max-message-bytes`）。
    #: 默认 100MB，与领域常量 `part_limits.MAX_REQUEST_BODY_BYTES` 同值（本模块不依赖领域层，
    #: 同值由判据钉住）；取负值关闭预检，权威 §6.1 的应急开关写作 `-1`。
    max_message_bytes: int = 104857600

    #: 完成回调能力开关，权威键 `openjiuwen.service.a2a.push-notifications`。
    #:
    #: 权威 FEAT-001 L2 §6.2：布尔、默认 false、是 push 能力的输入之一，为 false 时
    #: 回调接收入口不暴露；§6.4：能力位不只由它决定，还与装配事实求与。
    #: 上游同一位置是 `A2AProperties` 的 `isPushNotifications`。
    #:
    #: **它是唯一的开关**，两处读取：参考宿主据它决定是否装配配置存储与投递件
    #: （`deploy/host_app.py` 的 `_build_push_notification_pair`），
    #: `create_a2a_app` 的能力门把它与装配事实求与（`push_capability_enabled`）。
    #: **拼法**：加载器按**规范形式**匹配（`config/loader.py` 的 `_canonical_key`），
    #: 与上游 Spring Boot 的宽松绑定同语义——`push-notifications`、`pushNotifications`、
    #: `push_notifications`、`PUSH_NOTIFICATIONS` 是同一项。**照权威 YAML 写横杠即可**，
    #: 环境变量写 `OPENJIUWEN__SERVICE__A2A__PUSH_NOTIFICATIONS`，两者可并存、后者覆盖前者。
    #:
    #: **开关打开不等于能力可用**：能力门还要求五件装配物齐备。参考宿主打开开关后补上配置存储与投递件，
    #: 回灌通路（批次执行件）只在配置了远端端点时才注入，未配远端端点时能力位仍为假。沿革见台账 NAR-0576。
    push_notifications: bool = False

    #: 受信任回调主机清单，上游键 `openjiuwen.service.a2a.callback-allowed-hosts`
    #: （`A2AProperties.callbackAllowedHosts`）。默认空；只写主机名或地址，不写 URL、不含通配、
    #: 不限端口；命中的主机越过回调目标的非公网地址拒绝。读取方是宿主：构造
    #: `WebhookSettings` 时传给 `allowed_hosts`，注册与投递两侧共用（参考宿主
    #: `deploy/host_app.py` 的 `_build_push_notification_pair` 照此传入）。列表字段只能由配置文件提供。
    callback_allowed_hosts: tuple[str, ...] = ()


@dataclass(frozen=True)
class ConcurrencyConfig:
    """`openjiuwen.service.concurrency.*`——与上游同名的段（权威 `CL-88c91b157b56`）。

    上游 Java 侧由 `ConcurrencyProperties`（`@ConfigurationProperties`，前缀
    `openjiuwen.service.concurrency`）承载配置，`ConcurrencyAutoConfiguration`
    把它装成 Bean。本段是它在无框架 Python 侧的对等物，装配点在
    `bootstrap/concurrency_wiring.py` 的 `build_task_concurrency`——**配置段与装配点
    必须成对存在**：只有配置类而没有装配路径，宿主照文档写一份配置文件一个字都不生效。

    **属性名取蛇形 `max_concurrent_tasks`，段名对齐上游**：那是**数据类字段名**的写法。
    配置里怎么写不受它限制——加载器按规范形式匹配（`config/loader.py` 的 `_canonical_key`），
    上游的连字符写法 `max-concurrent-tasks` 与蛇形是同一项，两种都绑得上。
    沿革见台账 NAR-0577。
    """

    #: 任务级并发上限。**默认 -1（不限制）**，逐字对齐上游的缺省值——上游详设
    #: §1.5「配置兼容」写着「`max-concurrent-tasks` 默认 -1，现有配置文件无需修改」。
    #:
    #: **这个默认值只在本段被显式写出来时才生效**：整段不写是另一回事（见
    #: `RuntimeConfig.concurrency` 的说明），那对应上游的「ext 模块未加载」。
    #:
    #: 取值语义：启动校验在 `bootstrap/concurrency_wiring.py`——只拒**低于 `-1`**（如 `-2`）
    #: 的取值，在装配期即报错（与有无共享存储无关）；`0` 是**零容量排空模式**，照常启动。
    #: `application/task_admission.py` 的 `is_unlimited` 只判 `-1`（不建准入闸），不做校验。
    #:
    #: | 取值 | 含义 |
    #: |---|---|
    #: | `-1` | 不限制。不建准入闸，请求一律直接放行；**活跃任务跟踪仍然照常进行**
    #:   （上游 §2.3 异常响应表：不限制但仍跟踪） |
    #: | 正整数 N | 整实例最多 N 个任务同时在跑，超出即 503 |
    #: | `0` | 零容量排空：照常启动，准入闸拒绝全部新任务（上游同义，见上文） |
    #: | `-2` 及以下 | 没有任何语义，装配期即报错——静默当成 -1 会让「配错了」与「配了不限制」读数相同，
    #:   那正是本段要避免的那类静默失效 |
    max_concurrent_tasks: int = -1


_GUARDRAIL_ACTION_VALUES = frozenset({"allow", "ask", "deny"})


def _framework_has_path_guard() -> bool:
    """F6 导入探测：当前框架是否有路径防护模块（Feat-DFX-003b §4.3.3，不读版本号）。"""
    import importlib

    try:
        importlib.import_module("openjiuwen.harness.security.file_guard")
        return True
    except ImportError:
        return False


@dataclass(frozen=True)
class GuardrailFileEntry:
    """一条文件护栏条目（Feat-DFX-003b §4.3）。严格段。"""

    strict_section = True  # 无注解类属性：严格段标记（§4.3.1），非配置字段

    path: str = ""
    read: str = ""
    write: str = ""

    def __post_init__(self) -> None:
        # F8：path 写法校验（绝对路径、非根、非 ~/$ 展开、非通配）。
        if not self.path:
            raise ValueError("file-guard 条目缺 path（必填）")
        if self.path in {".", "..", "*", "**"} or self.path[0] in "~$":
            raise ValueError(
                f"file-guard 条目 path 写法非法：{self.path!r}"
                "（须为绝对路径、非根、非 ~/$ 展开、非通配）"
            )
        #: 按 POSIX 规范化（与运行平台无关）：F8 是「规范化后以 `/` 开头」的字符串契约。用 `os.path` 时 Windows 上是 `ntpath`，
        #: 把 `/etc/ssl` 规范成 `\etc\ssl`，任何合法路径都被判成不是绝对路径（测试团队 2026-10-28 Windows 实测）。
        normalized = posixpath.normpath(self.path)
        if not normalized.startswith("/"):
            raise ValueError(f"file-guard 条目 path 不是绝对路径：{self.path!r}")
        if normalized in {"/", "//"}:
            raise ValueError(f"file-guard 条目 path 只有根：{self.path!r}")
        # F2：read/write 若非空须为 allow/ask/deny。
        for axis, value in (("read", self.read), ("write", self.write)):
            if value and value not in _GUARDRAIL_ACTION_VALUES:
                raise ValueError(
                    f"file-guard 条目 {axis} 取值非法：{value!r}（须为 allow/ask/deny 或留空）"
                )


@dataclass(frozen=True)
class GuardrailRule:
    """一条命令级规则（Feat-DFX-003b §4.3）。严格段。"""

    strict_section = True  # 无注解类属性：严格段标记（§4.3.1），非配置字段

    pattern: str = ""
    action: str = ""
    tools: Tuple[str, ...] = ()

    def __post_init__(self) -> None:
        # F3：pattern/action/tools 任一缺失。
        if not self.pattern:
            raise ValueError("rule 缺 pattern")
        if not self.action:
            raise ValueError("rule 缺 action")
        if not self.tools:
            raise ValueError("rule 缺 tools")
        # F2：action 取值。
        if self.action not in _GUARDRAIL_ACTION_VALUES:
            raise ValueError(f"rule action 取值非法：{self.action!r}（须为 allow/ask/deny）")
        # F4：tools 全为 shell 类工具名（作者面 5 名）；非 shell 名或混类会让整条规则被静默跳过。
        for name in self.tools:
            if name not in SHELL_TOOL_NAMES:
                raise ValueError(f"rule tools 含非 shell 类工具名：{name!r}（整条规则会被静默跳过）")
        # F5：`re:` 前缀的正则可编译。
        #
        # **前缀识别照 agent-core**（`openjiuwen.harness.security.tiered_policy._shell_pattern_matches`：
        # `pattern.strip()` 后 `p.lower().startswith("re:")`），不是裸 `startswith("re:")`：
        # 区分大小写或不去首尾空白时，`RE:(` 与前导空白的 ` re:(` 都跳过本处的编译校验，
        # 却在 agent-core 仍按正则处理——坏正则要等求值期才现形（失败关闭下表现为拒绝），
        # 而这里本可以在启动时就拒掉。依详设 F5/T24。沿革见台账 NAR-0578。
        normalized = self.pattern.strip()
        if normalized.lower().startswith("re:"):
            try:
                re.compile(normalized[3:])
            except re.error as exc:
                raise ValueError(f"rule pattern 的 re: 正则无法编译：{self.pattern!r}") from exc


@dataclass(frozen=True)
class GuardrailConfig:
    """护栏配置段（Feat-DFX-003b §4.3）。严格段；整段缺省即 RuntimeConfig.guardrail 为空。"""

    strict_section = True  # 无注解类属性：严格段标记（§4.3.1），非配置字段

    enabled: bool = False
    allowed_tools: Tuple[str, ...] = ()
    defaults: str = ""
    tools: Mapping[str, str] = field(default_factory=dict)
    rules: Mapping[str, GuardrailRule] = field(default_factory=dict)
    file_guard: Mapping[str, GuardrailFileEntry] = field(default_factory=dict)
    workspace_root: str = ""

    def __post_init__(self) -> None:
        # F9：allowed-tools 含空串（作者笔误）。
        if "" in self.allowed_tools:
            raise ValueError("allowed-tools 含空串条目（作者笔误）")
        # F2：defaults / tools.<名> 取值。
        if self.defaults and self.defaults not in _GUARDRAIL_ACTION_VALUES:
            raise ValueError(f"defaults 取值非法：{self.defaults!r}（须为 allow/ask/deny 或留空）")
        for name, action in self.tools.items():
            if action and action not in _GUARDRAIL_ACTION_VALUES:
                raise ValueError(f"tools.{name} 取值非法：{action!r}（须为 allow/ask/deny 或留空）")
        # F7：file-guard 非空而没 workspace-root。
        if self.file_guard and not self.workspace_root:
            raise ValueError("file-guard 非空但未配 workspace-root（路径防护无工作区根时对任何路径放行）")
        # F6：file-guard 非空而当前框架没有路径防护（导入探测）。
        if self.file_guard and not _framework_has_path_guard():
            raise ValueError("file-guard 非空但当前框架没有路径防护模块（openjiuwen.harness.security.file_guard）")


@dataclass(frozen=True)
class SecurityConfig:
    """安全配置根段（详设 `Feat-Func-043b` §6.3）。

    属性路径 `openjiuwen.service.security.*`。``tls`` 是全局 TLS 段（端口层
    ``GlobalTlsSettings``，端点 ``ref: global`` 时从这里继承）；本层只绑定类型，
    取值检查在装配期。
    """

    tls: GlobalTlsSettings = field(default_factory=GlobalTlsSettings)


@dataclass(frozen=True)
class RequestContextConfig:
    """`openjiuwen.service.agentcore.request-context.*`（Feat-DFX-002b 任务对象工厂篇 §4.2、§6.2）。

    **键名与缺省值逐字取自上游**（Java `JiuwenCoreAgentExtHandler` 的
    `request-context.enabled`，缺省 `false`，字段注释写 "disabled by default for
    compatibility"）。
    """

    #: 打开后，处理器建框架会话时把部署层执行环境、请求层身份四项与请求快照
    #: `runtime.request_context` 交入会话；宿主组件经会话的 `get_env`／`get_envs` 读得到。
    #:
    #: **关闭时会话内容与引入前逐字相同**（V11 钉住），所以升级后不改配置没有任何变化。
    #: 打开后有两处可观察变化，进部署交底（详设 §11）：其一，部署层执行环境里框架会读的
    #: 键（`_execute_timeout` 一类）将**盖过**同名进程环境变量；其二，身份四键与请求快照
    #: 进入会话，宿主的 Rail 与组件读得到。
    #:
    #: **它只决定会话内容，不启用任何创建路径**（与 `agent_factory` 构造形参相互独立：
    #: 不配工厂也可以打开，配了工厂也可以不开）。
    enabled: bool = False


@dataclass(frozen=True)
class AgentCoreConfig:
    """`openjiuwen.service.agentcore.*`——与上游同名的段（Feat-DFX-002b §6.2）。

    本段**不是严格段**，也不取 `Optional`：它承载的开关缺省为假即可，整段没写与写了
    `enabled: false` 是同一件事（都与上游「缺省关」一致）。这与 `concurrency` 段不同——
    那一段「整段没写」要表达「ext 模块未加载」，与「写了 -1」是两种行为（见
    `RuntimeConfig.concurrency` 的说明）。

    **配置段与装配点成对存在**：只有配置类而没有装配路径，宿主照文档写配置一个字都不生效。
    装配点是 `bootstrap/agentcore_wiring.py`（由 `create_a2a_app`／`create_rest_app` 在
    已有的 `set_trajectory` 注入点旁调用）。
    """

    request_context: RequestContextConfig = field(default_factory=RequestContextConfig)


@dataclass(frozen=True)
class RuntimeConfig:
    """配置根。属性路径即字段路径——`runtime.lifecycle.shutdown_timeout_s`。"""

    extensions: Mapping[str, ExtensionConfig] = field(default_factory=dict)
    lifecycle: LifecycleConfig = field(default_factory=LifecycleConfig)
    credential: CredentialConfig = field(default_factory=CredentialConfig)
    #: 安全配置（`openjiuwen.service.security.*`，Feat-Func-043b §6.3）。
    #: 配置无 security 段时取缺省段（全局 TLS 未启用）：只用 ``ref: inline`` 的端点不依赖全局段
    #: （§6.1 示例的写法），宿主是否构造安全件只看有没有端点启用目标 TLS（§4.10 接线表第 2 步）。
    security: SecurityConfig = field(default_factory=SecurityConfig)
    #: northbound 暴露配置（`runtime.a2a_access.*`）。权威 `CL-44f03f7a1b77` 与 `:74` 两条 MUST。
    a2a_access: A2AAccessConfig = field(default_factory=A2AAccessConfig)
    #: OTel 轨迹采集上报配置（`openjiuwen.service.otel.*`，DFX-001 批一）。
    otel: OtelConfig = field(default_factory=OtelConfig)
    #: 全链路与审计配置（`openjiuwen.service.trajectory.link.*`，DFX-001 批二）。
    trajectory: TrajectoryConfig = field(default_factory=TrajectoryConfig)
    #: 远端委派上限与开关（`runtime.a2a.remote_invocation.*`，对齐上游属性路径）。
    a2a: A2AConfig = field(default_factory=A2AConfig)
    #: Task 快照的数据库档（存量可选档，默认关）。
    runtime_db: RuntimeDbConfig = field(default_factory=RuntimeDbConfig)
    #: 任务级并发（`runtime.concurrency.*`，对齐上游属性路径）。
    #:
    #: **整段缺省即 `None`，不是「一个取默认值的段」**——这两者行为不同，必须分得开：
    #:
    #: | 配置文件里 | 绑定结果 | 行为 |
    #: |---|---|---|
    #: | 没有 `concurrency` 段 | `None` | 特性**不激活**：准入闸与活跃任务跟踪器都不构造，A2A 准入中间件不挂载，热路径一次 Redis 往返都不发生 |
    #: | 写了 `max_concurrent_tasks: -1` | `ConcurrencyConfig(-1)` | 激活跟踪、不限流 |
    #:
    #: 依据是上游的**两个独立开关**，不是一个：`Feat-DFX-002` §2.3 异常响应表
    #: 「ext 模块未加载 → 200、空列表（`ObjectProvider<ActiveTaskQuery>` 返回 null，
    #: 降级为零任务响应）」与「`max-concurrent-tasks` = -1 → `currentActiveTasks`
    #: 仍返回实际数」是两行不同的条目，后者的前提是 ext 已加载；§1.5 升级路径
    #: 更把它写成「可分两步激活：第一步升级依赖，行为不变；第二步配置
    #: `max-concurrent-tasks`」。**Python 侧没有「ext 模块是否加载」这个信号，
    #: 本段是否被显式写出来就是它的对等物。**
    #:
    #: 代价上也不该默认打开：上游的跟踪落在 `ConcurrentHashMap`（进程内、近乎零成本），
    #: 我方外置到 Redis，每个创建任务的请求多两次往返——把它做成「配了 Redis 就自动开」
    #: 会让零配置升级的部署凭空多出这笔开销。
    concurrency: Optional[ConcurrencyConfig] = None
    #: 工具安全护栏（`guardrail.*`，Feat-DFX-003b §4.3）。**整段缺省即 `None`＝未启用**；
    #: 写了段才激活（严格段，未知键启动失败）。
    guardrail: Optional[GuardrailConfig] = None
    #: agent-core 适配层的开关（`openjiuwen.service.agentcore.*`，Feat-DFX-002b §6.2）。
    #: 缺省构造：本段的开关缺省为假，整段没写与写了假是同一件事。
    agentcore: AgentCoreConfig = field(default_factory=AgentCoreConfig)


__all__ = [
    "A2AAccessConfig",
    "A2AConfig",
    "SecurityConfig",
    "AgentCoreConfig",
    "RequestContextConfig",
    "HostedCardConfig",
    "RemoteEndpointConfig",
    "RemoteInvocationConfig",
    "RuntimeDbConfig",
    "AgentCardCapabilitiesConfig",
    "AgentSkillConfig",
    "ConcurrencyConfig",
    "CredentialConfig",
    "GuardrailConfig",
    "GuardrailFileEntry",
    "GuardrailRule",
    "ExtensionConfig",
    "LifecycleConfig",
    "OtelConfig",
    "RuntimeConfig",
    "TrajectoryConfig",
    "TrajectoryLinkConfig",
]
