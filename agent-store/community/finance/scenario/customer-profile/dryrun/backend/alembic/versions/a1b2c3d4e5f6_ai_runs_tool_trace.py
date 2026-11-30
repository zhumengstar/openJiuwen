"""ai_runs tool_trace

Revision ID: a1b2c3d4e5f6
Revises: 629e05070e49
Create Date: 2026-10-16

AIRun 补工具调用轨迹列（tool_trace JSON），
使「可核工具轨迹」可持久化，SSE/同步同等审计。
"""

from __future__ import annotations

from collections.abc import Sequence

import sqlalchemy as sa

from alembic import op

revision: str = "a1b2c3d4e5f6"
down_revision: str | None = "629e05070e49"
branch_labels: str | Sequence[str] | None = None
depends_on: str | Sequence[str] | None = None


def upgrade() -> None:
    with op.batch_alter_table("ai_runs", schema=None) as batch_op:
        batch_op.add_column(sa.Column("tool_trace", sa.JSON(), nullable=False, server_default="[]"))


def downgrade() -> None:
    with op.batch_alter_table("ai_runs", schema=None) as batch_op:
        batch_op.drop_column("tool_trace")
