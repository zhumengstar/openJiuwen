# coding: utf-8
"""出站安全件（Feat-Func-043b）：目标 TLS 材料解析与安全上下文、被接管目标装配。

详设文件布局（`Feat-Func-043b` §2.3.1 文件布局节）：
- ``tls_material.py``：``TlsMaterial``、``resolve_tls_material``（合并与校验，不读文件）
- ``ssl_context.py``：``build_ssl_context``（读库文件、解密口令、协议范围、客户端证书）
- ``outbound_security.py``：``OutboundSecurity``、``SecuredTarget``
- ``secured_client.py``：``SecuredA2AClient``（惰性代理）、``AuthHeaderInterceptor``
- ``interface_select.py``：``select_jsonrpc_interface``（实际调用地址的选择）
"""
