"""DDL 模板与加载器。"""

from .loader import load_schema, load_sql_file, render_sql, split_statements

__all__ = ["load_schema", "load_sql_file", "render_sql", "split_statements"]
