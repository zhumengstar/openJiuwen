# 测试说明

## 目录结构

```
testcase/
├── ut/                        # 单元测试
│   ├── conftest.py             # 测试配置（导入路径）
│   ├── test_table_cleaning.py  # 表格清洗逻辑测试
│   ├── test_tree_building.py   # 树构建 & 深度过滤测试
│   └── requirements-dev.txt    # 测试依赖
└── e2e/                       # 端到端测试
    ├── conftest.py             # 测试配置（生成 sample PDF）
    ├── test_toc_extraction.py  # 目录提取全链路测试
    ├── test_table_extraction.py# 表格提取全链路测试
    ├── test-data/
    │   └── sample.pdf          # 测试用 PDF（自动生成）
    └── requirements-dev.txt    # 测试依赖
```

---

## 快速开始

### 准备工作

```bash
# 进入项目根目录
cd community/finance/scenario/fintable-extract

# 安装生产依赖
pip install -r dryrun/requirements.txt
```

### 运行单元测试（UT）

无需 LLM / 网络，只测试纯逻辑：

```bash
pip install -r testcase/ut/requirements-dev.txt
pytest testcase/ut -v
```

| 测试文件 | 覆盖内容 | 用例数 |
|----------|----------|--------|
| `test_table_cleaning.py` | `_is_empty_row()` 空行检测<br>`_clean_table_data()` 表格清洗（首尾空行、空表、单行表） | 8 |
| `test_tree_building.py` | `_build_tree()` 树构建（平铺、层级、空列表）<br>`_filter_tree_depth()` 深度过滤<br>`_has_page_numbers()` 页码检测 | 10 |

### 运行端到端测试（E2E）

需要 `reportlab` 生成测试用 PDF（含中文字体），验证全链路：

```bash
pip install -r testcase/e2e/requirements-dev.txt
pytest testcase/e2e -v
```

> **注意**：E2E 测试会自动生成 `test-data/sample.pdf`，首次运行需要 Windows 环境存在中文字体（`C:/Windows/Fonts/msyh.ttc` 或 `simsun.ttc`）。

| 测试文件 | 覆盖内容 | 用例数 |
|----------|----------|--------|
| `test_toc_extraction.py` | 正则提取章节数量 & 页码合法性校验 | 2 |
| `test_table_extraction.py` | 从 sample PDF 提取表格、空章节边界处理 | 2 |

### 运行全部测试

```bash
pip install -r testcase/ut/requirements-dev.txt
pip install -r testcase/e2e/requirements-dev.txt
pytest testcase/ -v
```

---

## 测试用例清单

### UT: 表格清洗 (`test_table_cleaning.py`)

| 用例 | 说明 |
|------|------|
| `test_all_empty_cells` | 全空单元格 → `True` |
| `test_partial_empty` | 部分有值 → `False` |
| `test_single_cell` | 单单元格空/非空 |
| `test_normal_table` | 正常三列的 header + body 分离 |
| `test_trailing_empty_rows` | 去除尾部全空行 |
| `test_leading_and_middle_empty_rows` | 去除首部空行 + 中间空行 |
| `test_empty_table` | 空列表输入 |
| `test_single_row_table` | 单行表（仅 header） |
| `test_all_empty` | 全空行 → 返回空 |

### UT: 树构建 (`test_tree_building.py`)

| 用例 | 说明 |
|------|------|
| `test_build_flat_list` | 平级多章节目录 |
| `test_build_hierarchy` | 两级父子层级 |
| `test_build_empty_sections` | 空章节列表 |
| `test_build_single_section` | 单章节 |
| `test_depth_filtering` | 深度 1/2 过滤，子节点裁切 |
| `test_physical_index_mapping` | `physical_index` → `start_page` 映射 |
| `test_no_pages` | 无页码检测 |
| `test_has_start_page` | 有 `start_page` 字段 |
| `test_has_physical_index` | 有 `physical_index` 字段 |
| `test_child_has_page` | 子节点含页码 → 父节点为 `True` |

### E2E: 目录提取 (`test_toc_extraction.py`)

| 用例 | 说明 |
|------|------|
| `test_extract_sections_from_sample` | 从 sample PDF 提取目录，含"公司概况"和"财务数据" |
| `test_page_ranges_are_valid` | 所有章节 `start_page > 0` 且 `end_page >= start_page` |

### E2E: 表格提取 (`test_table_extraction.py`)

| 用例 | 说明 |
|------|------|
| `test_extract_tables_from_sample` | 从"财务数据"章节提取表格，验证 row_count + headers |
| `test_empty_chapter_no_error` | 无表格章节不应报错 |

---

## 测试依赖

| 包 | 用途 | 范围 |
|----|------|------|
| `pytest>=8.0` | 测试框架 | UT + E2E |
| `pymupdf>=1.23.0` | PDF 解析 | UT + E2E |
| `reportlab>=4.0` | 生成 sample PDF | E2E 专属 |
| `pandas>=1.5.0` | 表格数据处理 | 生产依赖 |
| `pdfplumber>=0.9.0` | 表格提取 | 生产依赖 |
| `camelot-py>=0.11.0` | 表格提取备用 | 生产依赖 |
| `scikit-learn>=1.3.0` | TF-IDF 向量匹配 | 生产依赖 |
