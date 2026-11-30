# coding: utf-8

"""RedisTrajectoryStore：`TrajectoryStore` 端口的 Redis 实现（DFX-001 批二）。

## key 空间（与 Java 批二同一形态，跨端可读）

```
runtime:run:{runId}                  → 节点 JSON（camelCase：parentRunId/kind/startedAt/endedAt/finalState/traceId/tenantId）
runtime:run-idx:trace:{traceId}:{runId}   → 按链路索引（值空）
runtime:run-idx:parent:{parentRunId}:{runId} → 父子索引（值空）
runtime:run-idx:conv:{conversationId}:{runId}  → 会话反向索引（查询面；不挂自动清理）
runtime:run-edge:{parentRunId}:{runId} → 委托边 JSON（toolCallId/agentName/state/traceId/tenantId；resultCategory 无数据源不写）
runtime:audit:{tenantId}:{conversationId}:{seq:08d} → 快照 JSON（append-only）
runtime:audit-idx:{tenantId}:{conversationId}:latest → 最新 seq（**存在性索引**——跨租户
  判定扫键名；其值只作 claim 的非权威 hint，不参与正确性。**单写者拓扑前提**：
  Java/Python 两运行时不共享同一 Redis 数据面，跨端可读指键空间形态兼容）
runtime:audit-dec:{tenantId}:{conversationId}:{seq:08d}:{decisionSeq:04d} → 决策记录 JSON
```

## 安全编码

key 中所有客户端可控段（runId 内含 taskId、conversationId、tenantId、traceId）
先入 **base64-url（去填充）** 再入 key——防 glob 元字符（`*?[]`）破坏前缀扫描，
与 `a2a/task_store.py` 的键面纪律同款（与 Java 批二同口径）。

## TTL 纪律

端口强制一切写入带过期；索引 key 的 TTL **不短于**记录 key（调用方给同一个
ttl_s 即可，本实现不另行缩短）。

## 故障隔离

任何 Redis/序列化失败只记 WARN 并降级（None / 空列表 / seq=0）——
执行树与审计记录的缺失绝不影响 Agent 执行（version-scope 故障隔离 MUST）。沿革见台账 NAR-0428。
"""
from __future__ import annotations

import base64
import json
import logging
from typing import Optional

from agent_runtime.ports.cache import RuntimeRedisClient
from agent_runtime.ports.trajectory import TrajectoryStore

_logger = logging.getLogger(__name__)

_CLAIM_RETRY_LIMIT = 3


def _enc(segment: str) -> str:
    """客户端可控段的安全编码：base64-url 去填充，无 glob 元字符。"""
    return base64.urlsafe_b64encode(str(segment).encode("utf-8")).decode("ascii").rstrip("=")


def _dec(segment: str) -> str:
    """_enc 的逆（查询重建时还原 run_id 等）。"""
    padding = "=" * (-len(segment) % 4)
    return base64.urlsafe_b64decode(segment + padding).decode("utf-8")


def _dumps(value: dict) -> bytes:
    return json.dumps(value, ensure_ascii=False, default=str).encode("utf-8")


def _loads(raw: Optional[bytes]) -> Optional[dict]:
    if raw is None:
        return None
    try:
        value = json.loads(raw.decode("utf-8"))
        return value if isinstance(value, dict) else None
    except ValueError:  # UnicodeDecodeError 是 ValueError 子类，不并列（G.ERR.09）
        return None


