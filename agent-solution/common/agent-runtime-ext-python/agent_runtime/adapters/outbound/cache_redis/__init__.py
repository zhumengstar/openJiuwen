# coding: utf-8

"""RuntimeRedisClient 的 Redis 实现（FEAT-003）：standalone / cluster / customer + factory。

redis-py（asyncio）绑定只出现在本 adapter 内（洋葱纪律）。默认 in-memory 不经此包
（走 a2a-sdk InMemoryTaskStore，Feat-Func-003b §4.1）；仅配 Redis(opt-in) 时装配。
"""
