# coding: utf-8

"""`allowed-tools` 不能由环境变量提供（Feat-DFX-003b §12.1 / 判据 T35）。

**期望值只从详设取**（§12.1 的 `allowed-tools` 行）：「白名单；空表示不设约束……
环境变量加载器没有把字符串拆成列表的路径，所以只能由配置文件提供」；T35 行要求
「报错说明只能由配置文件提供；映射类字段的环境变量写法可用」。

**为什么要有这条明确错误**：环境变量天然是字符串。把它当成列表字段的标量输入时，
旧行为是 `guardrail.allowed_tools 应为列表，实得 str`——部署方看不出这不是拼写问题，
而是「环境变量表达不了列表」，反复改写法也过不去。白名单又是权限开关，静默按单元素
读入会把清单收窄成一条，属安全后果，所以启动即失败、并在消息里指出出路。

**这组判据必须能红**：删掉 `_reject_env_scalars_for_list_fields` 的调用或列表分支，
第一条转红；把它扩大到映射值内部，第三条转红（那条断言映射写法照旧可用）。
"""
from __future__ import annotations

import pytest

from agent_runtime.bootstrap.config.loader import ConfigLoader
from agent_runtime.bootstrap.config.runtime_config import RuntimeConfig

ENV = "OPENJIUWEN__SERVICE__"


def test_allowed_tools_from_the_environment_fails_with_the_reason(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """环境变量给白名单一个字符串 → 启动失败，消息说明只能由配置文件提供。"""
    monkeypatch.setenv(f"{ENV}GUARDRAIL__ALLOWED_TOOLS", "read_file,write_file")

    with pytest.raises(Exception) as caught:  # noqa: PT011 - 断言消息，不在类型上做文章
        ConfigLoader().load(RuntimeConfig)

    message = str(caught.value)
    assert "只能由配置文件提供" in message, f"错误没有说明出路：{message}"
    assert "guardrail.allowed_tools" in message, f"错误不含完整键路径：{message}"
    assert "read_file,write_file" in message, f"错误没带实际值，部署方无法定位：{message}"
    # 出路一句里的键路径不得与前面的词裸贴（读起来像拼错的长单词）。
    assert "设置 guardrail.allowed_tools" in message, (
        f"出路一句里的键路径与前面的词裸贴：{message}"
    )


def test_mapping_fields_can_still_come_from_the_environment(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """对照格（T35 后半句）：映射类字段的环境变量写法照旧可用。"""
    monkeypatch.setenv(f"{ENV}OTEL__HEADERS__X_SCOPE_ORGID", "1001")

    config = ConfigLoader().load(RuntimeConfig)

    # 键名会被环境变量的宽松绑定规则改写（`_` 参与分段），本判据只锁「值进来了、
    # 映射写法没被判死」这件事——键名的具体改写规则有它自己的判据。
    assert "1001" in config.otel.headers.values(), (
        f"映射类字段的环境变量写法被误伤：{config.otel.headers}"
    )


def test_a_list_inside_a_mapping_value_keeps_the_old_error(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """边界：映射值内部的列表（`rules.*.tools`）不走这条新错误。

    设计的限制只针对段内直接列表字段（`allowed-tools`）；映射写法本身被声明为可用，
    把映射值内部的列表一并判成「只能由配置文件提供」会把一条现存的写法整体判死。
    """
    monkeypatch.setenv(f"{ENV}GUARDRAIL__RULES__NO_RM__PATTERN", "rm -rf")
    monkeypatch.setenv(f"{ENV}GUARDRAIL__RULES__NO_RM__ACTION", "deny")
    monkeypatch.setenv(f"{ENV}GUARDRAIL__RULES__NO_RM__TOOLS", "execute_cmd")

    with pytest.raises(Exception) as caught:  # noqa: PT011
        ConfigLoader().load(RuntimeConfig)

    message = str(caught.value)
    assert "应为列表" in message, f"映射值内部的列表错误变了：{message}"
    assert "只能由配置文件提供" not in message, (
        f"映射值内部的列表被新判据误伤（映射写法本应可用）：{message}"
    )
