# coding: utf-8

"""OTel 轨迹能力的出站适配层（DFX-001 批一）。

洋葱纪律：OTel SDK（provider/exporter 绑定）只允许出现在本包与
`bootstrap/trajectory.py` 装配入口。OTel API（开 span 的 `trace.Tracer`）
另允许出现在 `adapters/inbound/trajectory/`（入口根 span 中间件）。
"""
