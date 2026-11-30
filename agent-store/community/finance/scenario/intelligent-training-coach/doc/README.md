# 附件文件说明

本目录包含以下文件，用于智能陪练系统的部署和配置。

## 1. `DryRun部署指导.docx`

- **格式**：Microsoft Word 文档
- **用途**：DryRun 部署操作指南，包含以下内容：
  - **Workflow 部署**：如何在 openJiuwen 平台导入工作流（考点生成、拟客、话术推荐、细化点评等），并配置模型。
  - **API 配置**：配置 `api_config.json` 文件，填写各 workflow 对应的 API 地址（`learn_api_url`、`exam_api_url`、`recommend_api_url`、`stage_feedback_api_url`、`upload_url`）。
  - **远端安装DryRun**：在 Linux 环境通过 Miniconda 安装 DryRun 的步骤说明。
