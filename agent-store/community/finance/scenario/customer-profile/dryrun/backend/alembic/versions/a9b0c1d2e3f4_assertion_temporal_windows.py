"""意图 Assertion 独立时态窗口。

- assertions 新增 valid_from/valid_to（业务适用窗口）与 known_from/known_to
  （系统获知窗口）四列，全部 nullable；
- 旧行 NULL 保留未知语义，不回填历史（迁移即加列，无数据搬运）；
- C 到期不等于 S 窗口到期 / Consent 到期，三窗口各自独立表达。
"""

from __future__ import annotations

from collections.abc import Sequence

import sqlalchemy as sa

from alembic import op

revision: str = "a9b0c1d2e3f4"
down_revision: str | None = "f8a9b0c1d2e3"
branch_labels: str | Sequence[str] | None = None
depends_on: str | Sequence[str] | None = None


def upgrade() -> None:
    with op.batch_alter_table("assertions") as batch:
        batch.add_column(sa.Column("valid_from", sa.DateTime(), nullable=True))
        batch.add_column(sa.Column("valid_to", sa.DateTime(), nullable=True))
        batch.add_column(sa.Column("known_from", sa.DateTime(), nullable=True))
        batch.add_column(sa.Column("known_to", sa.DateTime(), nullable=True))


def downgrade() -> None:
    with op.batch_alter_table("assertions") as batch:
        batch.drop_column("known_to")
        batch.drop_column("known_from")
        batch.drop_column("valid_to")
        batch.drop_column("valid_from")
