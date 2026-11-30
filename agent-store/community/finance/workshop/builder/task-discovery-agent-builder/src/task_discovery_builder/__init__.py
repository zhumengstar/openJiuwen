"""「找事」Task Discovery Agent Builder。

FEAT-001 首期能力包：标准需求规格构建（C1）、个人事务 SPI 消费层（C2）、
装配器（C3）、找事 Agent 产物运行单元（C4）与内联基线判定（C5）。

依赖接入两种方式（实施约定，见 docs/guides/developer-usage.md）：

1. 通过 builder 根的 uv workspace / editable 安装；
2. 测试与脚本场景直接设置 PYTHONPATH::

       PYTHONPATH="<repo>/community/finance/builder/base/src;<repo>/.../src" python -m pytest

公共依赖方向约束：仅允许 import ``finance_builder_base`` 与本包内部；
禁止反向依赖 Base 或跨 builder 导入。新增第三方运行依赖需回人工门禁。
"""

__version__ = "0.2.1"
SPEC_VERSION = "1"
MANIFEST_VERSION = 1

__all__ = ["__version__", "SPEC_VERSION", "MANIFEST_VERSION"]
