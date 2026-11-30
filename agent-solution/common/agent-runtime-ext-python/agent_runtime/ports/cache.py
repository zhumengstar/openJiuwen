# coding: utf-8

"""统一 Redis 端口 RuntimeRedisClient（洋葱内圈，零框架依赖，FEAT-003）。

**Redis client 抽象（Redis-only）**，命令面对齐 java `spec/spi/RuntimeRedisClient`
（get/set/setex/setnx/del/exists/expire/mget/scanIter）——runtime 必需的最小集，不承诺
Redis 全命令。序列化、key 选取与 **TTL 取值**由**各消费方**决定，本端口只做 **bytes I/O + TTL
施加**（数据视图 §1.2 物理模型）。

**此处原写「TTL 策略在 application」，与实际落位不符**：TTL 是各存储用途各自的策略，
它们本就长在各自的消费方上，application 一处都没有——
`adapters/inbound/a2a/task_store.py` 的任务快照存活期、
`adapters/inbound/a2a/push_receiver.py` 的回调判重窗口、
`adapters/inbound/a2a/webhook.py` 的回调配置存活期、
`adapters/inbound/session_context.py` 的会话上下文存活期，四处四个值、
各自对应一件事该活多久。把它们上收到 application 不会让任何一处更正确，
只会让「这个值为什么是这个数」离它的理由更远。改的是这句话，不是落位。默认 in-memory 路径**不经**本端口（走 a2a-sdk
InMemoryTaskStore，Feat-Func-003b §4.1）。

**无 `cas`**（总体设计 §8.2「Task 推进的并发正确性」：不做 CAS，对齐上游 Java）：Task 推进的并发正确性由 **a2a-sdk 单写者 per Task + 部署实例
亲和**保证（overview §9.2），不做 CAS——原「必须 CAS」经核实：① 偏离 java（其端口无
cas，只有 setnx/expire）；② 在 protobuf 快照上做整值字节比较不成立（序列化非规范化 →
假失败/活锁）；③ 只盖 runtime 一层（agent-core 自有 Redis checkpointer 盖不住）。
亲和破坏窗口的残余风险明写接受（同 resilience R1）；版本化乐观并发属 draft 未来、归平台。
"""
from __future__ import annotations

from typing import AsyncIterator, NoReturn, Optional, Protocol, runtime_checkable

from agent_runtime.ports.contract import default_method


