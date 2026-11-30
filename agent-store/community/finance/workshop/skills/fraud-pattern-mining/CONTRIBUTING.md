# 参与贡献

感谢您对涉案模式挖掘项目的关注！

## 行为准则

本项目采用开源社区通用行为准则。我们希望所有参与者都能营造一个开放、友好的社区环境。

## 贡献方式

### 报告问题

提交 Issue 时请包含：

- 问题描述
- 复现步骤
- 运行环境（Python 版本、操作系统）
- 相关日志或截图

### 提交代码

1. Fork 本仓库
2. 创建特性分支: `git checkout -b feature/your-feature`
3. 提交改动: `git commit -m 'feat: add xxx'`
4. 推送分支: `git push origin feature/your-feature`
5. 提交 Pull Request

### Commit 规范

参考 [Conventional Commits](https://www.conventionalcommits.org/)：

```
feat: 新功能
fix: 修复
docs: 文档
style: 代码格式
refactor: 重构
test: 测试
chore: 构建/工具
```

### 代码规范

- Python 代码遵循 PEP 8
- 所有函数需有类型注解和 docstring
- 新增功能需附带测试
- 保持模块间低耦合

### 开发环境

```bash
pip install -r requirements.txt
```

## 项目路线图

- [ ] 支持更多数据格式（Parquet, ORC）
- [ ] 集成 LLM 自动语义总结
- [ ] 扩展特征工程维度
- [ ] 支持流式增量聚类
- [ ] 多语言看板支持
