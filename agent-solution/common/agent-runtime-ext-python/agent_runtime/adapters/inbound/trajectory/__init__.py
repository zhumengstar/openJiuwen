# coding: utf-8

"""OTel 轨迹能力的入站适配层（DFX-001 批一）。

OTel API 在本包只用于开 span（`http.request` 根）；OTel SDK 的
provider/exporter 绑定在 `adapters/outbound/trajectory/` 与
`bootstrap/trajectory.py`。
"""
