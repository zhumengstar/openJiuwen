# coding: utf-8

"""FEAT-017 入向适配：消费循环、控制面桥、流引用。

**为什么在 inbound**：事件从外部进来、驱动本 runtime 执行，与 HTTP 入口同向。
响应发布才是出向（`agent_runtime/adapters/outbound/bus/`）。两者混在一处会让
层次检查失效——入向件依赖编排层，出向件被编排层依赖。
"""
