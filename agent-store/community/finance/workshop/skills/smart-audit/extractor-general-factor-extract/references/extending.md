# 扩展凭证类型教程

## 添加 Prompt 配置

在 `assets/prompts/` 目录创建 `新类型.md` 或 `新类型.yaml`：

```yaml
name: 新类型
prompt: |
  请从图像中提取以下信息...
output_schema:
  type: object
  properties: ...
```

## 创建专用 Skill

1. 创建独立 skill 目录（参考 credit-letter-extractor）：
   ```
   skills/新类型-extractor/
   ├── SKILL.md
   ├── scripts/
   │   ├── extractor.py
   │   └── configs/
   │       └── SKILL.yaml
   ├── assets/
   │   └── prompts/
   └── tests/
   ```

2. 编写 `SKILL.md`（遵循 Agent Skills 规范）
3. 编写 `scripts/extractor.py` 实现提取逻辑
4. 在 `credential-extractor/scripts/configs/sub-skills.yaml` 中注册：
   ```yaml
   sub_skills:
     - name: 新类型-extractor
       path: ../新类型-extractor
       credential_type: 新类型
       skill_yaml: scripts/configs/SKILL.yaml
   ```