class RedisTrajectoryStore(TrajectoryStore):
    """`TrajectoryStore` 的 Redis 实现（经 `RuntimeRedisClient` 端口读写，不自持连接）。"""

    def __init__(self, redis: RuntimeRedisClient) -> None:
        self._redis = redis

    # ── key 构造 ──
    @staticmethod
    def _run_key(run_id: str) -> str:
        return f"runtime:run:{_enc(run_id)}"

    @staticmethod
    def _edge_key(parent_run_id: str, run_id: str) -> str:
        return f"runtime:run-edge:{_enc(parent_run_id)}:{_enc(run_id)}"

    @staticmethod
    def _audit_prefix(tenant_id: str, conversation_id: str) -> str:
        return f"runtime:audit:{_enc(tenant_id)}:{_enc(conversation_id)}"

    @staticmethod
    def _latest_key(tenant_id: str, conversation_id: str) -> str:
        return f"runtime:audit-idx:{_enc(tenant_id)}:{_enc(conversation_id)}:latest"

    # ── 轮次记录（执行树的 roundSeq 恢复面；实现级方法，不在端口面上）──
    async def get_round(self, task_id: str) -> int:
        """该 Task 当前轮次（重启后恢复用）；无记录返回 0。"""
        try:
            raw = await self._redis.get(f"runtime:run-round:{_enc(task_id)}")
            return int(raw.decode("utf-8")) if raw else 0
        except Exception:  # noqa: BLE001
            _logger.warning("轮次记录读取失败（%s）", task_id, exc_info=True)
            return 0

    async def put_round(self, task_id: str, seq: int, ttl_s: int) -> None:
        """推进该 Task 的轮次记录（覆盖写，属索引维护非审计记录本体）。"""
        try:
            await self._redis.set(
                f"runtime:run-round:{_enc(task_id)}", str(seq).encode("utf-8"), ttl_s=ttl_s
            )
        except Exception:  # noqa: BLE001
            _logger.warning("轮次记录写入失败（%s）", task_id, exc_info=True)

    # ── 执行树节点与边 ──
    async def put_run_node(self, run_id: str, node: dict, *, ttl_s: int) -> None:
        try:
            await self._redis.set(self._run_key(run_id), _dumps(node), ttl_s=ttl_s)
        except Exception:  # noqa: BLE001
            _logger.warning("执行树节点写入失败（%s）", run_id, exc_info=True)

    async def put_run_node_if_absent(self, run_id: str, node: dict, *, ttl_s: int) -> bool:
        """节点不存在才写入（单命令原子 setnx）；返回是否写入成功。

        「开轮首写赢」的正确实现——`SessionRequestStore.put_request_if_absent`
        明文要求的同一形态。GET 判空再 SET 的两步式在并发下会双写（后写者
        静默覆掉前写者的 endedAt/finalState），正是被禁止的实现方式。
        """
        try:
            return bool(await self._redis.setnx(self._run_key(run_id), _dumps(node), ttl_s=ttl_s))
        except Exception:  # noqa: BLE001
            _logger.warning("执行树节点原子写入失败（%s）", run_id, exc_info=True)
            return False

    async def get_run_node(self, run_id: str) -> Optional[dict]:
        try:
            return _loads(await self._redis.get(self._run_key(run_id)))
        except Exception:  # noqa: BLE001
            _logger.warning("执行树节点读取失败（%s）", run_id, exc_info=True)
            return None

    async def put_run_edge(self, parent_run_id: str, run_id: str, edge: dict, *, ttl_s: int) -> None:
        try:
            await self._redis.set(self._edge_key(parent_run_id, run_id), _dumps(edge), ttl_s=ttl_s)
        except Exception:  # noqa: BLE001
            _logger.warning("委托边写入失败（%s→%s）", parent_run_id, run_id, exc_info=True)

    async def index_run(self, run_id: str, *, trace_id: str, parent_run_id: str,
                        conversation_id: str, ttl_s: int) -> None:
        enc_run = _enc(run_id)
        # **空 trace_id 不写 trace 索引**——`runtime:run-idx:trace::{enc_run}` 是
        # 垃圾键：它把所有无 trace 的 run 堆进同一个伪 trace 桶，查询侧会把
        # 不相干的执行树拼成一棵（X1）。
        keys = [f"runtime:run-idx:trace:{_enc(trace_id)}:{enc_run}"] if trace_id else []
        if parent_run_id:
            keys.append(f"runtime:run-idx:parent:{_enc(parent_run_id)}:{enc_run}")
        if conversation_id:
            keys.append(f"runtime:run-idx:conv:{_enc(conversation_id)}:{enc_run}")
        for key in keys:
            try:
                await self._redis.set(key, b"", ttl_s=ttl_s)
            except Exception:  # noqa: BLE001
                _logger.warning("执行树索引写入失败（%s）", key, exc_info=True)

    async def list_runs_by_trace(self, trace_id: str) -> list[dict]:
        """按 trace_id 重建执行树：索引扫描 → mget 节点与边。"""
        prefix = f"runtime:run-idx:trace:{_enc(trace_id)}:"
        try:
            index_keys = [key async for key in self._redis.scan(prefix + "*")]
        except Exception:  # noqa: BLE001
            _logger.warning("执行树索引扫描失败（%s）", prefix, exc_info=True)
            return []
        if not index_keys:
            return []
        run_ids = [key.decode("utf-8")[len(prefix):] for key in index_keys]
        node_keys = [f"runtime:run:{run_id}" for run_id in run_ids]
        try:
            raw_nodes = await self._redis.mget(node_keys)
        except Exception:  # noqa: BLE001
            _logger.warning("执行树节点批量读取失败", exc_info=True)
            return []
        out: list[dict] = []
        for run_id, raw in zip(run_ids, raw_nodes, strict=True):
            node = _loads(raw)
            if node is None:
                continue  # 索引在、记录已过期——跳过（缺洞由调用方按 run_id 判定）
            node = dict(node)
            node.setdefault("runId", _dec(run_id))
            node["_encoded_run_id"] = run_id
            out.append(node)
        # 边：按节点逐一取（边数与节点同量级，MVP 形态）
        for node in out:
            parent = str(node.get("parentRunId") or "")
            if not parent:
                continue
            edge_key = self._edge_key(parent, node["runId"])
            try:
                edge = _loads(await self._redis.get(edge_key))
            except Exception:  # noqa: BLE001
                edge = None
            if edge is not None:
                node["edge"] = edge
        return out

    # ── 审计快照（append-only） ──
    async def claim_snapshot_seq(self, tenant_id: str, conversation_id: str, *, ttl_s: int) -> int:
        """开轮即预占 seq：hint 先行、扫描兜底，SETNX 仲裁。

        - **hint 路径（O(1)，常见路径）**：latest 键的值只当**提示**（非权威）
          ——hint+1 起试 ≤3 次 SETNX。hint 过期/回退只是多撞几次车，正确性
          由 SETNX 保证，值不参与任何判定。
        - **扫描兜底（hint 全撞才走）**：从槽位键扫描的最大序号派生候选——SCAN MATCH
          的代价是全库键数，热路径上不能当常态路径，只在 hint 真被并发打穿时付这个代价。

        latest 键保留为**跨租户存在性判定的索引**（`audit_conversation_exists`
        扫它），best-effort 推进。**单写者拓扑前提**：Java/Python 两运行时
        不共享同一 Redis 数据面（跨端可读指键空间形态兼容，非双写同库）。

        **hint 解析失败与 latest 推进失败都不得中止 claim**：hint 值损坏（非法数字/非法编码）
        按 `hint=0` 处理、自然落到扫描兜底——不能因为一个只读的性能提示解析失败就丢整轮。
        latest 推进写失败同理：该键只是 best-effort 索引，槽位已经 SETNX 成功即算 claim 成功，
        索引没写上不该撤销一次已经成立的预占（否则会在 Redis 里留一个 `_claimed` 占位、
        永不被 `put_snapshot` 填充、直到 TTL 才消失的洞）。见 `_advance_latest`。
        沿革见台账 NAR-0429。
        """
        latest_key = self._latest_key(tenant_id, conversation_id)
        prefix = self._audit_prefix(tenant_id, conversation_id)
        try:
            hint_raw = await self._redis.get(latest_key)
            try:
                hint = int(hint_raw.decode("utf-8")) if hint_raw else 0
            except ValueError:  # UnicodeDecodeError 是 ValueError 子类，不并列（G.ERR.09）
                hint = 0
            for candidate in range(hint + 1, hint + 1 + _CLAIM_RETRY_LIMIT):
                slot_key = f"{prefix}:{candidate:08d}"
                if await self._redis.setnx(slot_key, _dumps({"_claimed": candidate}), ttl_s=ttl_s):
                    await self._advance_latest(latest_key, candidate, ttl_s=ttl_s)
                    return candidate
            # hint 全撞（并发打穿/指针滞后）——扫描槽位键取真实最大序号再试
            slot_keys = [key async for key in self._redis.scan(f"{prefix}:*")]
            max_seq = 0
            for key in slot_keys:
                tail = key.decode("utf-8").rpartition(":")[2]
                if tail.isdigit():
                    max_seq = max(max_seq, int(tail))
            for candidate in range(max_seq + 1, max_seq + 1 + _CLAIM_RETRY_LIMIT):
                slot_key = f"{prefix}:{candidate:08d}"
                if await self._redis.setnx(slot_key, _dumps({"_claimed": candidate}), ttl_s=ttl_s):
                    await self._advance_latest(latest_key, candidate, ttl_s=ttl_s)
                    return candidate
            _logger.warning("快照 seq 预占竞争超限（%s/%s，%d 次）", tenant_id, conversation_id, _CLAIM_RETRY_LIMIT)
            return 0
        except Exception:  # noqa: BLE001
            _logger.warning("快照 seq 预占失败（%s/%s）", tenant_id, conversation_id, exc_info=True)
            return 0

    async def _advance_latest(self, latest_key: str, candidate: int, *, ttl_s: int) -> None:
        """推进 `latest` 存在性索引：best-effort，失败只 WARN。

        绝不撤销已经通过 SETNX 成立的槽位预占：这一步与槽位预占不共用同一层异常处理，
        索引写失败不会连带丢弃已经成功的 claim。沿革见台账 NAR-0430。
        """
        try:
            await self._redis.set(latest_key, str(candidate).encode("utf-8"), ttl_s=ttl_s)
        except Exception:  # noqa: BLE001
            _logger.warning("latest 索引推进失败（%s），不影响已成立的槽位预占 %d", latest_key, candidate, exc_info=True)

    async def put_snapshot(self, tenant_id: str, conversation_id: str, seq: int,
                           snapshot: dict, *, ttl_s: int) -> None:
        """闭轮时填充预占槽位（覆写占位值是设计内动作；**不得覆写非占位记录**——
        append-only 的边界就是这里。
        """
        slot_key = f"{self._audit_prefix(tenant_id, conversation_id)}:{seq:08d}"
        try:
            existing = _loads(await self._redis.get(slot_key))
            if existing is not None and "_claimed" not in existing:
                _logger.warning(
                    "拒绝覆写既有快照（%s seq=%d）——append-only 边界", slot_key, seq
                )
                return
            payload = dict(snapshot)
            payload.setdefault("seq", seq)
            await self._redis.set(slot_key, _dumps(payload), ttl_s=ttl_s)
        except Exception:  # noqa: BLE001
            _logger.warning("快照写入失败（%s）", slot_key, exc_info=True)

    async def list_snapshots(self, tenant_id: str, conversation_id: str) -> list[dict]:
        prefix = self._audit_prefix(tenant_id, conversation_id) + ":"
        try:
            # scan 按端口契约产 bytes 键，mget 契约收 list[str]——边界统一解码
            keys = sorted([key.decode("utf-8") async for key in self._redis.scan(prefix + "*")])
        except Exception:  # noqa: BLE001
            _logger.warning("快照扫描失败（%s）", prefix, exc_info=True)
            return []
        if not keys:
            return []
        try:
            raws = await self._redis.mget(keys)
        except Exception:  # noqa: BLE001
            _logger.warning("快照批量读取失败", exc_info=True)
            return []
        out: list[dict] = []
        for raw in raws:
            snapshot = _loads(raw)
            if snapshot is None or "_claimed" in snapshot:
                continue  # 占位未填充或已过期——缺洞由调用方按 seq 标记
            out.append(snapshot)
        return out

    # ── 决策记录 ──
    async def audit_conversation_exists(self, conversation_id: str, *,
                                        exclude_tenant: str = "") -> bool:
        """跨租户存在性判定（X8）：扫 audit-idx 的 latest 键（每 (租户,会话) 恰一个）。

        运维面查询专用，量级与「有审计的会话数」同阶；只回布尔。
        """
        prefix = "runtime:audit-idx:"
        suffix = f":{_enc(conversation_id)}:latest"
        excluded = _enc(exclude_tenant)
        try:
            async for key in self._redis.scan(prefix + "*"):
                key_str = key.decode("utf-8")
                if not key_str.endswith(suffix):
                    continue
                tenant_seg = key_str[len(prefix):-len(suffix)]
                if tenant_seg != excluded:
                    return True
        except Exception:  # noqa: BLE001
            _logger.warning("跨租户存在性判定失败（%s）", conversation_id, exc_info=True)
        return False

    # ── 决策记录 ──
    async def put_decision(self, tenant_id: str, conversation_id: str, seq: int,
                           decision_seq: int, record: dict, *, ttl_s: int) -> Optional[int]:
        """写一条决策记录（append-only：目标键已存在则不覆写，顺移下一个空位）。

        返回实际落盘的 dseq（失败/丢弃返回 None）——调用侧的 decision_seq 是
        进程内存计数，与落盘脱节时（有界内存面逐出归零、轮次未闭合即崩溃的
        窄窗口、seq=0 轮外桶长期累积）靠返回值**回正计数器**，否则恢复路径
        是粘性的：此后每次调用都重撞 3 次再重扫（复核三轮实证）。
        """
        prefix = f"runtime:audit-dec:{_enc(tenant_id)}:{_enc(conversation_id)}:{seq:08d}"
        for candidate in range(decision_seq, decision_seq + _CLAIM_RETRY_LIMIT):
            key = f"{prefix}:{candidate:04d}"
            try:
                if await self._redis.setnx(key, _dumps(record), ttl_s=ttl_s):
                    if candidate != decision_seq:
                        _logger.warning(
                            "决策记录键撞车顺移（%s，%d→%d）——调用侧计数与落盘脱节",
                            prefix, decision_seq, candidate,
                        )
                    return candidate
            except Exception:  # noqa: BLE001
                _logger.warning("决策记录写入失败（%s）", key, exc_info=True)
                return None
        # 顺移窗口耗尽——真实触发面：seq=0 轮外大杂烩桶的长期累积、内存计数
        # 被容量逐出归零、轮次未闭合即崩溃的窄窗口。扫描现存最大序号接着写
        # （决策序号是 {dseq:04d} **最小宽度**——dseq≥10000 产生 5 位键尾，
        # 扫描过滤不得按定长 4 筛，否则该桶此后每条新决策都被静默丢弃，
        # 复核三轮实证）。
        try:
            max_existing = 0
            async for key in self._redis.scan(f"{prefix}:*"):
                tail = key.decode("utf-8").rpartition(":")[2]
                if tail.isdigit():
                    max_existing = max(max_existing, int(tail))
            for candidate in range(max_existing + 1, max_existing + 1 + _CLAIM_RETRY_LIMIT):
                key = f"{prefix}:{candidate:04d}"
                if await self._redis.setnx(key, _dumps(record), ttl_s=ttl_s):
                    _logger.warning(
                        "决策序号经扫描恢复（%s，计数 %d → 落盘 %d）",
                        prefix, decision_seq, candidate,
                    )
                    return candidate
        except Exception:  # noqa: BLE001
            _logger.warning("决策记录扫描恢复失败（%s）", prefix, exc_info=True)
        _logger.warning(
            "决策记录顺移与恢复均超限（%s，自 %d 起）——本条决策丢弃",
            prefix, decision_seq,
        )
        return None

    # ── 会话重置清理 ──
    async def clear_conversation(self, conversation_id: str) -> None:
        """按反向索引清节点/边/轮次/三类索引；审计与决策 key 按 glob 形态扫描清理。"""
        enc_conv = _enc(conversation_id)
        conv_prefix = f"runtime:run-idx:conv:{enc_conv}:"
        try:
            index_keys = [key async for key in self._redis.scan(conv_prefix + "*")]
            for index_key in index_keys:
                index_key_str = index_key.decode("utf-8")
                run_id = index_key_str[len(conv_prefix):]
                node = await self.get_run_node(_dec(run_id)) or {}
                parent = str(node.get("parentRunId") or "")
                trace_id = str(node.get("traceId") or "")
                task_id = _dec(run_id).split("#", 1)[0]
                keys_to_delete = [
                    f"runtime:run:{run_id}",
                    index_key_str,
                    f"runtime:run-round:{_enc(task_id)}",
                    *([self._edge_key(parent, _dec(run_id))] if parent else []),
                    *([f"runtime:run-idx:trace:{_enc(trace_id)}:{run_id}"] if trace_id else []),
                    *([f"runtime:run-idx:parent:{_enc(parent)}:{run_id}"] if parent else []),
                ]
                for key in keys_to_delete:
                    try:
                        await self._redis.delete(key)
                    except Exception:  # noqa: BLE001
                        pass
            # 审计/决策/最新索引：tenantId 段在 conversationId 之前，用 glob 形态
            for pattern in (
                f"runtime:audit:*:{enc_conv}:*",
                f"runtime:audit-dec:*:{enc_conv}:*",
                f"runtime:audit-idx:*:{enc_conv}:latest",
            ):
                async for key in self._redis.scan(pattern):
                    try:
                        # scan 产 bytes 键，delete 契约收 str——边界统一解码
                        await self._redis.delete(key.decode("utf-8"))
                    except Exception:  # noqa: BLE001
                        pass
        except Exception:  # noqa: BLE001
            _logger.warning("会话重置清理失败（%s）", conversation_id, exc_info=True)
