# 金融AI应用风险治理可运行样板

| 中文名称 | 金融AI应用风险治理可运行样板                    |
| ---- | ------------------------------------------ |
| 英文名称 | financial-app-risk-governance-dryrun      |

本 DryRun 演示银行保险 AI 应用风险分类分级全链路：五维风险评估 → 四级风险判定 → 管控矩阵查询 → 批量盘点 → 热力可视化 → 监管报表导出。

## 基本功能

- 应用总览：22 条已知案例 + 自定义应用，卡片/表格双视图，雷达图展示
- 新增评估：五维等级选择 → 实时风险定级 + 判定过程 + 雷达图
- 批量导入：CSV 文本粘贴 / Excel 文件上传，自动批量评估
- 四级热力矩阵：分布柱状图 + 平均雷达图 + 应用×维度热力表
- 风险管控矩阵：四级管控要求查询 + 关联应用展示
- 监管报表导出：6 工作表 Excel 报表生成

## 业务场景

| 维度     | 说明                              |
| -------- | --------------------------------- |
| 演示对象 | 销售 Demo / 内部联调 / 验收        |
| 对应场景 | [`../`](../) financial-app-risk-governance |
| 依赖 Agent | `../agent/`                       |

## 架构概览

```
前端 SPA (index.html + CSS + JS)  →  Flask 后端 (routes.py + engine.py)  →  YAML 配置 + JSON 持久化
                                        ↓
                              workshop/skills/app-risk-suite (规则引擎)
                              workshop/tools/app-risk-classifier (参考实现)
```

## 快速开始

```bash
# 1. 安装依赖
pip install -r requirements.txt

# 2. 启动
python run.py

# 3. 验收
# 浏览器访问 http://127.0.0.1:5000
# 首页展示 22 条已知案例的应用总览与统计
# 进入「新增应用评估」可录入应用并评估风险等级
```

## 目录说明

| 路径                | 说明                                            |
| ------------------- | ----------------------------------------------- |
| `app/`               | Flask 应用：引擎、路由、状态管理、Excel 生成器   |
| `config/`            | YAML 配置：维度定义、管控矩阵、已知案例           |
| `templates/`         | Jinja2 SPA 模板                                  |
| `static/css/`        | 界面样式（遵循 impeccable Operate mode 设计）     |
| `static/js/`         | 前端交互逻辑（API 调用 + ECharts 渲染）          |
| `data/`              | 运行时数据（custom_apps.json）                    |

## 配置与安全

- 所有配置通过 YAML 文件驱动（`config/` 目录），无硬编码业务规则
- 自定义应用数据持久化到 `data/custom_apps.json`
- 敏感配置仅放 `.env`（参考 `.env.example`），禁止提交密钥

## 相关资产

| 类型   | 路径                                      |
| ------ | ----------------------------------------- |
| 场景   | `../README.md`                             |
| Agent  | `../agent/`                                |
| workshop Skill | `../../../../workshop/skills/app-risk-suite/` |
| workshop Tool  | `../../../../workshop/tools/app-risk-classifier/` |
