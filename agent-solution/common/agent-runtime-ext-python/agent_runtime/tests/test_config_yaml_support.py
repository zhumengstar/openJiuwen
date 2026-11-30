# coding: utf-8

"""配置文件的 YAML 承载判据（遵从上位）。

## 这组判据防的是什么

权威 `Technical-AF/docs/develop/02-features/FEAT-001-standardized-agent-service-entrypoint.md:80`
那一行的载体栏逐字是「**YAML 配置**」——A2A access 配置就该以 YAML 承载。
而 `agent_runtime/bootstrap/config/loader.py` 此前只调 `json.loads`：
按权威写一份 YAML 的部署方在启动期就会拿到「解析失败」。

实测（修前）：同一份内容写成 YAML 报 `Expecting value: line 2 column 1`，写成 JSON 正常。

## 先 JSON 后 YAML 的理由不是「取值会不同」

实测：对一份**合法 JSON**，`yaml.safe_load` 与 `json.loads` 给出相同结果。
真实理由是解析失败时的错误信息可定位性——详见 `loader.py` 的 `_parse_config_text`。

## 每条判据怎样会失败

- YAML 支持被去掉 → 第一条读到解析失败
- JSON 配置整体不能加载 → 第二条红（**注意**：只删「先 JSON」那条分支不会红，YAML 会兜住）
- 顶层不是对象时不报错 → 第三条红
"""
from __future__ import annotations

import json
import os
import tempfile

import pytest

from agent_runtime.bootstrap.config.loader import ConfigLoader, ConfigSource, SourceKind
from agent_runtime.bootstrap.config.runtime_config import RuntimeConfig
from agent_runtime.bootstrap.errors import ConfigError


def _load(text: str, suffix: str = ".yaml") -> RuntimeConfig:
    # **用上下文管理器而不是 `mkdtemp`**：后者留下的目录没人删，被判 G.FIO.04。
    with tempfile.TemporaryDirectory() as directory:
        path = os.path.join(directory, f"runtime{suffix}")
        with open(path, "w", encoding="utf-8") as handle:
            handle.write(text)
        return ConfigLoader().load(
        RuntimeConfig, sources=[ConfigSource(kind=SourceKind.FILE, location=path)]
    )


def test_a_yaml_configuration_file_loads() -> None:
    """按权威写的 YAML 配置能被加载。

    **这条判据能失败**：把 YAML 支持去掉立刻转红——同一份内容会报 JSON 解析失败。
    """
    config = _load(
        """
a2a_access:
  public_url: "https://gw.corp.example/"
  description: "企业网关后的智能体"
  capabilities:
    streaming: true
  skills:
    - id: balance
      name: 查余额
lifecycle:
  shutdown_timeout_s: 45
"""
    )

    assert config.a2a_access.public_url == "https://gw.corp.example/"
    assert config.a2a_access.description == "企业网关后的智能体"
    assert [skill.id for skill in config.a2a_access.skills] == ["balance"]
    assert config.lifecycle.shutdown_timeout_s == 45


def test_existing_json_configuration_files_still_load() -> None:
    """既有的 JSON 配置文件照常加载——加 YAML 支持不改变它们。

    **本条不断言「JSON 取值不被 YAML 规则改写」**：那一版断言写过，
    变异验证读出它锚不住任何东西——对一份**合法 JSON**，`yaml.safe_load` 与
    `json.loads` 给出相同结果（YAML 1.1 的标量规则只作用在不带引号的裸标量上，
    而 JSON 里字符串必须带引号）。把「先 JSON」写成正确性理由是错的，
    代码注释已一并订正。

    **本条锚的是「JSON 配置能加载」这个能力，不是「先 JSON」那条代码分支**：
    把那条分支删掉时本条**不红**——YAML 解析器会兜住合法 JSON。变异验证读出了这一点。
    「先 JSON」的取舍（解析失败时的错误信息更可定位）**无判据可锚**，
    它是一个关于报错质量的选择，不是关于取值的，已在 `loader.py` 里标明。
    """
    document = {"credential": {"decryptor": "on"}, "lifecycle": {"init_fail_fast": False}}
    config = _load(json.dumps(document), suffix=".json")

    assert config.credential.decryptor == "on"
    assert config.lifecycle.init_fail_fast is False


def test_a_non_object_top_level_is_rejected() -> None:
    """顶层不是对象时给可诊断错误，不静默当成空配置。

    YAML 的顶层可以是标量或列表——放行会让一份写错结构的配置看起来「加载成功」，
    而所有配置项都取了默认值。

    **这条判据能失败**：去掉顶层类型校验立刻转红。
    """
    with pytest.raises(ConfigError) as detail:
        _load("- 这是一个列表，不是对象\n")

    assert "顶层" in str(detail.value)


def test_the_yaml_shape_the_design_docs_prescribe_actually_loads() -> None:
    """**详设 §6 里那种嵌套形态的 YAML 必须真能读到**，不是只在文档里好看。

    期望值来源：`tools/config_namespace_guard.py` 把详设配置示例的根键定死为
    `openjiuwen`、第二层定死为 `service`（依据是权威接口表与上游 Java 九个
    `@ConfigurationProperties` 的挂载点）。宿主照文档抄配置文件，抄出来的就是这个形状。

    **这条判据此前不存在，缺口是致命的**：加载器从 YAML 根直接绑模型、不剥前缀，
    于是按文档写的配置**一个字段都读不到**，而且不报错——绑的是默认值。
    实测读数（修复前）：嵌套形态给 `shutdown_timeout_s: 42`，读出 30.0。

    没有任何东西会红，因为三方各自自洽：文档用嵌套（命名空间门禁守着）、
    加载器认扁平、而本文件里那条「按权威写的 YAML 能被加载」的判据**用的也是扁平**。
    判据锚在加载器那一侧，于是它和加载器一起偏离了文档。

    **这条判据能失败**：去掉加载器的前缀剥离，本条立刻转红。
    """
    config = _load(
        """
openjiuwen:
  service:
    a2a_access:
      public_url: "https://gw.corp.example/"
    lifecycle:
      shutdown_timeout_s: 45
"""
    )
    assert config.a2a_access.public_url == "https://gw.corp.example/"
    assert config.lifecycle.shutdown_timeout_s == 45


def test_the_flat_shape_still_loads_unchanged() -> None:
    """扁平形态照旧——剥前缀不得破坏既有配置文件。

    **前缀不完整就原样放行**：既有产物（判据、参考宿主、部署脚本里的配置）
    直接给的是该根之下的内容，它们一个字都不用改。

    **这不是「两种形态都推荐」**：文档一律用嵌套形态，扁平只是过渡兼容。
    两条判据一起把行为夹住——嵌套必须生效，扁平不许被改坏。

    **这条判据能失败**：把剥前缀写成无条件取两层（不判前缀是否存在），本条转红。
    """
    config = _load("lifecycle:\n  shutdown_timeout_s: 45\n")
    assert config.lifecycle.shutdown_timeout_s == 45


def test_a_non_object_root_section_fails_loudly() -> None:
    """`openjiuwen.service` 写成标量时立即报错，不静默当作扁平配置。

    **静默退回是这里最坏的处置**：那会让一份写坏了的配置表现为「全用默认值」，
    与本判据文件上一条要防的是同一类事故。

    **这条判据能失败**：把类型判断去掉、直接返回原 dict，本条转红。
    """
    with pytest.raises(ConfigError) as exc:
        _load("openjiuwen:\n  service: 42\n")
    assert "openjiuwen.service" in str(exc.value)
