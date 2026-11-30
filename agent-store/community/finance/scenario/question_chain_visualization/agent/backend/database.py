"""SQLite 任务管理模块 —— 研究任务持久化"""
from __future__ import annotations
import os
import sqlite3
import json
import logging
from datetime import datetime, timezone

logger = logging.getLogger(__name__)

DB_PATH = os.path.join(os.path.dirname(__file__), 'tasks.db')


class TaskRunningError(Exception):
    """运行中任务不允许执行历史节点更新。"""


def get_conn() -> sqlite3.Connection:
    """获取数据库连接"""
    conn = sqlite3.connect(DB_PATH, check_same_thread=False)
    conn.row_factory = sqlite3.Row
    return conn


def init_db() -> None:
    """初始化数据库表结构"""
    with get_conn() as conn:
        conn.execute(
            '''
            CREATE TABLE IF NOT EXISTS tasks (
                id TEXT PRIMARY KEY,
                topic TEXT NOT NULL,
                status TEXT DEFAULT 'running',
                created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                completed_at TIMESTAMP,
                config_json TEXT DEFAULT '{}',
                nodes_json TEXT DEFAULT '[]',
                report_json TEXT,
                progress_message TEXT,
                metrics_json TEXT DEFAULT '{}'
            )
            '''
        )
        conn.commit()
    logger.info('[DB] 数据库初始化完成')


def create_task(task_id: str, topic: str, config: dict) -> None:
    """创建新任务记录（使用本地时间）"""
    with get_conn() as conn:
        conn.execute(
            '''
            INSERT INTO tasks (id, topic, status, created_at, config_json)
            VALUES (?, ?, 'running', ?, ?)
            ''',
            (
                task_id,
                topic,
                datetime.now(timezone.utc).isoformat(),
                json.dumps(config, ensure_ascii=False),
            ),
        )
        conn.commit()
    logger.info(f'[DB] 创建任务 {task_id}: {topic[:40]}')


def update_task(task_id: str, **fields) -> None:
    """更新任务字段（按需）"""
    if not fields:
        return

    # 将 datetime 对象转为 ISO 格式字符串
    processed = {}
    for k, v in fields.items():
        if isinstance(v, datetime):
            processed[k] = v.isoformat()
        else:
            processed[k] = v

    columns = ', '.join(f'{k} = ?' for k in processed)
    values = list(processed.values()) + [task_id]

    with get_conn() as conn:
        conn.execute(
            f'UPDATE tasks SET {columns} WHERE id = ?',
            values,
        )
        conn.commit()
    logger.debug('[DB] 更新任务 %s: %s', task_id, list(processed.keys()))


def update_task_node(task_id: str, updated_node: dict) -> dict:
    """在终态任务中按 ID 合并节点，使用事务避免并发覆盖。"""
    conn = get_conn()
    try:
        with conn:
            conn.execute('BEGIN IMMEDIATE')
            row = conn.execute(
                'SELECT status, nodes_json FROM tasks WHERE id = ?', (task_id,)
            ).fetchone()
            if not row:
                raise LookupError('任务不存在')
            if row['status'] == 'running':
                raise TaskRunningError('任务正在运行，暂不支持深入探索')

            nodes = json.loads(row['nodes_json'] or '[]')
            merged_node = None
            for index, existing in enumerate(nodes):
                if existing.get('id') == updated_node.get('id'):
                    merged_node = {**existing, **updated_node}
                    nodes[index] = merged_node
                    break
            if merged_node is None:
                raise LookupError('节点不存在')

            conn.execute(
                'UPDATE tasks SET nodes_json = ? WHERE id = ?',
                (json.dumps(nodes, ensure_ascii=False), task_id),
            )
            conn.commit()
            return merged_node
    finally:
        conn.close()


def get_task(task_id: str) -> dict | None:
    """获取单个任务详情"""
    with get_conn() as conn:
        row = conn.execute(
            'SELECT * FROM tasks WHERE id = ?', (task_id,)
        ).fetchone()

    if not row:
        return None

    return _row_to_dict(row)


def list_tasks(limit: int = 50) -> list[dict]:
    """获取任务列表（按创建时间倒序）"""
    with get_conn() as conn:
        rows = conn.execute(
            'SELECT * FROM tasks ORDER BY created_at DESC LIMIT ?',
            (limit,),
        ).fetchall()

    return [_row_to_dict(row) for row in rows]


def delete_task(task_id: str) -> None:
    """删除任务"""
    with get_conn() as conn:
        conn.execute('DELETE FROM tasks WHERE id = ?', (task_id,))
        conn.commit()
    logger.info(f'[DB] 删除任务 {task_id}')


def _row_to_dict(row: sqlite3.Row) -> dict:
    """将数据库行转为字典"""
    return {
        'id': row['id'],
        'topic': row['topic'],
        'status': row['status'],
        'created_at': row['created_at'],
        'completed_at': row['completed_at'],
        'config_json': row['config_json'],
        'nodes_json': row['nodes_json'],
        'report_json': row['report_json'],
        'progress_message': row['progress_message'],
        'metrics_json': row['metrics_json']
    }
