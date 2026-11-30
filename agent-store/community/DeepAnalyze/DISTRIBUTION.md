# Distribution Maintenance

本仓库为 DeepAnalyze 的内部分发版,仅接收 bug 修复。

## 仓库关系

- **源仓库**:主开发,新功能 + bug 修复
- **本分发仓库**:仅 bug 修复

## Bug 修复 Port 流程

当源仓库修复一个 bug(commit hash 为 `<upstream-hash>`):

1. 在源仓库导出 patch:
   ```
   git -C /path/to/source/deepanalyze format-patch -1 <upstream-hash> -o /tmp/patches/
   ```
2. 应用到本分发仓库:
   ```
   git -C /path/to/dist-deepanalyze am /tmp/patches/0001-*.patch
   ```
3. 若上下文漂移导致冲突:手动 port 对应改动,`git am --skip` 跳过原 patch 后手动 commit
4. 测试 → 打新 patch tag(如 v1.0.1)→ push main + tag → 创建 release

## 不 Port 的内容

- 新功能 commit(分发版刻意滞后于源仓库的功能迭代)
- 重构/清理类 commit(除非修复了实际 bug)

## 版本号约定

- `v1.0.0`:初始分发版(对应源仓库 v1.0.0 tag)
- `v1.0.1`、`v1.0.2`...:bug 修复 patch 版本
- 不跟进 `v1.1.0`+ 的新功能版本(如需新功能,从源仓库重新导出新分发版)
