import hashlib
import json
from typing import Optional

import redis.asyncio as aioredis

from app.config import settings


class RedisClient:
    """Async Redis cache client with typed key operations."""

    def __init__(self):
        self._redis: Optional[aioredis.Redis] = None

    async def init(self):
        """Create Redis connection pool and verify connectivity."""
        self._redis = aioredis.Redis(
            host=settings.redis_host,
            port=settings.redis_port,
            decode_responses=True,
        )
        await self._redis.ping()

    async def close(self):
        """Close the Redis connection."""
        if self._redis:
            try:
                await self._redis.close()
            except RuntimeError:
                # Event loop was already closed during cleanup (harmless)
                pass
            self._redis = None

    # ── Profile (Hash, TTL 3600) ──

    async def get_profile(self, customer_id: str) -> Optional[dict]:
        """Get customer profile as a dict from hash."""
        data = await self._redis.hgetall(f"profile:{customer_id}")
        return data if data else None

    async def set_profile(self, customer_id: str, data: dict, ttl: int = 3600):
        """Set customer profile as a hash with TTL."""
        key = f"profile:{customer_id}"
        await self._redis.hset(key, mapping=data)
        await self._redis.expire(key, ttl)

    async def del_profile(self, customer_id: str):
        """删除客户画像缓存。"""
        await self._redis.delete(f"profile:{customer_id}")

    # ── History (List of JSON strings, TTL 7200) ──

    async def get_history(self, customer_id: str) -> list:
        """Get customer history list (JSON-serialized dicts)."""
        items = await self._redis.lrange(f"history:{customer_id}", 0, -1)
        return [json.loads(i) for i in items] if items else []

    async def set_history(self, customer_id: str, history: list, ttl: int = 7200):
        """Set customer history list and TTL (replaces any existing)."""
        key = f"history:{customer_id}"
        await self._redis.delete(key)
        if history:
            await self._redis.rpush(key, *[json.dumps(item, ensure_ascii=False) for item in history])
            await self._redis.expire(key, ttl)

    async def del_history(self, customer_id: str):
        """删除客户行为历史缓存。"""
        await self._redis.delete(f"history:{customer_id}")

    # ── SID Map (Hash, TTL 86400) ──

    async def get_sid_map(self, product_id: str) -> Optional[dict]:
        """Get SID mapping dict from hash."""
        data = await self._redis.hgetall(f"sid_map:{product_id}")
        return data if data else None

    async def set_sid_map(self, product_id: str, data: dict, ttl: int = 86400):
        """Set SID mapping as a hash with TTL."""
        key = f"sid_map:{product_id}"
        await self._redis.hset(key, mapping=data)
        await self._redis.expire(key, ttl)

    # ── Cached Result (String, md5 req_hash, TTL 600, 含 trace/prompt/raw) ──

    async def get_cached_result(self, customer_id: str, instruction: str, candidates_string: str) -> Optional[str]:
        """Get cached result JSON（含 recommendations + trace + prompt_text + raw_response）。"""
        req_hash = compute_req_hash(customer_id, instruction, candidates_string)
        return await self._redis.get(f"result_cache:{req_hash}")

    async def set_cached_result(self, customer_id: str, instruction: str, candidates_string: str,
                                 result: str, ttl: int = 600):
        """Cache a result JSON string with TTL keyed by (customer_id, instruction, candidates_string)。"""
        req_hash = compute_req_hash(customer_id, instruction, candidates_string)
        await self._redis.set(f"result_cache:{req_hash}", result, ex=ttl)

    # ── Session (String, TTL 1800) ──

    async def get_session(self, session_id: str) -> Optional[str]:
        """Get session data by session ID."""
        return await self._redis.get(f"session:{session_id}")

    async def set_session(self, session_id: str, data: str, ttl: int = 1800):
        """Set session data with TTL."""
        await self._redis.set(f"session:{session_id}", data, ex=ttl)

    # ── Warmup ──

    async def warmup_sid_maps(self, sid_map: dict):
        """Batch warmup SID mappings.

        Args:
            sid_map: Dict of {product_id: {sid_key: sid_value, ...}}
        """
        for product_id, data in sid_map.items():
            await self.set_sid_map(str(product_id), data)


# Module-level singleton
redis_client = RedisClient()


def compute_req_hash(customer_id: str, instruction: str, candidates_string: str) -> str:
    """Compute md5 hex digest for request cache key."""
    raw = f"{customer_id}{instruction}{candidates_string}"
    return hashlib.md5(raw.encode("utf-8")).hexdigest()