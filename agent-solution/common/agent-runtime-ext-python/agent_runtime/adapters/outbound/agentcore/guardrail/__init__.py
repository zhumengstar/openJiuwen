# coding: utf-8

"""openJiuwen agent-core 的工具安全护栏适配（Feat-DFX-003b，出站适配层）。

本包承载护栏在框架侧的落地：捕获型判定引擎（``engine``）、权限 Rail 适配
子类（``rail``）、配置转换器（``config_converter``）、白名单场景钩子
（``whitelist``）、安装器（``installer``）、确认受理件（``acceptor``）、确认
载荷成形（``ask_shape``）、审计分派与缺省落地（``audit``）。

各子模块按完整路径导入（如 ``...guardrail.ask_shape.build_guardrail_ask``），
本 ``__init__`` 不做再导出——避免在包导入期把引擎/Rail 的框架依赖拖进只
需要纯函数（``ask_shape``）的消费方。
"""
