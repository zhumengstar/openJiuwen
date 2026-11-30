"""AIRun 失败类型化七类。

error_category：success / rule_fallback / auth_denied_before /
auth_denied_after / provider_error / pipeline_error / cancelled。
旧行 server_default 空串——健康分母按 provider_error 或空串/NULL 保守
计入（auth.py or_ 三条件），不借迁移回填虚构历史分类。
"""

from __future__ import annotations

from collections.abc import Sequence

import sqlalchemy as sa

from alembic import op

revision: str = "e7f8a9b0c1d2"
down_revision: str | None = "d5e6f7a8b9c0"
branch_labels: str | Sequence[str] | None = None
depends_on: str | Sequence[str] | None = None


def upgrade() -> None:
    op.add_column(
        "ai_runs",
        sa.Column("error_category", sa.String(length=32), nullable=False, server_default=""),
    )


def downgrade() -> None:
    op.drop_column("ai_runs", "error_category")
