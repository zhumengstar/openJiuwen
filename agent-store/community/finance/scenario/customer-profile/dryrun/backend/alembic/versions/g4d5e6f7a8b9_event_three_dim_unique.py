"""events 唯一约束补 customer_id 维。

baseline（629e05070e49）events 唯一约束 uq_event_source_key 仅两维
(source_namespace, source_event_id)，与 ORM 三维约束
(customer_id, source_namespace, source_event_id) 不一致——旧库升级路径
实际允许同键不同客户插入两行。本迁移在 SQLite batch_alter_table 下：
1. 删除旧两维唯一约束；
2. 创建显式三维唯一约束（与 ORM 同名 uq_event_source_key）。

空库/旧库升级路径一致可验证：upgrade 后插入同 (customer_id, namespace, key)
重复行被唯一约束拒绝；同 (namespace, key) 不同 customer_id 允许。
"""

from alembic import op

revision: str = "g4d5e6f7a8b9"
down_revision: str | None = "a9b0c1d2e3f4"


def upgrade() -> None:
    with op.batch_alter_table("events", schema=None) as batch_op:
        batch_op.drop_constraint("uq_event_source_key", type_="unique")
    with op.batch_alter_table("events", schema=None) as batch_op:
        batch_op.create_unique_constraint(
            "uq_event_source_key", ["customer_id", "source_namespace", "source_event_id"]
        )


def downgrade() -> None:
    with op.batch_alter_table("events", schema=None) as batch_op:
        batch_op.drop_constraint("uq_event_source_key", type_="unique")
    with op.batch_alter_table("events", schema=None) as batch_op:
        batch_op.create_unique_constraint("uq_event_source_key", ["source_namespace", "source_event_id"])