@runtime_checkable
class RuntimeRedisClient(Protocol):
    """Redis 操作面（bytes 端口）。切换单机/集群/集成方封装只换实现，业务代码不变。

    方法面是闭集：既有 11 项（必须实现）加新增 9 项结构化命令与脚本执行（带默认体，
    实现方只写用得到的）——闭集判据钉在 `agent_runtime/tests/test_cache_store.py` 与
    `test_runtime_redis_client_port.py`（Feat-Func-003b §12.1 判据一）。
    """

    async def get(self, key: str) -> Optional[bytes]:
        ...

    async def set(self, key: str, value: bytes, *, ttl_s: int) -> None:
        """带过期写入，等价 `SETEX`。过期值由消费方给出（数据架构视图 §2.1「统一过期时间」）。

        **`ttl_s` 必填，不是可选参数**——这是「所有写入一律带过期、无例外键」这条保证
        在端口层面成立的方式。可选参数拦不住任何人：省略一个默认参数不会报错、不会被
        类型检查拦下、评审时也看不出来，而它写出的键永不过期。本仓曾有一处无过期写入
        正是这样混进去的（中断续接的等待点键，已随该模块一并删除）。

        收窄相对上游 Java 的理由见总体设计 §4 该端口的注：权威把方法面交给 L2 设计
        （`Technical-AF/docs/develop/02-features/FEAT-003-agent-task-state-cache.md` §3），
        本设计据此不保留无过期的通用写入形态。
        """
        ...

    async def setex(self, key: str, ttl_s: int, value: bytes) -> None:
        """带过期写入（对齐 java `setex`）。"""
        ...

    async def setnx(self, key: str, value: bytes, *, ttl_s: int) -> bool:
        """键不存在才写入（对齐 java `setnx`）；返回是否写入成功。

        用于「一次性领取」类语义（如等待点领取、到期转终态领取）——单写者+亲和下已足够，
        无需 CAS —— 总体设计 §8.2 明写不做 CAS（对齐上游 Java），并发正确性靠单写者与实例亲和。

        `ttl_s` 同样必填，理由见 `set`。实现必须以**单命令原子**完成（`SET key value NX EX ttl`）。
        分成 `setnx` + `expire` 两步是缺陷：崩在两步之间会留下**永不过期的领取键**，
        使该资源的领取永久失败。沿革见台账 NAR-0680。
        """
        ...

    async def delete(self, key: str) -> None:
        ...

    async def delete_if_equals(self, key: str, expected: bytes) -> bool:
        """**当前值等于 `expected` 才删除**；返回是否真的删掉了。

        比对与删除必须是**一个原子动作**。分成 `get` 再 `delete` 两步是缺陷：
        两步之间键可能到期并被别人重新占用，那一删就删掉了**别人的**占用。

        与 `setnx` 配对使用，构成「谁领的谁还，还不动别人的」这一对语义：
        `setnx` 写入本次领取独有的记号，本方法凭同一记号释放。`setnx` 的文档说
        单写者+亲和下无需 CAS——那对「一次性领取且键不复用」成立；**键会被反复
        领取与释放**时（如固定大小的槽位池）不成立，此时确定性的键名不足以标识
        「哪一次领取」，必须带记号比对。

        返回 `False` 有明确含义：**本次领取已经不在了**（超过 TTL 被回收，
        可能已被他人领走）。调用方应当把它当作可观测信号处理，不要静默当成成功。
        """
        ...

    async def exists(self, key: str) -> bool:
        ...

    async def write_externally_governed(self, key: str, value: bytes) -> None:
        """**具名的外部治理写入**：不带过期，键的回收由外部统一管理。

        **仅供注入给 agent-core 的存储对象使用**（DeepAgent Todolist）。除该注入路径外
        任何调用都是违规——除 `eval`（脚本自理过期，端口不替它施加）外，本方法是端口上唯一能写出永不过期键的入口。

        依据：权威 `Technical-AF/docs/develop/02-features/FEAT-003-agent-task-state-cache.md`
        §5.1.4 明写 Todolist 用 `BaseKVStore.set()` 写入、**不调用** `setex` 或 `expire`，
        过期时间由外部 Redis 连接池配置或运维侧统一管理；同文 §2 与 §3 把 Todolist 的
        过期时间排除在本特性的配置项之外。故 §6「默认配置下避免无 TTL 写入」那条强制项的
        对象（A2A Task 快照与 Agent checkpoints）**不含 Todolist**，本方法不违反它。

        **为什么是具名而非给通用写入加可选过期参数**：可选参数省一个就无声产出永不过期的
        键，且省略不会报错、类型检查不拦、评审看不出。具名形态把这条路径收敛到一个可被
        静态审计的入口——越出注入路径即为违规，扫一次调用点就能查。

        **方法名刻意不以 `set` 开头**：守门判据按前缀扫描通用写入面，具名方法若混在其中，
        判据要么误报、要么被迫加白名单，而白名单会被下一个人继续加长。
        """
        ...

    async def mget(self, keys: list[str]) -> list[Optional[bytes]]:
        ...

    async def scan(self, match: str, *, count: int = 100) -> AsyncIterator[bytes]:
        """只读遍历既有键（对齐 java `scanIter`，返回异步迭代器）。

        **`async def` 且体内带 `yield`**——那才是异步生成器的正确协议声明。
        写成 `def ... -> AsyncIterator` 时 mypy 认，但 pylint 判实现方
        「签名不符」（G.CLS.02），而上游 CodeCheck 据此拦合并请求。
        """
        yield  # type: ignore[misc]

    async def aclose(self) -> None:
        """释放底层连接资源。

        **对齐上游**：其同名端口继承自「可自动关闭」——释放是契约的一部分，
        不是实现方各自加的额外能力（`openJiuwen/agent-runtime-java` 的
        `spec/spi/RuntimeRedisClient extends AutoCloseable`）。端口不声明它时，包装件只能靠
        属性探测决定要不要穿透释放，按端口写出来的实现没有该方法，探测落空、底层连接
        **一次也不会被关**，且零日志零信号。

        **无资源可释放时空实现即可**——空实现与「探测不到」是两回事：前者是
        「确实没事可做」，后者是「有没有能力不知道」。沿革见台账 NAR-0681。
        """
        ...

    # —— 结构化命令与脚本执行（FEAT-003 MUST：直接在统一接口上扩展，不新增分层接口）——
    # 这一组方法在端口基类里有默认实现：显式失败、信息含命令名，对应上游的 default 方法。
    # 九个方法都带 `ports/contract.py` 的 `@default_method` 标注：装配期契约校验据此把它们
    # 当可选成员——实现方可以不写，写了仍核对签名（Java default 方法的 Python 对位）。
    # **不继承端口的实现缺这些方法时，调用得到 `AttributeError` 而不是 `NotImplementedError`**；
    # 要拿到显式失败，客户实现须显式继承 `RuntimeRedisClient`（接入指南据此要求）。

    @default_method
    async def hset(self, key: str, field: str, value: bytes, *, ttl_s: int) -> int:
        """写 Hash 的一个字段，返回新建的字段数（新建为 1，覆盖为 0）。

        参数 ttl_s：过期秒数，**必填**，理由同 `set`。过期是**键级**的，每次写入重设整个键。
        实现者必须保证：字段写入与过期设置是**同一个原子单元**（单键脚本），不得拆成两条独立命令。
        `ttl_s` 必须是正整数，否则抛 `ValueError` 且不发往 Redis：脚本里 `EXPIRE` 收到零或负数会把
        刚写的键删掉并仍返回成功，那是静默丢数据。
        """
        _unsupported_command("hset")

    @default_method
    async def hget(self, key: str, field: str) -> Optional[bytes]:
        """读 Hash 的一个字段。键或字段不存在返回 `None`；故障时同 `get`，不得返回 `None`。"""
        _unsupported_command("hget")

    @default_method
    async def hdel(self, key: str, *fields: str) -> int:
        """删除 Hash 的若干字段，返回实际删除的个数。删不存在的字段不视为错误。`fields` 为空抛 `ValueError`（不发往 Redis）。"""
        _unsupported_command("hdel")

    @default_method
    async def hgetall(self, key: str) -> dict[str, bytes]:
        """读 Hash 的全部字段，键不存在返回空字典。字段名按 UTF-8 解码为字符串，值保持字节。

        字段名不是合法 UTF-8 时抛 `ValueError`、不返回部分结果（不用替换字符：不同字段名
        替换后会撞成同一个键）。依赖客户端以字节模式返回；注入已自行解码的客户端属接入指南
        禁止的形态。
        """
        _unsupported_command("hgetall")

    @default_method
    async def sadd(self, key: str, *members: str, ttl_s: int) -> int:
        """向 Set 加入成员，返回新加入的个数。

        `ttl_s` 必填，键级过期，每次写入重设；原子性要求同 `hset`。成员很多时脚本分批处理
        （每批 500 个），不依赖 Lua `unpack` 的数量上限，此时**每批原子、整个调用不原子**：
        中途失败留下部分写入，过期仍在，重试后收敛到同一状态。`members` 为空、`ttl_s` 非正均抛
        `ValueError`。
        """
        _unsupported_command("sadd")

    @default_method
    async def sismember(self, key: str, member: str) -> bool:
        """成员是否在 Set 内。键不存在为假。"""
        _unsupported_command("sismember")

    @default_method
    async def srem(self, key: str, *members: str) -> int:
        """从 Set 删除成员，返回实际删除的个数。删不存在的成员不视为错误。`members` 为空抛 `ValueError`；分批处理同 `sadd`。"""
        _unsupported_command("srem")

    @default_method
    async def hincrby(self, key: str, field: str, delta: int, *, ttl_s: int) -> int:
        """原子地给 Hash 字段加 `delta`，返回加完后的值。字段不存在按 0 起算。

        实现者必须保证：**多实例并发下所有增量都被反映**（`CL-37965bb64cb6`），且增量与过期
        设置是同一个原子单元。做不到原子就显式失败（抛 `NotImplementedError`），不得退化为读后写。
        **非幂等**：任何配置下都不重试（§4.2.1）；`ttl_s` 校验同 `hset`。
        """
        _unsupported_command("hincrby")

    @default_method
    async def eval(self, script: str, keys: list[str], *args: object) -> object:
        """执行 Lua 脚本，承载单条命令表达不了的 CAS 类原子语义；返回脚本结果，类型取决于脚本。

        实现者必须保证：`keys` 恰好一个，否则抛 `ValueError` 且不发往 Redis（集群上按槽路由，
        跨槽脚本不成立）；每次携带脚本文本执行，不建模脚本缓存执行；做不到原子语义就显式失败。
        端口不替脚本施加过期：脚本里创建的键由脚本自己设过期，这条写进接入指南。字节模式下返回
        值形态由客户端库决定且三种接入形态相同：Lua 字符串得 `bytes`、数字得 `int`、表得 `list`、
        `nil` 与假得 `None`，端口不再归一。**非幂等**：任何配置下都不重试。
        """
        _unsupported_command("eval")


def _unsupported_command(command: str) -> NoReturn:
    """端口默认体：该命令未被实现覆盖时的显式失败。

    **信息不含任何外层名**——由端口类自己的名字拼出（分层门禁对内层文件的字符串字面量
    有外层名规则）。**方法体不直接 `raise`**：写成裸 raise 会让显式继承的子类触发 pylint
    「抽象方法未覆盖」告警，辅助函数形态不触发；本函数标注 `NoReturn`，mypy 不再要求
    每个默认体补返回值。沿革见台账 NAR-0682。
    """
    raise NotImplementedError(
        f"{command} not supported by this {RuntimeRedisClient.__name__} implementation"
    )
